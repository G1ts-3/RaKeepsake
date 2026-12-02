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
import kotlinx.serialization.json.JsonElement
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

/** Hasil verifikasi status sesi Instagram (`sessionid`) terhadap API instagram.com. */
data class InstagramSessionStatus(
    val valid: Boolean,
    val username: String? = null,
    val expired: Boolean = false,
    val challengeRequired: Boolean = false,
    val message: String = "",
)

object SharedInstagramAccount {
    suspend fun check(handle: String, sessionCookie: String? = null): AccountCheck {
        val clean = SharedInstagramResolver.normalizeHandle(handle)
        if (clean.isBlank()) throw PlatformException("Username Instagram tidak boleh kosong.")

        val session = SharedInstagramResolver.parseSession(sessionCookie)
        val activeSession = if (session != null && !SharedInstagramResolver.isSessionMarkedExpired(sessionCookie)) {
            SharedInstagramResolver.hydrateSession(session)
        } else null
        var loginRequiredSeen = false
        var notFoundSeen = false

        if (activeSession != null) {
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                val res = SharedInstagramResolver.fetchWebProfileInfo(clean, base, activeSession)
                when {
                    res.check != null -> return res.check
                    res.notFound -> notFoundSeen = true
                    res.loginRequired -> loginRequiredSeen = true
                }
            }
            SharedInstagramResolver.fetchProfileViaGraphQl(clean, activeSession)?.check?.let { return it }
        }

        SharedInstagramResolver.fetchEmbedProfile(clean)?.check?.let { return it }

        if (activeSession == null) {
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
        if (loginRequiredSeen || SharedInstagramResolver.isSessionMarkedExpired(sessionCookie)) {
            throw PlatformException("Session ID Instagram diperlukan atau kedaluwarsa untuk memeriksa @$clean. Perbarui di Setelan.")
        }
        throw PlatformException("Akun Instagram @$clean tidak ditemukan atau dibatasi Instagram.")
    }
}

/** Resolver postingan, carousel, Reels, Story, serta status & manifest MPEG-DASH Live Instagram murni Kotlin. */
object SharedInstagramResolver {
    /** Logger diagnostik opsional (tanpa membocorkan cookie/secret). */
    var diagLogger: ((String) -> Unit)? = null

    private fun diag(msg: String) {
        runCatching { diagLogger?.invoke(msg) }
    }

    private fun sanitizeLoc(url: String): String =
        url.substringBefore('?').take(120)

    private fun jsonErrorHint(body: String): String {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return "nonJson len=${body.length}"
        val status = root.str("status")
        val msg = root.str("message")
        val reqLogin = root.bool("require_login")
        return "status=$status msg=${msg.take(60)} reqLogin=$reqLogin len=${body.length}"
    }

