package id.rakeepsake.cloud.drive

import id.rakeepsake.cloud.VerifyOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveStorageProviderTest {

    @Test
    fun parseRangeNextByte_handlesValidMissingAndClampedHeaders() {
        val total = 20_000_000L
        assertEquals(0L, DriveStorageProvider.parseRangeNextByte(null, total))
        assertEquals(0L, DriveStorageProvider.parseRangeNextByte("", total))
        assertEquals(8_388_608L, DriveStorageProvider.parseRangeNextByte("bytes=0-8388607", total))
        assertEquals(16_777_216L, DriveStorageProvider.parseRangeNextByte("Bytes=0-16777215", total))
        assertEquals(total, DriveStorageProvider.parseRangeNextByte("bytes=0-19999999", total))
        assertEquals(total, DriveStorageProvider.parseRangeNextByte("bytes=0-99999999", total))
    }

    @Test
    fun computeChunkRange_splitsIntoAlignedChunksAndFinalTail() {
        val total = 20_000_000L
        val chunk1 = DriveStorageProvider.computeChunkRange(0L, total)
        assertEquals(0L, chunk1.start)
        assertEquals(8_388_607L, chunk1.endInclusive)
        assertEquals(8_388_608L, chunk1.length)
        assertEquals("bytes 0-8388607/20000000", chunk1.toContentRangeHeader())

        val chunk2 = DriveStorageProvider.computeChunkRange(8_388_608L, total)
        assertEquals(8_388_608L, chunk2.start)
        assertEquals(16_777_215L, chunk2.endInclusive)
        assertEquals("bytes 8388608-16777215/20000000", chunk2.toContentRangeHeader())

        val chunk3 = DriveStorageProvider.computeChunkRange(16_777_216L, total)
        assertEquals(16_777_216L, chunk3.start)
        assertEquals(19_999_999L, chunk3.endInclusive)
        assertEquals(3_222_784L, chunk3.length)
        assertEquals("bytes 16777216-19999999/20000000", chunk3.toContentRangeHeader())
    }

    @Test
    fun mapDriveHttpError_mapsDriveReasonsToExpectedKinds() {
        val err401 = DriveStorageProvider.mapDriveHttpError(401, "{}")
        assertEquals(DriveErrorKind.UNAUTHORIZED, err401.kind)
        assertEquals("Izin Google Drive hilang. Hubungkan ulang.", err401.userMessage)

        val quotaJson = """{"error":{"code":403,"errors":[{"reason":"storageQuotaExceeded"}]}}"""
        val errQuota = DriveStorageProvider.mapDriveHttpError(403, quotaJson)
        assertEquals(DriveErrorKind.QUOTA_FULL, errQuota.kind)
        assertEquals("Penyimpanan Google Drive penuh. File lokal tidak dihapus.", errQuota.userMessage)

        val rateJson = """{"error":{"code":403,"errors":[{"reason":"userRateLimitExceeded"}]}}"""
        val errRate = DriveStorageProvider.mapDriveHttpError(403, rateJson)
        assertEquals(DriveErrorKind.RATE_LIMIT, errRate.kind)

        assertEquals(DriveErrorKind.RATE_LIMIT, DriveStorageProvider.mapDriveHttpError(429, "{}").kind)
        assertEquals(DriveErrorKind.SESSION_NOT_FOUND, DriveStorageProvider.mapDriveHttpError(404, "{}").kind)
        assertEquals(DriveErrorKind.SERVER_ERROR, DriveStorageProvider.mapDriveHttpError(503, "{}").kind)
    }

    @Test
    fun parseVerifyResponse_checksHttpStatusTrashedAndExactSize() {
        val okJson = """{"id":"file123","size":"20000000","trashed":false}"""
        assertTrue(DriveStorageProvider.parseVerifyResponse(200, okJson, 20_000_000L))
        assertFalse(DriveStorageProvider.parseVerifyResponse(200, okJson, 19_999_999L))
        assertFalse(DriveStorageProvider.parseVerifyResponse(404, okJson, 20_000_000L))

        val trashedJson = """{"id":"file123","size":"20000000","trashed":true}"""
        assertFalse(DriveStorageProvider.parseVerifyResponse(200, trashedJson, 20_000_000L))

        val missingSizeJson = """{"id":"file123","trashed":false}"""
        assertFalse(DriveStorageProvider.parseVerifyResponse(200, missingSizeJson, 20_000_000L))
    }

    @Test
    fun classifyVerifyResponse_distinguishesVerifiedMissingAndTransientErrors() {
        val okJson = """{"id":"file123","size":"2048","trashed":false}"""
        assertEquals(VerifyOutcome.VERIFIED, DriveStorageProvider.classifyVerifyResponse(200, okJson, 2048L))
        assertEquals(VerifyOutcome.NOT_FOUND_OR_MISMATCH, DriveStorageProvider.classifyVerifyResponse(200, okJson, 1024L))
        assertEquals(
            VerifyOutcome.NOT_FOUND_OR_MISMATCH,
            DriveStorageProvider.classifyVerifyResponse(200, """{"id":"file123","size":"2048","trashed":true}""", 2048L),
        )
        assertEquals(VerifyOutcome.NOT_FOUND_OR_MISMATCH, DriveStorageProvider.classifyVerifyResponse(404, "{}", 2048L))
        assertEquals(VerifyOutcome.NOT_FOUND_OR_MISMATCH, DriveStorageProvider.classifyVerifyResponse(410, "{}", 2048L))
        assertEquals(VerifyOutcome.TRANSIENT_ERROR, DriveStorageProvider.classifyVerifyResponse(429, "{}", 2048L))
        assertEquals(VerifyOutcome.TRANSIENT_ERROR, DriveStorageProvider.classifyVerifyResponse(503, "{}", 2048L))
        assertEquals(VerifyOutcome.TRANSIENT_ERROR, DriveStorageProvider.classifyVerifyResponse(401, "{}", 2048L))
    }

    @Test
    fun resolveDriveFolderSegments_uploadsDirectlyToRaKeepsakeRootWithoutSubfolders() {
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("tt_post_abyvree_sabtu_28-11-2026_01.jpg", "image/jpeg"),
        )
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("tt_story_abyvree_sabtu_28-11-2026_02.mp4", "video/mp4"),
        )
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("tt_live_abyvree_sabtu_28-11-2026.mp4", "video/mp4"),
        )
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("tt_story_abyvree_senin_30-11-2026_audio.m4a", "audio/mp4"),
        )
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("tw_post_enchrypte_senin_07-12-2026_1796646991650.mp4", "video/mp4"),
        )
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("ig_post_jkt48.nala_rabu_02-12-2026_01.webp", "image/webp"),
        )
        assertEquals(
            emptyList<String>(),
            DriveStorageProvider.resolveDriveFolderSegments("idn_live_jkt48_ella_minggu_06-12-2026.mp4", "video/mp4"),
        )
    }

    @Test
    fun classifyAuthorizationError_distinguishesCanceledUnregisteredNetworkAndOther() {
        val sampleSha1 = "5D:DA:B6:D1:27:A5:BD:D2:AD:F2:8F:D5:0A:4B:DB:CE:20:A3:81:06"

        val devErr = GoogleAuthManager.classifyAuthorizationError(
            statusCode = com.google.android.gms.common.api.CommonStatusCodes.DEVELOPER_ERROR,
            rawMessage = "10: DEVELOPER_ERROR",
            signingSha1 = sampleSha1,
        )
        assertEquals(GoogleAuthManager.AuthFailureKind.UNREGISTERED_APP, devErr.kind)
        assertEquals(sampleSha1, devErr.signingSha1)
        assertTrue(devErr.userMessage.contains("Google Cloud Console"))
        assertTrue(devErr.userMessage.contains(sampleSha1))

        val unregisteredMsg = GoogleAuthManager.classifyAuthorizationError(
            statusCode = com.google.android.gms.common.api.CommonStatusCodes.ERROR,
            rawMessage = "13: UNREGISTERED_ON_API_CONSOLE",
            signingSha1 = null,
        )
        assertEquals(GoogleAuthManager.AuthFailureKind.UNREGISTERED_APP, unregisteredMsg.kind)

        val canceled = GoogleAuthManager.classifyAuthorizationError(
            statusCode = com.google.android.gms.common.api.CommonStatusCodes.CANCELED,
            rawMessage = "16: ",
            signingSha1 = sampleSha1,
        )
        assertEquals(GoogleAuthManager.AuthFailureKind.CANCELED, canceled.kind)

        val net = GoogleAuthManager.classifyAuthorizationError(
            statusCode = com.google.android.gms.common.api.CommonStatusCodes.NETWORK_ERROR,
            rawMessage = "7: NETWORK_ERROR",
            signingSha1 = sampleSha1,
        )
        assertEquals(GoogleAuthManager.AuthFailureKind.NETWORK_OR_TIMEOUT, net.kind)

        val other = GoogleAuthManager.classifyAuthorizationError(
            statusCode = 8,
            rawMessage = "8: INTERNAL_ERROR",
            signingSha1 = sampleSha1,
        )
        assertEquals(GoogleAuthManager.AuthFailureKind.OTHER, other.kind)
        assertTrue(other.userMessage.contains("INTERNAL_ERROR"))
    }

    @Test
    fun googleAuthAccountSelectionHelpers_handleFallbackAndAccountSwitch() {
        assertEquals(
            "baru@gmail.com",
            GoogleAuthManager.resolveGrantedAccountEmail(googleSignInEmail = null, pickedEmail = " baru@gmail.com "),
        )
        assertEquals(
            "resmi@gmail.com",
            GoogleAuthManager.resolveGrantedAccountEmail(googleSignInEmail = " resmi@gmail.com ", pickedEmail = "baru@gmail.com"),
        )
        assertEquals(
            null,
            GoogleAuthManager.resolveGrantedAccountEmail(googleSignInEmail = "  ", pickedEmail = null),
        )
        assertTrue(GoogleAuthManager.didAccountSwitch("lama@gmail.com", "baru@gmail.com"))
        assertFalse(GoogleAuthManager.didAccountSwitch("Sama@gmail.com", "sama@gmail.com"))
        assertFalse(GoogleAuthManager.didAccountSwitch(null, "baru@gmail.com"))
        assertEquals(null, GoogleAuthManager.extractSelectedAccountName(null))

        assertTrue(GoogleAuthManager.shouldResetUploadsForAccount("lama@gmail.com", "baru@gmail.com", 0))
        assertTrue(GoogleAuthManager.shouldResetUploadsForAccount(null, "baru@gmail.com", 3))
        assertFalse(GoogleAuthManager.shouldResetUploadsForAccount("sama@gmail.com", "sama@gmail.com", 0))

        assertEquals(
            listOf("a@gmail.com", "b@gmail.com", "c@gmail.com"),
            GoogleAuthManager.mergeAccountEmails(
                listOf("a@gmail.com", null, "  "),
                listOf("A@gmail.com", "b@gmail.com"),
                listOf("c@gmail.com"),
            ),
        )

        val rowAkunA = id.rakeepsake.cloud.data.CloudUpload(
            localPath = "content://media/1",
            displayName = "vid1.mp4",
            mimeType = "video/mp4",
            sizeBytes = 1024L,
            state = id.rakeepsake.cloud.data.UploadState.DONE,
            accountEmail = "lama@gmail.com",
        )
        assertTrue(id.rakeepsake.cloud.work.CloudUploadScheduler.isUploadedForAccount(rowAkunA, "lama@gmail.com", null))
        assertFalse(id.rakeepsake.cloud.work.CloudUploadScheduler.isUploadedForAccount(rowAkunA, "baru@gmail.com", "lama@gmail.com"))

        val legacyNullRow = rowAkunA.copy(accountEmail = null)
        assertFalse(id.rakeepsake.cloud.work.CloudUploadScheduler.isUploadedForAccount(legacyNullRow, "baru@gmail.com", null))
        assertTrue(id.rakeepsake.cloud.work.CloudUploadScheduler.isUploadedForAccount(legacyNullRow, "lama@gmail.com", "lama@gmail.com"))

        val rootQuery = DriveStorageProvider.buildFolderSearchQuery(parentId = null)
        assertTrue(rootQuery.contains("'root' in parents"))
        assertTrue(rootQuery.contains("name='RaKeepsake'"))
        assertTrue(rootQuery.contains("trashed=false"))
    }

    @Test
    fun googleUserProfileParsersAndSnapshotLookup_workCorrectly() {
        assertEquals(
            "https://lh3.googleusercontent.com/a/photo_hash=s160-c",
            GoogleAuthManager.normalizeGooglePhotoUrl("http://lh3.googleusercontent.com/a/photo_hash=s64"),
        )
        assertEquals(
            "https://lh3.googleusercontent.com/a/photo_plain",
            GoogleAuthManager.normalizeGooglePhotoUrl("https://lh3.googleusercontent.com/a/photo_plain"),
        )
        assertEquals(null, GoogleAuthManager.normalizeGooglePhotoUrl("  "))
        assertEquals(null, GoogleAuthManager.normalizeGooglePhotoUrl("javascript:alert(1)"))

        val aboutBody = """
            {
              "user": {
                "kind": "drive#user",
                "displayName": "Pengguna Uji",
                "photoLink": "https://lh3.googleusercontent.com/a/abc=s64-c",
                "emailAddress": "tester@example.com"
              }
            }
        """.trimIndent()
        val profile = GoogleAuthManager.parseDriveAboutUserJson(aboutBody)
        assertNotNull(profile)
        assertEquals("tester@example.com", profile?.email)
        assertEquals("Pengguna Uji", profile?.displayName)
        assertEquals("https://lh3.googleusercontent.com/a/abc=s160-c", profile?.photoUrl)

        val decoded = id.rakeepsake.cloud.CloudSettings.decodeProfileMap(
            """{"Tester@Example.com":"https://lh3.googleusercontent.com/a/xyz=s160-c","":"ignored"}""",
        )
        assertEquals(1, decoded.size)
        val snap = id.rakeepsake.cloud.CloudSettings.Snapshot(
            cloudEnabled = true,
            connectedAccountEmail = "Tester@Example.com",
            accountPhotos = decoded,
            accountNames = mapOf("tester@example.com" to "Pengguna Uji"),
        )
        assertEquals("https://lh3.googleusercontent.com/a/xyz=s160-c", snap.photoFor("tester@example.com"))
        assertEquals("Pengguna Uji", snap.displayNameFor("TESTER@example.com"))
    }
}
