package id.rakeepsake.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class SettingsDefaultsTest {
    @Test
    fun freshInstallDefaults_allSessionCookiesStartEmpty() {
        val snap = SettingsStore.Snapshot()
        assertEquals("", snap.tiktokSession)
        assertEquals("", snap.twitterSession)
        assertEquals("", snap.instagramSession)

        val sharedSnap = SharedSettings()
        assertEquals("", sharedSnap.tiktokCookie)
        assertEquals("", sharedSnap.twitterSession)
        assertEquals("", sharedSnap.instagramSession)
    }

    @Test
    fun legacyMigrationDecision_distinguishesFreshInstallVsInPlaceUpdate() {
        assertEquals(
            LegacySecretsMigrationAction.ALREADY_INITIALIZED,
            InstallOriginHelper.decideLegacyMigration(
                hasNoBackupMarker = true,
                firstInstallTimeMs = 100_000L,
                lastUpdateTimeMs = 100_000L,
            ),
        )
        assertEquals(
            LegacySecretsMigrationAction.SCRUB_AUTO_BACKUP_RESTORE,
            InstallOriginHelper.decideLegacyMigration(
                hasNoBackupMarker = false,
                firstInstallTimeMs = 1_796_720_000_000L,
                lastUpdateTimeMs = 1_796_720_000_000L,
            ),
        )
        assertEquals(
            LegacySecretsMigrationAction.SCRUB_AUTO_BACKUP_RESTORE,
            InstallOriginHelper.decideLegacyMigration(
                hasNoBackupMarker = false,
                firstInstallTimeMs = 0L,
                lastUpdateTimeMs = 0L,
            ),
        )
        assertEquals(
            LegacySecretsMigrationAction.MIGRATE_IN_PLACE_UPDATE,
            InstallOriginHelper.decideLegacyMigration(
                hasNoBackupMarker = false,
                firstInstallTimeMs = 1_795_000_000_000L,
                lastUpdateTimeMs = 1_796_720_000_000L,
            ),
        )
    }

    @Test
    fun sessionSecretsFileStore_persistsTrimsAndRecoversSafely() {
        val root = createTempDirectory("rk_secrets_test").toFile()
        try {
            val file = File(root, "session_secrets.json")
            val store = SessionSecretsFileStore(file)
            assertFalse(store.exists())
            assertEquals(SessionSecretsPayload(), store.read())

            store.write(
                SessionSecretsPayload(
                    tiktokSession = "  tt_abc123  ",
                    twitterSession = " tw_xyz ",
                    instagramSession = " ig_999 ",
                ),
            )
            assertTrue(store.exists())
            val readBack = store.read()
            assertEquals("tt_abc123", readBack.tiktokSession)
            assertEquals("tw_xyz", readBack.twitterSession)
            assertEquals("ig_999", readBack.instagramSession)

            file.writeText("{corrupt json")
            assertEquals(SessionSecretsPayload(), store.read())
        } finally {
            root.deleteRecursively()
        }
    }
}
