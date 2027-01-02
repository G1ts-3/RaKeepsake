package id.rakeepsake.data

import androidx.compose.runtime.Immutable
import id.rakeepsake.shared.util.TimeUtil
import kotlinx.serialization.Serializable

/** Model lintas platform untuk akun yang dipantau (dipakai Compose UI & penyimpanan JSON iOS). */
@Immutable
@Serializable
data class SharedAccount(
    val id: Long = 0,
    val platform: String,
    val handle: String,
    val displayName: String,
    val avatarUrl: String? = null,
    val recordLive: Boolean = true,
    val watchPosts: Boolean = false,
    val notifyOnly: Boolean = false,
    val deleteAfterUpload: Boolean = false,
    val lastPostId: String? = null,
    val lastLiveAt: Long = 0,
    val createdAt: Long = TimeUtil.currentTimeMillis(),
    val isFavorite: Boolean = false,
    val memberColorHex: String? = null,
)

/** Model lintas platform untuk riwayat unduhan postingan / Story. */
@Immutable
@Serializable
data class SharedPost(
    val id: Long = 0,
    val postId: String,
    val accountId: Long = 0,
    val type: String = "VIDEO",
    val caption: String = "",
    val author: String = "",
    val remoteCreatedAt: Long = 0,
    val downloadedAt: Long = 0,
    val filePaths: String = "",
    val status: String = "QUEUED",
    val error: String? = null,
    val thumbUrl: String? = null,
    val sourceUrl: String = "",
    val platform: String = Platform.TIKTOK.name,
    val isStory: Boolean = false,
    val isManual: Boolean = false,
)

/** Model lintas platform untuk riwayat & status rekaman live. */
@Immutable
@Serializable
data class SharedRecording(
    val id: Long = 0,
    val accountId: Long,
    val platform: String,
    val title: String = "",
    val startedAt: Long,
    val endedAt: Long? = null,
    val filePath: String = "",
    val sizeBytes: Long = 0,
    val status: String = "RECORDING",
    val error: String? = null,
    val uploadedDriveId: String? = null,
)

/** Snapshot pengaturan lintas platform. */
@Immutable
@Serializable
data class SharedSettings(
    val pollSeconds: Int = 45,
    val quality: String = "ASLI",
    val includeAudioOnPhoto: Boolean = true,
    val includeAudioOnVideo: Boolean = false,
    val keepAwakeOnLive: Boolean = true,
    val autoSaveToPhotos: Boolean = true,
    val minFreeMb: Long = 500L,
    val autoDeleteAfterUpload: Boolean = false,
    val tiktokCookie: String = "",
    val twitterSession: String = "",
    val instagramSession: String = "",
    val relayUrl: String = "",
    val scheduleEnabled: Boolean = false,
    val scheduleStartMinutes: Int = 18 * 60,
    val scheduleEndMinutes: Int = 2 * 60,
    val autoUpdateCheck: Boolean = true,
    val updateSource: String = "G1ts-3/RaKeepsake",
    val lastUpdateCheckAt: Long = 0L,
    val showMemberPresets: Boolean = false,
)
