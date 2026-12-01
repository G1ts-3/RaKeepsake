package id.rakeepsake.shared.net

import id.rakeepsake.net.AccountCheck
import id.rakeepsake.net.LiveStatus
import id.rakeepsake.net.PlatformException
import id.rakeepsake.net.PostRef
import id.rakeepsake.net.ResolveException
import id.rakeepsake.net.ResolvedMedia
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.TimeUtil
import id.rakeepsake.shared.util.XmlParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Sesi login Instagram hasil parsing (`sessionid`, `ds_user_id`, `csrftoken`, dan cookie tambahan). */
data class InstagramSession(
    val sessionId: String,
    val dsUserId: String = "",
    val csrfToken: String = "",
    val extraCookie: String = "",
) {
    fun effectiveCsrfToken(): String {
        if (csrfToken.isNotBlank()) return csrfToken
        val alpha = TextCodec.decodeUrlParam(sessionId).filter { it.isLetterOrDigit() }
        return ("rk" + alpha).take(32).padEnd(22, '0')
    }

    fun cookieHeader(): String = KtorHttp.mergeCookies(
        extraCookie,
        "sessionid=$sessionId",
        "csrftoken=${effectiveCsrfToken()}",
        dsUserId.takeIf { it.isNotBlank() }?.let { "ds_user_id=$it" },
    )
}

data class DashSegmentRef(
    val key: String,
    val url: String,
)

data class DashTrackSegments(
    val initializationUrl: String?,
    val segments: List<DashSegmentRef>,
)

data class DashManifestPlan(
    val isDynamic: Boolean,
    val video: DashTrackSegments?,
    val audio: DashTrackSegments?,
)

object SharedInstagramAccount {
    suspend fun check(handle: String, sessionCookie: String? = null): AccountCheck {
        val clean = SharedInstagramResolver.normalizeHandle(handle)
        if (clean.isBlank()) throw PlatformException("Username Instagram tidak boleh kosong.")

        val session = SharedInstagramResolver.parseSession(sessionCookie)
        var loginRequiredSeen = false
        var notFoundSeen = false

        if (session != null) {
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                val res = SharedInstagramResolver.fetchWebProfileInfo(clean, base, session)
                when {
                    res.check != null -> return res.check
                    res.notFound -> notFoundSeen = true
                    res.loginRequired -> loginRequiredSeen = true
                }
            }
        }

        SharedInstagramResolver.fetchEmbedProfile(clean)?.check?.let { return it }

        if (session == null) {
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                val res = SharedInstagramResolver.fetchWebProfileInfo(clean, base, null)
                when {
                    res.check != null -> return res.check
                    res.notFound -> notFoundSeen = true
                    res.loginRequired -> loginRequiredSeen = true
                }
            }
        }

        SharedInstagramResolver.fetchCrawlerProfile(clean)?.let { return it }

        if (notFoundSeen) throw PlatformException("Akun Instagram @$clean tidak ditemukan.")
        if (loginRequiredSeen) {
            throw PlatformException("Session ID Instagram diperlukan atau kedaluwarsa untuk memeriksa @$clean. Perbarui di Setelan.")
        }
        throw PlatformException("Akun Instagram @$clean tidak ditemukan atau dibatasi Instagram.")
    }
}

/** Resolver postingan, carousel, Reels, Story, serta status & manifest MPEG-DASH Live Instagram murni Kotlin. */
object SharedInstagramResolver {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    const val IG_WEB_APP_ID = "936619743392459"
    private const val CRAWLER_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
    private const val SHORTCODE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    private val cacheMutex = Mutex()
    private val userIdCache = mutableMapOf<String, String>()

    private val IG_HOSTS = setOf(
        "instagram.com", "www.instagram.com", "m.instagram.com",
        "i.instagram.com", "instagr.am", "www.instagr.am",
    )

    private val RESERVED_PATH_ROOTS = setOf(
        "p", "reel", "reels", "tv", "stories", "explore", "accounts", "direct", "share", "api", "live", "about", "legal", "developer",
    )

