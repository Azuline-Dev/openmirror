package com.openmirror.roku

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class HlsServer(private val port: Int = 8765) {

    data class Segment(
        val index: Long,
        val durationSec: Double,
        val data: ByteArray,
        val discontinuity: Boolean = false
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    private val segments = ConcurrentHashMap<Long, Segment>()
    private val segmentOrder = ArrayDeque<Long>()
    private val nextIndex = AtomicLong(0)
    private val lock = Any()

    @Volatile private var videoWidth: Int = 1280
    @Volatile private var videoHeight: Int = 720
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private data class AudioClient(val out: OutputStream, val done: CountDownLatch = CountDownLatch(1))
    private val audioClients = CopyOnWriteArrayList<AudioClient>()

    enum class LinkQuality { EXCELLENT, FAIR, CONGESTED }
    @Volatile var onLinkQualityChanged: ((LinkQuality, Long) -> Unit)? = null
    @Volatile private var emaWriteMs: Double = 15.0
    @Volatile private var lastReportedQuality: LinkQuality = LinkQuality.EXCELLENT
    @Volatile private var lastQualityReportNs: Long = 0L

    fun start(): Int {
        if (running.getAndSet(true)) return serverSocket?.localPort ?: port
        val ss = try {
            ServerSocket(port)
        } catch (_: Exception) {
            ServerSocket(0)
        }
        serverSocket = ss
        executor.execute {
            while (running.get()) {
                try {
                    val client = ss.accept()
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        return ss.localPort
    }

    fun updateDimensions(width: Int, height: Int) {
        videoWidth = width
        videoHeight = height
    }

    fun updateJpegFrame(jpegBytes: ByteArray) {
        latestJpeg.set(jpegBytes)
    }

    fun hasJpegFrame(): Boolean = latestJpeg.get() != null

    fun pushAudioPcm(pcmBytes: ByteArray, length: Int) {
        if (audioClients.isEmpty()) return
        val slice = if (length == pcmBytes.size) pcmBytes else pcmBytes.copyOf(length)
        for (client in audioClients) {
            try {
                synchronized(client) {
                    client.out.write(slice)
                    client.out.flush()
                }
            } catch (_: Exception) {
                audioClients.remove(client)
                client.done.countDown()
            }
        }
    }

    private fun buildStreamingWavHeader(sampleRate: Int = 48000, channels: Int = 2, bitsPerSample: Int = 16): ByteArray {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = channels * bitsPerSample / 8
        val dataSize = 0x7FFFF000
        val riffSize = dataSize + 36
        fun leInt(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 24) and 0xFF).toByte()
        )
        fun leShort(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
        return "RIFF".toByteArray(Charsets.US_ASCII) +
            leInt(riffSize) +
            "WAVEfmt ".toByteArray(Charsets.US_ASCII) +
            leInt(16) +
            leShort(1) + // PCM
            leShort(channels) +
            leInt(sampleRate) +
            leInt(byteRate) +
            leShort(blockAlign) +
            leShort(bitsPerSample) +
            "data".toByteArray(Charsets.US_ASCII) +
            leInt(dataSize)
    }

    fun pushSegment(durationSec: Double, tsBytes: ByteArray, discontinuity: Boolean = false): Long {
        val idx = nextIndex.getAndIncrement()
        val seg = Segment(idx, durationSec.coerceAtLeast(0.20), tsBytes, discontinuity)
        synchronized(lock) {
            segments[idx] = seg
            segmentOrder.addLast(idx)
            // Advertise latest 3 segments (~3s window) for minimal Roku HLS lag,
            // while retaining 12 segments in RAM so Roku never hits 404 mid-fetch.
            while (segmentOrder.size > 3) {
                segmentOrder.removeFirst()
            }
            val oldestKeep = idx - 12
            if (oldestKeep >= 0) {
                segments.keys.removeIf { it < oldestKeep }
            }
        }
        return idx
    }

    fun segmentCount(): Int = synchronized(lock) { segmentOrder.size }

    private fun buildMasterPlaylist(): String {
        return "#EXTM3U\n" +
            "#EXT-X-VERSION:3\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=2128000,RESOLUTION=${videoWidth}x${videoHeight},CODECS=\"avc1.42E01F,mp4a.40.2\"\n" +
            "stream.m3u8\n"
    }

    private fun buildPlaylist(): String {
        val snapshot: List<Segment> = synchronized(lock) {
            segmentOrder.mapNotNull { segments[it] }
        }
        if (snapshot.isEmpty()) {
            return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n#EXT-X-MEDIA-SEQUENCE:0\n"
        }
        val firstSeq = snapshot.first().index
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:1\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(firstSeq).append('\n')
        sb.append("#EXT-X-START:TIME-OFFSET=-2.0,PRECISE=YES\n")
        sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n")
        for (seg in snapshot) {
            if (seg.discontinuity) {
                sb.append("#EXT-X-DISCONTINUITY\n")
            }
            sb.append(String.format(Locale.US, "#EXTINF:%.3f,\n", seg.durationSec))
            sb.append("seg_").append(seg.index).append(".ts\n")
        }
        return sb.toString()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val parts = requestLine.split(' ')
            val method = parts.getOrNull(0) ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore('?') ?: "/"
            val isHead = method.equals("HEAD", ignoreCase = true)
            val out = s.getOutputStream()

            if (path != "/frame.jpg") {
                Log.i("OpenMirror", "HTTP $method $path from ${s.inetAddress.hostAddress}")
            }

            when {
                path == "/master.m3u8" -> {
                    val body = buildMasterPlaylist().toByteArray(Charsets.UTF_8)
                    writeResponse(out, "application/vnd.apple.mpegurl", body, isHead)
                }
                path == "/stream.m3u8" -> {
                    val body = buildPlaylist().toByteArray(Charsets.UTF_8)
                    writeResponse(out, "application/vnd.apple.mpegurl", body, isHead)
                }
                path == "/audio.wav" -> {
                    val header =
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: audio/wav\r\n" +
                            "Cache-Control: no-cache, no-store\r\n" +
                            "Connection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    if (!isHead) {
                        out.write(buildStreamingWavHeader())
                        out.flush()
                        s.soTimeout = 0
                        val client = AudioClient(out)
                        audioClients.add(client)
                        try {
                            client.done.await()
                        } catch (_: InterruptedException) {
                        } finally {
                            audioClients.remove(client)
                        }
                    } else {
                        out.flush()
                    }
                }
                path == "/frame.jpg" -> {
                    val jpg = latestJpeg.get()
                    if (jpg != null) {
                        writeResponse(out, "image/jpeg", jpg, isHead)
                    } else {
                        out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                }
                path.startsWith("/seg_") && path.endsWith(".ts") -> {
                    val id = path.removePrefix("/seg_").removeSuffix(".ts").toLongOrNull()
                    val seg = id?.let { segments[it] }
                    if (seg != null) {
                        writeResponse(out, "video/mp2t", seg.data, isHead)
                    } else {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                }
                else -> {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        }
    }

    private fun writeResponse(out: java.io.OutputStream, contentType: String, body: ByteArray, isHead: Boolean) {
        val header =
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: $contentType\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
        val t0 = System.nanoTime()
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHead) out.write(body)
        out.flush()
        if (!isHead && body.size >= 8192) {
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            recordTransferLatency(ms)
        }
    }

    private fun recordTransferLatency(ms: Double) {
        emaWriteMs = emaWriteMs * 0.75 + ms * 0.25
        val q = when {
            emaWriteMs < 45.0 -> LinkQuality.EXCELLENT
            emaWriteMs < 110.0 -> LinkQuality.FAIR
            else -> LinkQuality.CONGESTED
        }
        val now = System.nanoTime()
        if (q != lastReportedQuality || (now - lastQualityReportNs) > 3_000_000_000L) {
            lastReportedQuality = q
            lastQualityReportNs = now
            onLinkQualityChanged?.invoke(q, emaWriteMs.toLong())
        }
    }

    fun clearStreamState() {
        latestJpeg.set(null)
        for (client in audioClients) {
            client.done.countDown()
        }
        audioClients.clear()
        synchronized(lock) {
            segments.clear()
            segmentOrder.clear()
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        clearStreamState()
    }
}
