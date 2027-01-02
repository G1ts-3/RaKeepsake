package id.rakeepsake.work

import id.rakeepsake.util.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class YoutubeDownloadUnitTest {
    @Test
    fun urlHelperExtractsIdsAndRejectsPlaylistsOrChannels() {
        assertTrue(YoutubeUrlHelper.isYoutubeUrl("https://www.youtube.com/watch?v=F8cGtzjLNEI&si=PXQQZ236v5wR1ftG"))
        assertTrue(YoutubeUrlHelper.isYoutubeUrl("Tonton https://youtu.be/F8cGtzjLNEI?si=PXQQZ236v5wR1ftG"))
        assertTrue(YoutubeUrlHelper.isYoutubeUrl("https://youtube.com/shorts/abcdefghijk?feature=share"))
        assertFalse(YoutubeUrlHelper.isYoutubeUrl("https://www.tiktok.com/@creator/video/1234567890"))

        assertEquals("F8cGtzjLNEI", YoutubeUrlHelper.extractVideoId("https://youtu.be/F8cGtzjLNEI?si=PXQQZ236v5wR1ftG"))
        assertEquals("F8cGtzjLNEI", YoutubeUrlHelper.extractVideoId("https://m.youtube.com/watch?v=F8cGtzjLNEI&t=42s"))
        assertEquals("F8cGtzjLNEI", YoutubeUrlHelper.extractVideoId("https://www.youtube.com/shorts/F8cGtzjLNEI"))
        assertEquals("F8cGtzjLNEI", YoutubeUrlHelper.extractVideoId("https://www.youtube.com/live/F8cGtzjLNEI?si=99"))
        assertEquals("F8cGtzjLNEI", YoutubeUrlHelper.extractVideoId("https://www.youtube-nocookie.com/embed/F8cGtzjLNEI"))
        assertEquals(
            "F8cGtzjLNEI",
            YoutubeUrlHelper.extractVideoId("https://www.youtube.com/attribution_link?u=%2Fwatch%3Fv%3DF8cGtzjLNEI%26feature%3Dshare"),
        )
        assertNull(YoutubeUrlHelper.extractVideoId("https://www.youtube.com/playlist?list=PL12345"))
        assertNull(YoutubeUrlHelper.extractVideoId("https://www.youtube.com/@SomeCreator"))
    }

    @Test
    fun coreYtdlpOptionsMatchSpecificationWithoutHardcodedPlayerClient() {
        val opts = YoutubeDownloadExecutor.buildCoreYtdlpOptions()
        assertTrue(opts.contains("-f" to "bv*+ba/b"))
        assertTrue(opts.contains("-S" to "res,fps,vcodec:h264,acodec:aac"))
        assertTrue(opts.contains("--merge-output-format" to "mp4"))
        assertTrue(opts.contains("--remux-video" to "mp4"))
        assertTrue(opts.contains("-c" to null))
        assertTrue(opts.any { it.first == "--retries" })
        assertTrue(opts.any { it.first == "--fragment-retries" })
        assertFalse(opts.any { it.first.contains("extractor-args") || (it.second?.contains("player_client") == true) })
    }

    @Test
    fun freeSpaceCheckRequiresApproxDoubleSizeWhenFreshAndAccountsForPartialOnResume() {
        val size9Gb = 9L * 1024L * 1024L * 1024L
        val minFree = 500L * 1024L * 1024L

        val freshRequired = YoutubeDownloadExecutor.requiredFreeBytesForWork(size9Gb, 0L, minFree)
        assertTrue("Expected >= 2x size (~18GB), got $freshRequired", freshRequired >= size9Gb * 2L)

        val partial5Gb = 5L * 1024L * 1024L * 1024L
        val resumeRequired = YoutubeDownloadExecutor.requiredFreeBytesForWork(size9Gb, partial5Gb, minFree)
        assertTrue("Expected resume headroom < fresh headroom", resumeRequired < freshRequired)
        assertTrue("Expected resume headroom >= ~13GB, got $resumeRequired", resumeRequired >= (size9Gb * 2L - partial5Gb))
    }

    @Test
    fun progressParserHandlesLargeGiBAndSpeedUnits() {
        val line = "[download]  12.5% of ~  9.30GiB at    4.50MiB/s ETA 30:12"
        val parsed = YoutubeDownloadExecutor.parseProgressLine(line)!!
        assertEquals(12.5f, parsed.percent, 0.01f)
        assertTrue(parsed.totalBytes > 9L * 1024L * 1024L * 1024L)
        assertTrue(parsed.downloadedBytes > 1024L * 1024L * 1024L)
        assertEquals((4.5 * 1024 * 1024).toLong(), parsed.speedBytesPerSec)
        assertTrue(parsed.stageLabel.contains("4.5 MB/s"))
    }

    @Test
    fun transientErrorClassifierDistinguishesNetworkDropFromHttp403() {
        assertTrue(YoutubeDownloadExecutor.isTransientFailure(IOException("reset"), "", ""))
        assertTrue(
            YoutubeDownloadExecutor.isTransientFailure(
                IllegalStateException("fail"),
                "ERROR: Unable to download data: Connection timed out",
                "",
            ),
        )
        assertFalse(
            YoutubeDownloadExecutor.isTransientFailure(
                IllegalStateException("fail"),
                "ERROR: unable to download video data: HTTP Error 403: Forbidden",
                "",
            ),
        )
    }

    @Test
    fun mp4AndMkvMagicSniffAndMimeSupported() {
        assertEquals("video/mp4", Storage.mimeFor("mp4"))
        assertEquals("video/x-matroska", Storage.mimeFor("mkv"))
        val ftyp = byteArrayOf(
            0x00, 0x00, 0x00, 0x18,
            'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
        )
        assertEquals(Storage.SniffedMedia.Video("mp4", "video/mp4"), Storage.sniffMediaHeader(ftyp, ftyp.size))
        val ebml = byteArrayOf(0x1A.toByte(), 0x45.toByte(), 0xDF.toByte(), 0xA3.toByte(), 0x9F.toByte(), 0x42.toByte())
        val sniffed = Storage.sniffMediaHeader(ebml, ebml.size)
        assertEquals(Storage.SniffedMedia.Video("mkv", "video/x-matroska"), sniffed)
    }

    @Test
    fun findCompletedOutputFilePrefersMp4OverMkv() {
        val dir = kotlin.io.path.createTempDirectory("rk_yt_out_test").toFile()
        try {
            val mkv = java.io.File(dir, "video.mkv").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val mp4 = java.io.File(dir, "video.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            java.io.File(dir, "video.mp4.part").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val picked = YoutubeDownloadExecutor.findCompletedOutputFile(dir)
            assertEquals(mp4.name, picked?.name)
            mp4.delete()
            assertEquals(mkv.name, YoutubeDownloadExecutor.findCompletedOutputFile(dir)?.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dumpJsonDecoderHandlesNullNumericFieldsCleanly() {
        val rawJson = """
            {
              "id": "F8cGtzjLNEI",
              "title": "Sample Concert",
              "uploader": "Channel Name",
              "uploader_id": "@ChannelHandle",
              "duration": 15000.5,
              "width": null,
              "height": null,
              "filesize": null,
              "filesize_approx": null,
              "requested_formats": [
                {"format_id": "299", "width": 1920, "height": 1080, "fps": 60.0, "filesize": null, "filesize_approx": 9080000000},
                {"format_id": "140", "width": null, "height": null, "fps": null, "filesize": 240000000, "tbr": 128.5}
              ]
            }
        """.trimIndent()
        val json = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            explicitNulls = false
        }
        val parsed = json.decodeFromString<YoutubeDownloadExecutor.YtdlpDumpJson>(rawJson)
        assertEquals("F8cGtzjLNEI", parsed.id)
        assertEquals(2, parsed.requestedFormats.size)
        assertEquals(9080000000L, parsed.requestedFormats[0].filesizeApprox)
        assertEquals(240000000L, parsed.requestedFormats[1].filesize)
    }
}