    private val POST_URL_REGEX = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]{5,32})""", RegexOption.IGNORE_CASE)
    private val STORY_URL_REGEX = Regex("""/stories/([A-Za-z0-9_.]{1,40})(?:/(\d{6,30}))?""", RegexOption.IGNORE_CASE)
    private val PROFILE_URL_REGEX = Regex(
        """https?://(?:www\.|m\.)?(?:instagram\.com|instagr\.am)/([A-Za-z0-9_.]{1,40})(?:[/?#]|$)""",
        RegexOption.IGNORE_CASE,
    )

    fun isInstagramHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase().orEmpty()
        return h in IG_HOSTS || h.endsWith(".instagram.com")
    }

    fun isInstagramCdnHost(host: String?): Boolean {
        val h = host?.trim()?.lowercase().orEmpty()
        return h.contains("cdninstagram.com") || h.contains("fbcdn.net")
    }

    fun isInstagramUrl(raw: String): Boolean {
        val lower = raw.trim().lowercase()
        return lower.contains("instagram.com/") ||
            lower.contains("instagr.am/") ||
            lower == "instagram.com" ||
            lower == "www.instagram.com"
    }

    fun normalizeHandle(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'', '<', '>').removePrefix("@")
        if (trimmed.contains("instagram.com", ignoreCase = true) || trimmed.contains("instagr.am", ignoreCase = true)) {
            extractAuthorHandle(trimmed)?.let { return it }
        }
        return trimmed.substringBefore("?").substringBefore("#").substringBefore("/").trim()
    }

    fun extractUrl(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'', '<', '>')
        val match = Regex("""https?://[^\s"'<>]*(?:instagram\.com|instagr\.am)[^\s"'<>]*""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        return (match?.value ?: trimmed).trimEnd('.', ',', ')', ']')
    }

    fun extractAuthorHandle(url: String): String? {
        STORY_URL_REGEX.find(url)?.groupValues?.getOrNull(1)?.let { u ->
            if (u.lowercase() !in RESERVED_PATH_ROOTS) return u
        }
        val cand = PROFILE_URL_REGEX.find(url)?.groupValues?.getOrNull(1)?.trim()
        if (!cand.isNullOrBlank() && cand.lowercase() !in RESERVED_PATH_ROOTS) return cand
        return null
    }

    fun shortcodeFrom(url: String): String? = POST_URL_REGEX.find(url)?.groupValues?.getOrNull(1)

    fun storyIdFrom(url: String): String? =
        STORY_URL_REGEX.find(url)?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }

    fun shortcodeToMediaId(shortcode: String): String? =
        TextCodec.base64AlphabetToDecimalString(shortcode, SHORTCODE_ALPHABET)

    suspend fun normalize(raw: String, sessionCookie: String? = null): String {
        val url = extractUrl(raw)
        if (!url.contains("instagr.am", ignoreCase = true) && !url.contains("/share/", ignoreCase = true)) {
            return url.substringBefore("?igsh=").substringBefore("&igsh=").ifBlank { url }
        }
        val session = parseSession(sessionCookie)
        return runCatching {
            val finalUrl = KtorHttp.resolveFinalUrl(url, referer = "https://www.instagram.com/", headers = buildApiHeaders(session))
            if (isInstagramUrl(finalUrl)) finalUrl else url
        }.getOrElse { url }
    }

    fun parseSession(rawCookie: String?): InstagramSession? {
        val raw = rawCookie?.trim().orEmpty()
        if (raw.isBlank()) return null
        val pairs = if (raw.contains("=")) KtorHttp.parseCookiePairs(raw) else mapOf("sessionid" to raw)
        val sessionId = pairs["sessionid"]?.trim().orEmpty()
        if (sessionId.isBlank()) return null

        val derivedUserId = TextCodec.decodeUrlParam(sessionId)
            .substringBefore(':')
            .takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            .orEmpty()
        val dsUserId = pairs["ds_user_id"]?.takeIf { it.isNotBlank() } ?: derivedUserId
        val csrfToken = pairs["csrftoken"]?.takeIf { it.isNotBlank() }.orEmpty()

        val filteredExtra = pairs.filterKeys {
            it !in setOf("sessionid", "ds_user_id", "csrftoken")
        }.entries.joinToString("; ") { "${it.key}=${it.value}" }

        return InstagramSession(sessionId, dsUserId, csrfToken, filteredExtra)
    }

    fun buildApiHeaders(
        session: InstagramSession? = null,
        referer: String = "https://www.instagram.com/",
    ): Map<String, String> = buildMap {
        put("User-Agent", KtorHttp.UA_WEB)
        put("Accept", "*/*")
        put("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
        put("X-IG-App-ID", IG_WEB_APP_ID)
        put("X-ASBD-ID", "129477")
        put("X-IG-WWW-Claim", "0")
        put("X-Requested-With", "XMLHttpRequest")
        put("Origin", "https://www.instagram.com")
        put("Referer", referer)
        put("Sec-Fetch-Dest", "empty")
        put("Sec-Fetch-Mode", "cors")
        put("Sec-Fetch-Site", "same-origin")
        if (session != null) {
            put("Cookie", session.cookieHeader())
            put("X-CSRFToken", session.effectiveCsrfToken())
        }
    }

    data class ProfileFetchOutcome(
        val check: AccountCheck? = null,
        val userId: String? = null,
        val isPrivate: Boolean = false,
        val notFound: Boolean = false,
        val loginRequired: Boolean = false,
        val timelinePosts: List<PostRef> = emptyList(),
    )

    data class ParsedGraphNode(
        val ref: PostRef,
        val author: String? = null,
        val needsVideoResolve: Boolean = false,
    )

    data class EmbedProfileOutcome(
        val check: AccountCheck? = null,
        val userId: String? = null,
        val posts: List<ParsedGraphNode> = emptyList(),
    )

    suspend fun fetchWebProfileInfo(
        handle: String,
        baseUrl: String = "https://www.instagram.com",
        session: InstagramSession? = null,
    ): ProfileFetchOutcome {
        val enc = TextCodec.encodeUrlParam(handle)
        val url = "$baseUrl/api/v1/users/web_profile_info/?username=$enc"
        return try {
            val raw = KtorHttp.getRaw(url, referer = "https://www.instagram.com/$handle/", headers = buildApiHeaders(session))
            when (raw.statusCode) {
                404 -> return ProfileFetchOutcome(notFound = true)
                401, 403 -> return ProfileFetchOutcome(loginRequired = raw.body.contains("login_required", true) || raw.statusCode == 401)
            }
            if (!raw.isSuccessful || raw.body.isBlank()) {
                return ProfileFetchOutcome(loginRequired = raw.body.contains("login_required", true))
            }
            val parsed = parseWebProfileInfoJson(raw.body, handle)
            parsed.userId?.let { uid -> cacheMutex.withLock { userIdCache[handle.lowercase()] = uid } }
            parsed
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (_: Exception) {
            ProfileFetchOutcome()
        }
    }

    fun parseWebProfileInfoJson(body: String, expectedHandle: String): ProfileFetchOutcome {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return ProfileFetchOutcome()
        if (root.str("message") == "login_required" || root.bool("require_login") == true) {
            return ProfileFetchOutcome(loginRequired = true)
        }
        val user = (root["data"] as? JsonObject)?.get("user") as? JsonObject
            ?: root["user"] as? JsonObject
            ?: return ProfileFetchOutcome()

        val username = user.str("username").ifBlank { expectedHandle }
        if (!username.equals(expectedHandle, ignoreCase = true)) return ProfileFetchOutcome()
        val userId = user.str("id").ifBlank { user.str("pk") }
        val fullName = user.str("full_name").ifBlank { username }
        val avatarUrl = user.str("profile_pic_url_hd").ifBlank { user.str("profile_pic_url") }
            .takeIf { it.startsWith("http", ignoreCase = true) }
        val isPrivate = user.bool("is_private") == true
        val posts = parseGraphTimelineEdges(user["edge_owner_to_timeline_media"] as? JsonObject, username)
        return ProfileFetchOutcome(
            check = AccountCheck(username, fullName, avatarUrl),
            userId = userId.takeIf { it.isNotBlank() },
            isPrivate = isPrivate,
            timelinePosts = posts,
        )
    }

    internal suspend fun fetchEmbedProfile(handle: String): EmbedProfileOutcome? {
        val clean = normalizeHandle(handle)
        if (clean.isBlank()) return null
        return runCatchingNonCancel {
            val raw = KtorHttp.getRaw(
                "https://www.instagram.com/$clean/embed/",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_EMBED,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7",
                ),
            )
            if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel null
            val parsed = parseProfileEmbedHtml(raw.body, clean)
            parsed?.userId?.let { uid -> cacheMutex.withLock { userIdCache[clean.lowercase()] = uid } }
            parsed
        }.getOrNull()
    }

    fun parseProfileEmbedHtml(html: String, expectedHandle: String): EmbedProfileOutcome? {
        val contexts = extractEmbedContextObjects(html)
        if (contexts.isEmpty()) return null
        for (root in contexts) {
            val ctx = root["context"] as? JsonObject ?: continue
            val username = ctx.str("username").ifBlank { expectedHandle }
            if (!username.equals(expectedHandle, ignoreCase = true)) continue
            val uid = ctx.str("owner_id").ifBlank { ctx.str("user_id") }.takeIf { it.isNotBlank() }
            val fullName = ctx.str("full_name").ifBlank { username }
            val avatar = XmlParser.decodeXmlEntities(ctx.str("profile_pic_url"))
                .takeIf { it.startsWith("http", ignoreCase = true) }
            val mediaArr = ctx["graphql_media"] as? JsonArray
            val posts = mutableListOf<ParsedGraphNode>()
            if (mediaArr != null) {
                for (el in mediaArr) {
                    val obj = el as? JsonObject ?: continue
                    val node = (obj["shortcode_media"] as? JsonObject) ?: obj
                    parseGraphMediaNode(node, username)?.let { posts.add(it) }
                }
            }
            return EmbedProfileOutcome(
                check = AccountCheck(username, fullName, avatar),
                userId = uid,
                posts = posts,
            )
        }
        return null
    }

    suspend fun fetchCrawlerProfile(handle: String): AccountCheck? {
        return runCatchingNonCancel {
            val raw = KtorHttp.getRaw(
                "https://www.instagram.com/$handle/",
                headers = mapOf("User-Agent" to CRAWLER_UA, "Accept" to "text/html,application/xhtml+xml"),
            )
            if (!raw.isSuccessful) return@runCatchingNonCancel null
            parseCrawlerProfileWithId(raw.body, handle).also { (_, uid) ->
                if (!uid.isNullOrBlank()) cacheMutex.withLock { userIdCache[handle.lowercase()] = uid }
            }.first
        }.getOrNull()
    }

    fun parseCrawlerProfileHtml(html: String, expectedHandle: String): AccountCheck? =
        parseCrawlerProfileWithId(html, expectedHandle).first

    private fun parseCrawlerProfileWithId(html: String, expectedHandle: String): Pair<AccountCheck?, String?> {
        if (html.isBlank()) return null to null
        val ogType = TextCodec.extractMetaContent(html, "og:type").orEmpty()
        val ogUrl = TextCodec.extractMetaContent(html, "og:url").orEmpty()
        val ogTitle = TextCodec.extractMetaContent(html, "og:title").orEmpty()
        val matchesUrl = ogUrl.contains("/$expectedHandle", ignoreCase = true)
        val matchesTitle = ogTitle.contains("@$expectedHandle", ignoreCase = true)
        if (!ogType.equals("profile", ignoreCase = true) && !matchesUrl && !matchesTitle) return null to null

        val uid = Regex(""""(?:profile_id|user_id|owner_id|id)"\s*:\s*"(\d{4,25})"""").find(html)?.groupValues?.getOrNull(1)
        val displayName = ogTitle.substringBefore("(@").substringBefore("• Instagram").trim().ifBlank { expectedHandle }
        val avatar = TextCodec.extractMetaContent(html, "og:image")?.takeIf { it.startsWith("http", ignoreCase = true) }
        return AccountCheck(expectedHandle, displayName, avatar) to uid
    }

    private suspend fun resolveUserId(handle: String, session: InstagramSession?): String? {
        val key = handle.lowercase()
        cacheMutex.withLock { userIdCache[key] }?.let { return it }

        if (session != null) {
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                val prof = fetchWebProfileInfo(handle, base, session)
                if (!prof.userId.isNullOrBlank()) return prof.userId
            }
        }
        fetchEmbedProfile(handle)?.userId?.let { return it }
        if (session == null) {
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                val prof = fetchWebProfileInfo(handle, base, null)
                if (!prof.userId.isNullOrBlank()) return prof.userId
            }
        }
        fetchCrawlerProfile(handle)
        return cacheMutex.withLock { userIdCache[key] }
    }

    private suspend fun fetchPostEmbedMedia(shortcode: String): ResolvedMedia? {
        for (kind in listOf("p", "reel")) {
            val resolved = runCatching {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/$kind/$shortcode/embed/captioned/",
                    referer = "https://www.instagram.com/",
                    headers = mapOf(
                        "User-Agent" to KtorHttp.UA_EMBED,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    ),
                )
                if (!raw.isSuccessful || raw.body.isBlank()) return@runCatching null
                parsePostEmbedHtml(raw.body, shortcode)
            }.getOrNull()
            if (resolved != null && resolved.mediaUrls.isNotEmpty()) return resolved
        }
        return null
    }

    suspend fun fetchRecentMedia(handle: String, limit: Int = 15, sessionCookie: String? = null): List<PostRef> {
        val clean = normalizeHandle(handle)
        if (clean.isBlank()) return emptyList()
        val session = parseSession(sessionCookie)
        val collected = LinkedHashMap<String, PostRef>()

        var userId = cacheMutex.withLock { userIdCache[clean.lowercase()] }

        // 1. Jalur profil publik via /embed/ (berfungsi tanpa login dan tanpa 429)
        val embedOutcome = fetchEmbedProfile(clean)
        if (embedOutcome != null) {
            if (!embedOutcome.userId.isNullOrBlank()) userId = embedOutcome.userId
            val nowMs = TimeUtil.currentTimeMillis()
            for ((idx, item) in embedOutcome.posts.withIndex()) {
                val ref = item.ref
                val ageMs = if (ref.createdAt > 0L) nowMs - ref.createdAt else Long.MAX_VALUE
                val isRecent = ageMs in -60_000L..(36 * 3600_000L) || idx < 2
                val finalRef = if (item.needsVideoResolve && isRecent) {
                    val enriched = fetchPostEmbedMedia(ref.id)
                    if (enriched != null && enriched.mediaUrls.isNotEmpty()) {
                        ref.copy(mediaUrls = enriched.mediaUrls, isPhoto = enriched.extension == "jpg")
                    } else {
                        // Kosongkan URL gambar pratinjau agar DownloadWorker me-resolve MP4 asli saat mengunduh
                        ref.copy(mediaUrls = emptyList())
                    }
                } else if (item.needsVideoResolve) {
                    ref.copy(mediaUrls = emptyList())
                } else {
                    ref
                }
                if (!collected.containsKey(finalRef.id)) collected[finalRef.id] = finalRef
            }
        }

        // 2. Jalur web_profile_info & feed terautentikasi (wajib untuk akun privat, daftar penuh, & Story)
        if (session != null || collected.isEmpty()) {
            val profOutcome = fetchWebProfileInfo(clean, "https://www.instagram.com", session)
            if (!profOutcome.userId.isNullOrBlank()) userId = profOutcome.userId
            for (p in profOutcome.timelinePosts) {
                if (!collected.containsKey(p.id)) collected[p.id] = p
            }
        }

        if (userId.isNullOrBlank()) userId = resolveUserId(clean, session)

        if (session != null) {
            val feedUrls = buildList {
                if (!userId.isNullOrBlank()) {
                    add("https://www.instagram.com/api/v1/feed/user/$userId/?count=${limit.coerceIn(5, 25)}")
                    add("https://i.instagram.com/api/v1/feed/user/$userId/?count=${limit.coerceIn(5, 25)}")
                }
                add("https://www.instagram.com/api/v1/feed/user/$clean/username/?count=${limit.coerceIn(5, 25)}")
            }
            var feedRedirected = false
            for (feedUrl in feedUrls) {
                val items = runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(feedUrl, referer = "https://www.instagram.com/$clean/", headers = buildApiHeaders(session), followRedirects = false)
                    if (raw.statusCode in 300..399) {
                        feedRedirected = true
                        return@runCatchingNonCancel emptyList()
                    }
                    if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel emptyList()
                    parseFeedItemsJson(raw.body, clean)
                }.getOrDefault(emptyList())
                if (items.isNotEmpty()) {
                    for (item in items) {
                        if (!collected.containsKey(item.id)) collected[item.id] = item
                    }
                    break
                }
                if (feedRedirected && feedUrl.contains("www.instagram.com")) break
            }

            if (!userId.isNullOrBlank() && !feedRedirected) {
                // Tambahan tab Reels agar unggahan video pendek terpantau
                runCatchingNonCancel {
                    val clipsBody = KtorHttp.postForm(
                        "https://www.instagram.com/api/v1/clips/user/",
                        params = mapOf(
                            "target_user_id" to userId,
                            "page_size" to limit.coerceIn(5, 15).toString(),
                            "include_feed_video" to "true",
                        ),
                        headers = buildApiHeaders(session, referer = "https://www.instagram.com/$clean/reels/"),
                    )
                    for (clip in parseFeedItemsJson(clipsBody, clean)) {
                        if (!collected.containsKey(clip.id)) collected[clip.id] = clip
                    }
                }

                val storyUrls = listOf(
                    "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$userId",
                    "https://i.instagram.com/api/v1/feed/user/$userId/story/",
                    "https://i.instagram.com/api/v1/feed/user/$userId/reel_media/",
                )
                for (storyUrl in storyUrls) {
                    val stories = runCatchingNonCancel {
                        val raw = KtorHttp.getRaw(storyUrl, referer = "https://www.instagram.com/stories/$clean/", headers = buildApiHeaders(session), followRedirects = false)
                        if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel emptyList()
                        parseStoryItemsJson(raw.body, clean, userId)
                    }.getOrDefault(emptyList())
                    if (stories.isNotEmpty()) {
                        for (st in stories) {
                            if (!collected.containsKey(st.id)) collected[st.id] = st
                        }
                        break
                    }
                }
            }
        }

        return collected.values.sortedByDescending { it.createdAt }.take(limit)
    }

    suspend fun checkLive(handle: String, sessionCookie: String? = null): LiveStatus {
        val clean = normalizeHandle(handle)
        if (clean.isBlank()) return LiveStatus(false)
        val session = parseSession(sessionCookie)
        val userId = if (session != null) runCatchingNonCancel { resolveUserId(clean, session) }.getOrNull() else null

        if (session != null && !userId.isNullOrBlank()) {
            var webInfoSucceeded = false
            var webInfoAuthBlocked = false
            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/api/v1/live/web_info/?target_user_id=$userId",
                    referer = "https://www.instagram.com/$clean/live/",
                    headers = buildApiHeaders(session),
                    followRedirects = false,
                )
                if (raw.statusCode in 300..399 || raw.statusCode == 401 || raw.statusCode == 403) {
                    webInfoAuthBlocked = true
                } else if (raw.isSuccessful) {
                    val root = json.parseToJsonElement(raw.body) as? JsonObject
                    if (root != null) {
                        webInfoSucceeded = true
                        val broadcastObj = (root["broadcast"] as? JsonObject) ?: root
                        parseBroadcastObject(broadcastObj, clean)?.let { if (it.live) return it }
                    }
                }
            }

            var reelsMediaSucceeded = false
            var reelsMediaAuthBlocked = false
            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$userId",
                    referer = "https://www.instagram.com/$clean/",
                    headers = buildApiHeaders(session),
                    followRedirects = false,
                )
                if (raw.statusCode in 300..399 || raw.statusCode == 401 || raw.statusCode == 403) {
                    reelsMediaAuthBlocked = true
                } else if (raw.isSuccessful) {
                    val root = runCatching { json.parseToJsonElement(raw.body) as? JsonObject }.getOrNull()
                    if (root != null) {
                        reelsMediaSucceeded = true
                        parseLiveFromReelsMedia(raw.body, clean, userId)?.let { if (it.live) return it }
                    }
                }
            }

            // Hentikan cepat jika API merespons valid tanpa live ATAU sesi terdeteksi kedaluwarsa/302 (hindari redirect loop 21 hop).
            if ((webInfoSucceeded && reelsMediaSucceeded) || (webInfoAuthBlocked && reelsMediaAuthBlocked)) {
                return LiveStatus(false)
            }

            if (!webInfoSucceeded && !webInfoAuthBlocked) {
                runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        "https://i.instagram.com/api/v1/live/web_info/?target_user_id=$userId",
                        referer = "https://www.instagram.com/$clean/live/",
                        headers = buildApiHeaders(session),
                        followRedirects = false,
                    )
                    if (raw.isSuccessful) {
                        val root = json.parseToJsonElement(raw.body) as? JsonObject
                        val broadcastObj = (root?.get("broadcast") as? JsonObject) ?: root
                        parseBroadcastObject(broadcastObj, clean)?.let { if (it.live) return it }
                    }
                }
            }

            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/api/v1/feed/reels_tray/",
                    referer = "https://www.instagram.com/",
                    headers = buildApiHeaders(session),
                    followRedirects = false,
                )
                if (raw.isSuccessful) {
                    parseLiveFromReelsMedia(raw.body, clean, userId)?.let { if (it.live) return it }
                }
            }

            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/api/v1/users/$userId/info/",
                    referer = "https://www.instagram.com/$clean/",
                    headers = buildApiHeaders(session),
                    followRedirects = false,
                )
                if (raw.isSuccessful) {
                    val userObj = (json.parseToJsonElement(raw.body) as? JsonObject)?.get("user") as? JsonObject
                    val broadcastId = userObj?.str("live_broadcast_id")?.takeIf { it.isNotBlank() && it != "0" }
                    if (!broadcastId.isNullOrBlank()) {
                        val bRaw = KtorHttp.getRaw(
                            "https://www.instagram.com/api/v1/live/$broadcastId/info/",
                            referer = "https://www.instagram.com/$clean/live/",
                            headers = buildApiHeaders(session),
                            followRedirects = false,
                        )
                        if (bRaw.isSuccessful) {
                            val bObj = json.parseToJsonElement(bRaw.body) as? JsonObject
                            parseBroadcastObject(bObj, clean)?.let { if (it.live) return it }
                        }
                    }
                }
            }
        }

        // Fallback HTML halaman live publik (tolak redirect ke halaman login tanpa mengunduh payload besar)
        runCatchingNonCancel {
            val raw = KtorHttp.getRaw(
                "https://www.instagram.com/$clean/live/",
                referer = "https://www.instagram.com/$clean/",
                headers = buildMap {
                    put("User-Agent", KtorHttp.UA_WEB)
                    put("Accept", "text/html,application/xhtml+xml")
                    if (session != null) put("Cookie", session.cookieHeader())
                },
                followRedirects = false,
            )
            if (raw.isSuccessful && !raw.finalUrl.contains("/accounts/login", ignoreCase = true)) {
                parseLiveFromHtmlFallback(raw.body, clean)?.let { if (it.live) return it }
            }
        }

        return LiveStatus(false)
    }

    suspend fun resolve(rawUrl: String, sessionCookie: String? = null): ResolvedMedia {
        val url = normalize(rawUrl, sessionCookie)
        if (!isInstagramUrl(url)) throw ResolveException("Tautan bukan URL Instagram yang valid.")
        val session = parseSession(sessionCookie)
        val storyMatch = STORY_URL_REGEX.find(url)
        if (storyMatch != null) {
            return resolveStoryUrl(url, storyMatch.groupValues[1], storyMatch.groupValues[2], session)
        }

        val shortcode = shortcodeFrom(url)
            ?: throw ResolveException("Tempel tautan postingan, Reels, atau Story Instagram (/p/, /reel/, /stories/).")

        val mediaId = shortcodeToMediaId(shortcode)
        if (!mediaId.isNullOrBlank()) {
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                runCatching {
                    val body = KtorHttp.getText("$base/api/v1/media/$mediaId/info/", referer = url, headers = buildApiHeaders(session))
                    parseFeedItemsJson(body, expectedHandle = null).firstOrNull()?.let { ref ->
                        if (ref.mediaUrls.isNotEmpty()) {
                            return toResolvedMedia(
                                postId = ref.id.ifBlank { shortcode },
                                author = extractAuthorFromJson(body) ?: extractAuthorHandle(url) ?: "instagram",
                                caption = ref.caption,
                                mediaUrls = ref.mediaUrls,
                                isPhotoOnly = ref.isPhoto,
                                via = "ig-media-info",
                            )
                        }
                    }
                }
            }
        }

        // Jalur Embed SSR (contextJSON.gql_data.shortcode_media) — bekerja tanpa login untuk post, carousel, & Reels publik
        fetchPostEmbedMedia(shortcode)?.let { return it }

        runCatching {
            val cleanBase = url.substringBefore("?").trimEnd('/') + "/?__a=1&__d=dis"
            val body = KtorHttp.getText(cleanBase, referer = url, headers = buildApiHeaders(session))
            parseFeedItemsJson(body, expectedHandle = null).firstOrNull()?.let { ref ->
                if (ref.mediaUrls.isNotEmpty()) {
                    return toResolvedMedia(
                        postId = shortcode,
                        author = extractAuthorFromJson(body) ?: extractAuthorHandle(url) ?: "instagram",
                        caption = ref.caption,
                        mediaUrls = ref.mediaUrls,
                        isPhotoOnly = ref.isPhoto,
                        via = "ig-a1",
                    )
                }
            }
        }

        val embedUrls = listOf(
            "https://www.instagram.com/p/$shortcode/embed/captioned/",
            "https://www.instagram.com/p/$shortcode/",
        )
        for (targetUrl in embedUrls) {
            for (ua in listOf(KtorHttp.UA_WEB, CRAWLER_UA)) {
                runCatching {
                    val body = KtorHttp.getText(
                        targetUrl,
                        referer = "https://www.instagram.com/",
                        headers = buildMap {
                            put("User-Agent", ua)
                            put("Accept", "text/html,application/xhtml+xml")
                            if (session != null) put("Cookie", session.cookieHeader())
                        },
                    )
                    parsePostHtmlFallback(body, shortcode)?.let { return it }
                }
            }
        }

        val hint = if (session == null) {
            "Pastikan tautan valid. Untuk postingan akun privat atau Story, isi Instagram Session ID di Setelan -> Lanjutan."
        } else {
            "Gagal mengambil media Instagram (pastikan kamu sudah mengikuti akun privat ini atau perbarui Instagram Session ID di Setelan)."
        }
        throw ResolveException(hint, unavailable = true)
    }

    private suspend fun resolveStoryUrl(
        url: String,
        handleRaw: String,
        storyPk: String,
        session: InstagramSession?,
    ): ResolvedMedia {
        if (session == null) {
            throw ResolveException("Story Instagram memerlukan Instagram Session ID di Setelan -> Lanjutan.", unavailable = true)
        }
        val clean = normalizeHandle(handleRaw)
        if (storyPk.isNotBlank()) {
            runCatching {
                val body = KtorHttp.getText("https://i.instagram.com/api/v1/media/$storyPk/info/", referer = url, headers = buildApiHeaders(session))
                parseFeedItemsJson(body, expectedHandle = null).firstOrNull()?.let { ref ->
                    if (ref.mediaUrls.isNotEmpty()) {
                        return ResolvedMedia(
                            postId = storyPk,
                            author = clean.ifBlank { extractAuthorFromJson(body) ?: "instagram" },
                            caption = ref.caption.ifBlank { "Story @$clean" },
                            mediaUrls = ref.mediaUrls,
                            extension = if (ref.isPhoto) "jpg" else "mp4",
                            via = "story-ig-media",
                        )
                    }
                }
            }
        }
        val userId = resolveUserId(clean, session)
            ?: throw ResolveException("Akun Instagram @$clean tidak ditemukan untuk Story tersebut.", unavailable = true)

        val stories = runCatching {
            val body = KtorHttp.getText(
                "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$userId",
                referer = url,
                headers = buildApiHeaders(session),
            )
            parseStoryItemsJson(body, clean, userId)
        }.getOrDefault(emptyList())

        val picked = (
            if (storyPk.isNotBlank()) {
                stories.firstOrNull { it.id.contains(storyPk) } ?: stories.firstOrNull()
            } else {
                stories.firstOrNull()
            }
            ) ?: throw ResolveException("Story Instagram sudah kedaluwarsa atau tidak dapat diakses.", unavailable = true)

        return ResolvedMedia(
            postId = storyPk.ifBlank { picked.id },
            author = clean,
            caption = picked.caption.ifBlank { "Story @$clean" },
            mediaUrls = picked.mediaUrls,
            extension = if (picked.isPhoto) "jpg" else "mp4",
            via = "story-ig-reels",
        )
    }

    private fun toResolvedMedia(
        postId: String,
        author: String,
        caption: String,
        mediaUrls: List<String>,
        isPhotoOnly: Boolean,
        via: String,
    ): ResolvedMedia = ResolvedMedia(
        postId = postId,
        author = author,
        caption = caption,
        mediaUrls = mediaUrls,
        extension = if (isPhotoOnly) "jpg" else "mp4",
        via = via,
    )

    fun parseFeedItemsJson(body: String, expectedHandle: String?): List<PostRef> {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val arr = (root["items"] as? JsonArray)
            ?: ((root["graphql"] as? JsonObject)?.get("shortcode_media")?.let { JsonArray(listOf(it)) })
            ?: ((root["data"] as? JsonObject)?.get("xdt_api__v1__clips__user__connection_v2") as? JsonObject)?.get("edges") as? JsonArray
            ?: return emptyList()
        val out = mutableListOf<PostRef>()
        for (el in arr) {
            val rawObj = el as? JsonObject ?: continue
            val item = (rawObj["media"] as? JsonObject) ?: (rawObj["node"] as? JsonObject)?.let { n ->
                (n["media"] as? JsonObject) ?: n
            } ?: rawObj
            parseApiMediaItem(item, expectedHandle, isStory = false)?.let { out.add(it) }
        }
        return out
    }

    fun parseStoryItemsJson(body: String, expectedHandle: String, userId: String): List<PostRef> {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val reelsMap = root["reels"] as? JsonObject
        val reelObj = (reelsMap?.get(userId) as? JsonObject)
            ?: (root["reels_media"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: root
        val items = reelObj["items"] as? JsonArray ?: return emptyList()
        val out = mutableListOf<PostRef>()
        for (el in items) {
            val item = el as? JsonObject ?: continue
            parseApiMediaItem(item, expectedHandle, isStory = true)?.let { out.add(it) }
        }
        return out
    }

    private fun parseApiMediaItem(item: JsonObject, expectedHandle: String?, isStory: Boolean): PostRef? {
        val userObj = (item["user"] as? JsonObject) ?: (item["owner"] as? JsonObject)
        val itemHandle = userObj?.str("username").orEmpty()
        if (!expectedHandle.isNullOrBlank() && itemHandle.isNotBlank() && !itemHandle.equals(expectedHandle, ignoreCase = true)) {
            return null
        }

        val pk = item.str("pk").ifBlank { item.str("id").substringBefore("_") }
        val code = item.str("code").ifBlank { item.str("shortcode") }
        val takenSec = item.long("taken_at") ?: item.long("taken_at_timestamp") ?: 0L
        val createdAtMs = if (takenSec > 0L) takenSec * 1000L else 0L
        val caption = ((item["caption"] as? JsonObject)?.str("text") ?: "").trim()

        val urls = mutableListOf<String>()
        var hasVideo = false
        val carousel = item["carousel_media"] as? JsonArray
        if (carousel != null && carousel.isNotEmpty()) {
            for (c in carousel) {
                val slide = c as? JsonObject ?: continue
                val vid = pickBestVideoVersion(slide)
                if (!vid.isNullOrBlank()) {
                    urls.add(vid)
                    hasVideo = true
                } else {
                    pickBestImageVersion(slide)?.let { urls.add(it) }
                }
            }
        } else {
            val vid = pickBestVideoVersion(item) ?: item.str("video_url").takeIf { it.startsWith("http", true) }
            if (!vid.isNullOrBlank()) {
                urls.add(vid)
                hasVideo = true
            } else {
                val img = pickBestImageVersion(item) ?: item.str("display_url").takeIf { it.startsWith("http", true) }
                if (!img.isNullOrBlank()) urls.add(img)
            }
        }
        if (urls.isEmpty()) return null

        val keyId = if (isStory) "story_${pk.ifBlank { code }}" else code.ifBlank { pk }
        if (keyId.isBlank()) return null

        return PostRef(keyId, caption, createdAtMs, isStory, !hasVideo, urls.distinct())
    }

    private fun parseGraphTimelineEdges(edgeObj: JsonObject?, expectedHandle: String): List<PostRef> {
        val edges = edgeObj?.get("edges") as? JsonArray ?: return emptyList()
        val out = mutableListOf<PostRef>()
        for (el in edges) {
            val node = (el as? JsonObject)?.get("node") as? JsonObject ?: continue
            parseGraphMediaNode(node, expectedHandle)?.ref?.let { out.add(it) }
        }
        return out
    }

    fun parsePostEmbedHtml(html: String, shortcode: String): ResolvedMedia? {
        for (root in extractEmbedContextObjects(html)) {
            val sm = ((root["gql_data"] as? JsonObject)?.get("shortcode_media") as? JsonObject)
                ?: (((root["context"] as? JsonObject)?.get("graphql_media") as? JsonArray)?.firstOrNull() as? JsonObject)?.let {
                    (it["shortcode_media"] as? JsonObject) ?: it
                }
                ?: continue
            val parsed = parseGraphMediaNode(sm, expectedHandle = null) ?: continue
            if (!parsed.needsVideoResolve && parsed.ref.mediaUrls.isNotEmpty()) {
                return toResolvedMedia(
                    postId = parsed.ref.id.ifBlank { shortcode },
                    author = parsed.author ?: "instagram",
                    caption = parsed.ref.caption,
                    mediaUrls = parsed.ref.mediaUrls,
                    isPhotoOnly = parsed.ref.isPhoto,
                    via = "ig-embed-ctx",
                )
            }
        }
        return parsePostHtmlFallback(html, shortcode)
    }

    private fun parseGraphMediaNode(node: JsonObject, expectedHandle: String?): ParsedGraphNode? {
        val ownerObj = (node["owner"] as? JsonObject) ?: (node["user"] as? JsonObject)
        val ownerHandle = ownerObj?.str("username").orEmpty()
        if (!expectedHandle.isNullOrBlank() && ownerHandle.isNotBlank() && !ownerHandle.equals(expectedHandle, ignoreCase = true)) {
            return null
        }
        val code = node.str("shortcode").ifBlank { node.str("code") }
        val id = code.ifBlank { node.str("id").ifBlank { node.str("pk") } }
        if (id.isBlank()) return null

        val takenSec = node.long("taken_at_timestamp") ?: node.long("taken_at") ?: 0L
        val createdAtMs = if (takenSec > 0L) takenSec * 1000L else 0L
        val captionEdges = (node["edge_media_to_caption"] as? JsonObject)?.get("edges") as? JsonArray
        val caption = ((captionEdges?.firstOrNull() as? JsonObject)?.get("node") as? JsonObject)?.str("text")
            ?: (node["caption"] as? JsonObject)?.str("text")
            ?: ""

        val urls = mutableListOf<String>()
        var hasVideo = node.bool("is_video") == true
        var needsVideoResolve = false

        val sidecar = (node["edge_sidecar_to_children"] as? JsonObject)?.get("edges") as? JsonArray
        if (sidecar != null && sidecar.isNotEmpty()) {
            for (childEl in sidecar) {
                val cNode = (childEl as? JsonObject)?.get("node") as? JsonObject ?: continue
                val childIsVideo = cNode.bool("is_video") == true
                val vUrl = normalizeMediaUrl(cNode.str("video_url"))
                if (!vUrl.isNullOrBlank()) {
                    urls.add(vUrl)
                    hasVideo = true
                } else if (childIsVideo) {
                    hasVideo = true
                    needsVideoResolve = true
                } else {
                    pickGraphImageUrl(cNode)?.let { urls.add(it) }
                }
            }
        } else {
            val vUrl = normalizeMediaUrl(node.str("video_url"))
            if (!vUrl.isNullOrBlank()) {
                urls.add(vUrl)
                hasVideo = true
            } else if (hasVideo) {
                needsVideoResolve = true
                pickGraphImageUrl(node)?.let { urls.add(it) }
            } else {
                pickGraphImageUrl(node)?.let { urls.add(it) }
            }
        }

        if (urls.isEmpty() && !needsVideoResolve) return null
        val ref = PostRef(id, caption.trim(), createdAtMs, isStory = false, isPhoto = !hasVideo, mediaUrls = urls.distinct())
        return ParsedGraphNode(ref, ownerHandle.takeIf { it.isNotBlank() }, needsVideoResolve)
    }

    private fun pickGraphImageUrl(node: JsonObject): String? {
        normalizeMediaUrl(node.str("display_url"))?.let { return it }
        val res = node["display_resources"] as? JsonArray ?: return null
        return res.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val u = normalizeMediaUrl(obj.str("src")) ?: return@mapNotNull null
            val w = obj.long("config_width") ?: 0L
            u to w
        }.maxByOrNull { it.second }?.first
    }

    private fun normalizeMediaUrl(raw: String): String? =
        XmlParser.decodeXmlEntities(raw.replace("\\u0026", "&").replace("\\/", "/")).trim()
            .takeIf { it.startsWith("http", ignoreCase = true) }

    private fun extractEmbedContextObjects(html: String): List<JsonObject> {
        if (html.isBlank()) return emptyList()
        val out = mutableListOf<JsonObject>()
        val keyRegex = Regex(""""contextJSON"\s*:\s*""")
        for (m in keyRegex.findAll(html)) {
            var idx = m.range.last + 1
            while (idx < html.length && html[idx].isWhitespace()) idx++
            if (idx >= html.length || html[idx] != '"') continue
            var end = idx + 1
            var escaped = false
            while (end < html.length) {
                val c = html[end]
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') break
                end++
            }
            if (end >= html.length || html[end] != '"') continue
            val quotedLiteral = html.substring(idx, end + 1)
            val innerJson = runCatching { (json.parseToJsonElement(quotedLiteral) as? JsonPrimitive)?.contentOrNull }.getOrNull()
                ?: continue
            val obj = runCatching { json.parseToJsonElement(innerJson) as? JsonObject }.getOrNull() ?: continue
            out.add(obj)
        }
        return out
    }

    fun parsePostHtmlFallback(html: String, shortcode: String): ResolvedMedia? {
        if (html.isBlank()) return null
        val urls = mutableListOf<String>()
        var hasVideo = false
        val unescapedHtml = html.replace("\\u0026", "&").replace("\\/", "/")

        for (m in Regex(""""video_url"\s*:\s*"(https?://[^"]+)"""").findAll(unescapedHtml)) {
            val v = XmlParser.decodeXmlEntities(m.groupValues[1])
            if (v.startsWith("http", true) && !urls.contains(v)) {
                urls.add(v)
                hasVideo = true
            }
        }
        if (urls.isEmpty()) {
            TextCodec.extractMetaContent(html, "og:video")?.takeIf { it.startsWith("http", true) }?.let {
                urls.add(it)
                hasVideo = true
            }
        }
        if (urls.isEmpty()) {
            for (m in Regex(""""display_url"\s*:\s*"(https?://[^"]+)"""").findAll(unescapedHtml)) {
                val img = XmlParser.decodeXmlEntities(m.groupValues[1])
                if (img.startsWith("http", true) && !urls.contains(img)) urls.add(img)
            }
        }
        if (urls.isEmpty()) {
            Regex("""<img[^>]+class="[^"]*EmbeddedMediaImage[^"]*"[^>]+src="(https?://[^"]+)"""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { urls.add(XmlParser.decodeXmlEntities(it)) }
        }
        if (urls.isEmpty()) {
            TextCodec.extractMetaContent(html, "og:image")?.takeIf { it.startsWith("http", true) }?.let { urls.add(it) }
        }
        if (urls.isEmpty()) return null

        val author = Regex(""""username"\s*:\s*"([A-Za-z0-9_.]+)"""").find(unescapedHtml)?.groupValues?.getOrNull(1) ?: "instagram"
        val caption = TextCodec.extractMetaContent(html, "og:description").orEmpty().trim()
        return ResolvedMedia(shortcode, author, caption, urls.distinct(), extension = if (hasVideo) "mp4" else "jpg", via = "ig-html-fallback")
    }

    fun parseLiveFromReelsMedia(body: String, expectedHandle: String, userId: String): LiveStatus? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val broadcasts = root["broadcasts"] as? JsonArray
        if (broadcasts != null) {
            for (el in broadcasts) {
                val bObj = el as? JsonObject ?: continue
                val owner = (bObj["broadcast_owner"] as? JsonObject) ?: (bObj["owner"] as? JsonObject)
                val ownerId = owner?.str("pk").orEmpty().ifBlank { owner?.str("id").orEmpty() }
                val ownerName = owner?.str("username").orEmpty()
                if (ownerName.isBlank() && ownerId.isNotBlank() && userId.isNotBlank() && ownerId != userId) continue
                parseBroadcastObject(bObj, expectedHandle)?.let { if (it.live) return it }
            }
        }
        val reelsObj = root["reels"] as? JsonObject
        val userReel = reelsObj?.get(userId) as? JsonObject
        val b = userReel?.get("broadcast") as? JsonObject
        return parseBroadcastObject(b, expectedHandle)
    }

    fun parseBroadcastObject(broadcast: JsonObject?, expectedHandle: String): LiveStatus? {
        if (broadcast == null) return null
        val owner = (broadcast["broadcast_owner"] as? JsonObject) ?: (broadcast["owner"] as? JsonObject)
        val ownerName = owner?.str("username").orEmpty()
        if (ownerName.isNotBlank() && !ownerName.equals(expectedHandle, ignoreCase = true)) return null

        val rawStreamUrl = broadcast.str("dash_abr_playback_url")
            .ifBlank { broadcast.str("dash_playback_url") }
            .ifBlank { broadcast.str("hls_playback_url") }
            .ifBlank { broadcast.str("cobroadcast_playback_url") }
            .replace("\\u0026", "&")
            .replace("\\/", "/")
        val streamUrl = XmlParser.decodeXmlEntities(rawStreamUrl).takeIf { it.startsWith("http", ignoreCase = true) }

        val statusRaw = broadcast.str("broadcast_status").lowercase()
        val isStopped = statusRaw in setOf("stopped", "interrupted", "hard_stop", "post_live")
        val isActive = when {
            statusRaw.isNotBlank() -> !isStopped && statusRaw in setOf("active", "live", "live_paused", "1", "2")
            else -> broadcast.long("id")?.let { it > 0L } == true && streamUrl != null
        }
        if (!isActive || streamUrl == null) return LiveStatus(false)

        val title = broadcast.str("broadcast_message").ifBlank { broadcast.str("title") }.takeIf { it.isNotBlank() }
        val viewers = broadcast.long("viewer_count")
        val avatar = normalizeMediaUrl(owner?.str("profile_pic_url").orEmpty())

        return LiveStatus(true, streamUrl, title, viewers, avatar)
    }

    internal fun parseLiveFromHtmlFallback(html: String, expectedHandle: String): LiveStatus? {
        if (html.isBlank()) return null
        val unescaped = html.replace("\\u0026", "&").replace("\\/", "/")
        val mpdUrl = listOf("dash_abr_playback_url", "dash_playback_url", "hls_playback_url")
            .firstNotNullOfOrNull { key ->
                Regex(""""$key"\s*:\s*"(https?://[^"]+)"""").find(unescaped)?.groupValues?.getOrNull(1)
            }
            ?.let { normalizeMediaUrl(it) }
            ?: return null
        val statusRaw = Regex(""""broadcast_status"\s*:\s*"([^"]+)"""").find(unescaped)?.groupValues?.getOrNull(1)?.lowercase()
        if (statusRaw in setOf("stopped", "interrupted", "hard_stop", "post_live")) return null
        val title = Regex(""""broadcast_message"\s*:\s*"([^"]+)"""").find(unescaped)?.groupValues?.getOrNull(1)
        return LiveStatus(true, mpdUrl, title?.takeIf { it.isNotBlank() }, null, null)
    }

    /** Parser manifest MPEG-DASH (.mpd) murni Kotlin menjadi rencana unduhan segmen video & audio fMP4. */
    fun parseDashManifest(
        xmlText: String,
        manifestUrl: String,
        quality: String = "ASLI",
    ): DashManifestPlan {
        val mpdEl = XmlParser.parse(xmlText)
            ?: throw IllegalArgumentException("Manifest MPEG-DASH tidak valid")
        val isDynamic = mpdEl.attr("type").equals("dynamic", ignoreCase = true)
        val mpdBaseUrl = mpdEl.directChildText("BaseURL")?.let { TextCodec.resolveUri(manifestUrl, it) } ?: manifestUrl

        val period = mpdEl.firstDirectChild("Period") ?: return DashManifestPlan(isDynamic, null, null)
        val periodBaseUrl = period.directChildText("BaseURL")?.let { TextCodec.resolveUri(mpdBaseUrl, it) } ?: mpdBaseUrl

        val videoCandidates = mutableListOf<DashRepCandidate>()
        val audioCandidates = mutableListOf<DashRepCandidate>()

        for (adapt in period.directChildren("AdaptationSet")) {
            val adaptMime = adapt.attr("mimeType").lowercase()
            val adaptType = adapt.attr("contentType").lowercase()
            val adaptBaseUrl = adapt.directChildText("BaseURL")?.let { TextCodec.resolveUri(periodBaseUrl, it) } ?: periodBaseUrl
            val adaptTemplate = adapt.firstDirectChild("SegmentTemplate")

            for (rep in adapt.directChildren("Representation")) {
                val repId = rep.attr("id")
                val bandwidth = rep.attr("bandwidth").toLongOrNull() ?: 0L
                val width = rep.attr("width").toIntOrNull() ?: 0
                val height = rep.attr("height").toIntOrNull() ?: 0
                val codecs = rep.attr("codecs").ifBlank { adapt.attr("codecs") }.lowercase()
                val mime = rep.attr("mimeType").lowercase().ifBlank { adaptMime }
                val repBaseUrl = rep.directChildText("BaseURL")?.let { TextCodec.resolveUri(adaptBaseUrl, it) } ?: adaptBaseUrl
                val repTemplate = rep.firstDirectChild("SegmentTemplate") ?: adaptTemplate
                val repSegList = rep.firstDirectChild("SegmentList") ?: adapt.firstDirectChild("SegmentList")

                val isVideo = mime.startsWith("video/") || adaptType == "video" || codecs.startsWith("avc") || codecs.startsWith("hvc") || height > 0
                val isAudio = !isVideo && (mime.startsWith("audio/") || adaptType == "audio" || codecs.startsWith("mp4a"))

                val trackSegs: DashTrackSegments = (
                    if (repTemplate != null) {
                        buildSegmentsFromTemplate(repTemplate, repId, repBaseUrl)
                    } else if (repSegList != null) {
                        buildSegmentsFromList(repSegList, repBaseUrl)
                    } else if (repBaseUrl != manifestUrl && !repBaseUrl.endsWith(".mpd", ignoreCase = true)) {
                        DashTrackSegments(null, listOf(DashSegmentRef(repBaseUrl.substringBefore('?'), repBaseUrl)))
                    } else null
                    ) ?: continue

                val shortSide = if (height > 0 && width > 0) minOf(height, width) else maxOf(height, width)
                val cand = DashRepCandidate(bandwidth, shortSide, codecs.startsWith("avc"), trackSegs)
                when {
                    isVideo -> videoCandidates.add(cand)
                    isAudio -> audioCandidates.add(cand)
                }
            }
        }

        val chosenVideo = pickBestVideoRepresentation(videoCandidates, quality)
        val chosenAudio = audioCandidates.maxByOrNull { it.bandwidth }?.track
        return DashManifestPlan(isDynamic = isDynamic, video = chosenVideo, audio = chosenAudio)
    }

    private data class DashRepCandidate(
        val bandwidth: Long,
        val height: Int,
        val isAvc: Boolean,
        val track: DashTrackSegments,
    )

    private fun pickBestVideoRepresentation(candidates: List<DashRepCandidate>, quality: String): DashTrackSegments? {
        if (candidates.isEmpty()) return null
        val cap = when (quality.uppercase()) {
            "1080" -> 1080
            "720" -> 720
            "480" -> 480
            else -> Int.MAX_VALUE
        }
        val pool = candidates.filter { it.height <= 0 || it.height <= cap }.ifEmpty { candidates }
        val avcPool = pool.filter { it.isAvc }.ifEmpty { pool }
        return avcPool.maxWithOrNull(compareBy<DashRepCandidate> { it.height }.thenBy { it.bandwidth })?.track
    }

    private fun buildSegmentsFromTemplate(
        templateEl: id.rakeepsake.shared.util.XmlNode,
        repId: String,
        baseUrl: String,
    ): DashTrackSegments {
        val initRaw = templateEl.attr("initialization")
        val mediaRaw = templateEl.attr("media")
        val startNumber = templateEl.attr("startNumber").toLongOrNull() ?: 1L
        val initUrl = if (initRaw.isNotBlank()) {
            TextCodec.resolveUri(baseUrl, substituteTemplateVars(initRaw, repId, 0L, startNumber))
        } else null

        if (mediaRaw.isBlank()) return DashTrackSegments(initUrl, emptyList())

        val timeline = templateEl.firstDirectChild("SegmentTimeline")
        val segs = mutableListOf<DashSegmentRef>()
        if (timeline != null) {
            var currentTime = 0L
            var currentNum = startNumber
            for (sEl in timeline.directChildren("S")) {
                val tAttr = sEl.attr("t").toLongOrNull()
                if (tAttr != null) currentTime = tAttr
                val d = sEl.attr("d").toLongOrNull() ?: 0L
                val repeat = sEl.attr("r").toIntOrNull() ?: 0
                val count = if (repeat >= 0) repeat + 1 else 1
                for (i in 0 until count) {
                    val segRel = substituteTemplateVars(mediaRaw, repId, currentTime, currentNum)
                    val fullUrl = TextCodec.resolveUri(baseUrl, segRel)
                    segs.add(DashSegmentRef(fullUrl.substringBefore('?'), fullUrl))
                    currentTime += d
                    currentNum++
                }
            }
        } else {
            val segRel = substituteTemplateVars(mediaRaw, repId, 0L, startNumber)
            val fullUrl = TextCodec.resolveUri(baseUrl, segRel)
            segs.add(DashSegmentRef(fullUrl.substringBefore('?'), fullUrl))
        }
        return DashTrackSegments(initUrl, segs)
    }

    private fun buildSegmentsFromList(
        listEl: id.rakeepsake.shared.util.XmlNode,
        baseUrl: String,
    ): DashTrackSegments? {
        val initUrl = listEl.firstDirectChild("Initialization")?.attr("sourceURL")
            ?.takeIf { it.isNotBlank() }
            ?.let { TextCodec.resolveUri(baseUrl, it) }
        val segs = listEl.directChildren("SegmentURL").mapNotNull { el ->
            val mediaRel = el.attr("media").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val fullUrl = TextCodec.resolveUri(baseUrl, mediaRel)
            DashSegmentRef(fullUrl.substringBefore('?'), fullUrl)
        }
        return if (segs.isEmpty() && initUrl == null) null else DashTrackSegments(initUrl, segs)
    }

    private fun substituteTemplateVars(raw: String, repId: String, time: Long, number: Long): String {
        var out = raw
            .replace("\$RepresentationID\$", repId)
            .replace("\$Time\$", time.toString())
            .replace("\$Number\$", number.toString())
        out = Regex("\\\$Number%0(\\d+)d\\\$").replace(out) { m ->
            val width = m.groupValues[1].toIntOrNull() ?: 1
            number.toString().padStart(width, '0')
        }
        return out
    }

    private fun pickBestVideoVersion(obj: JsonObject): String? {
        val arr = obj["video_versions"] as? JsonArray ?: return null
        return arr.mapNotNull { el ->
            val v = el as? JsonObject ?: return@mapNotNull null
            val u = v.str("url").takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
            val w = v.long("width") ?: 0L
            val h = v.long("height") ?: 0L
            val type = v.long("type") ?: 0L
            Triple(u, w * h, type)
        }.maxWithOrNull(compareBy<Triple<String, Long, Long>> { it.second }.thenBy { it.third })?.first
    }

    private fun pickBestImageVersion(obj: JsonObject): String? {
        val candidates = (obj["image_versions2"] as? JsonObject)?.get("candidates") as? JsonArray ?: return null
        return candidates.mapNotNull { el ->
            val img = el as? JsonObject ?: return@mapNotNull null
            val u = img.str("url").takeIf { it.startsWith("http", true) } ?: return@mapNotNull null
            val w = img.long("width") ?: 0L
            val h = img.long("height") ?: 0L
            u to (w * h)
        }.maxByOrNull { it.second }?.first
    }

    private fun extractAuthorFromJson(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val first = (root["items"] as? JsonArray)?.firstOrNull() as? JsonObject
        return (first?.get("user") as? JsonObject)?.str("username")?.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
