package id.rakeepsake.net

import id.rakeepsake.shared.net.SharedInstagramAccount
import id.rakeepsake.shared.net.SharedInstagramResolver
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject

typealias InstagramSession = id.rakeepsake.shared.net.InstagramSession
internal typealias DashSegmentRef = id.rakeepsake.shared.net.DashSegmentRef
internal typealias DashTrackSegments = id.rakeepsake.shared.net.DashTrackSegments
internal typealias DashManifestPlan = id.rakeepsake.shared.net.DashManifestPlan

/** Validasi akun Instagram melalui [SharedInstagramAccount]. */
object InstagramAccount {
    fun check(handle: String, sessionCookie: String? = null): AccountCheck =
        runBlocking { SharedInstagramAccount.check(handle, sessionCookie) }
}

/** Adapter blocking Android untuk [SharedInstagramResolver] lintas platform. */
object InstagramResolver {
    internal const val IG_WEB_APP_ID = SharedInstagramResolver.IG_WEB_APP_ID

    internal data class ProfileFetchOutcome(
        val check: AccountCheck? = null,
        val userId: String? = null,
        val isPrivate: Boolean = false,
        val notFound: Boolean = false,
        val loginRequired: Boolean = false,
        val timelinePosts: List<PlatformApi.PostRef> = emptyList(),
    )

    fun isInstagramHost(host: String?): Boolean = SharedInstagramResolver.isInstagramHost(host)

    fun isInstagramCdnHost(host: String?): Boolean = SharedInstagramResolver.isInstagramCdnHost(host)

    fun isInstagramUrl(raw: String): Boolean = SharedInstagramResolver.isInstagramUrl(raw)

    fun normalizeHandle(raw: String): String = SharedInstagramResolver.normalizeHandle(raw)

    fun extractUrl(raw: String): String = SharedInstagramResolver.extractUrl(raw)

    fun extractAuthorHandle(url: String): String? = SharedInstagramResolver.extractAuthorHandle(url)

    fun shortcodeFrom(url: String): String? = SharedInstagramResolver.shortcodeFrom(url)

    fun storyIdFrom(url: String): String? = SharedInstagramResolver.storyIdFrom(url)

    fun shortcodeToMediaId(shortcode: String): String? = SharedInstagramResolver.shortcodeToMediaId(shortcode)

    fun normalize(raw: String, sessionCookie: String? = null): String =
        runBlocking { SharedInstagramResolver.normalize(raw, sessionCookie) }

    fun parseSession(rawCookie: String?): InstagramSession? =
        SharedInstagramResolver.parseSession(rawCookie)

    fun normalizeSessionInput(rawCookie: String?): String =
        SharedInstagramResolver.normalizeSessionInput(rawCookie)

    internal fun buildApiHeaders(
        session: InstagramSession? = null,
        referer: String = "https://www.instagram.com/",
    ): Map<String, String> = SharedInstagramResolver.buildApiHeaders(session, referer)

    internal fun fetchWebProfileInfo(
        handle: String,
        baseUrl: String = "https://www.instagram.com",
        session: InstagramSession? = null,
    ): ProfileFetchOutcome = runBlocking {
        SharedInstagramResolver.fetchWebProfileInfo(handle, baseUrl, session).toLegacy()
    }

    internal fun parseWebProfileInfoJson(body: String, expectedHandle: String): ProfileFetchOutcome =
        SharedInstagramResolver.parseWebProfileInfoJson(body, expectedHandle).toLegacy()

    internal fun fetchCrawlerProfile(handle: String): AccountCheck? =
        runBlocking { SharedInstagramResolver.fetchCrawlerProfile(handle) }

    internal fun parseCrawlerProfileHtml(html: String, expectedHandle: String): AccountCheck? =
        SharedInstagramResolver.parseCrawlerProfileHtml(html, expectedHandle)

    fun fetchRecentMedia(handle: String, limit: Int = 15, sessionCookie: String? = null): List<PlatformApi.PostRef> =
        runBlocking { SharedInstagramResolver.fetchRecentMedia(handle, limit, sessionCookie) }
            .map { PlatformApi.PostRef.fromCore(it) }

    fun checkLive(handle: String, sessionCookie: String? = null): LiveStatus =
        runBlocking { SharedInstagramResolver.checkLive(handle, sessionCookie) }

    fun resolve(rawUrl: String, sessionCookie: String? = null): ResolvedMedia =
        runBlocking { SharedInstagramResolver.resolve(rawUrl, sessionCookie) }

    internal fun parseFeedItemsJson(body: String, expectedHandle: String?): List<PlatformApi.PostRef> =
        SharedInstagramResolver.parseFeedItemsJson(body, expectedHandle).map { PlatformApi.PostRef.fromCore(it) }

    internal fun parseFeedItemsPage(body: String, expectedHandle: String?): MediaArchivePage =
        SharedInstagramResolver.parseFeedItemsPage(body, expectedHandle)

    internal fun parseStoryItemsJson(body: String, expectedHandle: String, userId: String): List<PlatformApi.PostRef> =
        SharedInstagramResolver.parseStoryItemsJson(body, expectedHandle, userId).map { PlatformApi.PostRef.fromCore(it) }

    internal fun parsePostHtmlFallback(html: String, shortcode: String): ResolvedMedia? =
        SharedInstagramResolver.parsePostHtmlFallback(html, shortcode)

    internal fun parseProfileEmbedHtml(html: String, expectedHandle: String) =
        SharedInstagramResolver.parseProfileEmbedHtml(html, expectedHandle)

    internal fun parsePostEmbedHtml(html: String, shortcode: String): ResolvedMedia? =
        SharedInstagramResolver.parsePostEmbedHtml(html, shortcode)

    internal fun parseGooglebotShortcodeHtml(html: String, shortcode: String): ResolvedMedia? =
        SharedInstagramResolver.parseGooglebotShortcodeHtml(html, shortcode)

    suspend fun verifySession(sessionCookie: String?): id.rakeepsake.shared.net.InstagramSessionStatus =
        SharedInstagramResolver.verifySession(sessionCookie)

    suspend fun lastSessionAuthWarning(sessionCookie: String?): String? =
        SharedInstagramResolver.lastSessionAuthWarning(sessionCookie)

    internal fun parseLiveFromReelsMedia(body: String, expectedHandle: String, userId: String): LiveStatus? =
        SharedInstagramResolver.parseLiveFromReelsMedia(body, expectedHandle, userId)

    internal fun parseBroadcastObject(broadcast: JsonObject?, expectedHandle: String): LiveStatus? =
        SharedInstagramResolver.parseBroadcastObject(broadcast, expectedHandle)

    internal fun parseDashManifest(
        xmlText: String,
        manifestUrl: String,
        quality: String = "ASLI",
    ): DashManifestPlan = SharedInstagramResolver.parseDashManifest(xmlText, manifestUrl, quality)

    private fun SharedInstagramResolver.ProfileFetchOutcome.toLegacy() = ProfileFetchOutcome(
        check = check,
        userId = userId,
        isPrivate = isPrivate,
        notFound = notFound,
        loginRequired = loginRequired,
        timelinePosts = timelinePosts.map { PlatformApi.PostRef.fromCore(it) },
    )
}
