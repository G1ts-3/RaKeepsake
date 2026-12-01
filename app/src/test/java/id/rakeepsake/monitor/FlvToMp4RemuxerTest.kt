package id.rakeepsake.monitor

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class FlvToMp4RemuxerTest {

    @Test
    fun scanHeaders_acceptsAudioOnlyFlvWithAacSequenceHeader() {
        // Bangun berkas FLV minimal khusus audio AAC (tanpa tag video/SPS/PPS sama sekali)
        val out = ByteArrayOutputStream()
        // FLV header: "FLV", version 1, flags 0x04 (audio only), dataOffset 9, prevTagSize0 = 0
        out.write(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 0x04, 0, 0, 0, 9, 0, 0, 0, 0))

        // Tag 8 (Audio AAC sequence header): 0xAF = AAC 44kHz 16-bit stereo, 0x00 = seq header, ASC = 0x11 0x90 (48kHz stereo LC)
        val ascTag = byteArrayOf(0xAF.toByte(), 0x00, 0x11, 0x90.toByte())
        writeFlvTag(out, tagType = 8, payload = ascTag)

        // Tag 8 (Audio raw AAC frame dummy)
        val aacFrame = byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x00, 0x01, 0x02)
        writeFlvTag(out, tagType = 8, payload = aacFrame)

        val tmp = File.createTempFile("audio_only_", ".flv")
        try {
            tmp.writeBytes(out.toByteArray())
            val headers = FlvToMp4Remuxer.scanHeaders(tmp)
            assertNotNull(headers)
            assertNull(headers!!.sps)
            assertNull(headers.pps)
            assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), headers.asc)
            assertEquals(48000, headers.sampleRate)
            assertEquals(2, headers.channels)
        } finally {
            tmp.delete()
        }
    }

    private fun writeFlvTag(out: ByteArrayOutputStream, tagType: Int, payload: ByteArray) {
        val len = payload.size
        out.write(tagType)
        out.write((len shr 16) and 0xFF)
        out.write((len shr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(byteArrayOf(0, 0, 0, 0, 0, 0, 0)) // timestamp + streamId
        out.write(payload)
        val total = 11 + len
        out.write((total shr 24) and 0xFF)
        out.write((total shr 16) and 0xFF)
        out.write((total shr 8) and 0xFF)
        out.write(total and 0xFF)
    }
}
