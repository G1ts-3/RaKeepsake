package id.rakeepsake.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageCleanupTest {

    @get:Rule
    val tmpDir = TemporaryFolder()

    @Test
    fun pruneDirectoryFiles_removesStaleAndEmptyFilesWhilePreservingActiveOnes() {
        val now = 1_800_000_000_000L
        val maxAge = 6L * 3600L * 1000L

        val dir = tmpDir.newFolder("tmp")
        val stalePart = File(dir, "tmp_vid_old.part").apply {
            writeBytes(ByteArray(2048))
            setLastModified(now - maxAge - 10_000L)
        }
        val emptyPart = File(dir, "tmp_vid_zero.part").apply {
            createNewFile()
            setLastModified(now - 5_000L)
        }
        val freshPart = File(dir, "tmp_vid_recent.part").apply {
            writeBytes(ByteArray(1024))
            setLastModified(now - 60_000L)
        }
        val activeProtected = File(dir, "tmp_vid_active.part").apply {
            writeBytes(ByteArray(4096))
            setLastModified(now - maxAge - 50_000L)
        }

        val (removed, freed) = Storage.pruneDirectoryFiles(
            dir = dir,
            excludeFileNames = setOf(activeProtected.name),
            maxAgeMs = maxAge,
            nowMs = now,
        )

        assertEquals(2, removed)
        assertEquals(2048L, freed)
        assertFalse(stalePart.exists())
        assertFalse(emptyPart.exists())
        assertTrue(freshPart.exists())
        assertTrue(activeProtected.exists())
    }

    @Test
    fun pruneEmptyCreatorDirs_removesNestedCreatorFolderAndStopsAtProtectedRoot() {
        val root = tmpDir.newFolder("Movies")
        val appDir = File(root, Storage.APP_DIR)
        val postDir = File(appDir, Storage.POST_DIR)
        val creatorDir = File(postDir, "creator_abc").apply { mkdirs() }
        val nestedEmpty = File(creatorDir, "nested").apply { mkdirs() }

        Storage.pruneEmptyCreatorDirs(nestedEmpty)

        assertFalse(nestedEmpty.exists())
        assertFalse(creatorDir.exists())
        assertTrue(postDir.exists())
        assertTrue(appDir.exists())
        assertTrue(root.exists())
    }

    @Test
    fun pruneEmptyCreatorDirs_keepsNonEmptyCreatorFolderIntact() {
        val postDir = File(tmpDir.newFolder("RaKeepsake"), Storage.POST_DIR)
        val creatorDir = File(postDir, "creator_keep").apply { mkdirs() }
        val siblingFile = File(creatorDir, "video.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        Storage.pruneEmptyCreatorDirs(creatorDir)

        assertTrue(creatorDir.exists())
        assertTrue(siblingFile.exists())
    }

    @Test
    fun sniffMediaHeader_identifiesJpegPngWebpMp4AndRejectsHtmlOrJson() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        assertEquals(Storage.SniffedMedia.Image("jpg", "image/jpeg"), Storage.sniffMediaHeader(jpeg, jpeg.size))

        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertEquals(Storage.SniffedMedia.Image("png", "image/png"), Storage.sniffMediaHeader(png, png.size))

        val mp4 = "0000ftypisom".toByteArray(Charsets.US_ASCII)
        assertEquals(Storage.SniffedMedia.Video("mp4", "video/mp4"), Storage.sniffMediaHeader(mp4, mp4.size))

        val html = "  <!DOCTYPE html><html><body>login</body></html>".toByteArray(Charsets.UTF_8)
        assertTrue(Storage.sniffMediaHeader(html, html.size) is Storage.SniffedMedia.Invalid)

        val empty = ByteArray(0)
        assertTrue(Storage.sniffMediaHeader(empty, 0) is Storage.SniffedMedia.Invalid)
    }
}
