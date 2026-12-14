package com.openmirror.roku

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder

data class RokuDevice(
    val ip: String,
    val name: String,
    val model: String
)

object RokuDiscovery {

    private const val SSDP_ADDR = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val M_SEARCH =
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "ST: roku:ecp\r\n\r\n"

    suspend fun discover(timeoutMs: Int = 2500): List<RokuDevice> = withContext(Dispatchers.IO) {
        val foundIps = linkedSetOf<String>()
        val socket = DatagramSocket()
        socket.soTimeout = 500
        try {
            val bytes = M_SEARCH.toByteArray()
            val packet = DatagramPacket(bytes, bytes.size, InetAddress.getByName(SSDP_ADDR), SSDP_PORT)
            socket.send(packet)

            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    val text = String(resp.data, 0, resp.length)
                    if (text.contains("roku:ecp", ignoreCase = true)) {
                        foundIps.add(resp.address.hostAddress ?: continue)
                    }
                } catch (_: Exception) {
                    // Timeout slice; continue until deadline
                }
            }
        } finally {
            socket.close()
        }

        foundIps.map { ip -> fetchDeviceInfo(ip) }
    }

    private fun fetchDeviceInfo(ip: String): RokuDevice {
        return try {
            val conn = URL("http://$ip:8060/query/device-info").openConnection() as HttpURLConnection
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            val xml = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val friendly = extractTag(xml, "friendly-device-name")
                ?: extractTag(xml, "user-device-name")
                ?: "Roku TV"
            val model = extractTag(xml, "friendly-model-name")
                ?: extractTag(xml, "model-name")
                ?: "Roku"
            RokuDevice(ip = ip, name = friendly, model = model)
        } catch (_: Exception) {
            RokuDevice(ip = ip, name = "Roku ($ip)", model = "Roku")
        }
    }

    private fun extractTag(xml: String, tag: String): String? {
        val regex = Regex("<$tag>(.*?)</$tag>")
        return regex.find(xml)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun launchReceiver(
        rokuIp: String,
        streamUrl: String,
        mode: String = "hls",
        audioUrl: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(streamUrl, "UTF-8")
        val modeEnc = URLEncoder.encode(mode, "UTF-8")
        val audioPart = if (!audioUrl.isNullOrEmpty()) "&audioUrl=${URLEncoder.encode(audioUrl, "UTF-8")}" else ""
        val isDevActive = try {
            val conn = URL("http://$rokuIp:8060/query/active-app").openConnection() as HttpURLConnection
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            val xml = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            xml.contains("id=\"dev\"")
        } catch (_: Exception) {
            false
        }
        if (isDevActive) {
            postEmpty("http://$rokuIp:8060/input?streamUrl=$encoded&mode=$modeEnc$audioPart")
        } else {
            postEmpty("http://$rokuIp:8060/launch/dev?streamUrl=$encoded&mode=$modeEnc$audioPart")
        }
    }

    suspend fun stopReceiver(rokuIp: String) = withContext(Dispatchers.IO) {
        postEmpty("http://$rokuIp:8060/input?action=stop")
    }

    private fun postEmpty(urlStr: String): Boolean {
        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            conn.doOutput = true
            conn.outputStream.close()
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }
}
