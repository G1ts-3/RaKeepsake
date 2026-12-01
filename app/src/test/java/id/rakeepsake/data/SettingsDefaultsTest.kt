package id.rakeepsake.data

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
