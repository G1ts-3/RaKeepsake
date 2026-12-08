package id.rakeepsake.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RecordingContinuityTest {

    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun parseHandleFallback_preservesUnderscoresInHandle() {
        assertEquals("mura_aozura", RecordingContinuity.parseHandleFallback("mura_aozura_20261207_0900.bin"))
        assertEquals("yoonieeroll_", RecordingContinuity.parseHandleFallback("yoonieeroll__20261207_0400_vid.mp4"))
        assertEquals("jkt48_nala", RecordingContinuity.parseHandleFallback("jkt48_nala_20261207_2106.ts"))
        assertEquals("comelcimol123", RecordingContinuity.parseHandleFallback("comelcimol123_20261207_1042.bin"))
    }

    @Test
    fun metaSidecar_writeReadAndDeleteRoundTrip() {
        val primary = File(tmpDir.root, "mura_aozura_20261207_0900.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val meta = ActiveRecordingMeta(
            accountId = 42L,
            recRowId = 99L,
            platform = "TIKTOK",
            handle = "mura_aozura",
            displayName = "Mura",
            startedAt = 1_795_400_000_000L,
            fileName = primary.name,
            audioFileName = null,
            isDash = false,
        )

        RecordingContinuity.writeMeta(primary, meta)
        assertTrue(RecordingContinuity.metaFileFor(primary).isFile)
        assertEquals(meta, RecordingContinuity.readMeta(primary))

        RecordingContinuity.deleteMeta(primary)
        assertFalse(RecordingContinuity.metaFileFor(primary).exists())
        assertNull(RecordingContinuity.readMeta(primary))
    }

    @Test
    fun trimFlvToLastCompleteTag_removesPartialCrashTailAndPreservesValidTags() {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('F'.code.toByte(), 'L'.code.toByte(), 'V'.code.toByte(), 1, 0x04, 0, 0, 0, 9, 0, 0, 0, 0))
        writeFlvTag(out, tagType = 8, payload = byteArrayOf(0xAF.toByte(), 0x00, 0x11, 0x90.toByte()))
        writeFlvTag(out, tagType = 8, payload = byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x00, 0x01, 0x02))
        val validBytes = out.toByteArray()

        val f = File(tmpDir.root, "partial_crash.bin")
        f.writeBytes(validBytes + byteArrayOf(8, 0, 0, 50, 0, 0, 0, 0, 0)) // tag terakhir terpotong saat crash

        val newLen = RecordingContinuity.trimFlvToLastCompleteTag(f)
        assertEquals(validBytes.size.toLong(), newLen)
        assertEquals(validBytes.size.toLong(), f.length())
        assertNotNull(FlvToMp4Remuxer.scanHeaders(f))
    }

    @Test
    fun trimFlvToLastCompleteTag_returnsMinusOneOnNonFlv() {
        val f = File(tmpDir.root, "not_flv.bin").apply { writeBytes(ByteArray(32) { 0x11 }) }
        assertEquals(-1L, RecordingContinuity.trimFlvToLastCompleteTag(f))
        assertEquals(32L, f.length())
    }

    @Test
    fun trimTsToPacketBoundary_truncatesPartialTrailingBytes() {
        val f = File(tmpDir.root, "partial.ts")
        val buf = ByteArray(188 * 3 + 55)
        for (pkt in 0 until 3) buf[pkt * 188] = 0x47
        buf[188 * 3] = 0x47 // paket ke-4 tidak utuh (hanya 55 byte)
        f.writeBytes(buf)

        val aligned = RecordingContinuity.trimTsToPacketBoundary(f)
        assertEquals(188L * 3L, aligned)
        assertEquals(188L * 3L, f.length())
    }

    @Test
    fun shouldDeferForResume_checksWindowBounds() {
        val now = 1_795_400_000_000L
        assertTrue(RecordingContinuity.shouldDeferForResume(now - 2 * 60_000L, nowMs = now))
        assertTrue(RecordingContinuity.shouldDeferForResume(now + 5_000L, nowMs = now))
        assertFalse(RecordingContinuity.shouldDeferForResume(now - RecordingContinuity.RESUME_WINDOW_MS - 1_000L, nowMs = now))
        assertFalse(RecordingContinuity.shouldDeferForResume(0L, nowMs = now))
    }

    @Test
    fun shouldEndDirectStream_waitsForOfflineConfirmationsOrGracePeriod() {
        val lastDataAt = 1_000_000L
        val grace = 5 * 60_000L

        // Error jaringan sesaat (belum 3x konfirmasi offline dan masih dalam grace 5 menit) -> JANGAN potong!
        assertFalse(
            RecordingContinuity.shouldEndDirectStream(
                nowMs = lastDataAt + 90_000L,
                lastDataReceivedAtMs = lastDataAt,
                offlineGraceMs = grace,
                confirmedOfflineChecks = 1,
            ),
        )
        assertFalse(
            RecordingContinuity.shouldEndDirectStream(
                nowMs = lastDataAt + 240_000L,
                lastDataReceivedAtMs = lastDataAt,
                offlineGraceMs = grace,
                confirmedOfflineChecks = 2,
            ),
        )

        // Terkonfirmasi offline 3x berturut-turut -> akhiri dengan bersih
        assertTrue(
            RecordingContinuity.shouldEndDirectStream(
                nowMs = lastDataAt + 45_000L,
                lastDataReceivedAtMs = lastDataAt,
                offlineGraceMs = grace,
                confirmedOfflineChecks = 3,
            ),
        )

        // Grace 5 menit tanpa data habis -> akhiri dengan bersih
        assertTrue(
            RecordingContinuity.shouldEndDirectStream(
                nowMs = lastDataAt + grace,
                lastDataReceivedAtMs = lastDataAt,
                offlineGraceMs = grace,
                confirmedOfflineChecks = 0,
            ),
        )
    }

    @Test
    fun isTransientNetworkThrowable_and_backoffDelayMs() {
        assertTrue(RecordingContinuity.isTransientNetworkThrowable(IOException("wrap", SocketTimeoutException("sleep"))))
        assertTrue(RecordingContinuity.isTransientNetworkThrowable(UnknownHostException("dns")))
        assertFalse(RecordingContinuity.isTransientNetworkThrowable(IllegalStateException("other")))

        assertEquals(2_000L, RecordingContinuity.backoffDelayMs(1))
        assertEquals(4_000L, RecordingContinuity.backoffDelayMs(2))
        assertEquals(6_000L, RecordingContinuity.backoffDelayMs(4))
        assertEquals(10_000L, RecordingContinuity.backoffDelayMs(8))
    }

    private fun writeFlvTag(out: ByteArrayOutputStream, tagType: Int, payload: ByteArray) {
        val len = payload.size
        out.write(tagType)
        out.write((len shr 16) and 0xFF)
        out.write((len shr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(byteArrayOf(0, 0, 0, 0, 0, 0, 0))
        out.write(payload)
        val total = 11 + len
        out.write((total shr 24) and 0xFF)
        out.write((total shr 16) and 0xFF)
        out.write((total shr 8) and 0xFF)
        out.write(total and 0xFF)
    }
}
