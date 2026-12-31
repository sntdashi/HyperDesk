package id.sntdashi.hyperdesk

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class SidecarUiState(
    val connected: Boolean = false,
    val status: String = "Searching Arch Linux…",
    val host: String = "",
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 0,
    val pingMs: Int = 0,
)

class SidecarClient(private val fallbackHost: String = "172.17.17.23") {
    companion object {
        private const val TAG = "HyperDesk"
        const val TCP_PORT = 47293
        const val UDP_PORT = 47294

        const val PKT_VIDEO: Byte = 0x01
        const val PKT_TOUCH: Byte = 0x02
        const val PKT_CONFIG: Byte = 0x03
        const val PKT_PING: Byte = 0x04

        const val ACT_DOWN: Byte = 0
        const val ACT_MOVE: Byte = 1
        const val ACT_UP: Byte = 2
        const val ACT_RIGHT_CLICK: Byte = 3
        const val ACT_SCROLL: Byte = 4
        const val ACT_MOVE_WIN: Byte = 5
        const val ACT_DISCONNECT: Byte = 6
    }

    private val _state = MutableStateFlow(SidecarUiState())
    val state: StateFlow<SidecarUiState> = _state

    private val running = AtomicBoolean(false)
    @Volatile private var surface: Surface? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var outStream: OutputStream? = null
    private val writeLock = Any()

    @Volatile private var customHost: String = fallbackHost
    @Volatile private var discoveredHost: String? = null

    private val framesDecoded = AtomicInteger(0)
    private val lastPingSentMs = AtomicLong(0L)

    private var workerThread: Thread? = null
    private var beaconThread: Thread? = null
    private var statsThread: Thread? = null

    fun setSurface(s: Surface?) {
        surface = s
    }

    fun setHost(h: String) {
        val clean = h.trim()
        if (clean.isNotEmpty()) {
            customHost = clean
            reconnectNow()
        }
    }

    fun reconnectNow() {
        try { socket?.close() } catch (_: Exception) {}
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        startUdpDiscovery()
        startStatsLoop()
        workerThread = Thread({ runClientLoop() }, "hyperdesk-net").apply {
            isDaemon = true
            start()
        }
    }

    fun stop(sendDisconnect: Boolean = false) {
        if (sendDisconnect) {
            sendTouch(ACT_DISCONNECT, 0f, 0f, 0f)
            try { Thread.sleep(60) } catch (_: Exception) {}
        }
        running.set(false)
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        outStream = null
    }

    fun sendTouch(action: Byte, nx: Float, ny: Float, dy: Float = 0f) {
        val out = outStream ?: return
        val buf = ByteBuffer.allocate(5 + 13)
        buf.put(PKT_TOUCH)
        buf.putInt(13)
        buf.put(action)
        buf.putFloat(nx)
        buf.putFloat(ny)
        buf.putFloat(dy)
        val bytes = buf.array()
        Thread {
            synchronized(writeLock) {
                try {
                    out.write(bytes)
                    out.flush()
                } catch (_: Exception) {}
            }
        }.start()
    }

    private fun sendPing() {
        val out = outStream ?: return
        val now = System.currentTimeMillis()
        lastPingSentMs.set(now)
        val buf = ByteBuffer.allocate(5 + 8)
        buf.put(PKT_PING)
        buf.putInt(8)
        buf.putLong(now)
        val bytes = buf.array()
        synchronized(writeLock) {
            try {
                out.write(bytes)
                out.flush()
            } catch (_: Exception) {}
        }
    }

    private fun startUdpDiscovery() {
        beaconThread = Thread({
            while (running.get()) {
                var ds: DatagramSocket? = null
                try {
                    ds = DatagramSocket(null).apply {
                        reuseAddress = true
                        soTimeout = 3000
                        bind(InetSocketAddress(UDP_PORT))
                    }
                    val buf = ByteArray(256)
                    val pkt = DatagramPacket(buf, buf.size)
                    while (running.get()) {
                        try {
                            ds.receive(pkt)
                            val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                            if (msg.startsWith("HYPERDESK|")) {
                                val ip = pkt.address.hostAddress
                                if (!ip.isNullOrBlank()) {
                                    discoveredHost = ip
                                }
                            }
                        } catch (_: Exception) {}
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "UDP listen retry: ${e.message}")
                    try { Thread.sleep(1500) } catch (_: Exception) {}
                } finally {
                    try { ds?.close() } catch (_: Exception) {}
                }
            }
        }, "hyperdesk-udp").apply {
            isDaemon = true
            start()
        }
    }

    private fun startStatsLoop() {
        statsThread = Thread({
            while (running.get()) {
                try { Thread.sleep(1000) } catch (_: Exception) {}
                if (_state.value.connected) {
                    val fps = framesDecoded.getAndSet(0)
                    _state.value = _state.value.copy(fps = fps)
                    sendPing()
                }
            }
        }, "hyperdesk-stats").apply {
            isDaemon = true
            start()
        }
    }

