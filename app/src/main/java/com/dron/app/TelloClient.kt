package com.dron.app

import android.net.Network
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Cliente UDP del DJI Tello (192.168.10.1). */
class TelloClient(private val network: Network?) {

    companion object {
        const val IP = "192.168.10.1"
        const val CMD_PORT = 8889
        const val STATE_PORT = 8890
        const val VIDEO_PORT = 11111
        private const val FULL_PACKET = 1460
    }

    private val addr: InetAddress = InetAddress.getByName(IP)
    private var cmdSocket: DatagramSocket? = null
    private var stateSocket: DatagramSocket? = null
    private var videoSocket: DatagramSocket? = null
    private val responses = LinkedBlockingQueue<String>()
    private val lock = Any()

    @Volatile private var running = false
    @Volatile private var rcPaused = false
    @Volatile private var videoRunning = false
    @Volatile private var flying = false
    @Volatile private var busyCmd = false
    @Volatile private var disconnectedNotified = false
    @Volatile private var lastPacketMs = 0L
    @Volatile private var lr = 0
    @Volatile private var fb = 0
    @Volatile private var ud = 0
    @Volatile private var yaw = 0

    /** Contadores de diagnóstico del video y telemetría. */
    @Volatile var videoPackets = 0L
        private set
    @Volatile var videoFrames = 0L
        private set
    @Volatile var lastBattery: Int? = null
        private set
    @Volatile var lastHeightCm: Int? = null
        private set

    private fun newSocket(port: Int): DatagramSocket {
        val s = DatagramSocket(null)
        s.reuseAddress = true
        try {
            network?.bindSocket(s)
        } catch (_: Exception) {
            // bindProcessToNetwork ya cubre este caso
        }
        s.bind(InetSocketAddress(port))
        return s
    }

    fun open() {
        close()
        val s = newSocket(0)
        cmdSocket = s
        running = true
        Thread({
            val buf = ByteArray(1024)
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    lastPacketMs = System.currentTimeMillis()
                    responses.offer(String(p.data, 0, p.length, Charsets.UTF_8).trim())
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }, "tello-cmd-rx").apply { isDaemon = true }.start()

        // Bucle de rc (10 Hz): solo mientras el dron está en vuelo
        Thread({
            while (running) {
                if (flying && !rcPaused) sendRaw("rc $lr $fb $ud $yaw")
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            }
        }, "tello-rc").apply { isDaemon = true }.start()
    }

    private fun sendRaw(cmd: String) {
        try {
            val data = cmd.toByteArray(Charsets.UTF_8)
            cmdSocket?.send(DatagramPacket(data, data.size, addr, CMD_PORT))
        } catch (_: Exception) {
        }
    }

    /** Envía una consulta y devuelve la respuesta cruda o null si vence el timeout. */
    fun sendQuery(cmd: String, timeoutMs: Long = 3000): String? = synchronized(lock) {
        busyCmd = true
        try {
            responses.clear()
            sendRaw(cmd)
            responses.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            busyCmd = false
        }
    }

    /** Envía un comando y espera "ok". */
    fun sendWait(cmd: String, timeoutMs: Long = 5000): Boolean {
        val r = sendQuery(cmd, timeoutMs) ?: return false
        return r.lowercase().contains("ok")
    }

