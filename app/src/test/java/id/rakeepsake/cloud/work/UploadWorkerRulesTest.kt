package id.rakeepsake.cloud.work

import id.rakeepsake.cloud.CloudSettings
import id.rakeepsake.cloud.data.CloudUpload
import id.rakeepsake.cloud.data.UploadState
import id.rakeepsake.cloud.data.UploadStateConverters
import id.rakeepsake.data.Account
import id.rakeepsake.data.Post
import id.rakeepsake.data.Recording
import id.rakeepsake.util.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class UploadWorkerRulesTest {

    @Test
    fun canDeleteLocalAfterUpload_requiresAllFiveConditions() {
        assertTrue(
            UploadWorker.canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = true,
                currentState = UploadState.DONE,
                verifiedInSameAttempt = true,
                fileStillExists = true,
                currentSizeBytes = 1024L,
                registeredSizeBytes = 1024L,
                isCurrentlyInUse = false,
            ),
        )

        // 1. Opsi hapus mati
        assertFalse(
            UploadWorker.canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = false,
                currentState = UploadState.DONE,
                verifiedInSameAttempt = true,
                fileStillExists = true,
                currentSizeBytes = 1024L,
                registeredSizeBytes = 1024L,
                isCurrentlyInUse = false,
            ),
        )
        // 2. State bukan DONE
        assertFalse(
            UploadWorker.canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = true,
                currentState = UploadState.FAILED,
                verifiedInSameAttempt = true,
                fileStillExists = true,
                currentSizeBytes = 1024L,
                registeredSizeBytes = 1024L,
                isCurrentlyInUse = false,
            ),
        )
        // 3. Verifikasi bukan dari percobaan yang sama
        assertFalse(
            UploadWorker.canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = true,
                currentState = UploadState.DONE,
                verifiedInSameAttempt = false,
                fileStillExists = true,
                currentSizeBytes = 1024L,
                registeredSizeBytes = 1024L,
                isCurrentlyInUse = false,
            ),
        )
        // 4. Ukuran file berubah sejak didaftarkan
        assertFalse(
            UploadWorker.canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = true,
                currentState = UploadState.DONE,
                verifiedInSameAttempt = true,
                fileStillExists = true,
                currentSizeBytes = 2048L,
                registeredSizeBytes = 1024L,
                isCurrentlyInUse = false,
            ),
        )
        // 5. File sedang diputar / dipakai bagian lain
        assertFalse(
            UploadWorker.canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = true,
                currentState = UploadState.DONE,
                verifiedInSameAttempt = true,
                fileStillExists = true,
                currentSizeBytes = 1024L,
                registeredSizeBytes = 1024L,
                isCurrentlyInUse = true,
            ),
        )
    }

    @Test
    fun isFileWriteStable_checksPendingSizeAndTimestamp() {
        assertTrue(UploadWorker.isFileWriteStable(5000L, 100L, 5000L, 100L, 0))
        assertFalse(UploadWorker.isFileWriteStable(5000L, 100L, 6000L, 100L, 0))
        assertFalse(UploadWorker.isFileWriteStable(5000L, 100L, 5000L, 101L, 0))
        assertFalse(UploadWorker.isFileWriteStable(5000L, 100L, 5000L, 100L, 1))
        assertFalse(UploadWorker.isFileWriteStable(0L, 100L, 0L, 100L, 0))
    }

    @Test
    fun cloudSettingsSnapshot_matchesSpecDefaults() {
        val def = CloudSettings.Snapshot()
        assertFalse(def.cloudEnabled)
        assertFalse(def.autoUpload)
        assertTrue(def.wifiOnly)
        assertFalse(def.chargingOnly)
        assertNull(def.driveFolderId)
        assertNull(def.connectedAccountEmail)
    }

    @Test
    fun cloudLocalDeletePolicy_isolatesDeleteAfterUploadPerAccountAndPlatform() {
        val ttKeep = Account(
            id = 1L,
            platform = "TIKTOK",
            handle = "jkt48.aralie",
            displayName = "Aralie",
            deleteAfterUpload = false,
        )
        val igDelete = Account(
            id = 2L,
            platform = "INSTAGRAM",
            handle = "jkt48.aralie",
            displayName = "Aralie",
            deleteAfterUpload = true,
        )
        val srDelete = Account(
            id = 3L,
            platform = "SHOWROOM",
            handle = "JKT48_Ella",
            displayName = "Ella",
            deleteAfterUpload = true,
        )
        val accounts = listOf(ttKeep, igDelete, srDelete)

        val postTtKeep = Post(
            id = 10L,
            postId = "tt_999",
            accountId = 1L,
            author = "jkt48.aralie",
            filePaths = "content://media/external/video/media/10",
            status = "DONE",
        )
        val postIgManual = Post(
            id = 11L,
            postId = "manual_ig_11",
            accountId = 0L,
            author = "@jkt48.aralie",
            sourceUrl = "https://www.instagram.com/reel/C8AbCdEf/",
            filePaths = "content://media/external/video/media/11",
            status = "DONE",
        )
        val postExternal = Post(
            id = 12L,
            postId = "manual_12",
            accountId = 0L,
            author = "random_user",
            sourceUrl = "https://example.org/clip",
            filePaths = "content://media/external/video/media/12",
            status = "DONE",
        )
        val recSr = Recording(
            id = 20L,
            accountId = 3L,
            platform = "SHOWROOM",
            handle = "JKT48_Ella",
            startedAt = 1000L,
            filePath = "content://media/external/video/media/20",
            status = "DONE",
        )

        val posts = listOf(postTtKeep, postIgManual, postExternal)
        val recordings = listOf(recSr)

        // 1. Cocokkan persis baris Recording dengan akun auto-delete aktif -> hapus diizinkan
        assertTrue(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/20",
                displayName = "sr_live_jkt48_ella_senin_22-12-2026.mp4",
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = posts,
                recordings = recordings,
            ),
        )

        // 2. Same handle di TikTok (false) vs Instagram (true): Post ID / URI TikTok wajib ditahan!
        assertFalse(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/10",
                displayName = "tt_post_jkt48.aralie_senin_22-12-2026.mp4",
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = posts,
                recordings = recordings,
            ),
        )

        // 3. Unduhan manual IG dengan author akun yang sama (true) -> ikut terhapus sesuai opsi IG akunnya
        assertTrue(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/11",
                displayName = "ig_post_jkt48.aralie_senin_22-12-2026.mp4",
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = posts,
                recordings = recordings,
            ),
        )

        // 4. Penamaan standar tanpa baris Post/Recording tetap memisahkan platform (ig_ -> true, tt_ -> false)
        assertTrue(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/991",
                displayName = "ig_story_jkt48.aralie_rabu_24-12-2026_02 (1).mp4",
                relativeDir = "Pictures/RaKeepsake/",
                accounts = accounts,
                posts = emptyList(),
                recordings = emptyList(),
            ),
        )
        assertFalse(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/992",
                displayName = "tt_post_jkt48.aralie_rabu_24-12-2026_02.mp4",
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = emptyList(),
                recordings = emptyList(),
            ),
        )

        // 5. Unduhan manual / eksternal tanpa akun pantauan tidak pernah boleh auto-hapus
        assertFalse(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/12",
                displayName = "ext_post_external_senin_22-12-2026.mp4",
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = posts,
                recordings = recordings,
            ),
        )

        // 6. Folder legacy ambigu (dipakai 2 platform untuk handle sama) tidak menghapus tanpa kepastian platform
        assertFalse(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/777",
                displayName = "legacy_clip.mp4",
                relativeDir = "Movies/RaKeepsake/jkt48.aralie/",
                accounts = accounts,
                posts = emptyList(),
                recordings = emptyList(),
            ),
        )

        // 7. Penamaan berkas baru dengan trailing caption tetap dikenali CloudLocalDeletePolicy secara akurat
        val igWithCap = Storage.buildFileName(
            platform = "INSTAGRAM",
            type = "POST",
            handle = "jkt48.aralie",
            timestampMs = 1796083200_000L,
            ext = "mp4",
            caption = "Behind the scene latihan seru?",
        )
        val ttWithCap = Storage.buildFileName(
            platform = "TIKTOK",
            type = "POST",
            handle = "jkt48.aralie",
            timestampMs = 1796083200_000L,
            ext = "mp4",
            caption = "Behind the scene latihan seru?",
        )
        assertTrue("got=$igWithCap", igWithCap.endsWith("_Behind the scene latihan seru.mp4"))
        assertTrue(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/993",
                displayName = igWithCap,
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = emptyList(),
                recordings = emptyList(),
            ),
        )
        assertFalse(
            CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = "content://media/external/video/media/994",
                displayName = ttWithCap,
                relativeDir = "Movies/RaKeepsake/",
                accounts = accounts,
                posts = emptyList(),
                recordings = emptyList(),
            ),
        )
    }

    @Test
    fun schedulerUniqueName_isDeterministicPrefixAndConvertersSafe() {
        val n1 = CloudUploadScheduler.uniqueWorkName("content://media/external/video/media/42")
        val n2 = CloudUploadScheduler.uniqueWorkName("content://media/external/video/media/42")
        assertEquals(n1, n2)
        assertTrue(n1.startsWith("cloud_upload_"))

        val conv = UploadStateConverters()
        assertEquals(UploadState.QUOTA_FULL, conv.toUploadState("QUOTA_FULL"))
        assertEquals(UploadState.PENDING, conv.toUploadState("UNKNOWN_FUTURE_STATE"))

        val rows = listOf(
            CloudUpload("content://a", "a.mp4", "video/mp4", 10L, UploadState.QUEUED, updatedAt = 1L),
            CloudUpload("content://b", "b.mp4", "video/mp4", 20L, UploadState.UPLOADING, updatedAt = 2L),
        )
        assertEquals(1 to 2, UploadWorker.computeBatchPosition(rows, "content://a"))
        assertEquals(2 to 2, UploadWorker.computeBatchPosition(rows, "content://b"))
    }

    @Test
    fun playbackGuardAndEmptyDirCleanup_behaveSafely() {
        val uri = "content://media/external/video/media/999"
        CloudUploadPlaybackGuard.markPlaying(uri)
        assertTrue(CloudUploadPlaybackGuard.isPlaying(uri))
        CloudUploadPlaybackGuard.markPendingCleanup(uri)
        assertTrue(CloudUploadPlaybackGuard.unmarkPlaying(uri))
        assertFalse(CloudUploadPlaybackGuard.isPlaying(uri))
        assertFalse(CloudUploadPlaybackGuard.unmarkPlaying(uri))

        val root = createTempDirectory("rk_prune_test").toFile()
        try {
            val postingan = File(root, "Movies/RaKeepsake/Postingan")
            val creatorEmpty = File(postingan, "YumeBoom").apply { mkdirs() }
            val creatorKeep = File(postingan, "Aralie").apply { mkdirs() }
            File(creatorKeep, "tw_post_aralie.mp4").writeBytes(byteArrayOf(1, 2, 3))

            Storage.pruneEmptyCreatorDirs(creatorEmpty)

            assertFalse(creatorEmpty.exists())
            assertTrue(postingan.exists())
            assertTrue(creatorKeep.exists())
            assertTrue(File(creatorKeep, "tw_post_aralie.mp4").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
