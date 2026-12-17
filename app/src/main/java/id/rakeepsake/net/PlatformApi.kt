package id.rakeepsake.net

import id.rakeepsake.data.Platform
import id.rakeepsake.shared.net.SharedPlatformApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

/** Adapter Android untuk [SharedPlatformApi] lintas platform. */
object PlatformApi {
    data class PostRef(
        val id: String,
        val caption: String,
        val createdAt: Long,
        val isStory: Boolean = false,
        val isPhoto: Boolean = false,
        val mediaUrls: List<String> = emptyList(),
        val audioUrl: String? = null,
        val mediaCookies: String? = null,
    ) {
        companion object {
            fun fromCore(core: id.rakeepsake.net.PostRef): PostRef = PostRef(
                id = core.id,
                caption = core.caption,
                createdAt = core.createdAt,
                isStory = core.isStory,
                isPhoto = core.isPhoto,
                mediaUrls = core.mediaUrls,
                audioUrl = core.audioUrl,
                mediaCookies = core.mediaCookies,
            )
        }
    }

    data class ResolvedAccountInfo(
        val platform: Platform,
        val handle: String,
        val displayName: String,
        val avatarUrl: String? = null,
    )

    fun isAvatarUrlExpiredOrBlank(url: String?, nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean =
        SharedPlatformApi.isAvatarUrlExpiredOrBlank(url, nowEpochSec)

    internal fun extractAvatarUrl(obj: JsonObject?): String? =
        SharedPlatformApi.extractAvatarUrl(obj)

    internal fun parseTikTokOpenGraphFromHtml(html: String, expectedHandle: String) =
        SharedPlatformApi.parseTikTokOpenGraphFromHtml(html, expectedHandle)

    internal fun parseTikTokUserDetailFromHtml(html: String, expectedHandle: String) =
        SharedPlatformApi.parseTikTokUserDetailFromHtml(html, expectedHandle)

    internal fun parseTiktokLiveRoomJson(body: String, handle: String): LiveStatus =
        SharedPlatformApi.parseTiktokLiveRoomJson(body, handle).first

    internal fun parseTikTokLiveHtmlFallback(html: String, handle: String): LiveStatus? =
        SharedPlatformApi.parseTikTokLiveHtmlFallback(html, handle)

    fun tiktokLive(handle: String, cookie: String? = null): LiveStatus =
        runBlocking { SharedPlatformApi.tiktokLive(handle, cookie) }

    fun fetchAccountAvatar(
        platform: String,
        handle: String,
        twitterCookie: String? = null,
        instagramCookie: String? = null,
    ): String? = runBlocking {
        SharedPlatformApi.fetchAccountAvatar(platform, handle, twitterCookie, instagramCookie)
    }

    fun tiktokCheck(handle: String): AccountCheck =
        runBlocking { SharedPlatformApi.tiktokCheck(handle) }

    fun tiktokRecentPosts(handle: String, limit: Int = 15, cookie: String? = null): List<PostRef> =
        runBlocking { SharedPlatformApi.tiktokRecentPosts(handle, limit, cookie) }
            .map { PostRef.fromCore(it) }

    fun detectPlatformHint(input: String): Platform? =
        SharedPlatformApi.detectPlatformHint(input)

    suspend fun resolveAccountInput(
        rawInput: String,
        fallbackPlatform: Platform = Platform.TIKTOK,
        twitterCookie: String? = null,
        instagramCookie: String? = null,
    ): ResolvedAccountInfo = SharedPlatformApi
        .resolveAccountInput(rawInput, fallbackPlatform, twitterCookie, instagramCookie)
        .let { ResolvedAccountInfo(it.platform, it.handle, it.displayName, it.avatarUrl) }

    fun twitterCheck(handle: String, sessionCookie: String? = null): AccountCheck =
        runBlocking { SharedPlatformApi.twitterCheck(handle, sessionCookie) }

    fun twitterRecentPosts(handle: String, limit: Int = 12, sessionCookie: String? = null): List<PostRef> =
        runBlocking { SharedPlatformApi.twitterRecentPosts(handle, limit, sessionCookie) }
            .map { PostRef.fromCore(it) }

    suspend fun twitterAllMediaPostsPaged(
        handle: String,
        sessionCookie: String? = null,
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, posts: List<PostRef>, hasMore: Boolean) -> Unit,
    ) = SharedPlatformApi.twitterAllMediaPostsPaged(
        handle = handle,
        sessionCookie = sessionCookie,
        maxPages = maxPages,
        shouldStop = shouldStop,
    ) { pageIndex, page ->
        onPage(pageIndex, page.posts.map { PostRef.fromCore(it) }, page.hasMore)
    }

    suspend fun allMediaPostsPaged(
        platform: Platform,
        handle: String,
        tiktokCookie: String? = null,
        twitterCookie: String? = null,
        instagramCookie: String? = null,
        relayUrl: String = "",
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, posts: List<PostRef>, hasMore: Boolean) -> Unit,
    ): BulkArchiveFetchSummary = SharedPlatformApi.allMediaPostsPaged(
        platform = platform,
        handle = handle,
        tiktokCookie = tiktokCookie,
        twitterCookie = twitterCookie,
        instagramCookie = instagramCookie,
        relayUrl = relayUrl,
        maxPages = maxPages,
        shouldStop = shouldStop,
    ) { pageIndex, page ->
        onPage(pageIndex, page.posts.map { PostRef.fromCore(it) }, page.hasMore)
    }

    fun instagramCheck(handle: String, sessionCookie: String? = null): AccountCheck =
        runBlocking { SharedPlatformApi.instagramCheck(handle, sessionCookie) }

    fun instagramRecentPosts(handle: String, limit: Int = 15, sessionCookie: String? = null): List<PostRef> =
        runBlocking { SharedPlatformApi.instagramRecentPosts(handle, limit, sessionCookie) }
            .map { PostRef.fromCore(it) }

    fun instagramLive(handle: String, sessionCookie: String? = null): LiveStatus =
        runBlocking { SharedPlatformApi.instagramLive(handle, sessionCookie) }

    fun showroomLive(roomKey: String): LiveStatus =
        runBlocking { SharedPlatformApi.showroomLive(roomKey) }

    fun showroomCheck(roomKey: String): AccountCheck =
        runBlocking { SharedPlatformApi.showroomCheck(roomKey) }

    fun idnLive(slugOrUser: String): LiveStatus =
        runBlocking { SharedPlatformApi.idnLive(slugOrUser) }

    fun idnCheck(slug: String): AccountCheck =
        runBlocking { SharedPlatformApi.idnCheck(slug) }
}
