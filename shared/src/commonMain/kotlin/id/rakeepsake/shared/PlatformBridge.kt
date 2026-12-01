package id.rakeepsake.shared

import androidx.compose.runtime.Immutable
import id.rakeepsake.data.SharedAccount
import id.rakeepsake.data.SharedPost
import id.rakeepsake.data.SharedRecording
import id.rakeepsake.data.SharedSettings

@Immutable
data class SharedMediaFile(
    val id: String,
    val name: String,
    val path: String,
    val relativeDir: String,
    val sizeBytes: Long,
    val dateModifiedSec: Long,
    val mime: String,
    val kind: String,
    val isFavorite: Boolean = false,
    val durationMs: Long = 0L,
    val thumbnailPath: String? = null,
)

@Immutable
data class ActiveLiveInfo(
    val accountId: Long,
    val handle: String,
    val platform: String,
    val title: String? = null,
    val viewers: Long? = null,
    val bytesWritten: Long = 0L,
    val startedAtMs: Long = 0L,
    val isRecording: Boolean = false,
)

data class StreamDownloadResult(
    val success: Boolean,
    val finalPath: String,
    val sizeBytes: Long,
    val outcome: String,
    val error: String? = null,
)

/** Abstraksi native OS (iOS / Android) yang dipakai oleh [SharedAppController] dan UI Compose Multiplatform. */
interface PlatformBridge {
    val appVersionName: String
    val appVersionCode: Int
    val assetExtension: String

    fun loadAccounts(): List<SharedAccount>
    fun saveAccounts(accounts: List<SharedAccount>)
    fun loadPosts(): List<SharedPost>
    fun savePosts(posts: List<SharedPost>)
    fun loadRecordings(): List<SharedRecording>
    fun saveRecordings(recordings: List<SharedRecording>)
    fun loadSettings(): SharedSettings
    fun saveSettings(settings: SharedSettings)
    fun loadFavorites(): Set<String>
    fun saveFavorites(favorites: Set<String>)

    fun listLibraryFiles(favorites: Set<String>): List<SharedMediaFile>
    fun deleteLibraryFile(path: String): Boolean
    fun clearLibraryFiles(): Int
    fun freeStorageBytes(): Long

    suspend fun downloadToFile(
        url: String,
        folder: String,
        fileName: String,
        headers: Map<String, String> = emptyMap(),
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<String>

    suspend fun recordLiveStream(
        platform: String,
        handle: String,
        initialStreamUrl: String,
        quality: String,
        sessionCookie: String?,
        minFreeBytes: Long,
        targetBaseName: String,
        shouldStop: () -> Boolean,
        onProgress: (bytesWritten: Long) -> Unit,
        refreshUrl: suspend () -> String?,
    ): StreamDownloadResult

    suspend fun saveToSystemGallery(file: SharedMediaFile): Result<String>
    fun openMediaPlayer(file: SharedMediaFile): Boolean
    fun shareFile(file: SharedMediaFile)
    fun shareText(text: String)
    fun copyToClipboard(label: String, text: String)
    fun readClipboard(): String?
    fun openExternalUrl(url: String)
    fun setKeepScreenAwake(enabled: Boolean)
    fun notify(title: String, body: String)
}
