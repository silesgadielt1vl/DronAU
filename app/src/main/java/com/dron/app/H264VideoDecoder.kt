package com.dron.app

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Decodifica H.264 con MediaCodec y renderiza directo en la Surface de la TextureView. */
class H264VideoDecoder {

    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var thread: Thread? = null
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false

    var onFirstFrame: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @Volatile var decodedFrames = 0L
        private set

    // SPS / PPS típicos del Tello (960x720). El stream trae los suyos, esto solo ayuda a arrancar.
    private val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x4d, 0x40, 0x28, 0x95.toByte(), 0xa0.toByte(), 0x3c, 0x05, 0xb9.toByte())
    private val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xee.toByte(), 0x3c, 0x80.toByte())

    fun start(texture: SurfaceTexture) {
        stop()
        decodedFrames = 0
        val s = Surface(texture)
        surface = s
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 960, 720)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, s, null, 0)
        c.start()
        codec = c
        queue.clear()
        running = true
        thread = Thread({ loop(c) }, "tello-decoder").apply { isDaemon = true; start() }
    }

    fun feed(data: ByteArray) {
        if (!running) return
        if (queue.size > 40) queue.clear()
        queue.offer(data)
    }

    private fun loop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var shown = false
        while (running) {
            try {
                val data = queue.poll(30, TimeUnit.MILLISECONDS)
                if (data != null) {
                    val idx = c.dequeueInputBuffer(30_000)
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
            } catch (e: IllegalStateException) {
                if (running) onError?.invoke("decoder: ${e.message}")
                break
            } catch (e: Exception) {
                // frame corrupto: se ignora y se sigue
            }
        }
    }

    fun stop() {
        running = false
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
