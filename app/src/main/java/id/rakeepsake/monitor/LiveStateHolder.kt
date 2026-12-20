package id.rakeepsake.monitor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Status in-memory untuk UI; diperbarui oleh LiveMonitorService dan HlsRecorder. */
object LiveStateHolder {
    data class RecState(
        val accountId: Long,
        val handle: String,
        val platform: String,
        val startedAt: Long,
        val sizeBytes: Long = 0,
        val lastError: String? = null,
    )

    data class LiveNow(
        val accountId: Long,
        val handle: String,
        val platform: String,
        val title: String? = null,
        val viewers: Long? = null,
    )

    val recording = ConcurrentHashMap<Long, RecState>()
    val liveNow = ConcurrentHashMap<Long, LiveNow>()
    @Volatile var lastTickAt: Long = 0
    @Volatile var lastTickError: String? = null
    @Volatile var nextCheckAt: Long = 0

    private val _igSessionWarning = MutableStateFlow<String?>(null)
    val igSessionWarning: StateFlow<String?> = _igSessionWarning.asStateFlow()
    private val _dismissedIgWarningDigest = MutableStateFlow("")
    val dismissedIgWarningDigest: StateFlow<String> = _dismissedIgWarningDigest.asStateFlow()
    @Volatile var lastIgWarningNotified: String? = null
    private val dismissedForDigest: String
        get() = _dismissedIgWarningDigest.value

    fun sessionDigest(rawSession: String?): String {
        val normalized = id.rakeepsake.shared.net.SharedInstagramResolver.parseSession(rawSession)?.sessionId
            ?: rawSession?.trim().orEmpty()
        if (normalized.isBlank()) return ""
        val bytes = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun seedDismissedIgWarningDigest(digest: String) {
        _dismissedIgWarningDigest.value = digest.trim()
    }

    fun shouldSuppressIgWarning(rawSession: String?): Boolean {
        val digest = sessionDigest(rawSession)
        return digest.isNotBlank() && digest == dismissedForDigest
    }

    fun setIgSessionWarning(warning: String?, forSession: String? = null, force: Boolean = false) {
        val clean = warning?.trim()?.takeIf { it.isNotBlank() }
        if (clean != null && !force && !forSession.isNullOrBlank() && shouldSuppressIgWarning(forSession)) {
            return
        }
        _igSessionWarning.value = clean
        if (clean == null) lastIgWarningNotified = null
    }

    fun dismissIgSessionWarning(forSession: String?) {
        val digest = sessionDigest(forSession)
        if (digest.isNotBlank()) _dismissedIgWarningDigest.value = digest
        _igSessionWarning.value = null
        lastIgWarningNotified = null
    }

    fun clearDismissedIgWarning() {
        _dismissedIgWarningDigest.value = ""
        _igSessionWarning.value = null
        lastIgWarningNotified = null
    }

    fun clear() {
        recording.clear()
        liveNow.clear()
    }
}
