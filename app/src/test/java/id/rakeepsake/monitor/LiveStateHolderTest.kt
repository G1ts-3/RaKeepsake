package id.rakeepsake.monitor

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveStateHolderTest {

    @Before
    @After
    fun resetState() {
        LiveStateHolder.clearDismissedIgWarning()
        LiveStateHolder.clear()
    }

    @Test
    fun dismissIgSessionWarning_suppressesSameSessionUntilSessionChangesOrForced() {
        val expiredSessionA = "12345%3Aexpired_token_a%3A1"
        val expiredSessionB = "99999%3Aexpired_token_b%3A2"
        val warnMsg = "Session ID Instagram sudah kedaluwarsa."

        LiveStateHolder.setIgSessionWarning(warnMsg, forSession = expiredSessionA)
        assertEquals(warnMsg, LiveStateHolder.igSessionWarning.value)

        // Klik tanda silang (×): hilangkan banner dan ingat digest sesi yang ditutup
        LiveStateHolder.dismissIgSessionWarning(expiredSessionA)
        assertNull(LiveStateHolder.igSessionWarning.value)
        assertTrue(LiveStateHolder.shouldSuppressIgWarning(expiredSessionA))
        assertTrue(LiveStateHolder.shouldSuppressIgWarning("sessionid=$expiredSessionA; csrftoken=xyz"))

        // Worker background yang memeriksa sesi yang sama tidak boleh memunculkan ulang banner
        LiveStateHolder.setIgSessionWarning(warnMsg, forSession = expiredSessionA)
        assertNull(LiveStateHolder.igSessionWarning.value)

        // Jika pengguna menekan tombol "Tes" manual (force = true), hasil verifikasi tetap ditampilkan
        LiveStateHolder.setIgSessionWarning(warnMsg, forSession = expiredSessionA, force = true)
        assertEquals(warnMsg, LiveStateHolder.igSessionWarning.value)

        // Menutup lagi tetap menekan peringatan untuk sesi A, tetapi sesi B tidak ikut ditekan
        LiveStateHolder.dismissIgSessionWarning(expiredSessionA)
        assertFalse(LiveStateHolder.shouldSuppressIgWarning(expiredSessionB))
        LiveStateHolder.setIgSessionWarning("Sesi B bermasalah", forSession = expiredSessionB)
        assertEquals("Sesi B bermasalah", LiveStateHolder.igSessionWarning.value)

        // Simulasi restart aplikasi + pemuatan ulang digest dari DataStore
        val digestA = LiveStateHolder.sessionDigest(expiredSessionA)
        assertEquals(64, digestA.length)
        LiveStateHolder.clearDismissedIgWarning()
        LiveStateHolder.seedDismissedIgWarningDigest(digestA)
        assertTrue(LiveStateHolder.shouldSuppressIgWarning(expiredSessionA))
    }
}
