package id.rakeepsake.net

import id.rakeepsake.shared.net.SharedTwitterAccount
import id.rakeepsake.shared.net.SharedTwitterResolver
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

typealias TwitterSession = id.rakeepsake.shared.net.TwitterSession

/** Validasi akun Twitter/X melalui [SharedTwitterAccount]. */
object TwitterAccount {
    fun check(handle: String, sessionCookie: String? = null): AccountCheck =
        runBlocking { SharedTwitterAccount.check(handle, sessionCookie) }
}

/** Adapter blocking Android untuk [SharedTwitterResolver] lintas platform. */
object TwitterResolver {
    internal const val X_WEB_BEARER = SharedTwitterResolver.X_WEB_BEARER

    internal data class GraphQlTweet(
        val id: String,
        val author: String,
        val caption: String,
        val createdAtMs: Long,
        val photoUrls: List<String>,
        val videoUrls: List<String>,
        val isRetweet: Boolean = false,
    ) {
        val allMediaUrls: List<String> get() = (photoUrls + videoUrls).distinct()
        val onlyPhotos: Boolean get() = photoUrls.isNotEmpty() && videoUrls.isEmpty()
    }

    fun parseTwitterSession(raw: String?): TwitterSession? =
        SharedTwitterResolver.parseTwitterSession(raw)

    fun isTwitterUrl(raw: String): Boolean =
        SharedTwitterResolver.isTwitterUrl(raw)

    fun extractUrl(raw: String): String =
        SharedTwitterResolver.extractUrl(raw)

    fun normalize(raw: String): String =
        runBlocking { SharedTwitterResolver.normalize(raw) }

    fun tweetIdFrom(url: String): String? =
        SharedTwitterResolver.tweetIdFrom(url)

    fun extractAuthorHandle(url: String): String? =
        SharedTwitterResolver.extractAuthorHandle(url)

    internal fun upgradeAvatarUrl(rawUrl: String?): String? =
        SharedTwitterResolver.upgradeAvatarUrl(rawUrl)

    internal fun normalizePhotoOrigUrl(rawUrl: String?): String? =
        SharedTwitterResolver.normalizePhotoOrigUrl(rawUrl)

    internal fun parseFxTwitterUser(body: String, expectedHandle: String): AccountCheck? =
        SharedTwitterResolver.parseFxTwitterUser(body, expectedHandle)

    internal fun parseGraphQlUserByScreenName(body: String, expectedHandle: String): AccountCheck? =
        SharedTwitterResolver.parseGraphQlUserByScreenName(body, expectedHandle)

    fun resolve(rawUrl: String, sessionCookie: String? = null): ResolvedMedia =
        runBlocking { SharedTwitterResolver.resolve(rawUrl, sessionCookie) }

    internal fun syndicationToken(tweetId: String): String =
        SharedTwitterResolver.syndicationToken(tweetId)

    internal fun parseFxTwitterTweet(body: String, fallbackTweetId: String): ResolvedMedia =
        SharedTwitterResolver.parseFxTwitterTweet(body, fallbackTweetId)

    internal fun parseSyndicationTweet(body: String, fallbackTweetId: String): ResolvedMedia =
        SharedTwitterResolver.parseSyndicationTweet(body, fallbackTweetId)

    internal fun parseTweetResultByRestId(body: String, fallbackTweetId: String): ResolvedMedia =
        SharedTwitterResolver.parseTweetResultByRestId(body, fallbackTweetId)

    internal fun extractGraphQlTweetData(
        rawResult: JsonObject,
        fallbackTweetId: String = "",
        includeQuoteFallback: Boolean = false,
    ): GraphQlTweet? = SharedTwitterResolver.extractGraphQlTweetData(rawResult, fallbackTweetId, includeQuoteFallback)?.let {
        GraphQlTweet(it.id, it.author, it.caption, it.createdAtMs, it.photoUrls, it.videoUrls, it.isRetweet)
    }

    internal fun parseFxTwitterMediaPage(body: String, expectedHandle: String): MediaArchivePage? =
        SharedTwitterResolver.parseFxTwitterMediaPage(body, expectedHandle)

    internal fun parseGraphQlTimeline(body: String, expectedHandle: String): List<PlatformApi.PostRef> =
        SharedTwitterResolver.parseGraphQlTimeline(body, expectedHandle).map { PlatformApi.PostRef.fromCore(it) }

    internal fun parseGraphQlTimelinePage(body: String, expectedHandle: String): MediaArchivePage =
        SharedTwitterResolver.parseGraphQlTimelinePage(body, expectedHandle)

    internal fun extractSsrTimelinePosts(html: String, expectedHandle: String): List<PlatformApi.PostRef> =
        SharedTwitterResolver.extractSsrTimelinePosts(html, expectedHandle).map { PlatformApi.PostRef.fromCore(it) }

    fun fetchRecentMediaPosts(
        handle: String,
        limit: Int = 12,
        sessionCookie: String? = null,
    ): List<PlatformApi.PostRef> =
        runBlocking { SharedTwitterResolver.fetchRecentMediaPosts(handle, limit, sessionCookie) }
            .map { PlatformApi.PostRef.fromCore(it) }

    suspend fun fetchAllMediaPostsPaged(
        handle: String,
        sessionCookie: String? = null,
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, posts: List<PlatformApi.PostRef>, hasMore: Boolean) -> Unit,
    ): BulkArchiveFetchSummary =
        SharedTwitterResolver.fetchAllMediaPostsPaged(
            handle = handle,
            sessionCookie = sessionCookie,
            maxPages = maxPages,
            shouldStop = shouldStop,
        ) { pageIndex, page ->
            onPage(pageIndex, page.posts.map { PlatformApi.PostRef.fromCore(it) }, page.hasMore)
        }

    internal fun fetchRssChannelUser(handle: String): AccountCheck? =
        runBlocking { SharedTwitterResolver.fetchRssChannelUser(handle) }

    internal fun fetchAuthenticatedUser(handle: String, session: TwitterSession): AccountCheck? =
        runBlocking { SharedTwitterResolver.fetchAuthenticatedUser(handle, session) }

    internal fun fetchGuestUser(handle: String): AccountCheck? =
        runBlocking { SharedTwitterResolver.fetchGuestUser(handle) }

    internal fun extractMissingRelayVariables(errorBody: String): List<String> =
        SharedTwitterResolver.extractMissingRelayVariables(errorBody)

    internal fun parseXWebQueryDefinitions(jsText: String): Map<String, String> =
        SharedTwitterResolver.parseXWebQueryDefinitions(jsText)

    internal fun parseFxTwitterChannelUser(xml: String, expectedHandle: String): AccountCheck? =
        SharedTwitterResolver.parseFxTwitterChannelUser(xml, expectedHandle)

    internal fun parseFxTwitterMediaRss(xml: String, expectedHandle: String): List<PlatformApi.PostRef> =
        SharedTwitterResolver.parseFxTwitterMediaRss(xml, expectedHandle).map { PlatformApi.PostRef.fromCore(it) }
}