    private fun connectCandidate(): Pair<Socket, String>? {
        val candidates = LinkedHashSet<String>()
        candidates.add("127.0.0.1")
        discoveredHost?.let { candidates.add(it) }
        if (customHost.isNotBlank()) candidates.add(customHost)
        candidates.add("172.17.17.23")

        for (host in candidates) {
            if (!running.get()) return null
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.receiveBufferSize = 256 * 1024
                s.connect(InetSocketAddress(host, TCP_PORT), 700)
                s.soTimeout = 6000
                return s to host
            } catch (_: Exception) {}
        }
        return null
    }

    private fun runClientLoop() {
        while (running.get()) {
            _state.value = _state.value.copy(
                connected = false,
                fps = 0,
                status = "Connecting to Arch Linux…",
            )
            val pair = connectCandidate()
            if (pair == null) {
                try { Thread.sleep(900) } catch (_: Exception) {}
                continue
            }
            val (s, host) = pair
            socket = s
            outStream = s.getOutputStream()
            val label = if (host == "127.0.0.1") "ADB Tunnel" else host
            _state.value = _state.value.copy(
                connected = true,
                host = label,
                status = "Connected · $label",
            )
            Log.i(TAG, "Connected to HyperDesk host $host:$TCP_PORT")

            var codec: MediaCodec? = null
            var drainThread: Thread? = null
            val codecRunning = AtomicBoolean(false)
            var videoW = 1920
            var videoH = 1080
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            var configured = false
            var ptsUs = 0L

            fun releaseCodec() {
                codecRunning.set(false)
                try { drainThread?.interrupt() } catch (_: Exception) {}
                try { codec?.stop() } catch (_: Exception) {}
                try { codec?.release() } catch (_: Exception) {}
                codec = null
                configured = false
            }

            fun tryStartCodec(): Boolean {
                val surf = surface ?: return false
                if (!surf.isValid) return false
                val spsBytes = sps ?: return false
                val ppsBytes = pps ?: return false
                try {
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoW, videoH)
                    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(spsBytes))
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(ppsBytes))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    dec.configure(fmt, surf, null, 0)
                    dec.start()
                    codec = dec
                    configured = true
                    codecRunning.set(true)

                    drainThread = Thread({
                        val info = MediaCodec.BufferInfo()
                        while (codecRunning.get() && running.get()) {
                            try {
                                val outIdx = dec.dequeueOutputBuffer(info, 16_000)
                                if (outIdx >= 0) {
                                    dec.releaseOutputBuffer(outIdx, true)
                                    framesDecoded.incrementAndGet()
                                }
                            } catch (_: Exception) {
                                break
                            }
                        }
                    }, "hyperdesk-decode").apply {
                        isDaemon = true
                        start()
                    }
                    Log.i(TAG, "Hardware H.264 MediaCodec started ${videoW}x${videoH}")
                    return true
                } catch (e: Exception) {
                    Log.e(TAG, "MediaCodec init failed: ${e.message}")
                    releaseCodec()
                    return false
                }
            }

            try {
                val dis = DataInputStream(BufferedInputStream(s.getInputStream(), 256 * 1024))
                while (running.get()) {
                    val pktType = dis.readByte()
                    val plen = dis.readInt()
                    if (plen < 0 || plen > 8 * 1024 * 1024) break
                    val payload = ByteArray(plen)
                    if (plen > 0) dis.readFully(payload)

                    when (pktType) {
                        PKT_CONFIG -> {
                            if (payload.size >= 8) {
                                val bb = ByteBuffer.wrap(payload)
                                videoW = bb.int.coerceIn(640, 3840)
                                videoH = bb.int.coerceIn(480, 2160)
                                _state.value = _state.value.copy(width = videoW, height = videoH)
                            }
                        }
                        PKT_PING -> {
                            val sent = lastPingSentMs.get()
                            if (sent > 0) {
                                val rtt = (System.currentTimeMillis() - sent).toInt().coerceIn(1, 999)
                                _state.value = _state.value.copy(pingMs = rtt)
                            }
                        }
                        PKT_VIDEO -> {
                            if (payload.size < 5) continue
                            val nalType = payload[4].toInt() and 0x1F
                            if (nalType == 7) {
                                sps = payload
                                if (!configured) tryStartCodec()
                                continue
                            } else if (nalType == 8) {
                                pps = payload
                                if (!configured) tryStartCodec()
                                continue
                            }
                            if (!configured && !tryStartCodec()) continue
                            val dec = codec ?: continue
                            val inIdx = try { dec.dequeueInputBuffer(25_000) } catch (_: Exception) { -1 }
                            if (inIdx >= 0) {
                                val ib = dec.getInputBuffer(inIdx)
                                if (ib != null) {
                                    ib.clear()
                                    ib.put(payload)
                                    ptsUs += 16_667L
                                    dec.queueInputBuffer(inIdx, 0, payload.size, ptsUs, 0)
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Stream closed: ${e.message}")
            } finally {
                releaseCodec()
                try { s.close() } catch (_: Exception) {}
                socket = null
                outStream = null
            }
            if (running.get()) {
                try { Thread.sleep(600) } catch (_: Exception) {}
            }
        }
    }
}