    private fun describeSession(rawCookie: String?, parsed: InstagramSession?): String {
        val raw = rawCookie?.trim().orEmpty()
        if (raw.isBlank()) return "sess=empty"
        return "sess=${parsed != null} rawLen=${raw.length} sidLen=${parsed?.sessionId?.length ?: 0} " +
            "hasCsrf=${parsed?.csrfToken?.isNotBlank() == true} dsId=${parsed?.dsUserId?.isNotBlank() == true}"
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    const val IG_WEB_APP_ID = "936619743392459"
    private const val CRAWLER_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
    private const val IG_APP_UA =
        "Instagram 275.0.0.27.98 Android (33/13; 420dpi; 1080x2400; Xiaomi/Redmi; M2010J19SG; lime; qcom; in_ID; 458229237)"
    private const val SHORTCODE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    // Doc ID Relay GraphQL Instagram Web terkini (dievaluasi fallback saat endpoint REST v1 mengembalikan 404).
    private const val DOC_PROFILE_CONTENT = "29609640381972919"
    private const val DOC_PROFILE_POSTS = "29291868417141794"
    private const val DOC_CLIPS_PAGINATION = "28319524737722713"
    private const val DOC_STORIES_GALLERY = "30276333305287704"
    private const val DOC_POST_ROOT = "40999294096328372"

    private const val ANON_COOKIE_TTL_MS = 30 * 60_000L
    private const val REELS_TRAY_TTL_MS = 20_000L
    private const val EXPIRED_RECHECK_MS = 10 * 60_000L

    private data class AnonBootstrap(
        val csrfToken: String,
        val mid: String,
        val igDid: String,
        val lsd: String,
        val fetchedAt: Long,
    )

    private data class ExpiredSessionEntry(
        val markedAt: Long,
        val challengeRequired: Boolean,
        val reason: String,
    )

    private data class TrayCacheEntry(
        val sessionId: String,
        val body: String,
        val fetchedAt: Long,
    )

    private enum class AuthRejectKind { NONE, EXPIRED, CHALLENGE }

    private val cacheMutex = Mutex()
    private val userIdCache = mutableMapOf<String, String>()
    private val expiredSessions = mutableMapOf<String, ExpiredSessionEntry>()
    private var anonBootstrap: AnonBootstrap? = null
    private var trayCache: TrayCacheEntry? = null

    suspend fun clearExpiredSessionCache(sessionCookie: String? = null) {
        val parsed = parseSession(sessionCookie)
        cacheMutex.withLock {
            if (parsed == null) {
                expiredSessions.clear()
                trayCache = null
            } else {
                expiredSessions.remove(parsed.sessionId)
                if (trayCache?.sessionId == parsed.sessionId) trayCache = null
            }
        }
    }

    suspend fun isSessionMarkedExpired(sessionCookie: String?): Boolean {
        val parsed = parseSession(sessionCookie) ?: return false
        return cacheMutex.withLock {
            val entry = expiredSessions[parsed.sessionId] ?: return@withLock false
            if (TimeUtil.currentTimeMillis() - entry.markedAt > EXPIRED_RECHECK_MS) {
                expiredSessions.remove(parsed.sessionId)
                false
            } else {
                true
            }
        }
    }

    suspend fun lastSessionAuthWarning(sessionCookie: String?): String? {
        val parsed = parseSession(sessionCookie) ?: return null
        return cacheMutex.withLock {
            val entry = expiredSessions[parsed.sessionId] ?: return@withLock null
            if (TimeUtil.currentTimeMillis() - entry.markedAt > EXPIRED_RECHECK_MS) null else entry.reason
        }
    }

    private suspend fun markSessionAuthRejected(session: InstagramSession, kind: AuthRejectKind) {
        if (kind == AuthRejectKind.NONE) return
        val reason = if (kind == AuthRejectKind.CHALLENGE) {
            "Instagram meminta verifikasi keamanan (challenge) untuk akun ini. Selesaikan di instagram.com lalu login ulang."
        } else {
            "Session ID Instagram sudah kedaluwarsa atau logout. Login ulang atau perbarui Session ID di Setelan -> Lanjutan."
        }
        cacheMutex.withLock {
            expiredSessions[session.sessionId] = ExpiredSessionEntry(
                markedAt = TimeUtil.currentTimeMillis(),
                challengeRequired = kind == AuthRejectKind.CHALLENGE,
                reason = reason,
            )
            if (trayCache?.sessionId == session.sessionId) trayCache = null
        }
    }

    private fun detectAuthRejection(raw: HttpRawResponse): AuthRejectKind {
        val loc = raw.location.lowercase()
        val hasDeletedCookie = raw.setCookies.any { sc ->
            val head = sc.substringBefore(';').trim().lowercase()
            head == "sessionid=\"\"" || head == "sessionid=deleted" || head == "sessionid="
        }
        if (loc.contains("/challenge") || raw.body.contains("challenge_required", true) || raw.body.contains("checkpoint_required", true)) {
            return AuthRejectKind.CHALLENGE
        }
        if (hasDeletedCookie || loc.contains("/accounts/login") || loc == "https://www.instagram.com/" || loc == "https://www.instagram.com") {
            return AuthRejectKind.EXPIRED
        }
        if (raw.statusCode == 401 && (raw.body.contains("login_required", true) || raw.body.contains("\"require_login\":true", true))) {
            return AuthRejectKind.EXPIRED
        }
        if (raw.body.contains("\"login_required\"", true) && raw.statusCode == 403 && !raw.finalUrl.contains("i.instagram.com/api/v1/feed/user/", true)) {
            return AuthRejectKind.EXPIRED
        }
        return AuthRejectKind.NONE
    }

    private suspend fun ensureAnonBootstrap(): AnonBootstrap? {
        val cached = cacheMutex.withLock {
            anonBootstrap?.takeIf { TimeUtil.currentTimeMillis() - it.fetchedAt < ANON_COOKIE_TTL_MS }
        }
        if (cached != null) return cached
        return runCatchingNonCancel {
            val home = KtorHttp.getRaw(
                "https://www.instagram.com/",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_WEB,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8",
                ),
                followRedirects = false,
            )
            val pairs = LinkedHashMap<String, String>()
            for (sc in home.setCookies) {
                val kv = sc.substringBefore(';').trim()
                val eq = kv.indexOf('=')
                if (eq > 0) pairs[kv.substring(0, eq).trim()] = kv.substring(eq + 1).trim().trim('"')
            }
            val lsd = Regex(""""LSD"\s*,\s*\[\s*\]\s*,\s*\{"token"\s*:\s*"([^"]+)"""").find(home.body)?.groupValues?.getOrNull(1).orEmpty()
            val boot = AnonBootstrap(
                csrfToken = pairs["csrftoken"].orEmpty(),
                mid = pairs["mid"].orEmpty(),
                igDid = pairs["ig_did"].orEmpty(),
                lsd = lsd,
                fetchedAt = TimeUtil.currentTimeMillis(),
            )
            if (boot.csrfToken.isNotBlank() || boot.mid.isNotBlank()) {
                cacheMutex.withLock { anonBootstrap = boot }
            }
            boot
        }.getOrNull()
    }

    internal suspend fun hydrateSession(session: InstagramSession): InstagramSession {
        if (session.csrfToken.isNotBlank() && session.extraCookie.contains("mid=", true)) return session
        val boot = ensureAnonBootstrap() ?: return session
        val extra = KtorHttp.mergeCookies(
            session.extraCookie,
            boot.mid.takeIf { it.isNotBlank() }?.let { "mid=$it" },
            boot.igDid.takeIf { it.isNotBlank() }?.let { "ig_did=$it" },
        )
        return session.copy(
            csrfToken = session.csrfToken.ifBlank { boot.csrfToken },
            extraCookie = extra,
        )
    }

    /** Verifikasi langsung apakah Session ID Instagram masih aktif diterima instagram.com. */
    suspend fun verifySession(sessionCookie: String?): InstagramSessionStatus {
        val parsed = parseSession(sessionCookie)
            ?: return InstagramSessionStatus(false, message = "Session ID Instagram belum diisi atau formatnya tidak dikenali.")
        clearExpiredSessionCache(sessionCookie)
        val hydrated = hydrateSession(parsed)
        val editCheck = runCatchingNonCancel {
            KtorHttp.getRaw(
                "https://www.instagram.com/api/v1/accounts/current_user/?edit=true",
                referer = "https://www.instagram.com/accounts/edit/",
                headers = buildApiHeaders(hydrated),
                followRedirects = false,
            )
        }.getOrNull()
        if (editCheck != null) {
            val rej = detectAuthRejection(editCheck)
            if (rej != AuthRejectKind.NONE) {
                markSessionAuthRejected(parsed, rej)
                val msg = if (rej == AuthRejectKind.CHALLENGE) {
                    "Instagram meminta verifikasi keamanan (challenge). Masuk lewat browser lalu login ulang."
                } else {
                    "Session ID kedaluwarsa atau sudah logout dari Instagram. Silakan Login Instagram lagi."
                }
                return InstagramSessionStatus(false, expired = rej == AuthRejectKind.EXPIRED, challengeRequired = rej == AuthRejectKind.CHALLENGE, message = msg)
            }
            if (editCheck.isSuccessful) {
                val root = runCatching { json.parseToJsonElement(editCheck.body) as? JsonObject }.getOrNull()
                val userObj = root?.get("user") as? JsonObject
                val uname = userObj?.str("username")?.takeIf { it.isNotBlank() }
                if (uname != null || root?.str("status") == "ok") {
                    return InstagramSessionStatus(
                        valid = true,
                        username = uname,
                        message = if (uname != null) "Session Instagram aktif (@$uname)." else "Session Instagram aktif.",
                    )
                }
            }
        }

        val trayRaw = runCatchingNonCancel {
            KtorHttp.getRaw(
                "https://www.instagram.com/api/v1/feed/reels_tray/",
                referer = "https://www.instagram.com/",
                headers = buildApiHeaders(hydrated),
                followRedirects = false,
            )
        }.getOrNull()
        if (trayRaw != null) {
            val rej = detectAuthRejection(trayRaw)
            if (rej != AuthRejectKind.NONE) {
                markSessionAuthRejected(parsed, rej)
                return InstagramSessionStatus(
                    valid = false,
                    expired = rej == AuthRejectKind.EXPIRED,
                    challengeRequired = rej == AuthRejectKind.CHALLENGE,
                    message = "Session ID Instagram ditolak / sudah kedaluwarsa. Silakan Login Instagram lagi.",
                )
            }
            if (trayRaw.isSuccessful && trayRaw.body.contains("\"tray\"")) {
                cacheMutex.withLock {
                    trayCache = TrayCacheEntry(parsed.sessionId, trayRaw.body, TimeUtil.currentTimeMillis())
                }
                return InstagramSessionStatus(true, message = "Session Instagram aktif dan terverifikasi.")
            }
        }
        return InstagramSessionStatus(false, message = "Gagal memverifikasi Session Instagram ke server. Coba lagi nanti.")
    }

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
        if (match != null) return match.value.trimEnd('.', ',', ')', ']')
        val noSchemeMatch = Regex("""(?:www\.|m\.)?(?:instagram\.com|instagr\.am)/[^\s"'<>]+""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (noSchemeMatch != null) return "https://" + noSchemeMatch.value.trimEnd('.', ',', ')', ']')
        return trimmed.trimEnd('.', ',', ')', ']')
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
        // Jangan kirim cookie kedaluwarsa atau header XHR ke URL share/shortlink agar tidak dialihkan ke login.
        return resolveRedirectUrlClean(url) ?: url
    }

    private suspend fun resolveRedirectUrlClean(startUrl: String): String? {
        var currentUrl = startUrl
        for (hop in 0 until 6) {
            val res = runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    currentUrl,
                    referer = "https://www.instagram.com/",
                    headers = mapOf(
                        "User-Agent" to KtorHttp.UA_MOBILE,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                        "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8",
                    ),
                    followRedirects = false,
                )
                raw
            }.getOrNull() ?: break
            val loc = res.location.trim()
            if (res.statusCode in setOf(301, 302, 303, 307, 308) && loc.isNotBlank()) {
                val nextUrl = TextCodec.resolveUri(currentUrl, loc)
                if (nextUrl.contains("/accounts/login", ignoreCase = true)) break
                currentUrl = nextUrl
                if (shortcodeFrom(currentUrl) != null || STORY_URL_REGEX.containsMatchIn(currentUrl)) {
                    return currentUrl.substringBefore("?igsh=").substringBefore("&igsh=")
                }
                continue
            }
            if (res.isSuccessful && res.body.isNotBlank()) {
                val canonical = Regex("""<link[^>]+rel="canonical"[^>]+href="([^"]+)"""", RegexOption.IGNORE_CASE)
                    .find(res.body)?.groupValues?.getOrNull(1)
                    ?: TextCodec.extractMetaContent(res.body, "og:url")
                if (!canonical.isNullOrBlank() && (shortcodeFrom(canonical) != null || STORY_URL_REGEX.containsMatchIn(canonical))) {
                    return canonical.substringBefore("?igsh=").substringBefore("&igsh=")
                }
            }
            break
        }
        return currentUrl.takeIf { isInstagramUrl(it) }?.substringBefore("?igsh=")?.substringBefore("&igsh=")
    }

    fun parseSession(rawCookie: String?): InstagramSession? {
        var raw = rawCookie?.trim().orEmpty()
        if (raw.isBlank()) return null
        if (raw.startsWith("cookie:", ignoreCase = true)) {
            raw = raw.substringAfter(':').trim()
        }
        if ((raw.startsWith("\"") && raw.endsWith("\"")) || (raw.startsWith("'") && raw.endsWith("'"))) {
            raw = raw.substring(1, raw.length - 1).trim()
        }
        val pairs: Map<String, String> = if (raw.contains("=") || raw.contains(";")) {
            KtorHttp.parseCookiePairs(raw).entries.associate { (k, v) ->
                k.lowercase() to v.trim().trim('"', '\'')
            }
        } else if (raw.contains('\t')) {
            val cols = raw.split('\t').map { it.trim().trim('"', '\'') }.filter { it.isNotBlank() }
            if (cols.size >= 2 && cols[0].equals("sessionid", ignoreCase = true)) {
                mapOf("sessionid" to cols[1])
            } else {
                mapOf("sessionid" to (cols.firstOrNull { it.contains(':') || it.contains("%3A", true) } ?: cols.last()))
            }
        } else {
            mapOf("sessionid" to raw.trim('"', '\''))
        }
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
        useMobileAppUa: Boolean = false,
    ): Map<String, String> = buildMap {
        put("User-Agent", if (useMobileAppUa) IG_APP_UA else KtorHttp.UA_WEB)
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
            val raw = KtorHttp.getRaw(url, referer = "https://www.instagram.com/$handle/", headers = buildApiHeaders(session), followRedirects = false)
            if (session != null) {
                val rej = detectAuthRejection(raw)
                if (rej != AuthRejectKind.NONE) {
                    markSessionAuthRejected(session, rej)
                    return ProfileFetchOutcome(loginRequired = true)
                }
            }
            when (raw.statusCode) {
                // HTML Page Not Found dari instagram.com menandakan endpoint dinonaktifkan, bukan user hilang.
                404 -> return ProfileFetchOutcome(notFound = raw.body.trimStart().startsWith("{"))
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

    internal suspend fun queryGraphQl(
        docId: String,
        variablesJson: String,
        session: InstagramSession?,
        referer: String = "https://www.instagram.com/",
        friendlyName: String? = null,
    ): String? {
        val boot = ensureAnonBootstrap()
        val hydrated = if (session != null) hydrateSession(session) else null
        val headers = buildMap {
            putAll(buildApiHeaders(hydrated, referer = referer))
            if (!boot?.lsd.isNullOrBlank()) put("X-FB-LSD", boot!!.lsd)
            if (!friendlyName.isNullOrBlank()) put("X-FB-Friendly-Name", friendlyName)
            if (hydrated == null && boot != null) {
                val anonC = KtorHttp.mergeCookies(
                    boot.csrfToken.takeIf { it.isNotBlank() }?.let { "csrftoken=$it" },
                    boot.mid.takeIf { it.isNotBlank() }?.let { "mid=$it" },
                    boot.igDid.takeIf { it.isNotBlank() }?.let { "ig_did=$it" },
                )
                if (anonC.isNotBlank()) put("Cookie", anonC)
                if (boot.csrfToken.isNotBlank()) put("X-CSRFToken", boot.csrfToken)
            }
        }
        val params = buildMap {
            put("variables", variablesJson)
            put("doc_id", docId)
            if (!boot?.lsd.isNullOrBlank()) put("lsd", boot!!.lsd)
            if (!friendlyName.isNullOrBlank()) put("fb_api_req_friendly_name", friendlyName)
        }
        val body = params.entries.joinToString("&") { (k, v) ->
            "${TextCodec.encodeUrlParam(k)}=${TextCodec.encodeUrlParam(v)}"
        }
        val raw = runCatchingNonCancel {
            KtorHttp.postRaw(
                "https://www.instagram.com/graphql/query",
                body = body,
                headers = headers,
                reqContentType = io.ktor.http.ContentType.Application.FormUrlEncoded,
            )
        }.getOrNull() ?: return null
        if (hydrated != null) {
            val rej = detectAuthRejection(raw)
            if (rej != AuthRejectKind.NONE) {
                markSessionAuthRejected(hydrated, rej)
                return null
            }
        }
        return raw.body.takeIf { raw.isSuccessful && it.isNotBlank() }
    }

    internal suspend fun fetchProfileViaGraphQl(handle: String, session: InstagramSession): ProfileFetchOutcome? {
        val clean = normalizeHandle(handle)
        if (clean.isBlank()) return null
        val cachedUid = cacheMutex.withLock { userIdCache[clean.lowercase()] }
        var userObj: JsonObject? = null
        if (!cachedUid.isNullOrBlank()) {
            val body = queryGraphQl(
                docId = DOC_PROFILE_CONTENT,
                variablesJson = """{"id":"$cachedUid","render_surface":"PROFILE"}""",
                session = session,
                referer = "https://www.instagram.com/$clean/",
                friendlyName = "PolarisProfilePageContentQuery",
            )
            if (!body.isNullOrBlank()) {
                val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                userObj = root?.let { findFirstObjectWithKey(it, "username") }
            }
        }
        val postsBody = queryGraphQl(
            docId = DOC_PROFILE_POSTS,
            variablesJson = """{"data":{"count":12,"include_reel_media_seen_timestamp":true,"include_relationship_info":true,"latest_besties_reel_media":true,"latest_reel_media":true},"username":"$clean"}""",
            session = session,
            referer = "https://www.instagram.com/$clean/",
            friendlyName = "PolarisProfilePostsQuery",
        )
        val posts = if (!postsBody.isNullOrBlank()) parseFeedItemsJson(postsBody, clean) else emptyList()
        if (userObj != null) {
            val uname = userObj.str("username").ifBlank { clean }
            val uid = userObj.str("pk").ifBlank { userObj.str("id") }.takeIf { it.isNotBlank() }
            if (uid != null) cacheMutex.withLock { userIdCache[clean.lowercase()] = uid }
            val fullName = userObj.str("full_name").ifBlank { uname }
            val avatar = normalizeMediaUrl(userObj.str("profile_pic_url_hd").ifBlank { userObj.str("profile_pic_url") })
            val isPriv = userObj.bool("is_private") == true
            return ProfileFetchOutcome(
                check = AccountCheck(uname, fullName, avatar),
                userId = uid,
                isPrivate = isPriv,
                timelinePosts = posts,
            )
        }
        if (posts.isNotEmpty()) {
            return ProfileFetchOutcome(userId = cachedUid, timelinePosts = posts)
        }
        return null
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
        for (ua in listOf(CRAWLER_UA, KtorHttp.UA_GOOGLEBOT)) {
            val found = runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/$handle/",
                    headers = mapOf("User-Agent" to ua, "Accept" to "text/html,application/xhtml+xml"),
                )
                if (!raw.isSuccessful) return@runCatchingNonCancel null
                parseCrawlerProfileWithId(raw.body, handle).also { (_, uid) ->
                    if (!uid.isNullOrBlank()) cacheMutex.withLock { userIdCache[handle.lowercase()] = uid }
                }.first
            }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    fun parseCrawlerProfileHtml(html: String, expectedHandle: String): AccountCheck? =
        parseCrawlerProfileWithId(html, expectedHandle).first

    private fun parseCrawlerProfileWithId(html: String, expectedHandle: String): Pair<AccountCheck?, String?> {
        if (html.isBlank()) return null to null
        if (html.contains("xig_user_by_igid_v2")) {
            for (el in extractScriptJsonElements(html, "xig_user_by_igid_v2")) {
                val uObj = findFirstObjectWithKey(el, "xig_user_by_igid_v2")?.get("xig_user_by_igid_v2") as? JsonObject
                    ?: continue
                val uname = uObj.str("username").ifBlank { expectedHandle }
                if (!uname.equals(expectedHandle, ignoreCase = true)) continue
                val uid = uObj.str("pk").takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                val full = uObj.str("full_name").ifBlank { uname }
                val avatar = normalizeMediaUrl(uObj.str("profile_pic_url_hd").ifBlank { uObj.str("profile_pic_url") })
                return AccountCheck(uname, full, avatar) to uid
            }
        }
        val ogType = TextCodec.extractMetaContent(html, "og:type").orEmpty()
        val ogUrl = TextCodec.extractMetaContent(html, "og:url").orEmpty()
        val ogTitle = TextCodec.extractMetaContent(html, "og:title").orEmpty()
        val matchesUrl = ogUrl.contains("/$expectedHandle", ignoreCase = true)
        val matchesTitle = ogTitle.contains("@$expectedHandle", ignoreCase = true)
        if (!ogType.equals("profile", ignoreCase = true) && !matchesUrl && !matchesTitle) return null to null

        val uid = Regex(""""(?:pk|profile_id|user_id|owner_id|id)"\s*:\s*"(\d{4,25})"""").find(html)?.groupValues?.getOrNull(1)
        val displayName = ogTitle.substringBefore("(@").substringBefore("• Instagram").trim().ifBlank { expectedHandle }
        val avatar = TextCodec.extractMetaContent(html, "og:image")?.takeIf { it.startsWith("http", ignoreCase = true) }
        return AccountCheck(expectedHandle, displayName, avatar) to uid
    }

    private suspend fun resolveUserId(handle: String, session: InstagramSession?): String? {
        val key = handle.lowercase()
        cacheMutex.withLock { userIdCache[key] }?.let { return it }

        fetchEmbedProfile(handle)?.userId?.let { return it }
        fetchCrawlerProfile(handle)
        cacheMutex.withLock { userIdCache[key] }?.let { return it }

        if (session != null && !isSessionMarkedExpired(session.sessionId)) {
            val hydrated = hydrateSession(session)
            fetchProfileViaGraphQl(handle, hydrated)?.userId?.let { return it }
            for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                val prof = fetchWebProfileInfo(handle, base, hydrated)
                if (!prof.userId.isNullOrBlank()) return prof.userId
            }
        }
        return cacheMutex.withLock { userIdCache[key] }
    }

    private fun extractScriptJsonElements(html: String, marker: String): List<JsonElement> {
        if (html.isBlank() || !html.contains(marker)) return emptyList()
        val out = mutableListOf<JsonElement>()
        var searchFrom = 0
        while (out.size < 6) {
            val idx = html.indexOf(marker, searchFrom)
            if (idx < 0) break
            val openTagEnd = html.lastIndexOf('>', idx)
            val scriptEnd = html.indexOf("</script>", idx, ignoreCase = true)
            if (openTagEnd >= 0 && scriptEnd > openTagEnd) {
                val rawJson = html.substring(openTagEnd + 1, scriptEnd).trim()
                if (rawJson.startsWith("{") || rawJson.startsWith("[")) {
                    runCatching { json.parseToJsonElement(rawJson) }.getOrNull()?.let { out.add(it) }
                }
            }
            searchFrom = if (scriptEnd > idx) scriptEnd + 9 else idx + marker.length
        }
        return out
    }

    private fun findFirstObjectWithKey(el: JsonElement, key: String, depth: Int = 0): JsonObject? {
        if (depth > 14) return null
        when (el) {
            is JsonObject -> {
                if (el.containsKey(key)) return el
                for (child in el.values) {
                    findFirstObjectWithKey(child, key, depth + 1)?.let { return it }
                }
            }
            is JsonArray -> {
                for (child in el) {
                    findFirstObjectWithKey(child, key, depth + 1)?.let { return it }
                }
            }
            else -> Unit
        }
        return null
    }

    /** Parser blok SSR Googlebot (`xdt_api__v1__media__shortcode__web_info`) untuk post, carousel, dan Reels modern. */
    fun parseGooglebotShortcodeHtml(html: String, shortcode: String): ResolvedMedia? {
        if (html.isBlank() || !html.contains("xdt_api__v1__media__shortcode__web_info")) return null
        for (rootEl in extractScriptJsonElements(html, "xdt_api__v1__media__shortcode__web_info")) {
            val webInfoHolder = findFirstObjectWithKey(rootEl, "xdt_api__v1__media__shortcode__web_info") ?: continue
            val webInfo = webInfoHolder["xdt_api__v1__media__shortcode__web_info"] as? JsonObject ?: continue
            val items = webInfo["items"] as? JsonArray ?: continue
            for (el in items) {
                val itemObj = el as? JsonObject ?: continue
                val ref = parseApiMediaItem(itemObj, expectedHandle = null, isStory = false) ?: continue
                if (ref.mediaUrls.isEmpty()) continue
                val userObj = (itemObj["user"] as? JsonObject) ?: (itemObj["owner"] as? JsonObject)
                val author = userObj?.str("username")?.takeIf { it.isNotBlank() } ?: "instagram"
                return toResolvedMedia(
                    postId = ref.id.ifBlank { shortcode },
                    author = author,
                    caption = ref.caption,
                    mediaUrls = ref.mediaUrls,
                    isPhotoOnly = ref.isPhoto,
                    via = "ig-googlebot-xdt",
                )
            }
        }
        return null
    }

    private suspend fun fetchPostGooglebotWebInfo(urlHint: String, shortcode: String): ResolvedMedia? {
        val targetUrls = buildList {
            if (urlHint.isNotBlank() && shortcodeFrom(urlHint) == shortcode && !urlHint.contains("/embed", true)) {
                add(urlHint.substringBefore("?").trimEnd('/') + "/")
            }
            add("https://www.instagram.com/reel/$shortcode/")
            add("https://www.instagram.com/p/$shortcode/")
        }.distinct()
        for (targetUrl in targetUrls) {
            for (ua in listOf(KtorHttp.UA_GOOGLEBOT_MOBILE, KtorHttp.UA_GOOGLEBOT)) {
                val resolved = runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        targetUrl,
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                            "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8",
                        ),
                        followRedirects = false,
                    )
                    if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel null
                    parseGooglebotShortcodeHtml(raw.body, shortcode)
                }.getOrNull()
                if (resolved != null && resolved.mediaUrls.isNotEmpty()) return resolved
            }
        }
        return null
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

    private suspend fun fetchReelsTrayCached(session: InstagramSession): String? {
        val now = TimeUtil.currentTimeMillis()
        val cached = cacheMutex.withLock {
            trayCache?.takeIf { it.sessionId == session.sessionId && now - it.fetchedAt < REELS_TRAY_TTL_MS }
        }
        if (cached != null) return cached.body
        val raw = runCatchingNonCancel {
            KtorHttp.getRaw(
                "https://www.instagram.com/api/v1/feed/reels_tray/",
                referer = "https://www.instagram.com/",
                headers = buildApiHeaders(session),
                followRedirects = false,
            )
        }.getOrNull() ?: return null
        val rej = detectAuthRejection(raw)
        if (rej != AuthRejectKind.NONE) {
            markSessionAuthRejected(session, rej)
            return null
        }
        if (raw.isSuccessful && raw.body.isNotBlank()) {
            cacheMutex.withLock {
                trayCache = TrayCacheEntry(session.sessionId, raw.body, TimeUtil.currentTimeMillis())
            }
            return raw.body
        }
        return null
    }

    private suspend fun fetchStoriesForUser(
        cleanHandle: String,
        reelId: String,
        hydratedSession: InstagramSession,
        referer: String,
    ): List<PostRef> {
        val storyEndpoints = listOf(
            "https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$reelId" to false,
            "https://i.instagram.com/api/v1/feed/user/$reelId/story/" to true,
            "https://i.instagram.com/api/v1/feed/user/$reelId/reel_media/" to true,
        )
        for ((storyUrl, useMobUa) in storyEndpoints) {
            val raw = runCatchingNonCancel {
                KtorHttp.getRaw(
                    storyUrl,
                    referer = referer,
                    headers = buildApiHeaders(hydratedSession, referer = referer, useMobileAppUa = useMobUa),
                    followRedirects = false,
                )
            }.getOrNull() ?: continue
            val rej = detectAuthRejection(raw)
            if (rej != AuthRejectKind.NONE) {
                markSessionAuthRejected(hydratedSession, rej)
                diag("story(@$cleanHandle) authRejected=$rej ${sanitizeLoc(storyUrl)}")
                return emptyList()
            }
            if (raw.isSuccessful && raw.body.isNotBlank()) {
                val parsed = parseStoryItemsJson(raw.body, cleanHandle, reelId)
                diag("story(@$cleanHandle) ${storyUrl.substringBefore('?').substringAfter(".com")} -> code=${raw.statusCode} parsed=${parsed.size}")
                if (parsed.isNotEmpty()) return parsed
            }
        }

        // GraphQL fallback Story Instagram Web terkini
        val gqlBody = queryGraphQl(
            docId = DOC_STORIES_GALLERY,
            variablesJson = """{"reel_ids_arr":["$reelId"]}""",
            session = hydratedSession,
            referer = referer,
            friendlyName = "PolarisStoriesV3ReelPageGalleryQuery",
        )
        if (!gqlBody.isNullOrBlank()) {
            val parsedGql = parseStoryItemsJson(gqlBody, cleanHandle, reelId)
            diag("storyGql(@$cleanHandle) parsed=${parsedGql.size}")
            if (parsedGql.isNotEmpty()) return parsedGql
        }
        if (isSessionMarkedExpired(hydratedSession.sessionId)) return emptyList()

        val trayBody = fetchReelsTrayCached(hydratedSession)
        if (!trayBody.isNullOrBlank()) {
            val trayStories = parseStoryItemsJson(trayBody, cleanHandle, reelId)
            if (trayStories.isNotEmpty()) return trayStories
        }
        return emptyList()
    }

    suspend fun fetchRecentMedia(handle: String, limit: Int = 15, sessionCookie: String? = null): List<PostRef> {
        val clean = normalizeHandle(handle)
        if (clean.isBlank()) return emptyList()
        val session = parseSession(sessionCookie)
        diag("fetchRecentMedia(@$clean) ${describeSession(sessionCookie, session)}")
        val collected = LinkedHashMap<String, PostRef>()

        var userId = cacheMutex.withLock { userIdCache[clean.lowercase()] }

        // 1. Jalur profil publik via /embed/ (berfungsi tanpa login dan tanpa 429)
        val embedOutcome = fetchEmbedProfile(clean)
        diag("embedProfile(@$clean) outcome=${embedOutcome != null} uid=${embedOutcome?.userId} posts=${embedOutcome?.posts?.size ?: 0}")
        if (embedOutcome != null) {
            if (!embedOutcome.userId.isNullOrBlank()) userId = embedOutcome.userId
            val nowMs = TimeUtil.currentTimeMillis()
            for ((idx, item) in embedOutcome.posts.withIndex()) {
                val ref = item.ref
                val ageMs = if (ref.createdAt > 0L) nowMs - ref.createdAt else Long.MAX_VALUE
                val isRecent = ageMs in -60_000L..(36 * 3600_000L) || idx < 2
                val finalRef = if (isRecent && (item.needsVideoResolve || ref.mediaUrls.size == 1)) {
                    val enriched = if (item.needsVideoResolve) {
                        fetchPostGooglebotWebInfo("", ref.id) ?: fetchPostEmbedMedia(ref.id)
                    } else {
                        // Untuk post carousel/terbaru, perkaya dari SSR Googlebot agar semua slide terbaca lengkap
                        fetchPostGooglebotWebInfo("", ref.id)
                    }
                    if (enriched != null && enriched.mediaUrls.isNotEmpty()) {
                        ref.copy(
                            caption = enriched.caption.ifBlank { ref.caption },
                            mediaUrls = enriched.mediaUrls,
                            isPhoto = enriched.extension == "jpg",
                        )
                    } else if (item.needsVideoResolve) {
                        ref.copy(mediaUrls = emptyList())
                    } else {
                        ref
                    }
                } else if (item.needsVideoResolve) {
                    ref.copy(mediaUrls = emptyList())
                } else {
                    ref
                }
                if (!collected.containsKey(finalRef.id)) collected[finalRef.id] = finalRef
            }
        }

        // 2. Jalur terautentikasi (post akun privat, Reels, & Story)
        val activeSession = if (session != null && !isSessionMarkedExpired(sessionCookie)) {
            hydrateSession(session)
        } else null

        if (activeSession != null && (collected.isEmpty() || userId.isNullOrBlank())) {
            val gqlProfile = fetchProfileViaGraphQl(clean, activeSession)
            if (gqlProfile != null) {
                if (!gqlProfile.userId.isNullOrBlank()) userId = gqlProfile.userId
                for (p in gqlProfile.timelinePosts) {
                    if (!collected.containsKey(p.id)) collected[p.id] = p
                }
            }
        }

        if (userId.isNullOrBlank()) userId = resolveUserId(clean, activeSession)

        if (activeSession != null && !isSessionMarkedExpired(sessionCookie)) {
            if (!userId.isNullOrBlank()) {
                val feedUrl = "https://i.instagram.com/api/v1/feed/user/$userId/?count=${limit.coerceIn(5, 25)}"
                runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        feedUrl,
                        referer = "https://www.instagram.com/$clean/",
                        headers = buildApiHeaders(activeSession, useMobileAppUa = true),
                        followRedirects = false,
                    )
                    val rej = detectAuthRejection(raw)
                    if (rej != AuthRejectKind.NONE) markSessionAuthRejected(activeSession, rej)
                    else if (raw.isSuccessful && raw.body.isNotBlank()) {
                        for (item in parseFeedItemsJson(raw.body, clean)) {
                            if (!collected.containsKey(item.id)) collected[item.id] = item
                        }
                    }
                }
            }

            if (!userId.isNullOrBlank() && !isSessionMarkedExpired(sessionCookie)) {
                runCatchingNonCancel {
                    val clipsRaw = KtorHttp.postForm(
                        "https://www.instagram.com/api/v1/clips/user/",
                        params = mapOf(
                            "target_user_id" to userId,
                            "page_size" to limit.coerceIn(5, 15).toString(),
                            "include_feed_video" to "true",
                        ),
                        headers = buildApiHeaders(activeSession, referer = "https://www.instagram.com/$clean/reels/"),
                    )
                    for (clip in parseFeedItemsJson(clipsRaw, clean)) {
                        if (!collected.containsKey(clip.id)) collected[clip.id] = clip
                    }
                }
                if (!isSessionMarkedExpired(sessionCookie)) {
                    val gqlClips = queryGraphQl(
                        docId = DOC_CLIPS_PAGINATION,
                        variablesJson = """{"data":{"include_feed_video":true,"page_size":12,"target_user_id":"$userId"}}""",
                        session = activeSession,
                        referer = "https://www.instagram.com/$clean/reels/",
                        friendlyName = "PolarisClipsTabRootPaginationQuery",
                    )
                    if (!gqlClips.isNullOrBlank()) {
                        for (clip in parseFeedItemsJson(gqlClips, clean)) {
                            if (!collected.containsKey(clip.id)) collected[clip.id] = clip
                        }
                    }
                }

                if (!isSessionMarkedExpired(sessionCookie)) {
                    val stories = fetchStoriesForUser(clean, userId, activeSession, "https://www.instagram.com/stories/$clean/")
                    for (st in stories) {
                        if (!collected.containsKey(st.id)) collected[st.id] = st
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
        val activeSession = if (session != null && !isSessionMarkedExpired(sessionCookie)) {
            hydrateSession(session)
        } else null
        val userId = if (activeSession != null) runCatchingNonCancel { resolveUserId(clean, activeSession) }.getOrNull() else null

        if (activeSession != null && !userId.isNullOrBlank()) {
            val trayBody = fetchReelsTrayCached(activeSession)
            if (!trayBody.isNullOrBlank()) {
                parseLiveFromReelsMedia(trayBody, clean, userId)?.let { if (it.live) return it }
            }
            if (isSessionMarkedExpired(sessionCookie)) return LiveStatus(false)

            var webInfoSucceeded = false
            var webInfoAuthBlocked = false
            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://www.instagram.com/api/v1/live/web_info/?target_user_id=$userId",
                    referer = "https://www.instagram.com/$clean/live/",
                    headers = buildApiHeaders(activeSession),
                    followRedirects = false,
                )
                val rej = detectAuthRejection(raw)
                if (rej != AuthRejectKind.NONE) {
                    markSessionAuthRejected(activeSession, rej)
                    webInfoAuthBlocked = true
                } else if (raw.statusCode == 401 || raw.statusCode == 403 || raw.statusCode in 300..399) {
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
            if (webInfoSucceeded || webInfoAuthBlocked || isSessionMarkedExpired(sessionCookie)) {
                return LiveStatus(false)
            }

            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://i.instagram.com/api/v1/users/$userId/info/",
                    referer = "https://www.instagram.com/$clean/",
                    headers = buildApiHeaders(activeSession, useMobileAppUa = true),
                    followRedirects = false,
                )
                if (raw.isSuccessful) {
                    val userObj = (json.parseToJsonElement(raw.body) as? JsonObject)?.get("user") as? JsonObject
                    val broadcastId = userObj?.str("live_broadcast_id")?.takeIf { it.isNotBlank() && it != "0" }
                    if (!broadcastId.isNullOrBlank()) {
                        val bRaw = KtorHttp.getRaw(
                            "https://www.instagram.com/api/v1/live/$broadcastId/info/",
                            referer = "https://www.instagram.com/$clean/live/",
                            headers = buildApiHeaders(activeSession),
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

        // Fallback HTML halaman live publik tanpa mengirim cookie yang sudah kedaluwarsa.
        val htmlSess = if (!isSessionMarkedExpired(sessionCookie)) activeSession else null
        runCatchingNonCancel {
            val raw = KtorHttp.getRaw(
                "https://www.instagram.com/$clean/live/",
                referer = "https://www.instagram.com/$clean/",
                headers = buildMap {
                    put("User-Agent", KtorHttp.UA_WEB)
                    put("Accept", "text/html,application/xhtml+xml")
                    if (htmlSess != null) put("Cookie", htmlSess.cookieHeader())
                },
                followRedirects = false,
            )
            if (raw.isSuccessful && !raw.location.contains("/accounts/login", ignoreCase = true)) {
                parseLiveFromHtmlFallback(raw.body, clean)?.let { if (it.live) return it }
            }
        }

        return LiveStatus(false)
    }

    suspend fun resolve(rawUrl: String, sessionCookie: String? = null): ResolvedMedia {
        val url = normalize(rawUrl, sessionCookie)
        if (!isInstagramUrl(url)) throw ResolveException("Tautan bukan URL Instagram yang valid.")
        val session = parseSession(sessionCookie)
        val activeSession = if (session != null && !isSessionMarkedExpired(sessionCookie)) {
            hydrateSession(session)
        } else null
        diag("resolve(${sanitizeLoc(url)}) ${describeSession(sessionCookie, session)}")

        val storyMatch = STORY_URL_REGEX.find(url)
        if (storyMatch != null) {
            return resolveStoryUrl(url, storyMatch.groupValues[1], storyMatch.groupValues[2], activeSession, rawSessionWasExpired = session != null && activeSession == null)
        }

        val shortcode = shortcodeFrom(url)
            ?: throw ResolveException("Tempel tautan postingan, Reels, atau Story Instagram (/p/, /reel/, /stories/).")

        val mediaId = shortcodeToMediaId(shortcode)
        if (activeSession != null && !mediaId.isNullOrBlank()) {
            for ((base, mobUa) in listOf("https://www.instagram.com" to false, "https://i.instagram.com" to true)) {
                val res = runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        "$base/api/v1/media/$mediaId/info/",
                        referer = url,
                        headers = buildApiHeaders(activeSession, useMobileAppUa = mobUa),
                        followRedirects = false,
                    )
                    val rej = detectAuthRejection(raw)
                    if (rej != AuthRejectKind.NONE) {
                        markSessionAuthRejected(activeSession, rej)
                        return@runCatchingNonCancel null
                    }
                    if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel null
                    parseFeedItemsJson(raw.body, expectedHandle = null).firstOrNull()?.let { ref ->
                        if (ref.mediaUrls.isNotEmpty()) {
                            toResolvedMedia(
                                postId = ref.id.ifBlank { shortcode },
                                author = extractAuthorFromJson(raw.body) ?: extractAuthorHandle(url) ?: "instagram",
                                caption = ref.caption,
                                mediaUrls = ref.mediaUrls,
                                isPhotoOnly = ref.isPhoto,
                                via = "ig-media-info",
                            )
                        } else null
                    }
                }.getOrNull()
                if (res != null) return res
                if (isSessionMarkedExpired(sessionCookie)) break
            }

            if (!isSessionMarkedExpired(sessionCookie)) {
                val gqlBody = queryGraphQl(
                    docId = DOC_POST_ROOT,
                    variablesJson = """{"shortcode":"$shortcode"}""",
                    session = activeSession,
                    referer = url,
                    friendlyName = "PolarisPostRootQuery",
                )
                if (!gqlBody.isNullOrBlank()) {
                    parseFeedItemsJson(gqlBody, expectedHandle = null).firstOrNull()?.let { ref ->
                        if (ref.mediaUrls.isNotEmpty()) {
                            return toResolvedMedia(
                                postId = ref.id.ifBlank { shortcode },
                                author = extractAuthorFromJson(gqlBody) ?: extractAuthorHandle(url) ?: "instagram",
                                caption = ref.caption,
                                mediaUrls = ref.mediaUrls,
                                isPhotoOnly = ref.isPhoto,
                                via = "ig-gql-post",
                            )
                        }
                    }
                }
            }
        }

        // Jalur SSR Googlebot (`xdt_api__v1__media__shortcode__web_info`): resolusi penuh video Reels & semua slide carousel tanpa login.
        fetchPostGooglebotWebInfo(url, shortcode)?.let { return it }

        // Jalur Embed SSR (contextJSON.gql_data.shortcode_media) — bekerja tanpa login untuk post & video publik
        fetchPostEmbedMedia(shortcode)?.let { return it }

        if (activeSession != null && !isSessionMarkedExpired(sessionCookie)) {
            runCatchingNonCancel {
                val cleanBase = url.substringBefore("?").trimEnd('/') + "/?__a=1&__d=dis"
                val raw = KtorHttp.getRaw(cleanBase, referer = url, headers = buildApiHeaders(activeSession), followRedirects = false)
                if (raw.isSuccessful && raw.body.isNotBlank()) {
                    parseFeedItemsJson(raw.body, expectedHandle = null).firstOrNull()?.let { ref ->
                        if (ref.mediaUrls.isNotEmpty()) {
                            return toResolvedMedia(
                                postId = shortcode,
                                author = extractAuthorFromJson(raw.body) ?: extractAuthorHandle(url) ?: "instagram",
                                caption = ref.caption,
                                mediaUrls = ref.mediaUrls,
                                isPhotoOnly = ref.isPhoto,
                                via = "ig-a1",
                            )
                        }
                    }
                }
            }
        }

        val htmlSession = if (!isSessionMarkedExpired(sessionCookie)) activeSession else null
        val embedUrls = listOf(
            "https://www.instagram.com/p/$shortcode/embed/captioned/",
            "https://www.instagram.com/reel/$shortcode/",
            "https://www.instagram.com/p/$shortcode/",
        )
        for (targetUrl in embedUrls) {
            for (ua in listOf(KtorHttp.UA_EMBED, KtorHttp.UA_GOOGLEBOT_MOBILE, KtorHttp.UA_WEB)) {
                val parsed = runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        targetUrl,
                        referer = "https://www.instagram.com/",
                        headers = buildMap {
                            put("User-Agent", ua)
                            put("Accept", "text/html,application/xhtml+xml")
                            if (htmlSession != null && !targetUrl.contains("/embed")) put("Cookie", htmlSession.cookieHeader())
                        },
                        followRedirects = false,
                    )
                    if (!raw.isSuccessful || raw.body.isBlank()) null
                    else parseGooglebotShortcodeHtml(raw.body, shortcode) ?: parsePostHtmlFallback(raw.body, shortcode)
                }.getOrNull()
                if (parsed != null && parsed.mediaUrls.isNotEmpty()) return parsed
            }
        }

        val hint = when {
            session == null ->
                "Pastikan tautan valid. Untuk postingan akun privat atau Story, isi Instagram Session ID di Setelan -> Lanjutan."
            isSessionMarkedExpired(sessionCookie) ->
                "Session ID Instagram sudah kedaluwarsa atau logout. Perbarui via Setelan -> Lanjutan."
            else ->
                "Gagal mengambil media Instagram (pastikan tautan publik valid atau Anda sudah mem-follow akun privat tersebut)."
        }
        throw ResolveException(hint, unavailable = true)
    }

    private suspend fun resolveStoryUrl(
        url: String,
        handleRaw: String,
        storyPk: String,
        activeSession: InstagramSession?,
        rawSessionWasExpired: Boolean = false,
    ): ResolvedMedia {
        if (rawSessionWasExpired) {
            throw ResolveException("Session ID Instagram kedaluwarsa atau sudah logout. Masuk ulang di Setelan -> Lanjutan.", unavailable = true)
        }
        if (activeSession == null) {
            throw ResolveException("Story Instagram memerlukan Instagram Session ID di Setelan -> Lanjutan.", unavailable = true)
        }
        val clean = normalizeHandle(handleRaw)
        if (storyPk.isNotBlank()) {
            for ((base, mobUa) in listOf("https://www.instagram.com" to false, "https://i.instagram.com" to true)) {
                val res = runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        "$base/api/v1/media/$storyPk/info/",
                        referer = url,
                        headers = buildApiHeaders(activeSession, referer = url, useMobileAppUa = mobUa),
                        followRedirects = false,
                    )
                    val rej = detectAuthRejection(raw)
                    if (rej != AuthRejectKind.NONE) {
                        markSessionAuthRejected(activeSession, rej)
                        return@runCatchingNonCancel null
                    }
                    if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel null
                    parseFeedItemsJson(raw.body, expectedHandle = null).firstOrNull()?.let { ref ->
                        if (ref.mediaUrls.isNotEmpty()) {
                            ResolvedMedia(
                                postId = storyPk,
                                author = clean.ifBlank { extractAuthorFromJson(raw.body) ?: "instagram" },
                                caption = ref.caption.ifBlank { "Story @$clean" },
                                mediaUrls = ref.mediaUrls,
                                extension = if (ref.isPhoto) "jpg" else "mp4",
                                via = "story-ig-media",
                            )
                        } else null
                    }
                }.getOrNull()
                if (res != null) return res
                if (isSessionMarkedExpired(activeSession.sessionId)) {
                    throw ResolveException("Session ID Instagram kedaluwarsa atau sudah logout. Masuk ulang di Setelan -> Lanjutan.", unavailable = true)
                }
            }
        }

        val isHighlight = clean.equals("highlights", ignoreCase = true) && storyPk.isNotBlank()
        val reelId = if (isHighlight) {
            "highlight:$storyPk"
        } else {
            resolveUserId(clean, activeSession)
                ?: throw ResolveException("Akun Instagram @$clean tidak ditemukan untuk Story tersebut.", unavailable = true)
        }

        val stories = fetchStoriesForUser(clean, reelId, activeSession, url)
        if (isSessionMarkedExpired(activeSession.sessionId)) {
            throw ResolveException("Session ID Instagram kedaluwarsa atau perlu verifikasi di instagram.com. Login ulang di Setelan -> Lanjutan.", unavailable = true)
        }

        val picked = (
            if (storyPk.isNotBlank() && !isHighlight) {
                stories.firstOrNull { it.id.contains(storyPk) } ?: stories.firstOrNull()
            } else {
                stories.firstOrNull()
            }
            ) ?: throw ResolveException("Story Instagram sudah kedaluwarsa, tidak ada, atau belum dapat diakses oleh akun Anda.", unavailable = true)

        return ResolvedMedia(
            postId = if (storyPk.isNotBlank() && !isHighlight) storyPk else picked.id,
            author = if (isHighlight) "instagram" else clean,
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
        val dataObj = root["data"] as? JsonObject
        val arr = (root["items"] as? JsonArray)
            ?: ((root["graphql"] as? JsonObject)?.get("shortcode_media")?.let { JsonArray(listOf(it)) })
            ?: (dataObj?.get("xdt_api__v1__clips__user__connection_v2") as? JsonObject)?.get("edges") as? JsonArray
            ?: (dataObj?.get("xdt_api__v1__feed__user_timeline_graphql_connection") as? JsonObject)?.get("edges") as? JsonArray
            ?: (dataObj?.get("xdt_shortcode_media")?.let { JsonArray(listOf(it)) })
            ?: (dataObj?.get("xdt_api__v1__media__shortcode__web_info") as? JsonObject)?.get("items") as? JsonArray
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
        val trayArr = root["tray"] as? JsonArray
        val trayMatch = trayArr?.firstOrNull { el ->
            val obj = el as? JsonObject ?: return@firstOrNull false
            val u = obj["user"] as? JsonObject
            obj.str("id") == userId ||
                u?.str("pk") == userId ||
                (expectedHandle.isNotBlank() && u?.str("username").equals(expectedHandle, ignoreCase = true))
        } as? JsonObject
        val xdtReels = findFirstObjectWithKey(root, "xdt_api__v1__feed__reels_media")
            ?.get("xdt_api__v1__feed__reels_media") as? JsonObject
        val reelObj = (reelsMap?.get(userId) as? JsonObject)
            ?: (root["reels_media"] as? JsonArray)?.firstOrNull { el ->
                val obj = el as? JsonObject ?: return@firstOrNull false
                val id = obj.str("id").ifBlank { (obj["user"] as? JsonObject)?.str("pk").orEmpty() }
                id.isBlank() || id == userId
            } as? JsonObject
            ?: (xdtReels?.get("reels_media") as? JsonArray)?.firstOrNull() as? JsonObject
            ?: trayMatch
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
                        buildSegmentsFromTemplate(repTemplate, repId, bandwidth, repBaseUrl)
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
        bandwidth: Long,
        baseUrl: String,
    ): DashTrackSegments {
        val initRaw = templateEl.attr("initialization")
        val mediaRaw = templateEl.attr("media")
        val startNumber = templateEl.attr("startNumber").toLongOrNull() ?: 1L
        val initUrl = if (initRaw.isNotBlank()) {
            TextCodec.resolveUri(baseUrl, substituteTemplateVars(initRaw, repId, bandwidth, 0L, startNumber))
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
                    val segRel = substituteTemplateVars(mediaRaw, repId, bandwidth, currentTime, currentNum)
                    val fullUrl = TextCodec.resolveUri(baseUrl, segRel)
                    segs.add(DashSegmentRef(fullUrl.substringBefore('?'), fullUrl))
                    currentTime += d
                    currentNum++
                }
            }
        } else {
            val segRel = substituteTemplateVars(mediaRaw, repId, bandwidth, 0L, startNumber)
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

    private fun substituteTemplateVars(raw: String, repId: String, bandwidth: Long, time: Long, number: Long): String {
        var out = raw
            .replace("\$RepresentationID\$", repId)
            .replace("\$Bandwidth\$", bandwidth.toString())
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
        val direct = (first?.get("user") as? JsonObject)?.str("username")?.takeIf { it.isNotBlank() }
        if (direct != null) return direct
        return findFirstObjectWithKey(root, "username")?.str("username")?.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