    /**
     * Escucha telemetría del Tello (puerto 8890) y supervisa la conexión.
     * Si el dron deja de enviar telemetría/video y no responde a 2 sondas "battery?",
     * dispara onDisconnected una sola vez.
     */
    fun startConnectionMonitor(onDisconnected: () -> Unit) {
        lastPacketMs = System.currentTimeMillis()
        disconnectedNotified = false

        // 1) Receptor pasivo de estado (UDP 8890)
        try {
            val ss = newSocket(STATE_PORT)
            ss.soTimeout = 2000
            stateSocket = ss
            Thread({
                val buf = ByteArray(512)
                while (running) {
                    try {
                        val p = DatagramPacket(buf, buf.size)
                        ss.receive(p)
                        lastPacketMs = System.currentTimeMillis()
                        parseState(String(p.data, 0, p.length, Charsets.UTF_8))
                    } catch (_: SocketTimeoutException) {
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }, "tello-state-rx").apply { isDaemon = true }.start()
        } catch (_: Exception) {
            // Si 8890 no está disponible, el watchdog igual usa sondas "battery?"
        }

        // 2) Watchdog de conexión
        Thread({
            var missedProbes = 0
            while (running && !disconnectedNotified) {
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
                if (!running || disconnectedNotified) break
                if (busyCmd) continue
                val silenceMs = System.currentTimeMillis() - lastPacketMs
                if (silenceMs > 3500L) {
                    val reply = sendQuery("battery?", 2000)
                    if (reply != null) {
                        missedProbes = 0
                        reply.trim().toIntOrNull()?.let { lastBattery = it }
                    } else {
                        missedProbes++
                        if (missedProbes >= 2 && running && !disconnectedNotified) {
                            disconnectedNotified = true
                            flying = false
                            onDisconnected()
                            break
                        }
                    }
                } else {
                    missedProbes = 0
                }
            }
        }, "tello-watchdog").apply { isDaemon = true }.start()
    }

    internal fun parseState(raw: String) {
        for (part in raw.split(';')) {
            val idx = part.indexOf(':')
            if (idx <= 0) continue
            val k = part.substring(0, idx).trim()
            val v = part.substring(idx + 1).trim()
            when (k) {
                "bat" -> v.toIntOrNull()?.let { lastBattery = it }
                "h" -> v.toIntOrNull()?.let { lastHeightCm = it }
            }
        }
    }

    fun handshake(): Boolean {
        repeat(4) { attempt ->
            if (sendWait("command", 1800)) return true
            // Si el Tello ya seguía en modo SDK tras una desconexión rápida, battery? responde al instante
            if (attempt >= 1) {
                val bat = sendQuery("battery?", 1500)?.trim()?.toIntOrNull()
                if (bat != null) {
                    lastBattery = bat
                    return true
                }
            }
        }
        return false
    }

    fun sendStreamOffSync() {
        sendRaw("streamoff")
    }

    fun takeoff(): Boolean {
        rcPaused = true
        setRc(0, 0, 0, 0)
        return try {
            val ok = sendWait("takeoff", 12000)
            if (ok) flying = true
            ok
        } finally {
            rcPaused = false
        }
    }

    fun land(): Boolean {
        flying = false
        setRc(0, 0, 0, 0)
        return sendWait("land", 12000)
    }

    fun setRc(lr: Int, fb: Int, ud: Int, yaw: Int) {
        this.lr = lr.coerceIn(-100, 100)
        this.fb = fb.coerceIn(-100, 100)
        this.ud = ud.coerceIn(-100, 100)
        this.yaw = yaw.coerceIn(-100, 100)
    }

    fun sendAsync(cmd: String) {
        Thread { sendWait(cmd, 2000) }.start()
    }

    internal fun nalType(b: ByteArray): Int {
        if (b.size > 5 && b[0] == 0.toByte() && b[1] == 0.toByte()) {
            if (b[2] == 1.toByte()) return b[3].toInt() and 0x1f
            if (b[2] == 0.toByte() && b[3] == 1.toByte()) return b[4].toInt() and 0x1f
        }
        return -1
    }

    /**
     * Abre el socket de video (11111) y entrega frames completos.
     * Conviene llamarlo ANTES de enviar "streamon" para no perder el primer keyframe.
     * El SPS/PPS (paquetes chicos) se junta con el frame que sigue.
     */
    fun startVideo(onFrame: (ByteArray) -> Unit) {
        stopVideo()
        videoPackets = 0
        videoFrames = 0
        val s = newSocket(VIDEO_PORT)
        s.soTimeout = 2000
        try { s.receiveBufferSize = 2 * 1024 * 1024 } catch (_: Exception) {}
        videoSocket = s
        videoRunning = true
        Thread({
            val buf = ByteArray(2048)
            val frame = ByteArrayOutputStream(32 * 1024)
            var pending = ByteArray(0)
            while (videoRunning) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    lastPacketMs = System.currentTimeMillis()
                    videoPackets++
                    frame.write(p.data, 0, p.length)
                    if (p.length < FULL_PACKET) {
                        val bytes = frame.toByteArray()
                        frame.reset()
                        if (bytes.size > 5) {
                            val t = nalType(bytes)
                            if (t == 7 || t == 8) {
                                pending += bytes
                            } else {
                                val out = if (pending.isNotEmpty()) pending + bytes else bytes
                                pending = ByteArray(0)
                                videoFrames++
                                onFrame(out)
                            }
                        }
                    } else if (frame.size() > 500_000) {
                        frame.reset()
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!videoRunning) break
                }
            }
        }, "tello-video-rx").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }.start()
    }

    fun stopVideo() {
        videoRunning = false
        try { videoSocket?.close() } catch (_: Exception) {}
        videoSocket = null
    }

    fun close() {
        running = false
        flying = false
        stopVideo()
        try { stateSocket?.close() } catch (_: Exception) {}
        stateSocket = null
        try { cmdSocket?.close() } catch (_: Exception) {}
        cmdSocket = null
    }
}
