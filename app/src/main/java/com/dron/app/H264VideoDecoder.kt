package com.dron.app

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Decodifica H.264 con MediaCodec en baja latencia y renderiza directo en la Surface.
 * Nunca descarta P-frames sin esperar el próximo keyframe (IDR/SPS), evitando pantallas verdes.
 */
class H264VideoDecoder {

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var thread: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false
    @Volatile private var waitingForKeyframe = false

    var onFirstFrame: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onFatalRestart: (() -> Unit)? = null

    @Volatile var decodedFrames = 0L
        private set

    // SPS / PPS típicos del Tello (960x720). El stream trae los suyos, esto solo ayuda a arrancar.
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x4d, 0x40, 0x28, 0x95.toByte(), 0xa0.toByte(), 0x3c, 0x05, 0xb9.toByte())
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xee.toByte(), 0x3c, 0x80.toByte())

    fun start(texture: SurfaceTexture) {
        stop()
        decodedFrames = 0
        waitingForKeyframe = false
        val s = Surface(texture)
        surface = s
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(format, s, null, 0)
        } catch (_: Exception) {
            val fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
            }
            c.configure(fallback, s, null, 0)
        }
        c.start()
        codec = c
        queue.clear()
        running = true
        thread = Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) } catch (_: Exception) {}
            loop(c)
        }, "tello-decoder").apply { isDaemon = true; start() }
    }

    /** Devuelve true si el frame contiene un NAL IDR (5) o SPS (7), seguro para reiniciar decodificación limpia. */
    private fun containsKeyframe(b: ByteArray): Boolean {
        var i = 0
        val limit = b.size - 4
        while (i < limit) {
            if (b[i] == 0.toByte() && b[i + 1] == 0.toByte()) {
                val nalIdx = when {
                    b[i + 2] == 1.toByte() -> i + 3
                    b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte() && i + 4 < b.size -> i + 4
                    else -> -1
                }
                if (nalIdx >= 0) {
                    val t = b[nalIdx].toInt() and 0x1f
                    if (t == 5 || t == 7) return true
                    i = nalIdx
                    continue
                }
            }
            i++
        }
        return false
    }

    fun feed(data: ByteArray) {
        if (!running) return
        val isKey = containsKeyframe(data)
        if (waitingForKeyframe) {
            if (!isKey) return
            waitingForKeyframe = false
        }
        // Si llega un keyframe nuevo y había frames viejos acumulados, saltamos directo al keyframe limpio
        if (isKey && queue.size >= 3) {
            queue.clear()
        } else if (queue.size >= 18) {
            // Solo ante atraso real (>600ms) vaciamos y esperamos el próximo keyframe (evita pantalla verde)
            queue.clear()
            if (!isKey) {
                waitingForKeyframe = true
                return
            }
        }
        queue.offer(data)
    }

    private fun loop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var shown = false
        while (running) {
            try {
                val data = queue.poll(5, TimeUnit.MILLISECONDS)
                if (data != null) {
                    val idx = c.dequeueInputBuffer(5_000)
                    if (idx >= 0) {
                        val buf = c.getInputBuffer(idx)
                        if (buf != null && data.size <= buf.capacity()) {
                            buf.clear()
                            buf.put(data)
                            c.queueInputBuffer(idx, 0, data.size, System.nanoTime() / 1000, 0)
                        } else {
                            c.queueInputBuffer(idx, 0, 0, 0, 0)
                        }
                    }
                }
                while (running) {
                    val out = c.dequeueOutputBuffer(info, 0)
                    if (out >= 0) {
                        c.releaseOutputBuffer(out, true)
                        decodedFrames++
                        if (!shown) {
                            shown = true
                            onFirstFrame?.invoke()
                        }
                    } else break
                }
            } catch (e: MediaCodec.CodecException) {
                if (!running) break
                // Error transitorio o paquete H.264 corrupto: limpiamos y esperamos próximo keyframe sin morir
                if (e.isTransient || e.isRecoverable) {
                    try {
                        c.flush()
                        queue.clear()
                        waitingForKeyframe = true
                    } catch (_: Exception) {
                        onFatalRestart?.invoke()
                        break
                    }
                } else {
                    onFatalRestart?.invoke()
                    break
                }
            } catch (e: IllegalStateException) {
                if (running) onFatalRestart?.invoke()
                break
            } catch (_: Exception) {
                // frame corrupto: se ignora y se sigue
            }
        }
    }

    fun stop() {
        running = false
        waitingForKeyframe = false
        try { thread?.join(500) } catch (_: Exception) {}
        thread = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
        try { surface?.release() } catch (_: Exception) {}
        surface = null
        queue.clear()
    }
}
