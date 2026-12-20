package id.rakeepsake.shared.net

import id.rakeepsake.net.AccountCheck
import id.rakeepsake.net.BulkArchiveFetchSummary
import id.rakeepsake.net.LiveStatus
import id.rakeepsake.net.MediaArchivePage
import id.rakeepsake.net.PlatformException
import id.rakeepsake.net.PostRef
import id.rakeepsake.net.ResolveException
import id.rakeepsake.net.ResolvedMedia
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.TimeUtil
import id.rakeepsake.shared.util.XmlParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Instant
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

    fun authCookieHeader(includeSyntheticCsrf: Boolean = true): String = KtorHttp.mergeCookies(
        extraCookie,
        "sessionid=$sessionId",
        if (includeSyntheticCsrf) "csrftoken=${effectiveCsrfToken()}" else csrfToken.takeIf { it.isNotBlank() }?.let { "csrftoken=$it" },
        dsUserId.takeIf { it.isNotBlank() }?.let { "ds_user_id=$it" },
    )

    fun cookieHeader(): String = authCookieHeader(includeSyntheticCsrf = true)

    fun withEncodedColons(): InstagramSession? {
        if (!sessionId.contains(':') || sessionId.contains("%3A", ignoreCase = true)) return null
        return copy(sessionId = sessionId.replace(":", "%3A"))
    }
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
    val rateLimited: Boolean = false,
    val csrfError: Boolean = false,
    val networkError: Boolean = false,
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
        val raw = rawCookie.orEmpty()
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return "sess=empty"
        val prefix4 = trimmed.take(4).replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
        val hasEncColon = raw.contains("%3A", ignoreCase = true)
        val hasColon = raw.contains(':')
        val hasSpace = raw.any { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
        val hasQuote = raw.contains('"') || raw.contains('\'')
        return "sess=${parsed != null} rawLen=${raw.length} trimLen=${trimmed.length} pfx=$prefix4 " +
            "pct3A=$hasEncColon colon=$hasColon space=$hasSpace quote=$hasQuote " +
            "sidLen=${parsed?.sessionId?.length ?: 0} hasCsrf=${parsed?.csrfToken?.isNotBlank() == true} dsId=${parsed?.dsUserId?.isNotBlank() == true}"
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    const val IG_WEB_APP_ID = "936619743392459"
    const val IG_ANDROID_APP_ID = "567067343352427"
    private const val CRAWLER_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"
    private const val IG_APP_UA =
        "Instagram 275.0.0.27.98 Android (33/13; 420dpi; 1080x2400; Xiaomi/Redmi; M2010J19SG; lime; qcom; in_ID; 458229237)"
    private const val SHORTCODE_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    // Doc ID Relay GraphQL Instagram Web terkini (termasuk Relay internal providedVariables yang wajib diisi).
    private const val DOC_PROFILE_CONTENT = "29367295022924226"
    private const val DOC_PROFILE_POSTS = "30046012218349412"
    private const val DOC_CLIPS_PAGINATION = "29618317707853212"
    private const val DOC_STORIES_GALLERY = "30276333305287704"
    private const val DOC_STORIES_STANDALONE = "39989351314045574"
    private const val DOC_POST_ROOT = "30100713172854205"

    private const val ANON_COOKIE_TTL_MS = 30 * 60_000L
    private const val REELS_TRAY_TTL_MS = 40_000L
    private const val RATE_LIMIT_COOLDOWN_MS = 180_000L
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

    enum class AuthRejectKind { NONE, EXPIRED, CHALLENGE, RATE_LIMIT, CSRF_ERROR }

    private data class AuthHydrationCacheEntry(
        val session: InstagramSession,
        val fetchedAt: Long,
    )

    private data class WebGraphTokens(
        val fbDtsg: String,
        val lsd: String,
        val fetchedAt: Long,
    )

    private val cacheMutex = Mutex()
    private val trayFetchMutex = Mutex()
    private val webTokensFetchMutex = Mutex()
    private val userIdCache = mutableMapOf<String, String>()
    private val expiredSessions = mutableMapOf<String, ExpiredSessionEntry>()
    private val authHydrationCache = mutableMapOf<String, AuthHydrationCacheEntry>()
    private val webTokensCache = mutableMapOf<String, WebGraphTokens>()
    private var anonBootstrap: AnonBootstrap? = null
    private var trayCache: TrayCacheEntry? = null
    @kotlin.concurrent.Volatile private var trayRateLimitUntilMs: Long = 0L
    @kotlin.concurrent.Volatile private var reelsMediaRateLimitUntilMs: Long = 0L
    @kotlin.concurrent.Volatile private var liveWebRateLimitUntilMs: Long = 0L
    @kotlin.concurrent.Volatile private var feedApiRateLimitUntilMs: Long = 0L

    private fun canonicalSessionKey(sessionId: String): String =
        TextCodec.decodeUrlParam(sessionId.trim())

    suspend fun clearExpiredSessionCache(sessionCookie: String? = null) {
        val parsed = parseSession(sessionCookie)
        trayRateLimitUntilMs = 0L
        reelsMediaRateLimitUntilMs = 0L
        liveWebRateLimitUntilMs = 0L
        feedApiRateLimitUntilMs = 0L
        cacheMutex.withLock {
            anonBootstrap = null
            if (parsed == null) {
                expiredSessions.clear()
                authHydrationCache.clear()
                webTokensCache.clear()
                trayCache = null
            } else {
                val canon = canonicalSessionKey(parsed.sessionId)
                expiredSessions.remove(parsed.sessionId)
                expiredSessions.remove(canon)
                authHydrationCache.remove(canon)
                webTokensCache.remove(canon)
                if (trayCache != null && canonicalSessionKey(trayCache!!.sessionId) == canon) trayCache = null
            }
        }
    }

    suspend fun isSessionMarkedExpired(sessionCookie: String?): Boolean {
        val parsed = parseSession(sessionCookie) ?: return false
        val canon = canonicalSessionKey(parsed.sessionId)
        return cacheMutex.withLock {
            val entry = expiredSessions[canon] ?: expiredSessions[parsed.sessionId] ?: return@withLock false
            if (TimeUtil.currentTimeMillis() - entry.markedAt > EXPIRED_RECHECK_MS) {
                expiredSessions.remove(canon)
                expiredSessions.remove(parsed.sessionId)
                false
            } else {
                true
            }
        }
    }

    suspend fun lastSessionAuthWarning(sessionCookie: String?): String? {
        val parsed = parseSession(sessionCookie) ?: return null
        val canon = canonicalSessionKey(parsed.sessionId)
        return cacheMutex.withLock {
            val entry = expiredSessions[canon] ?: expiredSessions[parsed.sessionId] ?: return@withLock null
            if (TimeUtil.currentTimeMillis() - entry.markedAt > EXPIRED_RECHECK_MS) null else entry.reason
        }
    }

    private suspend fun markSessionAuthRejected(session: InstagramSession, kind: AuthRejectKind) {
        if (kind != AuthRejectKind.EXPIRED && kind != AuthRejectKind.CHALLENGE) return
        val canon = canonicalSessionKey(session.sessionId)
        diag("markSessionAuthRejected canonPfx=${canon.take(4)} kind=$kind")
        val reason = if (kind == AuthRejectKind.CHALLENGE) {
            "Instagram meminta verifikasi keamanan (challenge) untuk akun ini. Selesaikan di instagram.com lalu login ulang."
        } else {
            "Session ID Instagram sudah kedaluwarsa atau logout. Login ulang atau perbarui Session ID di Setelan -> Lanjutan."
        }
        cacheMutex.withLock {
            expiredSessions[canon] = ExpiredSessionEntry(
                markedAt = TimeUtil.currentTimeMillis(),
                challengeRequired = kind == AuthRejectKind.CHALLENGE,
                reason = reason,
            )
            authHydrationCache.remove(canon)
            webTokensCache.remove(canon)
            if (trayCache != null && canonicalSessionKey(trayCache!!.sessionId) == canon) trayCache = null
        }
    }

    private fun isRateLimitBody(body: String): Boolean {
        if (body.isBlank()) return false
        return body.contains("wait a few minutes", ignoreCase = true) ||
            body.contains("harap tunggu beberapa menit", ignoreCase = true) ||
            body.contains("tunggu beberapa menit", ignoreCase = true) ||
            body.contains("too many requests", ignoreCase = true) ||
            body.contains("rate limit exceeded", ignoreCase = true) ||
            body.contains("\"code\":1675004", ignoreCase = true) ||
            body.contains("rate_limit", ignoreCase = true) ||
            body.contains("feedback_required", ignoreCase = true) ||
            body.contains("try again later", ignoreCase = true)
    }

    fun classifyAuthResponse(raw: HttpRawResponse): AuthRejectKind {
        val loc = raw.location.lowercase()
        val hasDeletedCookie = raw.setCookies.any { sc ->
            val head = sc.substringBefore(';').trim().lowercase()
            head == "sessionid=\"\"" || head == "sessionid=deleted" || head == "sessionid="
        }
        // Urutan kritis: Instagram sering mengembalikan 401 + Set-Cookie sessionid="" + require_login=true
        // bersamaan dengan pesan cooldown "Harap tunggu beberapa menit sebelum mencoba lagi."
        if (raw.statusCode == 429 || isRateLimitBody(raw.body)) {
            return AuthRejectKind.RATE_LIMIT
        }
        if (loc.contains("/challenge") ||
            loc.contains("/checkpoint") ||
            loc.contains("/consent") ||
            loc.contains("/two_factor") ||
            raw.body.contains("challenge_required", true) ||
            raw.body.contains("checkpoint_required", true) ||
            raw.body.contains("consent_required", true) ||
            raw.body.contains("two_factor_required", true)
        ) {
            return AuthRejectKind.CHALLENGE
        }
        if (raw.statusCode == 403 && (raw.body.contains("csrf", true) || (!raw.body.contains("login_required", true) && !raw.body.contains("\"require_login\":true", true) && !hasDeletedCookie && !loc.contains("/accounts/login")))) {
            return AuthRejectKind.CSRF_ERROR
        }
        if (hasDeletedCookie || loc.contains("/accounts/login")) {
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

    private fun detectAuthRejection(raw: HttpRawResponse): AuthRejectKind = classifyAuthResponse(raw)

    private fun parseSetCookiePairs(setCookies: List<String>): Map<String, String> {
        val pairs = LinkedHashMap<String, String>()
        for (sc in setCookies) {
            val kv = sc.substringBefore(';').trim()
            val eq = kv.indexOf('=')
            if (eq > 0) {
                val k = kv.substring(0, eq).trim().lowercase()
                val v = kv.substring(eq + 1).trim().trim('"')
                if (v.isNotEmpty() && v.lowercase() != "deleted") {
                    pairs[k] = v
                }
            }
        }
        return pairs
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
            val pairs = parseSetCookiePairs(home.setCookies)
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

    private fun extractViewerUsernameFromHtml(html: String): String? {
        if (html.isBlank()) return null
        val patterns = listOf(
            Regex(""""viewer"\s*:\s*\{[^}]{0,400}"username"\s*:\s*"([A-Za-z0-9_.]{1,40})""""),
            Regex(""""username"\s*:\s*"([A-Za-z0-9_.]{1,40})"[^}]{0,260}"is_supervised_user""""),
            Regex(""""PolarisViewer"[^}]{0,500}"username"\s*:\s*"([A-Za-z0-9_.]{1,40})""""),
        )
        for (p in patterns) {
            val hit = p.find(html)?.groupValues?.getOrNull(1)?.trim()
            if (!hit.isNullOrBlank() && !hit.equals("instagram", ignoreCase = true)) return hit
        }
        return null
    }

    internal suspend fun hydrateSession(session: InstagramSession): InstagramSession {
        if (session.csrfToken.isNotBlank() && session.extraCookie.contains("mid=", true)) return session
        val canon = canonicalSessionKey(session.sessionId)
        val cachedAuth = cacheMutex.withLock {
            authHydrationCache[canon]?.takeIf { TimeUtil.currentTimeMillis() - it.fetchedAt < ANON_COOKIE_TTL_MS }
        }
        if (cachedAuth != null) return cachedAuth.session

        // Ambil csrftoken & mid ASLI memakai cookie pengguna (bukan token anonim/sintetik "rk...").
        val authBoot = runCatchingNonCancel {
            KtorHttp.getRaw(
                "https://www.instagram.com/accounts/edit/",
                referer = "https://www.instagram.com/",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_WEB,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8",
                    "Cookie" to session.authCookieHeader(includeSyntheticCsrf = false),
                ),
                followRedirects = false,
            )
        }.getOrNull()
        val bootRej = authBoot?.let { classifyAuthResponse(it) } ?: AuthRejectKind.NONE
        if (bootRej == AuthRejectKind.EXPIRED || bootRej == AuthRejectKind.CHALLENGE) {
            markSessionAuthRejected(session, bootRej)
            return session
        }
        if (authBoot != null && bootRej == AuthRejectKind.NONE) {
            extractWebGraphTokensFromHtml(authBoot.body)?.let { toks ->
                cacheMutex.withLock { webTokensCache[canon] = toks }
            }
            val pairs = parseSetCookiePairs(authBoot.setCookies)
            val realCsrf = session.csrfToken.ifBlank { pairs["csrftoken"].orEmpty() }
            val extra = KtorHttp.mergeCookies(
                session.extraCookie,
                pairs["mid"]?.let { "mid=$it" },
                pairs["ig_did"]?.let { "ig_did=$it" },
                pairs["rur"]?.let { "rur=$it" },
            )
            if (realCsrf.isNotBlank() || extra.isNotBlank()) {
                val hydrated = session.copy(csrfToken = realCsrf, extraCookie = extra)
                if (realCsrf.isNotBlank()) {
                    cacheMutex.withLock {
                        authHydrationCache[canon] = AuthHydrationCacheEntry(hydrated, TimeUtil.currentTimeMillis())
                    }
                }
                return hydrated
            }
        }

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
    suspend fun verifySession(sessionCookie: String?): InstagramSessionStatus =
        verifySessionWithFetcher(sessionCookie) { url, referer, headers ->
            KtorHttp.getRaw(url, referer = referer, headers = headers, followRedirects = false)
        }

    suspend fun verifySessionWithFetcher(
        sessionCookie: String?,
        fetcher: suspend (url: String, referer: String?, headers: Map<String, String>) -> HttpRawResponse,
    ): InstagramSessionStatus {
        val rawTrimmed = sessionCookie?.trim().orEmpty()
        if (rawTrimmed.isBlank()) {
            return InstagramSessionStatus(false, message = "Session ID Instagram belum diisi.")
        }
        val parsed = parseSession(sessionCookie)
        diag("verifySession START ${describeSession(sessionCookie, parsed)}")
        if (parsed == null) {
            val looksLikeCsrfOnly = !rawTrimmed.contains(':') &&
                !rawTrimmed.contains("%3A", ignoreCase = true) &&
                !rawTrimmed.contains('=') &&
                !rawTrimmed.contains('\t') &&
                rawTrimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
                rawTrimmed.length in 16..64
            val msg = if (looksLikeCsrfOnly) {
                "Format tidak valid: nilai tersebut tampak seperti csrftoken (tanpa ID & ':' / '%3A'), bukan sessionid. Salin cookie sessionid dari instagram.com atau pakai Login Instagram."
            } else {
                "Format Session ID Instagram tidak dikenali. Pastikan menempel cookie sessionid yang valid."
            }
            return InstagramSessionStatus(false, message = msg)
        }

        clearExpiredSessionCache(sessionCookie)

        suspend fun runProbeWithSession(baseSession: InstagramSession): InstagramSessionStatus {
            val editPageHeaders = mapOf(
                "User-Agent" to KtorHttp.UA_WEB,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7",
                "Cookie" to baseSession.authCookieHeader(includeSyntheticCsrf = false),
            )
            val editPageRes = runCatchingNonCancel {
                fetcher("https://www.instagram.com/accounts/edit/", "https://www.instagram.com/", editPageHeaders)
            }
            var hydrated = baseSession
            var editPageAuthenticated = false
            var htmlUsername: String? = null
            var lastNetworkFailure: Throwable? = editPageRes.exceptionOrNull()

            val editPage = editPageRes.getOrNull()
            if (editPage != null) {
                val scNames = editPage.setCookies.map { it.substringBefore('=') }
                diag(
                    "verifySession accounts_edit -> code=${editPage.statusCode} loc=${sanitizeLoc(editPage.location)} " +
                        "setCookies=$scNames bodyLen=${editPage.body.length}",
                )
                val pageKind = classifyAuthResponse(editPage)
                when (pageKind) {
                    AuthRejectKind.EXPIRED -> {
                        val alt = baseSession.withEncodedColons()
                        if (alt != null && baseSession == parsed) {
                            diag("verifySession retrying with URL-encoded %3A colon")
                            val altStatus = runProbeWithSession(alt)
                            if (altStatus.valid || !altStatus.expired) return altStatus
                        }
                        markSessionAuthRejected(parsed, AuthRejectKind.EXPIRED)
                        return InstagramSessionStatus(
                            valid = false,
                            expired = true,
                            message = "Session ID kedaluwarsa atau sudah logout dari Instagram. Silakan Login Instagram lagi.",
                        )
                    }
                    AuthRejectKind.CHALLENGE -> {
                        markSessionAuthRejected(parsed, AuthRejectKind.CHALLENGE)
                        return InstagramSessionStatus(
                            valid = false,
                            challengeRequired = true,
                            message = "Instagram meminta verifikasi keamanan (challenge / persetujuan akun). Buka instagram.com atau Login Instagram ulang.",
                        )
                    }
                    AuthRejectKind.RATE_LIMIT -> {
                        return InstagramSessionStatus(
                            valid = false,
                            rateLimited = true,
                            message = "Instagram membatasi sementara (rate limit / tunggu beberapa menit). Session belum tentu kedaluwarsa — coba tes lagi nanti.",
                        )
                    }
                    else -> {
                        val pageCookies = parseSetCookiePairs(editPage.setCookies)
                        val realCsrf = baseSession.csrfToken.ifBlank { pageCookies["csrftoken"].orEmpty() }
                        val extra = KtorHttp.mergeCookies(
                            baseSession.extraCookie,
                            pageCookies["mid"]?.let { "mid=$it" },
                            pageCookies["ig_did"]?.let { "ig_did=$it" },
                            pageCookies["rur"]?.let { "rur=$it" },
                        )
                        hydrated = baseSession.copy(csrfToken = realCsrf, extraCookie = extra)
                        htmlUsername = extractViewerUsernameFromHtml(editPage.body)
                        val looksLikeLoginWallHtml = editPage.body.contains("/accounts/login/", true) &&
                            htmlUsername == null &&
                            !editPage.body.contains("PolarisViewer", true) &&
                            !editPage.body.contains("viewerId", true)
                        editPageAuthenticated = editPage.isSuccessful && !looksLikeLoginWallHtml &&
                            (htmlUsername != null || editPage.body.contains("PolarisViewer", true) || editPage.body.contains("viewerId", true) || realCsrf.isNotBlank())
                        diag(
                            "verifySession hydrated: csrfSrc=${if (baseSession.csrfToken.isNotBlank()) "input" else if (realCsrf.isNotBlank()) "accountsEdit" else "syntheticRk"} " +
                                "hasMid=${hydrated.extraCookie.contains("mid=", true)} editAuth=$editPageAuthenticated htmlUser=$htmlUsername",
                        )
                    }
                }
            } else {
                diag("verifySession accounts_edit THROW ${lastNetworkFailure?.let { "${it::class.simpleName}: ${it.message?.take(80)}" }}")
            }

            if (hydrated.csrfToken.isBlank()) {
                hydrated = hydrateSession(hydrated)
            }

            val trayRes = runCatchingNonCancel {
                fetcher(
                    "https://www.instagram.com/api/v1/feed/reels_tray/",
                    "https://www.instagram.com/",
                    buildApiHeaders(hydrated, referer = "https://www.instagram.com/"),
                )
            }
            if (trayRes.isFailure) lastNetworkFailure = trayRes.exceptionOrNull()
            val trayRaw = trayRes.getOrNull()
            var trayRateLimited = false
            var trayCsrfError = false
            if (trayRaw != null) {
                val scNames = trayRaw.setCookies.map { it.substringBefore('=') }
                diag(
                    "verifySession reels_tray -> code=${trayRaw.statusCode} loc=${sanitizeLoc(trayRaw.location)} " +
                        "setCookies=$scNames ${jsonErrorHint(trayRaw.body)}",
                )
                if (trayRaw.isSuccessful && trayRaw.body.contains("\"tray\"")) {
                    cacheMutex.withLock {
                        trayCache = TrayCacheEntry(parsed.sessionId, trayRaw.body, TimeUtil.currentTimeMillis())
                        authHydrationCache[canonicalSessionKey(parsed.sessionId)] = AuthHydrationCacheEntry(hydrated, TimeUtil.currentTimeMillis())
                    }
                    // Opsional ambil username bila current_user tersedia (abaikan jika current_user kena 401/429 cooldown).
                    val uname = htmlUsername ?: runCatchingNonCancel {
                        val cu = fetcher(
                            "https://www.instagram.com/api/v1/accounts/current_user/?edit=true",
                            "https://www.instagram.com/accounts/edit/",
                            buildApiHeaders(hydrated, referer = "https://www.instagram.com/accounts/edit/"),
                        )
                        if (cu.isSuccessful) {
                            (json.parseToJsonElement(cu.body) as? JsonObject)
                                ?.get("user")?.let { it as? JsonObject }?.str("username")?.takeIf { it.isNotBlank() }
                        } else null
                    }.getOrNull()
                    return InstagramSessionStatus(
                        valid = true,
                        username = uname,
                        message = if (uname != null) "Session Instagram aktif (@$uname)." else "Session Instagram aktif dan terverifikasi.",
                    )
                }
                when (val trayRej = classifyAuthResponse(trayRaw)) {
                    AuthRejectKind.EXPIRED -> {
                        markSessionAuthRejected(parsed, AuthRejectKind.EXPIRED)
                        return InstagramSessionStatus(
                            valid = false,
                            expired = true,
                            message = "Session ID kedaluwarsa atau sudah logout dari Instagram. Silakan Login Instagram lagi.",
                        )
                    }
                    AuthRejectKind.CHALLENGE -> {
                        markSessionAuthRejected(parsed, AuthRejectKind.CHALLENGE)
                        return InstagramSessionStatus(
                            valid = false,
                            challengeRequired = true,
                            message = "Instagram meminta verifikasi keamanan (challenge). Masuk lewat browser lalu login ulang.",
                        )
                    }
                    AuthRejectKind.RATE_LIMIT -> trayRateLimited = true
                    AuthRejectKind.CSRF_ERROR -> trayCsrfError = true
                    AuthRejectKind.NONE -> Unit
                }
            } else {
                diag("verifySession reels_tray THROW ${trayRes.exceptionOrNull()?.let { "${it::class.simpleName}: ${it.message?.take(80)}" }}")
            }

            val cuRes = runCatchingNonCancel {
                fetcher(
                    "https://www.instagram.com/api/v1/accounts/current_user/?edit=true",
                    "https://www.instagram.com/accounts/edit/",
                    buildApiHeaders(hydrated, referer = "https://www.instagram.com/accounts/edit/"),
                )
            }
            if (cuRes.isFailure) lastNetworkFailure = cuRes.exceptionOrNull()
            val editCheck = cuRes.getOrNull()
            var cuRateLimited = false
            var cuCsrfError = false
            if (editCheck != null) {
                val scNames = editCheck.setCookies.map { it.substringBefore('=') }
                diag(
                    "verifySession current_user -> code=${editCheck.statusCode} loc=${sanitizeLoc(editCheck.location)} " +
                        "setCookies=$scNames ${jsonErrorHint(editCheck.body)}",
                )
                if (editCheck.isSuccessful) {
                    val root = runCatching { json.parseToJsonElement(editCheck.body) as? JsonObject }.getOrNull()
                    val userObj = root?.get("user") as? JsonObject
                    val uname = userObj?.str("username")?.takeIf { it.isNotBlank() } ?: htmlUsername
                    if (uname != null || root?.str("status") == "ok") {
                        cacheMutex.withLock {
                            authHydrationCache[canonicalSessionKey(parsed.sessionId)] = AuthHydrationCacheEntry(hydrated, TimeUtil.currentTimeMillis())
                        }
                        return InstagramSessionStatus(
                            valid = true,
                            username = uname,
                            message = if (uname != null) "Session Instagram aktif (@$uname)." else "Session Instagram aktif.",
                        )
                    }
                }
                when (classifyAuthResponse(editCheck)) {
                    AuthRejectKind.EXPIRED -> {
                        if (!editPageAuthenticated) {
                            markSessionAuthRejected(parsed, AuthRejectKind.EXPIRED)
                            return InstagramSessionStatus(
                                valid = false,
                                expired = true,
                                message = "Session ID kedaluwarsa atau sudah logout dari Instagram. Silakan Login Instagram lagi.",
                            )
                        }
                        diag("verifySession ignoring current_user 401 since accounts/edit authenticated user")
                    }
                    AuthRejectKind.CHALLENGE -> {
                        markSessionAuthRejected(parsed, AuthRejectKind.CHALLENGE)
                        return InstagramSessionStatus(
                            valid = false,
                            challengeRequired = true,
                            message = "Instagram meminta verifikasi keamanan (challenge). Masuk lewat browser lalu login ulang.",
                        )
                    }
                    AuthRejectKind.RATE_LIMIT -> cuRateLimited = true
                    AuthRejectKind.CSRF_ERROR -> cuCsrfError = true
                    AuthRejectKind.NONE -> Unit
                }
            } else {
                diag("verifySession current_user THROW ${cuRes.exceptionOrNull()?.let { "${it::class.simpleName}: ${it.message?.take(80)}" }}")
            }

            if (editPageAuthenticated) {
                return InstagramSessionStatus(
                    valid = true,
                    username = htmlUsername,
                    message = if (htmlUsername != null) {
                        "Session Instagram aktif (@$htmlUsername)."
                    } else {
                        "Session Instagram aktif (halaman akun terautentikasi)."
                    },
                )
            }
            if (trayRateLimited || cuRateLimited) {
                return InstagramSessionStatus(
                    valid = false,
                    rateLimited = true,
                    message = "Instagram sedang membatasi permintaan (rate limit / tunggu beberapa menit). Status sesi belum bisa dipastikan — tidak ditandai kedaluwarsa.",
                )
            }
            if (trayCsrfError || cuCsrfError) {
                return InstagramSessionStatus(
                    valid = false,
                    csrfError = true,
                    message = "Server Instagram menolak header CSRF/permintaan (HTTP 403). Gunakan Login Instagram atau tempel cookie lengkap (sessionid + csrftoken).",
                )
            }
            if (editPage == null && trayRaw == null && editCheck == null) {
                return InstagramSessionStatus(
                    valid = false,
                    networkError = true,
                    message = "Gagal menghubungi Instagram (timeout atau gangguan jaringan). Session tetap disimpan — coba tes lagi nanti.",
                )
            }
            return InstagramSessionStatus(
                valid = false,
                networkError = true,
                message = "Respons server Instagram tidak menentu saat verifikasi. Status belum pasti — coba tes lagi beberapa saat.",
            )
        }

        return runProbeWithSession(parsed)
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

    internal fun extractRedirectTargetFromLoginUrl(url: String): String? {
        if (!url.contains("/accounts/login", ignoreCase = true)) return null
        val rawNext = Regex("""[?&]next=([^&#]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        var decoded = TextCodec.decodeUrlParam(rawNext).trim()
        if (decoded.startsWith("%2F", ignoreCase = true) || decoded.startsWith("https%3A", ignoreCase = true)) {
            decoded = TextCodec.decodeUrlParam(decoded).trim()
        }
        val resolved = TextCodec.resolveUri("https://www.instagram.com/", decoded)
        if (shortcodeFrom(resolved) == null && !STORY_URL_REGEX.containsMatchIn(resolved)) return null
        return resolved.substringBefore("?igsh=").substringBefore("&igsh=").ifBlank { resolved }
    }

    internal fun extractCanonicalPostUrlFromHtml(html: String): String? {
        if (html.isBlank()) return null
        val unescaped = html.replace("\\u0026", "&").replace("\\/", "/")
        val candidates = buildList {
            Regex("""<link[^>]+rel=["']canonical["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            Regex("""<link[^>]+href=["']([^"']+)["'][^>]+rel=["']canonical["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)?.let { add(it) }
            TextCodec.extractMetaContent(html, "og:url")?.let { add(it) }
            for (m in Regex(""""(?:canonical_url|permalink)"\s*:\s*"([^"]+)"""").findAll(unescaped)) {
                add(m.groupValues[1])
            }
            for (m in Regex("""https?://(?:www\.|m\.)?instagram\.com/(?:p|reel|reels|tv)/[A-Za-z0-9_-]{5,32}/?""", RegexOption.IGNORE_CASE).findAll(unescaped)) {
                add(m.value)
            }
        }
        for (rawCand in candidates) {
            val decoded = XmlParser.decodeXmlEntities(rawCand).trim()
            if (decoded.isBlank() || decoded.contains("/accounts/login", ignoreCase = true)) continue
            val resolved = TextCodec.resolveUri("https://www.instagram.com/", decoded)
            if (shortcodeFrom(resolved) != null || STORY_URL_REGEX.containsMatchIn(resolved)) {
                return resolved.substringBefore("?igsh=").substringBefore("&igsh=").ifBlank { resolved }
            }
        }
        return null
    }

    private suspend fun resolveRedirectUrlClean(startUrl: String): String? {
        extractRedirectTargetFromLoginUrl(startUrl)?.let { return it }
        var bestFallback: String? = null
        val uas = listOf(CRAWLER_UA, KtorHttp.UA_GOOGLEBOT_MOBILE, KtorHttp.UA_MOBILE, KtorHttp.UA_WEB)
        for (ua in uas) {
            var currentUrl = startUrl
            for (hop in 0 until 6) {
                val res = runCatchingNonCancel {
                    KtorHttp.getRaw(
                        currentUrl,
                        referer = "https://www.instagram.com/",
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                            "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8",
                        ),
                        followRedirects = false,
                    )
                }.getOrNull() ?: break
                val loc = res.location.trim()
                if (res.statusCode in setOf(301, 302, 303, 307, 308) && loc.isNotBlank()) {
                    val nextUrl = TextCodec.resolveUri(currentUrl, loc)
                    if (nextUrl.contains("/accounts/login", ignoreCase = true)) {
                        extractRedirectTargetFromLoginUrl(nextUrl)?.let { return it }
                        break
                    }
                    currentUrl = nextUrl
                    if (isInstagramUrl(currentUrl)) {
                        bestFallback = currentUrl.substringBefore("?igsh=").substringBefore("&igsh=")
                    }
                    if (shortcodeFrom(currentUrl) != null || STORY_URL_REGEX.containsMatchIn(currentUrl)) {
                        return currentUrl.substringBefore("?igsh=").substringBefore("&igsh=")
                    }
                    continue
                }
                if (res.isSuccessful && res.body.isNotBlank()) {
                    extractCanonicalPostUrlFromHtml(res.body)?.let { return it }
                }
                break
            }
        }
        return bestFallback
    }

    fun parseSession(rawCookie: String?): InstagramSession? {
        var raw = rawCookie?.trim().orEmpty()
        if (raw.isBlank()) return null
        fun unwrapOuterQuotes(s: String): String {
            var cur = s.trim()
            while ((cur.startsWith("\"") && cur.endsWith("\"") && cur.length >= 2) ||
                (cur.startsWith("'") && cur.endsWith("'") && cur.length >= 2)
            ) {
                cur = cur.substring(1, cur.length - 1).trim()
            }
            return cur
        }
        raw = unwrapOuterQuotes(raw)
        if (raw.startsWith("cookie:", ignoreCase = true)) {
            raw = raw.substringAfter(':').trim()
        }
        raw = unwrapOuterQuotes(raw).trimEnd(';').trim()
        if (raw.isBlank()) return null

        val lines = raw.lines().map { it.trim() }.filter { it.isNotBlank() }
        val pairs: Map<String, String> = if (lines.any { it.contains('\t') }) {
            val map = LinkedHashMap<String, String>()
            val knownKeys = setOf("sessionid", "csrftoken", "ds_user_id", "mid", "ig_did", "rur", "datr", "ig_nrcb", "ps_l", "ps_n", "wd")
            for (line in lines) {
                val cols = line.split('\t').map { it.trim().trim('"', '\'') }.filter { it.isNotBlank() }
                if (cols.isEmpty()) continue
                val key = cols[0].lowercase()
                if (cols.size >= 2 && key in knownKeys) {
                    map[key] = cols[1].trimEnd(';')
                } else if (cols.size == 1 && (cols[0].contains(':') || cols[0].contains("%3A", true))) {
                    if (!map.containsKey("sessionid")) map["sessionid"] = cols[0].trimEnd(';')
                } else {
                    cols.firstOrNull { it.contains(':') || it.contains("%3A", ignoreCase = true) }?.let { cand ->
                        if (!map.containsKey("sessionid")) map["sessionid"] = cand.trimEnd(';')
                    }
                }
            }
            if (map.isEmpty() && raw.contains("=")) {
                KtorHttp.parseCookiePairs(raw).entries.associate { (k, v) -> k.lowercase() to v.trim().trim('"', '\'') }
            } else {
                map
            }
        } else if (raw.contains("=") || raw.contains(";") || lines.size > 1) {
            KtorHttp.parseCookiePairs(raw).entries.associate { (k, v) ->
                k.lowercase() to v.trim().trim('"', '\'')
            }
        } else {
            val cleanTok = raw.trim('"', '\'', ';', ' ')
            if (!cleanTok.contains(':') && !cleanTok.contains("%3A", ignoreCase = true)) {
                return null
            }
            mapOf("sessionid" to cleanTok)
        }
        val sessionId = pairs["sessionid"]?.trim()?.trim('"', '\'')?.trimEnd(';')?.trim().orEmpty()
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

    /** Menormalisasi tempelan cookie / sessionid untuk disimpan konsisten di SettingsStore. */
    fun normalizeSessionInput(rawCookie: String?): String {
        val trimmed = rawCookie?.trim().orEmpty()
        if (trimmed.isBlank()) return ""
        val parsed = parseSession(trimmed) ?: return trimmed
        return if (parsed.csrfToken.isNotBlank() || parsed.extraCookie.isNotBlank()) {
            KtorHttp.mergeCookies(
                "sessionid=${parsed.sessionId}",
                parsed.csrfToken.takeIf { it.isNotBlank() }?.let { "csrftoken=$it" },
                parsed.dsUserId.takeIf { it.isNotBlank() }?.let { "ds_user_id=$it" },
                parsed.extraCookie,
            )
        } else {
            parsed.sessionId
        }
    }

    fun buildApiHeaders(
        session: InstagramSession? = null,
        referer: String = "https://www.instagram.com/",
        useMobileAppUa: Boolean = false,
    ): Map<String, String> = buildMap {
        put("User-Agent", if (useMobileAppUa) IG_APP_UA else KtorHttp.UA_WEB)
        put("Accept", "*/*")
        put("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7")
        put("X-ASBD-ID", "129477")
        if (useMobileAppUa) {
            // Header API Android (i.instagram.com): jangan kirim Origin/Sec-Fetch same-origin agar tidak ditolak 403 CSRF.
            put("X-IG-App-ID", IG_ANDROID_APP_ID)
        } else {
            put("X-IG-App-ID", IG_WEB_APP_ID)
            put("X-IG-WWW-Claim", "0")
            put("X-Requested-With", "XMLHttpRequest")
            put("Origin", "https://www.instagram.com")
            put("Referer", referer)
            put("Sec-Fetch-Dest", "empty")
            put("Sec-Fetch-Mode", "cors")
            put("Sec-Fetch-Site", "same-origin")
        }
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
            val isMobileApiHost = baseUrl.contains("i.instagram.com", ignoreCase = true)
            val anonBoot = if (session == null && !isMobileApiHost) ensureAnonBootstrap() else null
            val headers = buildApiHeaders(session, useMobileAppUa = isMobileApiHost).toMutableMap()
            if (session == null && anonBoot != null) {
                val anonCookie = KtorHttp.mergeCookies(
                    anonBoot.csrfToken.takeIf { it.isNotBlank() }?.let { "csrftoken=$it" },
                    anonBoot.mid.takeIf { it.isNotBlank() }?.let { "mid=$it" },
                    anonBoot.igDid.takeIf { it.isNotBlank() }?.let { "ig_did=$it" },
                )
                if (anonCookie.isNotBlank()) headers["Cookie"] = anonCookie
                if (anonBoot.csrfToken.isNotBlank()) headers["X-CSRFToken"] = anonBoot.csrfToken
            }
            val raw = KtorHttp.getRaw(
                url,
                referer = "https://www.instagram.com/$handle/",
                headers = headers,
                followRedirects = false,
            )
            if (session != null) {
                val rej = detectAuthRejection(raw)
                diag("webProfReq(@$handle) ${baseUrl.substringAfter("://")} code=${raw.statusCode} rej=$rej loc=${sanitizeLoc(raw.location)} len=${raw.body.length}")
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

    private fun extractWebGraphTokensFromHtml(html: String): WebGraphTokens? {
        if (html.isBlank()) return null
        val dtsgPatterns = listOf(
            Regex(""""DTSGInitData"\s*,\s*\[\s*\]\s*,\s*\{"token"\s*:\s*"([^"]+)""""),
            Regex(""""DTSGInitialData"\s*,\s*\[\s*\]\s*,\s*\{"token"\s*:\s*"([^"]+)""""),
            Regex(""""dtsg"\s*:\s*\{[^}]*"token"\s*:\s*"([^"]+)""""),
            Regex("""name=["']fb_dtsg["']\s+value=["']([^"']+)["']"""),
        )
        val fbDtsg = dtsgPatterns.firstNotNullOfOrNull { it.find(html)?.groupValues?.getOrNull(1)?.trim() }
            ?.takeIf { it.isNotBlank() }
            .orEmpty()
        val lsd = Regex(""""LSD"\s*,\s*\[\s*\]\s*,\s*\{"token"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotBlank() }
            .orEmpty()
        if (fbDtsg.isBlank() && lsd.isBlank()) return null
        return WebGraphTokens(fbDtsg = fbDtsg, lsd = lsd, fetchedAt = TimeUtil.currentTimeMillis())
    }

    private fun computeJazoest(fbDtsg: String): String {
        if (fbDtsg.isBlank()) return ""
        val sum = fbDtsg.sumOf { it.code }
        return "2$sum"
    }

    private suspend fun ensureWebGraphTokens(session: InstagramSession): WebGraphTokens? {
        val canon = canonicalSessionKey(session.sessionId)
        val nowFast = TimeUtil.currentTimeMillis()
        val fast = cacheMutex.withLock {
            webTokensCache[canon]?.takeIf { nowFast - it.fetchedAt < ANON_COOKIE_TTL_MS && it.fbDtsg.isNotBlank() }
        }
        if (fast != null) return fast

        return webTokensFetchMutex.withLock {
            val now = TimeUtil.currentTimeMillis()
            val inside = cacheMutex.withLock {
                webTokensCache[canon]?.takeIf { now - it.fetchedAt < ANON_COOKIE_TTL_MS && it.fbDtsg.isNotBlank() }
            }
            if (inside != null) return@withLock inside

            var bestTokens: WebGraphTokens? = cacheMutex.withLock { webTokensCache[canon] }
            for (pageUrl in listOf("https://www.instagram.com/", "https://www.instagram.com/accounts/edit/")) {
                val raw = runCatchingNonCancel {
                    KtorHttp.getRaw(
                        pageUrl,
                        referer = "https://www.instagram.com/",
                        headers = mapOf(
                            "User-Agent" to KtorHttp.UA_WEB,
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                            "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8",
                            "Cookie" to session.cookieHeader(),
                        ),
                        followRedirects = false,
                    )
                }.getOrNull() ?: continue
                val rej = classifyAuthResponse(raw)
                if (rej == AuthRejectKind.EXPIRED || rej == AuthRejectKind.CHALLENGE) {
                    markSessionAuthRejected(session, rej)
                    return@withLock null
                }
                if (raw.isSuccessful && raw.body.isNotBlank()) {
                    val toks = extractWebGraphTokensFromHtml(raw.body)
                    diag("webTokens($pageUrl) hasDtsg=${!toks?.fbDtsg.isNullOrBlank()} hasLsd=${!toks?.lsd.isNullOrBlank()}")
                    if (toks != null) {
                        bestTokens = toks
                        if (toks.fbDtsg.isNotBlank()) break
                    }
                }
            }
            if (bestTokens != null) {
                cacheMutex.withLock { webTokensCache[canon] = bestTokens!! }
            }
            bestTokens
        }
    }

    internal suspend fun queryGraphQl(
        docId: String,
        variablesJson: String,
        session: InstagramSession?,
        referer: String = "https://www.instagram.com/",
        friendlyName: String? = null,
    ): String? {
        val hydrated = if (session != null) hydrateSession(session) else null
        val authTokens = if (hydrated != null) ensureWebGraphTokens(hydrated) else null
        if (hydrated != null && isSessionMarkedExpired(hydrated.sessionId)) return null
        val boot = if (hydrated == null) ensureAnonBootstrap() else null
        val lsdTok = authTokens?.lsd?.takeIf { it.isNotBlank() } ?: boot?.lsd.orEmpty()
        val fbDtsg = authTokens?.fbDtsg.orEmpty()
        val headers = buildMap {
            putAll(buildApiHeaders(hydrated, referer = referer))
            if (lsdTok.isNotBlank()) put("X-FB-LSD", lsdTok)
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
            put("av", hydrated?.dsUserId?.takeIf { it.isNotBlank() } ?: "0")
            put("__d", "www")
            put("__user", "0")
            put("__a", "1")
            put("fb_api_caller_class", "RelayModern")
            if (fbDtsg.isNotBlank()) {
                put("fb_dtsg", fbDtsg)
                put("jazoest", computeJazoest(fbDtsg))
            }
            if (lsdTok.isNotBlank()) put("lsd", lsdTok)
            put("variables", variablesJson)
            put("doc_id", docId)
            if (!friendlyName.isNullOrBlank()) put("fb_api_req_friendly_name", friendlyName)
        }
        val body = params.entries.joinToString("&") { (k, v) ->
            "${TextCodec.encodeUrlParam(k)}=${TextCodec.encodeUrlParam(v)}"
        }
        val raw = runCatchingNonCancel {
            KtorHttp.postRaw(
                "https://www.instagram.com/api/graphql",
                body = body,
                headers = headers,
                reqContentType = io.ktor.http.ContentType.Application.FormUrlEncoded,
                followRedirects = false,
            )
        }.getOrNull() ?: return null
        if (hydrated != null) {
            val rej = detectAuthRejection(raw)
            val snippet = raw.body.replace("\n", " ").take(120)
            diag("gql(${friendlyName ?: docId}) code=${raw.statusCode} rej=$rej loc=${sanitizeLoc(raw.location)} len=${raw.body.length} snip=$snippet")
            if (rej != AuthRejectKind.NONE) {
                markSessionAuthRejected(hydrated, rej)
                return null
            }
        }
        if (raw.body.trimStart().startsWith("<")) return null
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
                variablesJson = """{"enable_integrity_filters":true,"id":"$cachedUid","__relay_internal__pv__PolarisCASB976ProfileEnabledrelayprovider":false,"__relay_internal__pv__PolarisCannesGuardianExperienceEnabledrelayprovider":false,"__relay_internal__pv__PolarisDSA16EntrypointEnabledrelayprovider":false,"__relay_internal__pv__PolarisProfileInformTreatmentBannerEnabledrelayprovider":false,"__relay_internal__pv__PolarisProfileRingsGradientEnabledrelayprovider":false,"__relay_internal__pv__PolarisRepostsConsumptionEnabledrelayprovider":false,"__relay_internal__pv__PolarisShortDramaEnabledrelayprovider":false,"__relay_internal__pv__PolarisWebSchoolsEnabledrelayprovider":false}""",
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
            variablesJson = """{"after":null,"before":null,"data":{"count":12,"include_reel_media_seen_timestamp":true,"include_relationship_info":true,"latest_besties_reel_media":true,"latest_reel_media":true},"first":null,"last":null,"username":"$clean","__relay_internal__pv__PolarisLinksInMediaEnabledrelayprovider":false,"__relay_internal__pv__PolarisMultiCaptionCarouselEnabledrelayprovider":false,"__relay_internal__pv__PolarisProductTagIndicatorEnabledrelayprovider":false,"__relay_internal__pv__PolarisReelsRecoDebugOverlayEnabledrelayprovider":false,"__relay_internal__pv__PolarisSEOIsCrawlerrelayprovider":false,"__relay_internal__pv__PolarisShortDramaEnabledrelayprovider":false,"__relay_internal__pv__PolarisThreadsStyleCommentsEnabledrelayprovider":false}""",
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
            val scriptStart = html.lastIndexOf("<script", idx, ignoreCase = true)
            val openTagEnd = if (scriptStart >= 0) html.indexOf('>', scriptStart) else -1
            if (openTagEnd < 0 || openTagEnd >= idx) {
                searchFrom = idx + marker.length
                continue
            }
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
        if (depth > 28) return null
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

    private suspend fun fetchHtmlFollowingPublicRedirects(
        startUrl: String,
        userAgent: String,
        cookieHeader: String? = null,
    ): HttpRawResponse? {
        var currentUrl = startUrl
        for (hop in 0 until 4) {
            val raw = KtorHttp.getRaw(
                currentUrl,
                referer = "https://www.instagram.com/",
                headers = buildMap {
                    put("User-Agent", userAgent)
                    put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    put("Accept-Language", "id-ID,id;q=0.9,en-US;q=0.8")
                    if (!cookieHeader.isNullOrBlank() && !currentUrl.contains("/embed")) {
                        put("Cookie", cookieHeader)
                    }
                },
                followRedirects = false,
            )
            val loc = raw.location.trim()
            if (raw.statusCode in setOf(301, 302, 303, 307, 308) && loc.isNotBlank()) {
                val nextUrl = TextCodec.resolveUri(currentUrl, loc)
                if (nextUrl.contains("/accounts/login", ignoreCase = true) || !isInstagramUrl(nextUrl)) return null
                currentUrl = nextUrl
                continue
            }
            return raw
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
                    val raw = fetchHtmlFollowingPublicRedirects(targetUrl, ua) ?: return@runCatchingNonCancel null
                    if (!raw.isSuccessful || raw.body.isBlank()) return@runCatchingNonCancel null
                    parseGooglebotShortcodeHtml(raw.body, shortcode)
                        ?: parsePostHtmlFallback(raw.body, shortcode)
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
        val nowFast = TimeUtil.currentTimeMillis()
        val fastCached = cacheMutex.withLock {
            trayCache?.takeIf { it.sessionId == session.sessionId && nowFast - it.fetchedAt < REELS_TRAY_TTL_MS }
        }
        if (fastCached != null) return fastCached.body
        if (nowFast < trayRateLimitUntilMs) return null

        // Single-flight mutex agar pengecekan beberapa akun sekaligus tidak memicu badai 429 ke reels_tray.
        return trayFetchMutex.withLock {
            val now = TimeUtil.currentTimeMillis()
            val cachedInside = cacheMutex.withLock {
                trayCache?.takeIf { it.sessionId == session.sessionId && now - it.fetchedAt < REELS_TRAY_TTL_MS }
            }
            if (cachedInside != null) return@withLock cachedInside.body
            if (now < trayRateLimitUntilMs) return@withLock null

            val raw = runCatchingNonCancel {
                KtorHttp.getRaw(
                    "https://www.instagram.com/api/v1/feed/reels_tray/",
                    referer = "https://www.instagram.com/",
                    headers = buildApiHeaders(session),
                    followRedirects = false,
                )
            }.getOrNull() ?: return@withLock null
            val rej = detectAuthRejection(raw)
            diag("reelsTray code=${raw.statusCode} rej=$rej loc=${sanitizeLoc(raw.location)} len=${raw.body.length}")
            if (rej == AuthRejectKind.RATE_LIMIT) {
                trayRateLimitUntilMs = TimeUtil.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
                return@withLock null
            }
            if (rej != AuthRejectKind.NONE) {
                markSessionAuthRejected(session, rej)
                return@withLock null
            }
            if (raw.isSuccessful && raw.body.isNotBlank()) {
                cacheMutex.withLock {
                    trayCache = TrayCacheEntry(session.sessionId, raw.body, TimeUtil.currentTimeMillis())
                }
                return@withLock raw.body
            }
            null
        }
    }

    private suspend fun fetchStoriesForUser(
        cleanHandle: String,
        reelId: String,
        hydratedSession: InstagramSession,
        referer: String,
    ): List<PostRef> {
        return fetchStoriesForUserWithFetcher(
            cleanHandle = cleanHandle,
            reelId = reelId,
            hydratedSession = hydratedSession,
            referer = referer,
            checkTrayFirst = true,
        ) { url, ref, headers ->
            KtorHttp.getRaw(url, referer = ref, headers = headers, followRedirects = false)
        }
    }

    private suspend fun fetchStoriesViaGraphQl(
        cleanHandle: String,
        reelId: String,
        hydratedSession: InstagramSession,
        referer: String,
    ): List<PostRef>? {
        for ((sDocId, sFriendly, sVars) in listOf(
            Triple(
                DOC_STORIES_STANDALONE,
                "PolarisStoriesV3ReelPageStandaloneQuery",
                """{"media_id":null,"reel_ids_arr":["$reelId"],"__relay_internal__pv__PolarisCommunityNoteStoriesLabelEnabledrelayprovider":false}""",
            ),
            Triple(
                DOC_STORIES_GALLERY,
                "PolarisStoriesV3ReelPageGalleryQuery",
                """{"first":3,"last":2,"initial_reel_id":"$reelId","reel_ids":["$reelId"],"__relay_internal__pv__PolarisCommunityNoteStoriesLabelEnabledrelayprovider":false}""",
            ),
        )) {
            val gqlBody = queryGraphQl(
                docId = sDocId,
                variablesJson = sVars,
                session = hydratedSession,
                referer = referer,
                friendlyName = sFriendly,
            )
            if (!gqlBody.isNullOrBlank()) {
                val parsedGql = parseStoryItemsJson(gqlBody, cleanHandle, reelId)
                val gHint = if (parsedGql.isEmpty()) " snip=${gqlBody.replace("\n", " ").take(140)}" else ""
                diag("storyGql(@$cleanHandle,$sFriendly) len=${gqlBody.length} parsed=${parsedGql.size}$gHint")
                if (parsedGql.isNotEmpty()) return parsedGql
            }
            if (isSessionMarkedExpired(hydratedSession.sessionId)) return emptyList()
        }
        return null
    }

    suspend fun fetchStoriesForUserWithFetcher(
        cleanHandle: String,
        reelId: String,
        hydratedSession: InstagramSession,
        referer: String,
        checkTrayFirst: Boolean = false,
        fetcher: suspend (url: String, referer: String?, headers: Map<String, String>) -> HttpRawResponse,
    ): List<PostRef> {
        var trayChecked = false
        if (checkTrayFirst) {
            trayChecked = true
            val trayBody = fetchReelsTrayCached(hydratedSession)
            if (!trayBody.isNullOrBlank()) {
                val trayStories = parseStoryItemsJson(trayBody, cleanHandle, reelId)
                diag("storyTray(@$cleanHandle) preCheck len=${trayBody.length} parsed=${trayStories.size}")
                if (trayStories.isNotEmpty()) return trayStories
            }
            if (isSessionMarkedExpired(hydratedSession.sessionId)) return emptyList()
        }

        val preferGraphQlFirst = checkTrayFirst
        if (preferGraphQlFirst) {
            fetchStoriesViaGraphQl(cleanHandle, reelId, hydratedSession, referer)?.let { return it }
            if (isSessionMarkedExpired(hydratedSession.sessionId)) return emptyList()
        }

        val storyEndpoints = buildList {
            if (!checkTrayFirst || TimeUtil.currentTimeMillis() >= reelsMediaRateLimitUntilMs) {
                add("https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=$reelId" to false)
            }
            add("https://i.instagram.com/api/v1/feed/user/$reelId/story/" to true)
            add("https://www.instagram.com/api/v1/feed/user/$reelId/story/" to false)
        }
        for ((storyUrl, useMobUa) in storyEndpoints) {
            val raw = runCatchingNonCancel {
                fetcher(
                    storyUrl,
                    referer,
                    buildApiHeaders(hydratedSession, referer = referer, useMobileAppUa = useMobUa),
                )
            }.getOrNull() ?: continue
            val rej = detectAuthRejection(raw)
            if (rej != AuthRejectKind.NONE) {
                if (rej == AuthRejectKind.RATE_LIMIT && storyUrl.contains("reels_media")) {
                    reelsMediaRateLimitUntilMs = TimeUtil.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
                }
                markSessionAuthRejected(hydratedSession, rej)
                diag("story(@$cleanHandle) authRejected=$rej code=${raw.statusCode} ${storyUrl.substringBefore('?').substringAfter(".com")}")
                if (rej == AuthRejectKind.EXPIRED || rej == AuthRejectKind.CHALLENGE) {
                    return emptyList()
                }
                continue
            }
            val parsed = if (raw.isSuccessful && raw.body.isNotBlank()) {
                parseStoryItemsJson(raw.body, cleanHandle, reelId)
            } else {
                emptyList()
            }
            val extraHint = if (raw.isSuccessful && parsed.isEmpty()) {
                val obj = runCatching { json.parseToJsonElement(raw.body) as? JsonObject }.getOrNull()
                val rootKeys = obj?.keys?.joinToString(",").orEmpty()
                val msg = obj?.str("message").orEmpty().take(50)
                " len=${raw.body.length} keys=[$rootKeys] msg=$msg"
            } else ""
            diag("story(@$cleanHandle) ${storyUrl.substringBefore('?').substringAfter(".com")} -> code=${raw.statusCode} parsed=${parsed.size}$extraHint")
            if (parsed.isNotEmpty()) return parsed
        }

        if (!preferGraphQlFirst) {
            fetchStoriesViaGraphQl(cleanHandle, reelId, hydratedSession, referer)?.let { return it }
        }
        if (isSessionMarkedExpired(hydratedSession.sessionId)) return emptyList()

        if (!trayChecked) {
            val trayBody = fetchReelsTrayCached(hydratedSession)
            if (!trayBody.isNullOrBlank()) {
                val trayStories = parseStoryItemsJson(trayBody, cleanHandle, reelId)
                diag("storyTray(@$cleanHandle) len=${trayBody.length} parsed=${trayStories.size}")
                if (trayStories.isNotEmpty()) return trayStories
            }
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

        // 2. Jalur terautentikasi (post terbaru, carousel, Reels, akun privat, & Story)
        // Jangan lewati jalur terautentikasi hanya karena /embed/ mengembalikan item grid lama!
        val activeSession = if (session != null && !isSessionMarkedExpired(sessionCookie)) {
            hydrateSession(session)
        } else null

        fun mergePost(ref: PostRef) {
            val existing = collected[ref.id]
            if (existing == null || (ref.mediaUrls.isNotEmpty() && (existing.mediaUrls.isEmpty() || ref.createdAt >= existing.createdAt))) {
                collected[ref.id] = ref
            }
        }

        if (userId.isNullOrBlank()) userId = resolveUserId(clean, activeSession)
        diag("fetchRecentMedia(@$clean) resolvedUid=$userId preFeedCollected=${collected.size}")

        if (activeSession != null && !isSessionMarkedExpired(sessionCookie)) {
            var authFeedCount = 0
            // 2a. Jalur GraphQL terautentikasi (paling andal di Web saat ini -> timeline + Reels).
            val gqlProfile = fetchProfileViaGraphQl(clean, activeSession)
            diag("gqlProfile(@$clean) uid=${gqlProfile?.userId} posts=${gqlProfile?.timelinePosts?.size ?: 0}")
            if (gqlProfile != null) {
                if (!gqlProfile.userId.isNullOrBlank()) userId = gqlProfile.userId
                for (p in gqlProfile.timelinePosts) mergePost(p)
                authFeedCount += gqlProfile.timelinePosts.size
            }

            // 2b. Fallback ke REST userFeed hanya jika GraphQL gagal / kosong.
            if (authFeedCount == 0 && !userId.isNullOrBlank() && TimeUtil.currentTimeMillis() >= feedApiRateLimitUntilMs && !isSessionMarkedExpired(sessionCookie)) {
                val countParam = limit.coerceIn(5, 25)
                for ((feedUrl, mobUa) in listOf(
                    "https://www.instagram.com/api/v1/feed/user/$userId/?count=$countParam" to false,
                    "https://i.instagram.com/api/v1/feed/user/$userId/?count=$countParam" to true,
                )) {
                    var gotFeedItems = false
                    runCatchingNonCancel {
                        val raw = KtorHttp.getRaw(
                            feedUrl,
                            referer = "https://www.instagram.com/$clean/",
                            headers = buildApiHeaders(activeSession, useMobileAppUa = mobUa),
                            followRedirects = false,
                        )
                        val rej = detectAuthRejection(raw)
                        if (rej != AuthRejectKind.NONE) {
                            if (rej == AuthRejectKind.RATE_LIMIT) {
                                feedApiRateLimitUntilMs = TimeUtil.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
                            }
                            markSessionAuthRejected(activeSession, rej)
                            diag("userFeed(@$clean) mob=$mobUa code=${raw.statusCode} rej=$rej")
                        } else if (raw.isSuccessful && raw.body.isNotBlank()) {
                            val items = parseFeedItemsJson(raw.body, clean)
                            diag("userFeed(@$clean) mob=$mobUa code=${raw.statusCode} items=${items.size}")
                            for (item in items) mergePost(item)
                            authFeedCount += items.size
                            gotFeedItems = items.isNotEmpty()
                        } else {
                            diag("userFeed(@$clean) mob=$mobUa code=${raw.statusCode} bodyLen=${raw.body.length}")
                        }
                    }
                    if (gotFeedItems || isSessionMarkedExpired(sessionCookie)) break
                }
            }

            if (authFeedCount == 0 && !isSessionMarkedExpired(sessionCookie)) {
                for (base in listOf("https://www.instagram.com", "https://i.instagram.com")) {
                    val prof = fetchWebProfileInfo(clean, base, activeSession)
                    diag("webProfile(@$clean) ${base.substringAfter("://")} uid=${prof.userId} priv=${prof.isPrivate} posts=${prof.timelinePosts.size} loginReq=${prof.loginRequired}")
                    if (!prof.userId.isNullOrBlank()) userId = prof.userId
                    for (p in prof.timelinePosts) mergePost(p)
                    authFeedCount += prof.timelinePosts.size
                    if (authFeedCount > 0 || isSessionMarkedExpired(sessionCookie)) break
                }
            }

            if (!userId.isNullOrBlank() && authFeedCount == 0 && !isSessionMarkedExpired(sessionCookie)) {
                val gqlClips = queryGraphQl(
                    docId = DOC_CLIPS_PAGINATION,
                    variablesJson = """{"after":null,"before":null,"data":{"include_feed_video":true,"page_size":12,"target_user_id":"$userId"},"first":null,"last":null,"__relay_internal__pv__PolarisLinksInMediaEnabledrelayprovider":false,"__relay_internal__pv__PolarisProductTagIndicatorEnabledrelayprovider":false,"__relay_internal__pv__PolarisReelsRecoDebugOverlayEnabledrelayprovider":false,"__relay_internal__pv__PolarisShortDramaEnabledrelayprovider":false,"__relay_internal__pv__PolarisThreadsStyleCommentsEnabledrelayprovider":false}""",
                    session = activeSession,
                    referer = "https://www.instagram.com/$clean/reels/",
                    friendlyName = "PolarisClipsTabRootPaginationQuery",
                )
                if (!gqlClips.isNullOrBlank()) {
                    val clips = parseFeedItemsJson(gqlClips, clean)
                    diag("clipsGql(@$clean) bodyLen=${gqlClips.length} items=${clips.size}")
                    for (clip in clips) mergePost(clip)
                }
            }

            if (!userId.isNullOrBlank() && !isSessionMarkedExpired(sessionCookie)) {
                val stories = fetchStoriesForUser(clean, userId, activeSession, "https://www.instagram.com/stories/$clean/")
                for (st in stories) mergePost(st)
            }
        }

        if (collected.isEmpty()) {
            val anonProf = fetchWebProfileInfo(clean, "https://www.instagram.com", null)
            diag("anonWebProfile(@$clean) uid=${anonProf.userId} posts=${anonProf.timelinePosts.size} loginReq=${anonProf.loginRequired}")
            if (!anonProf.userId.isNullOrBlank()) userId = anonProf.userId
            for (p in anonProf.timelinePosts) {
                val finalRef = if (p.mediaUrls.isEmpty()) {
                    val enriched = fetchPostGooglebotWebInfo("", p.id)
                    if (enriched != null && enriched.mediaUrls.isNotEmpty()) {
                        p.copy(
                            caption = enriched.caption.ifBlank { p.caption },
                            mediaUrls = enriched.mediaUrls,
                            isPhoto = enriched.extension == "jpg",
                        )
                    } else p
                } else p
                mergePost(finalRef)
            }
        }

        return collected.values.sortedByDescending { it.createdAt }.take(limit)
    }

    /**
     * Memindai seluruh postingan Feed, Reels/Video, Carousel, dan Story aktif Instagram
     * halaman demi halaman (dengan sesi login untuk arsip penuh & akun privat, atau fallback publik).
     */
    suspend fun fetchAllMediaPostsPaged(
        handle: String,
        sessionCookie: String? = null,
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, page: MediaArchivePage) -> Unit,
    ): BulkArchiveFetchSummary {
        val clean = normalizeHandle(handle)
        if (clean.isBlank()) throw PlatformException("Username Instagram tidak boleh kosong.")
        val session = parseSession(sessionCookie)
        val activeSession = if (session != null && !isSessionMarkedExpired(sessionCookie)) {
            hydrateSession(session)
        } else null

        val seenIds = HashSet<String>()
        val seenCursors = HashSet<String>()
        var pagesFetched = 0
        var totalPosts = 0
        var exhausted = false
        var partialError: String? = null
        var feedFound = false
        var source = if (activeSession != null) "ig-graphql" else "ig-public"

        var userId = cacheMutex.withLock { userIdCache[clean.lowercase()] }
        var embedBackup: EmbedProfileOutcome? = null

        if (userId.isNullOrBlank()) {
            embedBackup = fetchEmbedProfile(clean)
            embedBackup?.userId?.takeIf { it.isNotBlank() }?.let { userId = it }
        }
        if (userId.isNullOrBlank() && activeSession != null && !isSessionMarkedExpired(sessionCookie)) {
            userId = resolveUserId(clean, activeSession)
        }

        // 1. Story aktif 24 jam (bila sesi tersedia & userId ditemukan)
        if (activeSession != null && !userId.isNullOrBlank() && !isSessionMarkedExpired(sessionCookie) && !shouldStop()) {
            val stories = runCatchingNonCancel {
                fetchStoriesForUser(clean, userId!!, activeSession, "https://www.instagram.com/stories/$clean/")
            }.getOrDefault(emptyList())
            val uniqueStories = stories.filter { seenIds.add("story_${it.id}") }
            if (uniqueStories.isNotEmpty()) {
                pagesFetched++
                totalPosts += uniqueStories.size
                onPage(pagesFetched, MediaArchivePage(uniqueStories, hasMore = true, rawItemCount = uniqueStories.size))
            }
        }

        // 2. Paginasi GraphQL Timeline Feed (PolarisProfilePostsQuery)
        if (activeSession != null && !isSessionMarkedExpired(sessionCookie) && !shouldStop()) {
            var afterCursor: String? = null
            var gqlPages = 0
            while (pagesFetched < maxPages && !shouldStop()) {
                val afterJson = afterCursor?.let { JsonPrimitive(it).toString() } ?: "null"
                val vars = """{"after":$afterJson,"before":null,"data":{"count":12,"include_reel_media_seen_timestamp":true,"include_relationship_info":true,"latest_besties_reel_media":true,"latest_reel_media":true},"first":null,"last":null,"username":"$clean","__relay_internal__pv__PolarisLinksInMediaEnabledrelayprovider":false,"__relay_internal__pv__PolarisMultiCaptionCarouselEnabledrelayprovider":false,"__relay_internal__pv__PolarisProductTagIndicatorEnabledrelayprovider":false,"__relay_internal__pv__PolarisReelsRecoDebugOverlayEnabledrelayprovider":false,"__relay_internal__pv__PolarisSEOIsCrawlerrelayprovider":false,"__relay_internal__pv__PolarisShortDramaEnabledrelayprovider":false,"__relay_internal__pv__PolarisThreadsStyleCommentsEnabledrelayprovider":false}"""
                var body: String? = null
                val delays = longArrayOf(0L, 1500L)
                for (attempt in delays.indices) {
                    if (delays[attempt] > 0L) delay(delays[attempt])
                    if (shouldStop() || isSessionMarkedExpired(sessionCookie)) break
                    body = queryGraphQl(
                        docId = DOC_PROFILE_POSTS,
                        variablesJson = vars,
                        session = activeSession,
                        referer = "https://www.instagram.com/$clean/",
                        friendlyName = "PolarisProfilePostsQuery",
                    )
                    if (!body.isNullOrBlank()) break
                }
                if (body.isNullOrBlank() || isSessionMarkedExpired(sessionCookie)) {
                    if (gqlPages > 0) partialError = "Pemindaian Feed IG berhenti sementara pada halaman ${gqlPages + 1}."
                    break
                }
                if (userId.isNullOrBlank()) {
                    val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
                    val ownerObj = root?.let { findFirstObjectWithKey(it, "username") }
                    if (ownerObj?.str("username").equals(clean, ignoreCase = true)) {
                        userId = ownerObj?.str("pk")?.ifBlank { ownerObj.str("id") }?.takeIf { it.isNotBlank() }
                        if (userId != null) cacheMutex.withLock { userIdCache[clean.lowercase()] = userId!! }
                    }
                }
                val page = parseFeedItemsPage(body, clean)
                if (page.rawItemCount == 0 && page.posts.isEmpty()) {
                    if (gqlPages > 0) exhausted = true
                    break
                }
                gqlPages++
                feedFound = true
                pagesFetched++
                val unique = page.posts.filter { seenIds.add(it.id) }
                totalPosts += unique.size
                onPage(pagesFetched, page.copy(posts = unique))

                val nextCur = page.nextCursor
                if (!page.hasMore || nextCur == null || !seenCursors.add("gql_$nextCur")) {
                    exhausted = true
                    break
                }
                afterCursor = nextCur
                delay(750L)
            }
        }

        // 3. Fallback REST Feed API (/api/v1/feed/user/$userId/) bila GraphQL feed belum menghasilkan item
        if (!feedFound && activeSession != null && !userId.isNullOrBlank() &&
            !isSessionMarkedExpired(sessionCookie) &&
            TimeUtil.currentTimeMillis() >= feedApiRateLimitUntilMs &&
            !shouldStop()
        ) {
            source = "ig-rest-feed"
            var nextMaxId: String? = null
            var restPages = 0
            while (pagesFetched < maxPages && !shouldStop()) {
                val maxIdParam = nextMaxId?.let { "&max_id=${TextCodec.encodeUrlParam(it)}" }.orEmpty()
                var page: MediaArchivePage? = null
                for ((baseUrl, mobUa) in listOf(
                    "https://www.instagram.com/api/v1/feed/user/$userId/?count=24$maxIdParam" to false,
                    "https://i.instagram.com/api/v1/feed/user/$userId/?count=24$maxIdParam" to true,
                )) {
                    val raw = runCatchingNonCancel {
                        KtorHttp.getRaw(
                            baseUrl,
                            referer = "https://www.instagram.com/$clean/",
                            headers = buildApiHeaders(activeSession, useMobileAppUa = mobUa),
                            followRedirects = false,
                        )
                    }.getOrNull() ?: continue
                    val rej = detectAuthRejection(raw)
                    if (rej != AuthRejectKind.NONE) {
                        if (rej == AuthRejectKind.RATE_LIMIT) {
                            feedApiRateLimitUntilMs = TimeUtil.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
                        }
                        markSessionAuthRejected(activeSession, rej)
                        break
                    }
                    if (raw.isSuccessful && raw.body.isNotBlank()) {
                        val candidate = parseFeedItemsPage(raw.body, clean)
                        if (candidate.posts.isNotEmpty() || candidate.rawItemCount > 0) {
                            page = candidate
                            break
                        }
                    }
                }
                if (page == null) {
                    if (restPages > 0) partialError = "Pemindaian REST Feed IG tertahan sementara."
                    break
                }
                restPages++
                feedFound = true
                pagesFetched++
                val unique = page.posts.filter { seenIds.add(it.id) }
                totalPosts += unique.size
                onPage(pagesFetched, page.copy(posts = unique))

                val nextCur = page.nextCursor
                if (!page.hasMore || nextCur == null || !seenCursors.add("rest_$nextCur")) {
                    exhausted = true
                    break
                }
                nextMaxId = nextCur
                delay(750L)
            }
        }

        // 4. Paginasi tab Reels (Clips) agar Reels-only yang tidak tampil di grid juga terunduh
        if (activeSession != null && !userId.isNullOrBlank() && !isSessionMarkedExpired(sessionCookie) &&
            pagesFetched < maxPages && !shouldStop()
        ) {
            var clipsCursor: String? = null
            var clipsExhausted = false
            while (pagesFetched < maxPages && !shouldStop() && !isSessionMarkedExpired(sessionCookie)) {
                val afterJson = clipsCursor?.let { JsonPrimitive(it).toString() } ?: "null"
                val vars = """{"after":$afterJson,"before":null,"data":{"include_feed_video":true,"page_size":12,"target_user_id":"$userId"},"first":null,"last":null,"__relay_internal__pv__PolarisLinksInMediaEnabledrelayprovider":false,"__relay_internal__pv__PolarisProductTagIndicatorEnabledrelayprovider":false,"__relay_internal__pv__PolarisReelsRecoDebugOverlayEnabledrelayprovider":false,"__relay_internal__pv__PolarisShortDramaEnabledrelayprovider":false,"__relay_internal__pv__PolarisThreadsStyleCommentsEnabledrelayprovider":false}"""
                val gqlClips = queryGraphQl(
                    docId = DOC_CLIPS_PAGINATION,
                    variablesJson = vars,
                    session = activeSession,
                    referer = "https://www.instagram.com/$clean/reels/",
                    friendlyName = "PolarisClipsTabRootPaginationQuery",
                )
                if (gqlClips.isNullOrBlank() || isSessionMarkedExpired(sessionCookie)) break
                val page = parseFeedItemsPage(gqlClips, clean)
                if (page.rawItemCount == 0 && page.posts.isEmpty()) {
                    clipsExhausted = true
                    break
                }
                pagesFetched++
                val unique = page.posts.filter { seenIds.add(it.id) }
                totalPosts += unique.size
                if (unique.isNotEmpty()) {
                    onPage(pagesFetched, page.copy(posts = unique))
                }
                val nextCur = page.nextCursor
                if (!page.hasMore || nextCur == null || !seenCursors.add("clips_$nextCur")) {
                    clipsExhausted = true
                    break
                }
                clipsCursor = nextCur
                delay(750L)
            }
            if (feedFound && clipsExhausted) exhausted = true
        }

        // 5. Fallback publik (/embed/ + anonymous web_profile_info) bila belum ada Feed yang termuat
        if (!feedFound && !shouldStop()) {
            val embedOutcome = embedBackup ?: fetchEmbedProfile(clean)
            val publicRefs = mutableListOf<PostRef>()
            if (embedOutcome != null && embedOutcome.posts.isNotEmpty()) {
                for (item in embedOutcome.posts) {
                    val ref = if (item.needsVideoResolve) item.ref.copy(mediaUrls = emptyList()) else item.ref
                    if (seenIds.add(ref.id)) publicRefs.add(ref)
                }
            }
            if (publicRefs.isEmpty()) {
                val anonProf = fetchWebProfileInfo(clean, "https://www.instagram.com", null)
                if (!anonProf.userId.isNullOrBlank() && userId.isNullOrBlank()) userId = anonProf.userId
                for (ref in anonProf.timelinePosts) {
                    if (seenIds.add(ref.id)) publicRefs.add(ref)
                }
            }
            if (publicRefs.isNotEmpty()) {
                pagesFetched++
                totalPosts += publicRefs.size
                onPage(pagesFetched, MediaArchivePage(publicRefs, hasMore = false, rawItemCount = publicRefs.size))
                partialError = if (activeSession == null) {
                    "Tanpa Session IG aktif, hanya ${publicRefs.size} postingan publik terbaru yang tersedia. Login Instagram di Setelan untuk mengarsipkan seluruh Feed, Reels, & Story."
                } else null
            }
        }

        if (totalPosts == 0 && !shouldStop()) {
            val err = when {
                session != null && isSessionMarkedExpired(sessionCookie) ->
                    "Session ID Instagram kedaluwarsa atau logout. Perbarui lewat Login Instagram di Setelan."
                activeSession == null ->
                    "Gagal memuat postingan Instagram @$clean. Untuk akun privat, Story, dan arsip lengkap, Login Instagram di Setelan -> Lanjutan."
                else ->
                    "Tidak ada postingan foto/video ditemukan untuk Instagram @$clean."
            }
            throw PlatformException(err)
        }

        return BulkArchiveFetchSummary(
            pagesFetched = pagesFetched,
            totalMediaPosts = totalPosts,
            exhausted = exhausted,
            source = source,
            partialError = partialError,
        )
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

            var explicitOfflineBroadcast = false
            var webInfoAuthBlocked = false
            if (TimeUtil.currentTimeMillis() >= liveWebRateLimitUntilMs) {
                runCatchingNonCancel {
                    val raw = KtorHttp.getRaw(
                        "https://www.instagram.com/api/v1/live/web_info/?target_user_id=$userId",
                        referer = "https://www.instagram.com/$clean/live/",
                        headers = buildApiHeaders(activeSession),
                        followRedirects = false,
                    )
                    val rej = detectAuthRejection(raw)
                    if (rej != AuthRejectKind.NONE) {
                        if (rej == AuthRejectKind.RATE_LIMIT) {
                            liveWebRateLimitUntilMs = TimeUtil.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS
                        }
                        markSessionAuthRejected(activeSession, rej)
                        if (rej == AuthRejectKind.EXPIRED || rej == AuthRejectKind.CHALLENGE) {
                            webInfoAuthBlocked = true
                        }
                    } else if (raw.statusCode == 401 || raw.statusCode == 403 || raw.statusCode in 300..399) {
                        // Biarkan jatuh ke i.instagram.com mobile API
                    } else if (raw.isSuccessful) {
                        val root = json.parseToJsonElement(raw.body) as? JsonObject
                        if (root != null) {
                            val broadcastObj = (root["broadcast"] as? JsonObject) ?: root
                            parseBroadcastObject(broadcastObj, clean)?.let { if (it.live) return it }
                            val bStatus = broadcastObj.str("broadcast_status").lowercase()
                            if (bStatus in setOf("stopped", "interrupted", "hard_stop", "post_live")) {
                                explicitOfflineBroadcast = true
                            }
                        }
                    }
                }
            }
            if (explicitOfflineBroadcast || webInfoAuthBlocked || isSessionMarkedExpired(sessionCookie)) {
                return LiveStatus(false)
            }

            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(
                    "https://i.instagram.com/api/v1/users/$userId/info/",
                    referer = "https://www.instagram.com/$clean/",
                    headers = buildApiHeaders(activeSession, useMobileAppUa = true),
                    followRedirects = false,
                )
                val rej = detectAuthRejection(raw)
                if (rej != AuthRejectKind.NONE) {
                    markSessionAuthRejected(activeSession, rej)
                } else if (raw.isSuccessful) {
                    val userObj = (json.parseToJsonElement(raw.body) as? JsonObject)?.get("user") as? JsonObject
                    val broadcastId = userObj?.str("live_broadcast_id")?.takeIf { it.isNotBlank() && it != "0" }
                    if (!broadcastId.isNullOrBlank()) {
                        for ((liveInfoUrl, mobUa) in listOf(
                            "https://i.instagram.com/api/v1/live/$broadcastId/info/" to true,
                            "https://www.instagram.com/api/v1/live/$broadcastId/info/" to false,
                        )) {
                            val bRaw = KtorHttp.getRaw(
                                liveInfoUrl,
                                referer = "https://www.instagram.com/$clean/live/",
                                headers = buildApiHeaders(activeSession, useMobileAppUa = mobUa),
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
            for ((base, mobUa) in listOf("https://www.instagram.com" to false, "https://i.instagram.com" to false)) {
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
                    variablesJson = """{"shortcode":"$shortcode","fetch_tagged_user_count":null,"include_longform_landscape_cover":false,"__relay_internal__pv__PolarisAdDebugToolEnabledrelayprovider":false,"__relay_internal__pv__PolarisDSA16EntrypointEnabledrelayprovider":false,"__relay_internal__pv__PolarisLinksInMediaEnabledrelayprovider":false,"__relay_internal__pv__PolarisMultiCaptionCarouselEnabledrelayprovider":false,"__relay_internal__pv__PolarisProductTagIndicatorEnabledrelayprovider":false,"__relay_internal__pv__PolarisShortDramaEnabledrelayprovider":false,"__relay_internal__pv__PolarisThreadsStyleCommentsEnabledrelayprovider":false}""",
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

        val publicUrls = listOf(
            "https://www.instagram.com/p/$shortcode/embed/captioned/",
            "https://www.instagram.com/reel/$shortcode/",
            "https://www.instagram.com/p/$shortcode/",
        )
        for (targetUrl in publicUrls) {
            for (ua in listOf(CRAWLER_UA, KtorHttp.UA_EMBED, KtorHttp.UA_GOOGLEBOT_MOBILE, KtorHttp.UA_WEB)) {
                val parsed = runCatchingNonCancel {
                    val raw = fetchHtmlFollowingPublicRedirects(targetUrl, ua) ?: return@runCatchingNonCancel null
                    if (!raw.isSuccessful || raw.body.isBlank()) null
                    else parseGooglebotShortcodeHtml(raw.body, shortcode) ?: parsePostHtmlFallback(raw.body, shortcode)
                }.getOrNull()
                if (parsed != null && parsed.mediaUrls.isNotEmpty()) return parsed
            }
        }

        val htmlSession = if (!isSessionMarkedExpired(sessionCookie)) activeSession else null
        if (htmlSession != null) {
            for (targetUrl in listOf("https://www.instagram.com/reel/$shortcode/", "https://www.instagram.com/p/$shortcode/")) {
                val parsed = runCatchingNonCancel {
                    val raw = fetchHtmlFollowingPublicRedirects(targetUrl, KtorHttp.UA_WEB, htmlSession.cookieHeader())
                        ?: return@runCatchingNonCancel null
                    if (!raw.isSuccessful || raw.body.isBlank()) null
                    else parseGooglebotShortcodeHtml(raw.body, shortcode) ?: parsePostHtmlFallback(raw.body, shortcode)
                }.getOrNull()
                if (parsed != null && parsed.mediaUrls.isNotEmpty()) return parsed
            }
        }

        val hint = when {
            session == null ->
                "Tautan Instagram tidak dapat diakses secara publik (akun privat, postingan terhapus, atau dibatasi). Untuk akun privat/Story, login Instagram di Setelan -> Lanjutan."
            isSessionMarkedExpired(sessionCookie) ->
                "Postingan tidak tersedia di jalur publik dan Session ID Instagram kedaluwarsa. Perbarui sesi di Setelan -> Lanjutan bila perlu."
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
            for ((base, mobUa) in listOf("https://www.instagram.com" to false, "https://i.instagram.com" to false)) {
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

    fun parseFeedItemsJson(body: String, expectedHandle: String?): List<PostRef> =
        parseFeedItemsPage(body, expectedHandle).posts

    fun parseFeedItemsPage(body: String, expectedHandle: String?): MediaArchivePage {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return MediaArchivePage(emptyList())
        val dataObj = root["data"] as? JsonObject
        val clipsConn = dataObj?.get("xdt_api__v1__clips__user__connection_v2") as? JsonObject
        val feedConn = dataObj?.get("xdt_api__v1__feed__user_timeline_graphql_connection") as? JsonObject
        val edgeOwnerTimeline = ((dataObj?.get("user") as? JsonObject) ?: (root["user"] as? JsonObject))
            ?.get("edge_owner_to_timeline_media") as? JsonObject

        if (edgeOwnerTimeline != null && clipsConn == null && feedConn == null && root["items"] == null) {
            val edges = edgeOwnerTimeline["edges"] as? JsonArray ?: return MediaArchivePage(emptyList())
            val out = if (expectedHandle != null) {
                parseGraphTimelineEdges(edgeOwnerTimeline, expectedHandle)
            } else {
                edges.mapNotNull { el ->
                    val node = (el as? JsonObject)?.get("node") as? JsonObject ?: return@mapNotNull null
                    parseGraphMediaNode(node, null)?.ref
                }
            }
            val pageInfo = edgeOwnerTimeline["page_info"] as? JsonObject
            val hasNext = pageInfo?.bool("has_next_page") == true
            val endCur = pageInfo?.str("end_cursor")?.takeIf { it.isNotBlank() }
            return MediaArchivePage(
                posts = out.distinctBy { it.id },
                nextCursor = if (hasNext) endCur else null,
                hasMore = hasNext && endCur != null && edges.isNotEmpty(),
                rawItemCount = edges.size,
            )
        }

        val arr = (root["items"] as? JsonArray)
            ?: ((root["graphql"] as? JsonObject)?.get("shortcode_media")?.let { JsonArray(listOf(it)) })
            ?: (clipsConn?.get("edges") as? JsonArray)
            ?: (feedConn?.get("edges") as? JsonArray)
            ?: (dataObj?.get("xdt_shortcode_media")?.let { JsonArray(listOf(it)) })
            ?: (dataObj?.get("xdt_api__v1__media__shortcode__web_info") as? JsonObject)?.get("items") as? JsonArray
            ?: return MediaArchivePage(emptyList())

        val out = mutableListOf<PostRef>()
        for (el in arr) {
            val rawObj = el as? JsonObject ?: continue
            val item = (rawObj["media"] as? JsonObject) ?: (rawObj["node"] as? JsonObject)?.let { n ->
                (n["media"] as? JsonObject) ?: n
            } ?: rawObj
            parseApiMediaItem(item, expectedHandle, isStory = false)?.let { out.add(it) }
        }

        val connPageInfo = (feedConn?.get("page_info") as? JsonObject) ?: (clipsConn?.get("page_info") as? JsonObject)
        val pagingInfo = root["paging_info"] as? JsonObject
        val hasMoreConn = connPageInfo?.bool("has_next_page") == true
        val connCursor = connPageInfo?.str("end_cursor")?.takeIf { it.isNotBlank() }
        val hasMoreRest = root.bool("more_available") == true || pagingInfo?.bool("more_available") == true
        val restCursor = root.str("next_max_id").ifBlank { pagingInfo?.str("max_id").orEmpty() }.takeIf { it.isNotBlank() }

        val (hasMore, nextCursor) = when {
            connPageInfo != null -> (hasMoreConn && connCursor != null) to (if (hasMoreConn) connCursor else null)
            else -> (hasMoreRest && restCursor != null) to (if (hasMoreRest) restCursor else null)
        }
        return MediaArchivePage(
            posts = out.distinctBy { it.id },
            nextCursor = nextCursor,
            hasMore = hasMore && arr.isNotEmpty(),
            rawItemCount = arr.size,
        )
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
            ?: (root["reel"] as? JsonObject)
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

        return PostRef(keyId, caption, createdAtMs, isStory, !hasVideo, MediaUrlUtil.dedupeMediaUrls(urls))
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
        val isTruncatedSidecar = node.str("__typename") == "GraphSidecar" && sidecar.isNullOrEmpty()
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
            } else if (hasVideo || isTruncatedSidecar) {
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

    private fun isLikelyMediaCdnUrl(url: String): Boolean {
        if (!url.startsWith("http", ignoreCase = true)) return false
        val lower = url.lowercase()
        if (lower.contains("/rsrc.php") ||
            lower.contains("static.cdninstagram.com/rsrc") ||
            lower.contains("/images/ico/") ||
            lower.contains("favicon")
        ) return false
        return true
    }

    private fun pickBestVersionUrlFromJsonArray(arrayText: String): String? {
        val arr = runCatching { json.parseToJsonElement(arrayText) as? JsonArray }.getOrNull() ?: return null
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val url = obj.str("url").takeIf { isLikelyMediaCdnUrl(it) } ?: return@mapNotNull null
            val w = obj.long("width") ?: 0L
            val h = obj.long("height") ?: 0L
            url to (w * h)
        }.maxByOrNull { it.second }?.first
    }

    fun parsePostHtmlFallback(html: String, shortcode: String): ResolvedMedia? {
        if (html.isBlank()) return null
        val urls = mutableListOf<String>()
        var hasVideo = false
        val unescapedHtml = html.replace("\\u0026", "&").replace("\\/", "/")

        for (m in Regex(""""video_versions"\s*:\s*(\[[^\]]*\])""").findAll(unescapedHtml)) {
            val v = pickBestVersionUrlFromJsonArray(m.groupValues[1])
                ?.let { XmlParser.decodeXmlEntities(it) }
                ?: continue
            if (!urls.contains(v)) {
                urls.add(v)
                hasVideo = true
            }
        }
        for (m in Regex(""""video_url"\s*:\s*"(https?://[^"]+)"""").findAll(unescapedHtml)) {
            val v = XmlParser.decodeXmlEntities(m.groupValues[1])
            if (isLikelyMediaCdnUrl(v) && !urls.contains(v)) {
                urls.add(v)
                hasVideo = true
            }
        }
        if (urls.isEmpty()) {
            TextCodec.extractMetaContent(html, "og:video")
                ?.takeIf { isLikelyMediaCdnUrl(it) }
                ?.let {
                    urls.add(it)
                    hasVideo = true
                }
        }
        if (urls.isEmpty()) {
            for (m in Regex(""""image_versions2"\s*:\s*\{\s*"candidates"\s*:\s*(\[[^\]]*\])""").findAll(unescapedHtml)) {
                val img = pickBestVersionUrlFromJsonArray(m.groupValues[1])
                    ?.let { XmlParser.decodeXmlEntities(it) }
                    ?: continue
                if (!urls.contains(img)) urls.add(img)
            }
        }
        if (urls.isEmpty()) {
            for (m in Regex(""""display_url"\s*:\s*"(https?://[^"]+)"""").findAll(unescapedHtml)) {
                val img = XmlParser.decodeXmlEntities(m.groupValues[1])
                if (isLikelyMediaCdnUrl(img) && !urls.contains(img)) urls.add(img)
            }
        }
        if (urls.isEmpty()) {
            Regex("""<img[^>]+class="[^"]*EmbeddedMediaImage[^"]*"[^>]+src="(https?://[^"]+)"""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
                ?.let { XmlParser.decodeXmlEntities(it) }
                ?.takeIf { isLikelyMediaCdnUrl(it) }
                ?.let { urls.add(it) }
        }
        if (urls.isEmpty()) {
            TextCodec.extractMetaContent(html, "og:image")
                ?.takeIf { isLikelyMediaCdnUrl(it) }
                ?.let { urls.add(it) }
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
            .ifBlank { broadcast.str("dash_manifest") }
            .replace("\\u0026", "&")
            .replace("\\/", "/")
        val decodedStream = XmlParser.decodeXmlEntities(rawStreamUrl).trim()
        val streamUrl = decodedStream.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("<") }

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
        val availabilityStartMs = mpdEl.attr("availabilityStartTime").takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { Instant.parse(raw.trim()).toEpochMilliseconds() }.getOrNull()
        }
        val safeManifestBase = if (manifestUrl.trimStart().startsWith("<")) "https://www.instagram.com/" else manifestUrl
        val mpdBaseUrl = mpdEl.directChildText("BaseURL")?.let { TextCodec.resolveUri(safeManifestBase, it) } ?: safeManifestBase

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
                        buildSegmentsFromTemplate(
                            templateEl = repTemplate,
                            repId = repId,
                            bandwidth = bandwidth,
                            baseUrl = repBaseUrl,
                            isDynamic = isDynamic,
                            availabilityStartMs = availabilityStartMs,
                        )
                    } else if (repSegList != null) {
                        buildSegmentsFromList(repSegList, repBaseUrl)
                    } else if (repBaseUrl != safeManifestBase && !repBaseUrl.endsWith(".mpd", ignoreCase = true)) {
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
        isDynamic: Boolean = false,
        availabilityStartMs: Long? = null,
    ): DashTrackSegments {
        val initRaw = templateEl.attr("initialization")
        val mediaRaw = templateEl.attr("media")
        val startNumber = templateEl.attr("startNumber").toLongOrNull() ?: 1L
        val timescale = templateEl.attr("timescale").toLongOrNull()?.takeIf { it > 0L } ?: 1L
        val duration = templateEl.attr("duration").toLongOrNull()?.takeIf { it > 0L } ?: 0L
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
            val segDurMs = if (duration > 0L) (duration * 1000L) / timescale else 0L
            val numbers = if (isDynamic && segDurMs > 0L && availabilityStartMs != null) {
                val nowMs = TimeUtil.currentTimeMillis()
                val elapsedMs = (nowMs - availabilityStartMs).coerceAtLeast(0L)
                val liveIdx = startNumber + (elapsedMs / segDurMs)
                val firstIdx = (liveIdx - 3L).coerceAtLeast(startNumber)
                (firstIdx..liveIdx).toList()
            } else if (isDynamic) {
                (startNumber..(startNumber + 3L)).toList()
            } else {
                listOf(startNumber)
            }
            for (num in numbers) {
                val segRel = substituteTemplateVars(mediaRaw, repId, bandwidth, 0L, num)
                val fullUrl = TextCodec.resolveUri(baseUrl, segRel)
                segs.add(DashSegmentRef(fullUrl.substringBefore('?'), fullUrl))
            }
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
