package id.rakeepsake.net

import id.rakeepsake.data.Platform

/** Status live untuk satu akun. */
data class LiveStatus(
    val live: Boolean,
    val streamUrl: String? = null,
    val title: String? = null,
    val viewers: Long? = null,
    val avatarUrl: String? = null,
    val rateLimited: Boolean = false,
)

/** Keluaran cek akun. */
data class AccountCheck(val handle: String, val displayName: String, val avatarUrl: String?)

/** Referensi postingan / story terdeteksi oleh auto-watcher. */
data class PostRef(
    val id: String,
    val caption: String,
    val createdAt: Long,
    val isStory: Boolean = false,
    val isPhoto: Boolean = false,
    val mediaUrls: List<String> = emptyList(),
    val audioUrl: String? = null,
    val mediaCookies: String? = null,
)

/** Satu halaman hasil pemindaian media berpaginasi untuk fitur arsip penuh. */
data class MediaArchivePage(
    val posts: List<PostRef>,
    val nextCursor: String? = null,
    val hasMore: Boolean = false,
    val rawItemCount: Int = posts.size,
)

/** Ringkasan hasil pemindaian penuh arsip sebuah akun. */
data class BulkArchiveFetchSummary(
    val pagesFetched: Int,
    val totalMediaPosts: Int,
    val exhausted: Boolean,
    val source: String,
    val partialError: String? = null,
)

/** Hasil resolusi akun otomatis dari username atau URL profil. */
data class ResolvedAccountInfo(
    val platform: Platform,
    val handle: String,
    val displayName: String,
    val avatarUrl: String?,
)

/** Hasil resolusi media dari sebuah tautan postingan. */
data class ResolvedMedia(
    val postId: String,
    val author: String,
    val caption: String,
    val mediaUrls: List<String>,
    val audioUrl: String? = null,
    val extension: String = "mp4",
    val watermarkOnly: Boolean = false,
    val mediaCookies: String? = null,
    val via: String = "",
    val muxAudioWithVideo: Boolean = false,
    val userAgent: String? = null,
)

class PlatformException(message: String) : Exception(message)

class ResolveException(
    message: String,
    val watermarkOnly: Boolean = false,
    val unavailable: Boolean = false,
) : Exception(message)
