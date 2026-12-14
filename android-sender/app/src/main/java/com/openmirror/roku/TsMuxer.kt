package com.openmirror.roku

import java.io.ByteArrayOutputStream

/**
 * Spec-compliant MPEG-TS muxer for H.264 Annex-B (PID 0x0100) + optional AAC ADTS (PID 0x0101).
 * Prepends H.264 AUD NALUs, sets random_access_indicator on keyframes, emits periodic PCR with
 * 100ms decode lead, and writes PAT + PMT at the start of every segment.
 */
class TsMuxer {

    companion object {
        private const val PACKET_SIZE = 188
        private const val PID_PAT = 0x0000
        private const val PID_PMT = 0x1000
        private const val PID_VIDEO = 0x0100
        private const val PID_AUDIO = 0x0101
        private val H264_AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())
    }

    var hasAudio: Boolean = true

    private var patCc = 0
    private var pmtCc = 0
    private var videoCc = 0
    private var audioCc = 0
    private var videoFrameCount = 0

    private val out = ByteArrayOutputStream(512 * 1024)

    fun startNewSegment() {
        out.reset()
        videoFrameCount = 0
        writePat()
        writePmt()
    }

    fun finishSegment(): ByteArray = out.toByteArray()

    fun writeVideoFrame(annexBData: ByteArray, ptsUs: Long, isKeyFrame: Boolean) {
        val pts90k = ((ptsUs.coerceAtLeast(0L) * 90L) / 1000L) and 0x1FFFFFFFFL
        val withAud = ByteArray(H264_AUD.size + annexBData.size).also {
            System.arraycopy(H264_AUD, 0, it, 0, H264_AUD.size)
            System.arraycopy(annexBData, 0, it, H264_AUD.size, annexBData.size)
        }
        val pes = buildPesHeader(streamId = 0xE0, pts90k = pts90k, payloadLen = withAud.size, isVideo = true)
        val emitPcr = isKeyFrame || (videoFrameCount % 3 == 0)
        videoFrameCount++
        val pcr90k = if (emitPcr) (pts90k - 9000L).coerceAtLeast(0L) else null
        writeTsPackets(
            pid = PID_VIDEO,
            pesHeader = pes,
            payload = withAud,
            pcr90k = pcr90k,
            randomAccess = isKeyFrame,
            nextCc = { val c = videoCc; videoCc = (videoCc + 1) and 0x0F; c }
        )
    }

    fun writeAudioFrame(adtsData: ByteArray, ptsUs: Long) {
        if (!hasAudio) return
        val pts90k = ((ptsUs.coerceAtLeast(0L) * 90L) / 1000L) and 0x1FFFFFFFFL
        val pes = buildPesHeader(streamId = 0xC0, pts90k = pts90k, payloadLen = adtsData.size, isVideo = false)
        writeTsPackets(
            pid = PID_AUDIO,
            pesHeader = pes,
            payload = adtsData,
            pcr90k = null,
            randomAccess = false,
            nextCc = { val c = audioCc; audioCc = (audioCc + 1) and 0x0F; c }
        )
    }

    private fun buildPesHeader(streamId: Int, pts90k: Long, payloadLen: Int, isVideo: Boolean): ByteArray {
        val ptsBits = encodePts(pts90k)
        val totalAfterLen = 3 + 5 + payloadLen
        val pesLen = if (isVideo && totalAfterLen > 0xFFFF) 0 else totalAfterLen
        return byteArrayOf(
            0x00, 0x00, 0x01, streamId.toByte(),
            ((pesLen ushr 8) and 0xFF).toByte(), (pesLen and 0xFF).toByte(),
            0x80.toByte(),
            0x80.toByte(),
            0x05,
            ptsBits[0], ptsBits[1], ptsBits[2], ptsBits[3], ptsBits[4]
        )
    }

    private fun encodePts(pts90k: Long): ByteArray {
        val p = pts90k and 0x1FFFFFFFFL
        return byteArrayOf(
            (0x20 or (((p ushr 30) and 0x07).toInt() shl 1) or 0x01).toByte(),
            ((p ushr 22) and 0xFF).toByte(),
            ((((p ushr 15) and 0x7F).toInt() shl 1) or 0x01).toByte(),
            ((p ushr 7) and 0xFF).toByte(),
            (((p and 0x7F).toInt() shl 1) or 0x01).toByte()
        )
    }

    private inline fun writeTsPackets(
        pid: Int,
        pesHeader: ByteArray,
        payload: ByteArray,
        pcr90k: Long?,
        randomAccess: Boolean,
        nextCc: () -> Int
    ) {
        val combined = ByteArray(pesHeader.size + payload.size)
        System.arraycopy(pesHeader, 0, combined, 0, pesHeader.size)
        System.arraycopy(payload, 0, combined, pesHeader.size, payload.size)

        var offset = 0
        var first = true
        while (offset < combined.size) {
            val pkt = ByteArray(PACKET_SIZE) { 0xFF.toByte() }
            pkt[0] = 0x47
            val pusi = if (first) 0x40 else 0x00
            pkt[1] = (pusi or ((pid ushr 8) and 0x1F)).toByte()
            pkt[2] = (pid and 0xFF).toByte()

            val includePcr = first && pcr90k != null
            val includeRai = first && randomAccess
            val remaining = combined.size - offset
            val pcrAdaptBytes = if (includePcr) 8 else if (includeRai) 2 else 0
            val needStuffing = remaining < (184 - pcrAdaptBytes)

            val payloadStart: Int
            if (includePcr || includeRai || needStuffing) {
                pkt[3] = (0x30 or nextCc()).toByte()
                val minAdapt = if (includePcr) 8 else 2
                val maxPayload = 184 - minAdapt
                val toWrite = minOf(remaining, maxPayload)
                val adaptLen = 184 - 1 - toWrite
                pkt[4] = adaptLen.toByte()
                val flags = (if (includeRai) 0x40 else 0x00) or (if (includePcr) 0x10 else 0x00)
                pkt[5] = flags.toByte()
                if (includePcr) {
                    val base = pcr90k!! and 0x1FFFFFFFFL
                    pkt[6] = ((base ushr 25) and 0xFF).toByte()
                    pkt[7] = ((base ushr 17) and 0xFF).toByte()
                    pkt[8] = ((base ushr 9) and 0xFF).toByte()
                    pkt[9] = ((base ushr 1) and 0xFF).toByte()
                    pkt[10] = ((((base and 0x01) shl 7) or 0x7E)).toByte()
                    pkt[11] = 0x00
                }
                payloadStart = 5 + adaptLen
            } else {
                pkt[3] = (0x10 or nextCc()).toByte()
                payloadStart = 4
            }

            val copyLen = minOf(remaining, PACKET_SIZE - payloadStart)
            System.arraycopy(combined, offset, pkt, payloadStart, copyLen)
            out.write(pkt)
            offset += copyLen
            first = false
        }
    }

    private fun writePat() {
        val section = byteArrayOf(
            0x00,
            0x00,
            0xB0.toByte(), 0x0D,
            0x00, 0x01,
            0xC1.toByte(),
            0x00, 0x00,
            0x00, 0x01,
            (0xE0 or ((PID_PMT ushr 8) and 0x1F)).toByte(), (PID_PMT and 0xFF).toByte()
        )
        writePsiPacket(PID_PAT, section, patCc.also { patCc = (patCc + 1) and 0x0F })
    }

    private fun writePmt() {
        val section = if (hasAudio) {
            byteArrayOf(
                0x00,
                0x02,
                0xB0.toByte(), 0x17, // section_length = 23 (video + audio)
                0x00, 0x01,
                0xC1.toByte(),
                0x00, 0x00,
                (0xE0 or ((PID_VIDEO ushr 8) and 0x1F)).toByte(), (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00,
                0x1B,
                (0xE0 or ((PID_VIDEO ushr 8) and 0x1F)).toByte(), (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00,
                0x0F,
                (0xE0 or ((PID_AUDIO ushr 8) and 0x1F)).toByte(), (PID_AUDIO and 0xFF).toByte(),
                0xF0.toByte(), 0x00
            )
        } else {
            byteArrayOf(
                0x00,
                0x02,
                0xB0.toByte(), 0x12, // section_length = 18 (video only)
                0x00, 0x01,
                0xC1.toByte(),
                0x00, 0x00,
                (0xE0 or ((PID_VIDEO ushr 8) and 0x1F)).toByte(), (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00,
                0x1B,
                (0xE0 or ((PID_VIDEO ushr 8) and 0x1F)).toByte(), (PID_VIDEO and 0xFF).toByte(),
                0xF0.toByte(), 0x00
            )
        }
        writePsiPacket(PID_PMT, section, pmtCc.also { pmtCc = (pmtCc + 1) and 0x0F })
    }

    private fun writePsiPacket(pid: Int, sectionWithPointer: ByteArray, cc: Int) {
        val pkt = ByteArray(PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or ((pid ushr 8) and 0x1F)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or cc).toByte()

        System.arraycopy(sectionWithPointer, 0, pkt, 4, sectionWithPointer.size)
        val crc = mpegCrc32(sectionWithPointer, 1, sectionWithPointer.size - 1)
        val crcPos = 4 + sectionWithPointer.size
        pkt[crcPos] = ((crc ushr 24) and 0xFF).toByte()
        pkt[crcPos + 1] = ((crc ushr 16) and 0xFF).toByte()
        pkt[crcPos + 2] = ((crc ushr 8) and 0xFF).toByte()
        pkt[crcPos + 3] = (crc and 0xFF).toByte()
        out.write(pkt)
    }

    private fun mpegCrc32(data: ByteArray, offset: Int, length: Int): Int {
        var crc = -1
        for (i in offset until (offset + length)) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and Integer.MIN_VALUE) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }
}
