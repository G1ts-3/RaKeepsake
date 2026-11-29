package id.rakeepsake.net

import android.net.Uri
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.round

/** Sesi login X/Twitter hasil parsing (`auth_token`, optional `ct0`, dan cookie tambahan). */
data class TwitterSession(
    val authToken: String,
    val ct0: String? = null,
    val extraCookie: String = "",
) {
    fun cookieHeader(activeCt0: String): String =
        Http.mergeCookies(extraCookie, "auth_token=$authToken", "ct0=$activeCt0")
}

/** Validasi akun Twitter/X melalui API publik FxTwitter, fallback RSS/guest, dan GraphQL terautentikasi. */
object TwitterAccount {
    fun check(handle: String, sessionCookie: String? = null): AccountCheck {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) throw PlatformException("Username Twitter / X tidak boleh kosong.")

        var notFoundSeen = false
        for (attempt in 0 until 2) {
            runCatching {
                val body = Http.getText("https://api.fxtwitter.com/$clean", referer = "https://x.com/")
                TwitterResolver.parseFxTwitterUser(body, clean)?.let { return it }
            }.onFailure { err ->
                if (err.message?.contains("404") == true) notFoundSeen = true
            }
            if (attempt == 0) runCatching { Thread.sleep(250) }
        }

        val session = TwitterResolver.parseTwitterSession(sessionCookie)
        if (session != null) {
            runCatching {
                TwitterResolver.fetchAuthenticatedUser(clean, session)?.let { return it }
            }.onFailure { err ->
                if (err.message?.contains("Session ID X/Twitter", ignoreCase = true) == true) {
                    throw PlatformException(err.message ?: "Session ID X/Twitter tidak valid atau kedaluwarsa.")
                }
            }
        }

        TwitterResolver.fetchRssChannelUser(clean)?.let { return it }
        TwitterResolver.fetchGuestUser(clean)?.let { return it }

        if (notFoundSeen) {
            throw PlatformException("Akun X/Twitter @$clean tidak ditemukan.")
        }
        throw PlatformException("Akun X/Twitter @$clean tidak ditemukan atau tidak dapat diakses.")
    }
}

/** Resolver postingan foto, video, dan GIF Twitter/X (publik + sesi X terautentikasi untuk akun privat). */
object TwitterResolver {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    internal const val X_WEB_BEARER =
        "Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"

    private const val OP_USER_BY_SCREEN_NAME = "UserByScreenName"
    private const val OP_USER_TWEETS = "UserTweets"
    private const val OP_TWEET_RESULT_BY_REST_ID = "TweetResultByRestId"

    // Query hash aktif X web (per Nov 2026); disegarkan otomatis bila X memutar bundle JS.
    private val queryIdCache = ConcurrentHashMap<String, String>(
        mapOf(
            OP_USER_BY_SCREEN_NAME to "Vs4wvILQLHuuofaxvQV6cA",
            OP_USER_TWEETS to "uSCBy-mrv3Uuka3VI-haoA",
            OP_TWEET_RESULT_BY_REST_ID to "-GMof_5oJA0AyqlzZpJS2w",
        ),
    )
    private val ct0Cache = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastQueryRefreshMs: Long = 0L

    private val TWITTER_HOSTS = setOf(
        "x.com",
        "www.x.com",
        "mobile.x.com",
        "twitter.com",
        "www.twitter.com",
        "mobile.twitter.com",
        "fxtwitter.com",
        "www.fxtwitter.com",
        "fixupx.com",
        "www.fixupx.com",
        "vxtwitter.com",
        "www.vxtwitter.com",
        "twittpr.com",
        "t.co",
    )

    private val STATUS_REGEX = Regex("""/(?:statuses|status)/(\d{5,25})""", RegexOption.IGNORE_CASE)
    private val HANDLE_FROM_URL_REGEX = Regex(
        """https?://(?:www\.|mobile\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx)\.com/([A-Za-z0-9_]{1,30})/status/\d+""",
        RegexOption.IGNORE_CASE,
    )
    private val HANDLE_FROM_PROFILE_URL_REGEX = Regex(
        """https?://(?:www\.|mobile\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx)\.com/([A-Za-z0-9_]{1,30})(?:[/?#]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val IMG_SRC_REGEX = Regex("""<img[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ENTRY_JS_REGEX = Regex("""https://abs\.twimg\.com/x-web/x-web/[A-Za-z0-9._-]+\.js""")
    private val ASSET_CHUNK_REGEX = Regex("""assets/[A-Za-z0-9._-]+\.js""")
    private val REL_CHUNK_REGEX = Regex("""[`"]\./([A-Za-z0-9_-]+\.js)[`"]""")
    private val GQL_QUERY_DEF_REGEX = Regex(
        """id\s*:\s*[`"']([A-Za-z0-9_-]{10,45})[`"'][^;]{0,160}?name\s*:\s*[`"']([A-Za-z0-9_]+)[`"']""",
    )
    private val RESERVED_PATHS = setOf(
        "home", "explore", "notifications", "messages", "search", "settings", "i", "intent", "compose", "hashtag",
    )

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

    /** Parse input user (`auth_token` mentah atau string cookie `auth_token=...; ct0=...`). */
    fun parseTwitterSession(raw: String?): TwitterSession? {
        if (raw.isNullOrBlank()) return null
        var cleaned = raw.trim()
        if (cleaned.startsWith("Cookie:", ignoreCase = true)) {
            cleaned = cleaned.substringAfter(':').trim()
        }
        cleaned = cleaned.trim('"', '\'')
        if (cleaned.isBlank()) return null

        if (!cleaned.contains('=') && !cleaned.contains(';')) {
            val token = cleaned.replace(Regex("\\s+"), "")
            return token.takeIf { it.isNotBlank() }?.let { TwitterSession(authToken = it) }
        }

        val pairs = Http.parseCookiePairs(cleaned)
        val authEntry = pairs.entries.firstOrNull { it.key.equals("auth_token", ignoreCase = true) }
            ?: return null
        val authToken = authEntry.value.trim()
        if (authToken.isBlank()) return null
        val ct0 = pairs.entries.firstOrNull { it.key.equals("ct0", ignoreCase = true) }?.value?.trim()
            ?.takeIf { it.isNotBlank() }
        val extras = pairs.entries
            .filter { !it.key.equals("auth_token", ignoreCase = true) && !it.key.equals("ct0", ignoreCase = true) }
            .joinToString("; ") { "${it.key}=${it.value}" }
        return TwitterSession(authToken = authToken, ct0 = ct0, extraCookie = extras)
    }

    fun isTwitterUrl(raw: String): Boolean {
        val url = extractUrl(raw)
        val host = runCatching { Uri.parse(url).host.orEmpty().lowercase() }.getOrDefault("")
        if (host.isNotBlank()) return host in TWITTER_HOSTS || host.endsWith(".twitter.com") || host.endsWith(".x.com")
        val lower = url.lowercase()
        return lower.contains("x.com/") || lower.contains("twitter.com/") ||
            lower.contains("fxtwitter.com/") || lower.contains("vxtwitter.com/") ||
            lower.contains("fixupx.com/") || lower.contains("t.co/")
    }

    /** Ekstrak tautan Twitter/X murni dari teks yang ditempel. */
    fun extractUrl(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'', '<', '>')
        val match = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
            .findAll(trimmed)
            .map { it.value.trimEnd('.', ',', ')', ']') }
            .firstOrNull { candidate ->
                val lower = candidate.lowercase()
                lower.contains("x.com/") || lower.contains("twitter.com/") ||
                    lower.contains("fxtwitter.com/") || lower.contains("vxtwitter.com/") ||
                    lower.contains("fixupx.com/") || lower.contains("t.co/")
            }
        return match ?: trimmed
    }

    fun normalize(raw: String): String {
        val url = extractUrl(raw)
        if (!url.contains("t.co/", ignoreCase = true)) return url
        return runCatching {
            Http.client.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", Http.UA_MOBILE)
                    .build(),
            ).execute().use { resp -> resp.request.url.toString() }
        }.getOrDefault(url)
    }

    fun tweetIdFrom(url: String): String? =
        STATUS_REGEX.find(url)?.groupValues?.getOrNull(1)

    fun extractAuthorHandle(url: String): String? {
        val fromStatus = HANDLE_FROM_URL_REGEX.find(url)?.groupValues?.getOrNull(1)
        if (!fromStatus.isNullOrBlank() && !fromStatus.equals("i", ignoreCase = true)) {
            return fromStatus
        }
        val fromProfile = HANDLE_FROM_PROFILE_URL_REGEX.find(url)?.groupValues?.getOrNull(1)
        return fromProfile?.takeIf { it.lowercase() !in RESERVED_PATHS }
    }

    internal fun upgradeAvatarUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return if (rawUrl.contains("pbs.twimg.com/profile_images/", ignoreCase = true)) {
            rawUrl.replace("_normal.", "_400x400.", ignoreCase = true)
                .replace("_200x200.", "_400x400.", ignoreCase = true)
        } else {
            rawUrl
        }
    }

    internal fun normalizePhotoOrigUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank() || !rawUrl.startsWith("http")) return null
        if (!rawUrl.contains("pbs.twimg.com/media/", ignoreCase = true)) return rawUrl
        return if (rawUrl.contains("name=")) rawUrl else "$rawUrl?name=orig"
    }

    internal fun parseFxTwitterUser(body: String, expectedHandle: String): AccountCheck? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val user = root["user"] as? JsonObject ?: return null
        val screenName = user["screen_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (screenName.isBlank()) return null
        if (!screenName.equals(expectedHandle, ignoreCase = true)) {
            return null
        }
        val displayName = user["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: screenName
        val avatar = upgradeAvatarUrl(user["avatar_url"]?.jsonPrimitive?.contentOrNull)
        return AccountCheck(screenName, displayName, avatar)
    }

    /** Parse respons JSON GraphQL `UserByScreenName` (x-web & klasik). */
    internal fun parseGraphQlUserByScreenName(body: String, expectedHandle: String): AccountCheck? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val data = root["data"] as? JsonObject ?: return null
        val result = (data["user_result_by_screen_name"] as? JsonObject)?.get("result") as? JsonObject
            ?: (data["user"] as? JsonObject)?.get("result") as? JsonObject
            ?: return null
        if (result["__typename"]?.jsonPrimitive?.contentOrNull == "UserUnavailable") return null

        val core = result["core"] as? JsonObject
        val legacy = result["legacy"] as? JsonObject
        val screenName = core?.get("screen_name")?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: legacy?.get("screen_name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (screenName.isBlank() || !screenName.equals(expectedHandle, ignoreCase = true)) return null

        val displayName = core?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: legacy?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: screenName
        val rawAvatar = (result["avatar"] as? JsonObject)?.get("image_url")?.jsonPrimitive?.contentOrNull
            ?: legacy?.get("profile_image_url_https")?.jsonPrimitive?.contentOrNull
        return AccountCheck(screenName, displayName, upgradeAvatarUrl(rawAvatar))
    }

    fun resolve(rawUrl: String, sessionCookie: String? = null): ResolvedMedia {
        val canonical = normalize(rawUrl)
        val tweetId = tweetIdFrom(canonical)
            ?: throw ResolveException("Tautan X/Twitter harus merujuk ke postingan (/status/...).")
        val screenName = extractAuthorHandle(canonical) ?: "i"

        val errors = mutableListOf<String>()

        runCatching {
            val apiUrl = "https://api.fxtwitter.com/$screenName/status/$tweetId"
            val body = Http.getText(apiUrl, referer = "https://x.com/")
            return parseFxTwitterTweet(body, tweetId)
        }.onFailure { errors.add("fxtwitter: ${it.message}") }

        runCatching {
            val token = syndicationToken(tweetId)
            val synUrl = "https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&token=$token"
            val body = Http.getText(synUrl, referer = "https://platform.twitter.com/")
            return parseSyndicationTweet(body, tweetId)
        }.onFailure { errors.add("syndication: ${it.message}") }

        val session = parseTwitterSession(sessionCookie)
        if (session != null) {
            runCatching {
                val body = callGraphQl(OP_TWEET_RESULT_BY_REST_ID, session, tweetDetailVars(tweetId, isLoggedIn = true))
                return parseTweetResultByRestId(body, tweetId)
            }.onFailure { errors.add("x-auth: ${it.message}") }
        }

        val combined = errors.joinToString(" | ")
        if (combined.contains("Session ID X/Twitter", ignoreCase = true)) {
            throw ResolveException("Session ID X/Twitter tidak valid atau kedaluwarsa. Perbarui Session ID X di Setelan.")
        }
        if (combined.contains("tidak memiliki media", ignoreCase = true)) {
            throw ResolveException("Postingan X/Twitter ini hanya berisi teks dan tidak memiliki foto maupun video.", unavailable = true)
        }
        if (combined.contains("HTTP 404", ignoreCase = true) || combined.contains("NOT_FOUND", ignoreCase = true)) {
            val hint = if (session == null) {
                " Jika akun ini privat, isi Session ID X di Setelan -> Pengaturan Mahir."
            } else {
                " Pastikan akun privat tersebut sudah disetujui follow oleh akun X Anda."
            }
            throw ResolveException("Postingan X/Twitter tidak ditemukan, dihapus, atau berasal dari akun privat.$hint", unavailable = true)
        }
        if (combined.contains("UnknownHost", ignoreCase = true) ||
            combined.contains("timeout", ignoreCase = true) ||
            combined.contains("Failed to connect", ignoreCase = true)
        ) {
            throw ResolveException("Gagal terhubung ke server X/Twitter. Periksa koneksi internet lalu coba lagi.")
        }
        throw ResolveException("Gagal mengambil media dari X/Twitter ($combined).")
    }

    /** Menghitung token resmi widget embed Twitter untuk endpoint syndication/tweet-result. */
    internal fun syndicationToken(tweetId: String): String {
        val idNum = tweetId.toDoubleOrNull() ?: return "4c"
        val raw = (idNum / 1e15) * Math.PI
        return round(raw * 1e6).toLong().toString(36).replace("0", "").ifBlank { "4c" }
    }

    internal fun parseFxTwitterTweet(body: String, fallbackTweetId: String): ResolvedMedia {
        val root = json.parseToJsonElement(body).jsonObject
        val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (code != null && code != 200) {
            throw ResolveException(root["message"]?.jsonPrimitive?.contentOrNull ?: "Status FxTwitter $code")
        }
        val tweet = root["tweet"] as? JsonObject
            ?: throw ResolveException("Data tweet tidak ditemukan pada respons.")
        val id = tweet["id"]?.jsonPrimitive?.contentOrNull ?: fallbackTweetId
        val author = (tweet["author"] as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: "twitter"
        val text = tweet["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()

        val mediaObj = (tweet["media"] as? JsonObject)
            ?: ((tweet["quote"] as? JsonObject)?.get("media") as? JsonObject)

        val photoUrls = mutableListOf<String>()
        val videoUrls = mutableListOf<String>()

        if (mediaObj != null) {
            val allArr = mediaObj["all"] as? JsonArray
            if (allArr != null && allArr.isNotEmpty()) {
                for (el in allArr) {
                    val item = el as? JsonObject ?: continue
                    val itemType = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                    if (itemType == "photo") {
                        item["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }?.let { photoUrls.add(it) }
                    } else if (itemType == "video" || itemType == "gif") {
                        pickBestMp4Variant(item)?.let { videoUrls.add(it) }
                    }
                }
            } else {
                (mediaObj["photos"] as? JsonArray)?.forEach { el ->
                    val u = (el as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
                    if (!u.isNullOrBlank() && u.startsWith("http")) photoUrls.add(u)
                }
                (mediaObj["videos"] as? JsonArray)?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    pickBestMp4Variant(obj)?.let { videoUrls.add(it) }
                }
            }
        }

        val allUrls = (photoUrls + videoUrls).distinct()
        if (allUrls.isEmpty()) {
            throw ResolveException("Postingan ini tidak memiliki media foto/video.")
        }
        val onlyPhotos = photoUrls.isNotEmpty() && videoUrls.isEmpty()
        return ResolvedMedia(
            postId = id,
            author = author,
            caption = text.ifBlank { "Postingan @$author" },
            mediaUrls = allUrls,
            audioUrl = null,
            extension = if (onlyPhotos) "jpg" else "mp4",
            via = if (onlyPhotos) "fxtwitter-photo" else if (photoUrls.isNotEmpty()) "fxtwitter-mixed" else "fxtwitter-video",
        )
    }

    private fun extractBestMp4Variant(variants: JsonArray?): String? {
        if (variants == null || variants.isEmpty()) return null
        val mp4s = mutableListOf<Pair<Int, String>>()
        for (vEl in variants) {
            val v = vEl as? JsonObject ?: continue
            val ct = v["content_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val container = v["container"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val u = v["url"]?.jsonPrimitive?.contentOrNull?.trim() ?: continue
            if (!u.startsWith("http")) continue
            if (ct.equals("video/mp4", ignoreCase = true) ||
                container.equals("mp4", ignoreCase = true) ||
                u.contains(".mp4", ignoreCase = true)
            ) {
                val br = v["bitrate"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                mp4s.add(br to u)
            }
        }
        return mp4s.maxByOrNull { it.first }?.second
    }

    private fun pickBestMp4Variant(videoObj: JsonObject): String? {
        val formats = videoObj["formats"] as? JsonArray ?: videoObj["variants"] as? JsonArray
        extractBestMp4Variant(formats)?.let { return it }
        val directUrl = videoObj["url"]?.jsonPrimitive?.contentOrNull
        if (!directUrl.isNullOrBlank() && !directUrl.contains(".m3u8", ignoreCase = true)) {
            return directUrl
        }
        return null
    }

    internal fun parseSyndicationTweet(body: String, fallbackTweetId: String): ResolvedMedia {
        val root = json.parseToJsonElement(body).jsonObject
        val tombstone = root["tombstone"] as? JsonObject
        if (tombstone != null && root["mediaDetails"] == null) {
            throw ResolveException("Postingan tidak tersedia pada embed publik.")
        }
        val id = root["id_str"]?.jsonPrimitive?.contentOrNull ?: fallbackTweetId
        val author = (root["user"] as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: "twitter"
        val text = root["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val mediaDetails = root["mediaDetails"] as? JsonArray

        val photoUrls = mutableListOf<String>()
        val videoUrls = mutableListOf<String>()
        mediaDetails?.forEach { el ->
            val m = el as? JsonObject ?: return@forEach
            val type = m["type"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            if (type == "photo") {
                normalizePhotoOrigUrl(m["media_url_https"]?.jsonPrimitive?.contentOrNull)?.let { photoUrls.add(it) }
            } else if (type == "video" || type == "animated_gif") {
                val variants = (m["video_info"] as? JsonObject)?.get("variants") as? JsonArray
                extractBestMp4Variant(variants)?.let { videoUrls.add(it) }
            }
        }

        val allUrls = (photoUrls + videoUrls).distinct()
        if (allUrls.isEmpty()) {
            throw ResolveException("Postingan ini tidak memiliki media foto/video.")
        }
        val onlyPhotos = photoUrls.isNotEmpty() && videoUrls.isEmpty()
        return ResolvedMedia(
            postId = id,
            author = author,
            caption = text.ifBlank { "Postingan @$author" },
            mediaUrls = allUrls,
            extension = if (onlyPhotos) "jpg" else "mp4",
            via = "syndication",
        )
    }

    /** Parse respons JSON GraphQL `TweetResultByRestId` (`x-web` & klasik). */
    internal fun parseTweetResultByRestId(body: String, fallbackTweetId: String): ResolvedMedia {
        val root = json.parseToJsonElement(body).jsonObject
        val data = root["data"] as? JsonObject
            ?: throw ResolveException("Data tweet tidak ditemukan pada respons X.")
        val wrapper = (data["tweet_result_by_rest_id"] as? JsonObject)
            ?: (data["tweetResult"] as? JsonObject)
            ?: throw ResolveException("Postingan X/Twitter tidak ditemukan.")
        val rawResult = wrapper["result"] as? JsonObject
            ?: throw ResolveException("Postingan X/Twitter tidak tersedia atau berasal dari akun privat.")

        val parsed = extractGraphQlTweetData(rawResult, fallbackTweetId, includeQuoteFallback = true)
            ?: throw ResolveException("Postingan X/Twitter tidak tersedia atau berasal dari akun privat.")
        val allUrls = parsed.allMediaUrls
        if (allUrls.isEmpty()) {
            throw ResolveException("Postingan ini tidak memiliki media foto/video.")
        }
        return ResolvedMedia(
            postId = parsed.id,
            author = parsed.author,
            caption = parsed.caption.ifBlank { "Postingan @${parsed.author}" },
            mediaUrls = allUrls,
            extension = if (parsed.onlyPhotos) "jpg" else "mp4",
            via = if (parsed.onlyPhotos) "x-graphql-photo" else if (parsed.photoUrls.isNotEmpty()) "x-graphql-mixed" else "x-graphql-video",
        )
    }

    internal fun extractGraphQlTweetData(
        rawResult: JsonObject,
        fallbackTweetId: String = "",
        includeQuoteFallback: Boolean = false,
    ): GraphQlTweet? {
        val typename = rawResult["__typename"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (typename == "TweetTombstone" || typename == "TweetUnavailable") return null
        val tweet = (rawResult["tweet"] as? JsonObject) ?: rawResult

        val details = tweet["details"] as? JsonObject
        val legacy = tweet["legacy"] as? JsonObject
        val isRetweet = tweet["retweeted_status_results"] != null ||
            tweet["retweeted_status_result"] != null ||
            legacy?.get("retweeted_status_result") != null

        val id = tweet["rest_id"]?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: legacy?.get("id_str")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: fallbackTweetId
        if (id.isBlank()) return null

        val userResult = ((tweet["core"] as? JsonObject)?.get("user_results") as? JsonObject)?.get("result") as? JsonObject
        val author = (userResult?.get("core") as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?: (userResult?.get("legacy") as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
            ?: "twitter"

        val text = details?.get("full_text")?.jsonPrimitive?.contentOrNull
            ?: legacy?.get("full_text")?.jsonPrimitive?.contentOrNull
            ?: ""

        val createdAtMs = details?.get("created_at_ms")?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
            ?: legacy?.get("created_at")?.jsonPrimitive?.contentOrNull?.let { parseTwitterLegacyDate(it) }
            ?: 0L

        val (photoUrls, videoUrls) = collectGraphQlMedia(tweet)
        val finalPhotos = if (photoUrls.isEmpty() && videoUrls.isEmpty() && includeQuoteFallback) {
            val quoted = (tweet["quoted_tweet_results"] as? JsonObject)?.get("result") as? JsonObject
                ?: (tweet["quoted_status_result"] as? JsonObject)?.get("result") as? JsonObject
            val unwrappedQuote = quoted?.let { (it["tweet"] as? JsonObject) ?: it }
            if (unwrappedQuote != null) collectGraphQlMedia(unwrappedQuote).first else emptyList()
        } else {
            photoUrls
        }
        val finalVideos = if (photoUrls.isEmpty() && videoUrls.isEmpty() && includeQuoteFallback) {
            val quoted = (tweet["quoted_tweet_results"] as? JsonObject)?.get("result") as? JsonObject
                ?: (tweet["quoted_status_result"] as? JsonObject)?.get("result") as? JsonObject
            val unwrappedQuote = quoted?.let { (it["tweet"] as? JsonObject) ?: it }
            if (unwrappedQuote != null) collectGraphQlMedia(unwrappedQuote).second else emptyList()
        } else {
            videoUrls
        }

        val cleanedText = text.replace(Regex("https://t\\.co/[A-Za-z0-9]+$"), "").trim()
        return GraphQlTweet(
            id = id,
            author = author,
            caption = cleanedText.ifBlank { text.trim() },
            createdAtMs = createdAtMs,
            photoUrls = finalPhotos.distinct(),
            videoUrls = finalVideos.distinct(),
            isRetweet = isRetweet || text.startsWith("RT @"),
        )
    }

    private fun collectGraphQlMedia(tweet: JsonObject): Pair<List<String>, List<String>> {
        val legacy = tweet["legacy"] as? JsonObject
        val mediaArray = (tweet["media_entities2"] as? JsonArray)
            ?: ((legacy?.get("extended_entities") as? JsonObject)?.get("media") as? JsonArray)
            ?: ((legacy?.get("entities") as? JsonObject)?.get("media") as? JsonArray)
            ?: (tweet["mediaDetails"] as? JsonArray)

        val photos = mutableListOf<String>()
        val videos = mutableListOf<String>()
        mediaArray?.forEach { el ->
            val m = el as? JsonObject ?: return@forEach
            val type = m["type"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
            if (type == "photo") {
                normalizePhotoOrigUrl(
                    m["media_url_https"]?.jsonPrimitive?.contentOrNull
                        ?: m["url"]?.jsonPrimitive?.contentOrNull,
                )?.let { photos.add(it) }
            } else if (type == "video" || type == "animated_gif" || type == "gif") {
                val variants = (m["video_info"] as? JsonObject)?.get("variants") as? JsonArray
                extractBestMp4Variant(variants)?.let { videos.add(it) }
            }
        }
        return photos to videos
    }

    /** Parse timeline GraphQL (`UserTweets`, `UserOriginalsTimeline`, `UserPhotoTimeline`, dll.) menjadi `PostRef`. */
    internal fun parseGraphQlTimeline(body: String, expectedHandle: String): List<PlatformApi.PostRef> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val data = root["data"] as? JsonObject ?: return emptyList()
        val userResult = ((data["user_result_by_screen_name"] as? JsonObject)?.get("result") as? JsonObject)
            ?: ((data["user"] as? JsonObject)?.get("result") as? JsonObject)
            ?: return emptyList()

        val timelineContainers = listOfNotNull(
            (userResult["profile_user_originals_timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["profile_with_replies_timeline_v2"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["profile_user_photo_timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["profile_user_video_timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["timeline_v2"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
        )

        val rawTweets = mutableListOf<JsonObject>()
        for (tl in timelineContainers) {
            val instructions = tl["instructions"] as? JsonArray ?: continue
            for (insEl in instructions) {
                val ins = insEl as? JsonObject ?: continue
                (ins["entry"] as? JsonObject)?.let { collectTweetObjectsFromEntry(it, rawTweets) }
                (ins["entries"] as? JsonArray)?.forEach { eEl ->
                    (eEl as? JsonObject)?.let { collectTweetObjectsFromEntry(it, rawTweets) }
                }
                (ins["moduleItems"] as? JsonArray)?.forEach { mEl ->
                    val mObj = mEl as? JsonObject ?: return@forEach
                    extractTweetResultFromItem(mObj["item"] as? JsonObject)?.let { rawTweets.add(it) }
                }
            }
        }

        val out = mutableListOf<PlatformApi.PostRef>()
        for (rawTweet in rawTweets) {
            val parsed = extractGraphQlTweetData(rawTweet, includeQuoteFallback = false) ?: continue
            if (parsed.isRetweet) continue
            if (!parsed.author.equals(expectedHandle, ignoreCase = true)) continue
            val urls = parsed.allMediaUrls
            if (urls.isEmpty()) continue
            out.add(
                PlatformApi.PostRef(
                    id = parsed.id,
                    caption = parsed.caption.ifBlank { "Postingan @$expectedHandle" },
                    createdAt = parsed.createdAtMs,
                    isStory = false,
                    isPhoto = parsed.onlyPhotos,
                    mediaUrls = urls,
                ),
            )
        }
        return out.distinctBy { it.id }
    }

    private fun collectTweetObjectsFromEntry(entry: JsonObject, out: MutableList<JsonObject>) {
        val content = entry["content"] as? JsonObject ?: return
        extractTweetResultFromItem(content)?.let { out.add(it) }
        val moduleItems = (content["items"] as? JsonArray) ?: return
        for (el in moduleItems) {
            val mod = el as? JsonObject ?: continue
            extractTweetResultFromItem(mod["item"] as? JsonObject)?.let { out.add(it) }
        }
    }

    private fun extractTweetResultFromItem(itemObj: JsonObject?): JsonObject? {
        if (itemObj == null) return null
        val inner = (itemObj["content"] as? JsonObject)
            ?: (itemObj["itemContent"] as? JsonObject)
            ?: (itemObj["item_content"] as? JsonObject)
            ?: itemObj
        val tr = (inner["tweet_results"] as? JsonObject) ?: (inner["tweetResult"] as? JsonObject) ?: return null
        return tr["result"] as? JsonObject
    }

    /** Ekstrak JSON timeline SSR (`$R[n]={kind:"Result.Ok",value:"..."}`) dari HTML `https://x.com/<handle>` bila ada. */
    internal fun extractSsrTimelinePosts(html: String, expectedHandle: String): List<PlatformApi.PostRef> {
        if (!html.contains("profile_") && !html.contains("instructions")) return emptyList()
        val results = mutableListOf<PlatformApi.PostRef>()
        var searchFrom = 0
        val marker = "value:\""
        while (searchFrom < html.length) {
            val startIdx = html.indexOf(marker, searchFrom)
            if (startIdx < 0) break
            var cursor = startIdx + marker.length
            var escaped = false
            while (cursor < html.length) {
                val ch = html[cursor]
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    break
                }
                cursor++
            }
            if (cursor >= html.length) break
            val rawEscaped = html.substring(startIdx + marker.length, cursor)
            searchFrom = cursor + 1
            if (!rawEscaped.contains("instructions") && !rawEscaped.contains("media_entities2")) continue
            val unescaped = runCatching {
                json.parseToJsonElement("\"$rawEscaped\"").jsonPrimitive.contentOrNull
            }.getOrNull() ?: continue
            if (!unescaped.startsWith("{")) continue
            val parsed = parseGraphQlTimeline(unescaped, expectedHandle)
            if (parsed.isNotEmpty()) results.addAll(parsed)
        }
        return results.distinctBy { it.id }
    }

    /** Ambil daftar postingan media terbaru (foto/video) untuk auto-downloader. */
    fun fetchRecentMediaPosts(
        handle: String,
        limit: Int = 12,
        sessionCookie: String? = null,
    ): List<PlatformApi.PostRef> {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) return emptyList()

        val rssItems = fetchFromMediaRss(clean) { body ->
            parseFxTwitterMediaRss(body, clean).takeIf { it.isNotEmpty() }
        }.orEmpty()

        if (rssItems.isNotEmpty()) {
            val sorted = rssItems.distinctBy { it.id }.sortedByDescending { it.createdAt }.take(limit)
            val now = System.currentTimeMillis()
            var detailBudget = 5

            // Lengkapi item terbaru (<= 26 jam) lewat JSON status agar seluruh foto carousel & MP4 bitrate terbaik terambil.
            return sorted.map { ref ->
                val ageMs = now - ref.createdAt
                val shouldResolveDetail = ref.createdAt > 0L && ageMs <= 26 * 3600_000L && detailBudget > 0
                if (!shouldResolveDetail) {
                    ref
                } else {
                    detailBudget--
                    runCatching {
                        val statusUrl = "https://x.com/$clean/status/${ref.id}"
                        val detailed = resolve(statusUrl, sessionCookie)
                        ref.copy(
                            caption = detailed.caption.ifBlank { ref.caption },
                            isPhoto = detailed.extension == "jpg",
                            mediaUrls = detailed.mediaUrls.ifEmpty { ref.mediaUrls },
                        )
                    }.getOrDefault(ref)
                }
            }
        }

        // Fallback terautentikasi untuk akun privat / protected yang sudah diikuti (atau saat RSS publik buntu).
        val session = parseTwitterSession(sessionCookie) ?: return emptyList()
        val authPosts = fetchAuthenticatedTimeline(clean, session)
        if (authPosts.isEmpty()) return emptyList()
        return authPosts.distinctBy { it.id }.sortedByDescending { it.createdAt }.take(limit)
    }

    private inline fun <T> fetchFromMediaRss(handle: String, parse: (String) -> T?): T? {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) return null
        val feedUrls = listOf(
            "https://fxtwitter.com/$clean/media.xml",
            "https://fixupx.com/$clean/media.xml",
        )
        for (feedUrl in feedUrls) {
            for (attempt in 0 until 2) {
                val body = runCatching {
                    Http.getText(
                        feedUrl,
                        headers = mapOf(
                            "User-Agent" to Http.UA_WEB,
                            "Accept" to "application/rss+xml,application/xml,text/xml,*/*;q=0.8",
                        ),
                    )
                }.getOrNull()
                if (!body.isNullOrBlank()) {
                    val parsed = runCatching { parse(body) }.getOrNull()
                    if (parsed != null) return parsed
                }
                if (attempt == 0) runCatching { Thread.sleep(200) }
            }
        }
        return null
    }

    internal fun fetchRssChannelUser(handle: String): AccountCheck? =
        fetchFromMediaRss(handle) { body -> parseFxTwitterChannelUser(body, handle) }

    private fun userByScreenNameVars(handle: String, isLoggedIn: Boolean): LinkedHashMap<String, Any?> = linkedMapOf(
        "screenName" to handle,
        "withIdentity" to false,
        "__relay_internal__pv__xclientsfeaturesappviewercansendmoneyrelayprovider" to false,
        "__relay_internal__pv__xclientsfeaturesappviewerisloggedinrelayprovider" to isLoggedIn,
    )

    internal fun fetchAuthenticatedUser(handle: String, session: TwitterSession): AccountCheck? {
        val body = callGraphQl(OP_USER_BY_SCREEN_NAME, session, userByScreenNameVars(handle, isLoggedIn = true))
        return parseGraphQlUserByScreenName(body, handle)
    }

    internal fun fetchGuestUser(handle: String): AccountCheck? = runCatching {
        val body = callGraphQl(OP_USER_BY_SCREEN_NAME, null, userByScreenNameVars(handle, isLoggedIn = false))
        parseGraphQlUserByScreenName(body, handle)
    }.getOrNull()

    private fun fetchAuthenticatedTimeline(handle: String, session: TwitterSession): List<PlatformApi.PostRef> {
        val vars = linkedMapOf<String, Any?>(
            "screenName" to handle,
            "count" to 20,
            "cursor" to null,
            "sortByMostLiked" to null,
            "__relay_internal__pv__xclientsfeaturesappviewerisloggedinrelayprovider" to true,
            "__relay_internal__pv__xclientsfeaturestranslationgroktranslatedpostenabledrelayprovider" to false,
            "__relay_internal__pv__replydownvoteenabledrelayprovider" to false,
            "__relay_internal__pv__xclientsfeaturestweetcomponentsgrokanalyzepostrelayprovider" to false,
            "__relay_internal__pv__liveeventpostcontextenabledrelayprovider" to false,
            "__relay_internal__pv__xclientsfeaturestweetsportspostcontextenabledrelayprovider" to false,
            "__relay_internal__pv__xclientsfeaturestranslationnoteautotranslationenabledrelayprovider" to false,
            "__relay_internal__pv__postctafetchenabledrelayprovider" to false,
            "__relay_internal__pv__timelineuserbioautotranslationrelayprovider" to false,
        )

        val gqlPosts = runCatching {
            val body = callGraphQl(OP_USER_TWEETS, session, vars)
            parseGraphQlTimeline(body, handle)
        }.getOrDefault(emptyList())
        if (gqlPosts.isNotEmpty()) return gqlPosts

        // Fallback SSR HTML autentikasi (`x.com/<handle>`) bila GraphQL tidak mengembalikan entries
        val activeCt0 = ct0Cache[session.authToken] ?: session.ct0 ?: randomCsrfToken()
        return runCatching {
            val req = Request.Builder()
                .url("https://x.com/$handle")
                .header("User-Agent", Http.UA_WEB)
                .header("Cookie", session.cookieHeader(activeCt0))
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            Http.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use emptyList()
                val html = resp.body?.string().orEmpty()
                extractSsrTimelinePosts(html, handle)
            }
        }.getOrDefault(emptyList())
    }

    private fun tweetDetailVars(tweetId: String, isLoggedIn: Boolean): LinkedHashMap<String, Any?> = linkedMapOf(
        "restId" to tweetId,
        "withFocalTweet" to true,
        "__relay_internal__pv__xclientsfeaturesappviewerisloggedinrelayprovider" to isLoggedIn,
        "__relay_internal__pv__replydownvoteenabledrelayprovider" to false,
        "__relay_internal__pv__xclientsfeaturestranslationgroktranslatedpostenabledrelayprovider" to false,
        "__relay_internal__pv__postctafetchenabledrelayprovider" to false,
        "__relay_internal__pv__xclientsfeaturestweetcomponentsgrokanalyzepostrelayprovider" to false,
        "__relay_internal__pv__xclientsfeaturestranslationnoteautotranslationenabledrelayprovider" to false,
        "__relay_internal__pv__liveeventpostcontextenabledrelayprovider" to false,
        "__relay_internal__pv__xclientsfeaturestweetsportspostcontextenabledrelayprovider" to false,
    )

    private fun callGraphQl(
        opName: String,
        session: TwitterSession?,
        initialVars: Map<String, Any?>,
    ): String {
        val vars = LinkedHashMap<String, Any?>(initialVars)
        var qid = queryIdCache[opName] ?: error("QueryId X untuk $opName tidak tersedia")
        var refreshedBundles = false

        for (attempt in 0 until 4) {
            val varsJson = buildJsonObject {
                for ((k, v) in vars) {
                    when (v) {
                        null -> put(k, JsonNull)
                        is Boolean -> put(k, JsonPrimitive(v))
                        is Number -> put(k, JsonPrimitive(v))
                        else -> put(k, JsonPrimitive(v.toString()))
                    }
                }
            }.toString()
            val encodedVars = URLEncoder.encode(varsJson, "UTF-8")
            val url = "https://api.x.com/graphql/$qid/$opName?variables=$encodedVars"
            val (code, body) = if (session != null) {
                executeAuthenticatedXGet(url, session)
            } else {
                executeGuestXGet(url)
            }

            if (code in 200..299 && body.isNotBlank()) return body

            if (code == 404 && !refreshedBundles) {
                refreshedBundles = true
                if (refreshXWebQueryIds()) {
                    qid = queryIdCache[opName] ?: qid
                    continue
                }
            }

            if (code == 422 && body.contains("GRAPHQL_VALIDATION_FAILED")) {
                val missingVars = extractMissingRelayVariables(body)
                if (missingVars.isNotEmpty()) {
                    var changed = false
                    for (mv in missingVars) {
                        if (!vars.containsKey(mv)) {
                            vars[mv] = session != null && mv.contains("isloggedin", ignoreCase = true)
                            changed = true
                        }
                    }
                    if (changed) continue
                }
            }

            if (session != null && (code == 401 || code == 403)) {
                throw ResolveException("Session ID X/Twitter tidak valid atau kedaluwarsa (HTTP $code).")
            }
            throw ResolveException("HTTP $code dari X GraphQL ($opName)")
        }
        throw ResolveException("Gagal memanggil X GraphQL ($opName) setelah beberapa percobaan.")
    }

    private fun executeGuestXGet(url: String): Pair<Int, String> {
        val tokenReq = Request.Builder()
            .url("https://api.x.com/1.1/guest/activate.json")
            .post(ByteArray(0).toRequestBody(null))
            .header("User-Agent", Http.UA_WEB)
            .header("Authorization", X_WEB_BEARER)
            .build()
        val guestToken = Http.client.newCall(tokenReq).execute().use { resp ->
            if (!resp.isSuccessful) return resp.code to ""
            val body = resp.body?.string().orEmpty()
            json.parseToJsonElement(body).jsonObject["guest_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        } ?: return 403 to ""

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Http.UA_WEB)
            .header("Authorization", X_WEB_BEARER)
            .header("x-guest-token", guestToken)
            .header("x-twitter-active-user", "yes")
            .header("x-twitter-client-language", "en")
            .header("Referer", "https://x.com/")
            .build()
        return Http.client.newCall(req).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    internal fun extractMissingRelayVariables(errorBody: String): List<String> {
        val root = runCatching { json.parseToJsonElement(errorBody).jsonObject }.getOrNull() ?: return emptyList()
        val errs = root["errors"] as? JsonArray ?: return emptyList()
        val missing = mutableListOf<String>()
        for (e in errs) {
            val obj = e as? JsonObject ?: continue
            val path = obj["path"] as? JsonArray ?: continue
            if (path.size >= 2 && path[0].jsonPrimitive.contentOrNull == "variable") {
                path[1].jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }?.let { missing.add(it) }
            }
        }
        return missing
    }

    private fun executeAuthenticatedXGet(url: String, session: TwitterSession): Pair<Int, String> {
        var activeCt0 = session.ct0?.takeIf { it.isNotBlank() }
            ?: ct0Cache[session.authToken]
            ?: randomCsrfToken()

        repeat(2) { attempt ->
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", Http.UA_WEB)
                .header("Authorization", X_WEB_BEARER)
                .header("x-twitter-auth-type", "OAuth2Session")
                .header("x-twitter-active-user", "yes")
                .header("x-twitter-client-language", "en")
                .header("x-csrf-token", activeCt0)
                .header("Cookie", session.cookieHeader(activeCt0))
                .header("Referer", "https://x.com/")
                .header("Origin", "https://x.com")
                .build()

            Http.client.newCall(req).execute().use { resp ->
                val setCt0 = extractCt0FromResponse(resp)
                if (!setCt0.isNullOrBlank()) {
                    ct0Cache[session.authToken] = setCt0
                }
                val body = resp.body?.string().orEmpty()
                if (resp.code == 403 && attempt == 0 && !setCt0.isNullOrBlank() && setCt0 != activeCt0) {
                    activeCt0 = setCt0
                    return@repeat
                }
                return resp.code to body
            }
        }
        return 403 to ""
    }

    private fun extractCt0FromResponse(resp: okhttp3.Response): String? {
        for (sc in resp.headers("Set-Cookie")) {
            val kv = sc.substringBefore(';').trim()
            val eq = kv.indexOf('=')
            if (eq > 0 && kv.substring(0, eq).trim().equals("ct0", ignoreCase = true)) {
                return kv.substring(eq + 1).trim().takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun randomCsrfToken(): String = UUID.randomUUID().toString().replace("-", "")

    /** Muat ulang queryId GraphQL dari bundle `x-web` bila hash operasi diputar oleh X. */
    private fun refreshXWebQueryIds(): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastQueryRefreshMs < 5 * 60_000L) return false
        lastQueryRefreshMs = now

        val homeHtml = runCatching { Http.getText("https://x.com/home", referer = "https://x.com/") }.getOrNull()
            ?: return false
        val entryUrl = ENTRY_JS_REGEX.find(homeHtml)?.value ?: return false
        val baseUrl = entryUrl.substringBeforeLast('/') + "/"
        val entryJs = runCatching { Http.getText(entryUrl) }.getOrNull() ?: return false

        val chunkUrls = ASSET_CHUNK_REGEX.findAll(entryJs).map { it.value }.toMutableSet()
        var updated = false
        val scanned = mutableSetOf<String>()

        fun scanJs(txt: String) {
            parseXWebQueryDefinitions(txt).forEach { (name, qid) ->
                queryIdCache[name] = qid
                updated = true
            }
        }

        // Ambil bundel inti (router & graphql store) lalu chunk profil/tweet lazy
        for (rel in chunkUrls.toList()) {
            if (!scanned.add(rel)) continue
            val js = runCatching { Http.getText(baseUrl + rel) }.getOrNull() ?: continue
            scanJs(js)
            if (js.contains("UsernameProfile") || js.contains("TweetResultByRestId") || rel.startsWith("assets/C3m")) {
                REL_CHUNK_REGEX.findAll(js).take(25).forEach { m ->
                    val sub = "assets/${m.groupValues[1]}"
                    if (scanned.add(sub)) {
                        runCatching { Http.getText(baseUrl + sub) }.getOrNull()?.let { scanJs(it) }
                    }
                }
            }
        }
        return updated
    }

    internal fun parseXWebQueryDefinitions(jsText: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (m in GQL_QUERY_DEF_REGEX.findAll(jsText)) {
            val qid = m.groupValues[1]
            val name = m.groupValues[2]
            if (name == OP_USER_BY_SCREEN_NAME || name == OP_USER_TWEETS || name == OP_TWEET_RESULT_BY_REST_ID) {
                out[name] = qid
            }
        }
        return out
    }

    private fun parseXmlDocument(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml.trim())))
    }

    private fun directChild(parent: Element, tagName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            if (node.tagName.equals(tagName, ignoreCase = true) ||
                node.localName?.equals(tagName, ignoreCase = true) == true
            ) {
                return node
            }
        }
        return null
    }

    internal fun parseFxTwitterChannelUser(xml: String, expectedHandle: String): AccountCheck? {
        val trimmed = xml.trim()
        if (!trimmed.contains("<channel", ignoreCase = true)) return null
        val doc = runCatching { parseXmlDocument(trimmed) }.getOrNull() ?: return null
        val channel = doc.getElementsByTagName("channel").item(0) as? Element ?: return null

        val title = directChild(channel, "title")?.textContent?.trim().orEmpty()
        val link = directChild(channel, "link")?.textContent?.trim().orEmpty()

        val titleHandle = Regex("""\(@([A-Za-z0-9_]{1,30})\)\s*$""")
            .find(title)
            ?.groupValues
            ?.getOrNull(1)
        val linkHandle = link.takeIf { it.isNotBlank() }?.let { extractAuthorHandle(it) }
        val handle = titleHandle ?: linkHandle ?: return null
        if (!handle.equals(expectedHandle, ignoreCase = true)) return null

        val displayName = title
            .replace(Regex("""\s*\(@[A-Za-z0-9_]{1,30}\)\s*$"""), "")
            .trim()
            .ifBlank { handle }
        val rawAvatar = directChild(channel, "image")
            ?.let { directChild(it, "url")?.textContent?.trim() }
            ?.takeIf { it.startsWith("http", ignoreCase = true) }

        return AccountCheck(handle, displayName, upgradeAvatarUrl(rawAvatar))
    }

    internal fun parseFxTwitterMediaRss(xml: String, expectedHandle: String): List<PlatformApi.PostRef> {
        val trimmed = xml.trim()
        if (!trimmed.contains("<item", ignoreCase = true)) return emptyList()

        val doc = parseXmlDocument(trimmed)
        val items: NodeList = doc.getElementsByTagName("item")
        val out = mutableListOf<PlatformApi.PostRef>()

        for (i in 0 until items.length) {
            val item = items.item(i) as? Element ?: continue
            val link = childText(item, "link").ifBlank { childText(item, "guid") }.trim()
            val tweetId = tweetIdFrom(link) ?: continue

            val linkAuthor = extractAuthorHandle(link)
            if (linkAuthor != null && !linkAuthor.equals(expectedHandle, ignoreCase = true)) {
                continue
            }

            val title = childText(item, "title").trim()
            val descHtml = childText(item, "description").trim()
            val pubDateStr = childText(item, "pubDate").trim()
            val createdAt = parseRfc2822Date(pubDateStr)

            val mediaUrls = mutableListOf<String>()
            var hasVideo = false
            val enclosures = item.getElementsByTagName("enclosure")
            for (j in 0 until enclosures.length) {
                val enc = enclosures.item(j) as? Element ?: continue
                val url = enc.getAttribute("url").trim()
                val mime = enc.getAttribute("type").trim().lowercase()
                if (url.startsWith("http")) {
                    mediaUrls.add(url)
                    if (mime.contains("video") || url.contains(".mp4", ignoreCase = true)) {
                        hasVideo = true
                    }
                }
            }
            if (descHtml.isNotBlank()) {
                IMG_SRC_REGEX.findAll(descHtml).forEach { m ->
                    val imgUrl = m.groupValues[1].trim()
                    if (imgUrl.startsWith("http") && imgUrl !in mediaUrls) {
                        mediaUrls.add(imgUrl)
                    }
                }
            }

            val caption = cleanRssCaption(title.ifBlank { descHtml })
            out.add(
                PlatformApi.PostRef(
                    id = tweetId,
                    caption = caption.ifBlank { "Postingan @$expectedHandle" },
                    createdAt = createdAt,
                    isStory = false,
                    isPhoto = !hasVideo && mediaUrls.isNotEmpty(),
                    mediaUrls = mediaUrls.distinct(),
                ),
            )
        }
        return out
    }

    private fun childText(parent: Element, tagName: String): String {
        val nodes = parent.getElementsByTagName(tagName)
        if (nodes.length == 0) return ""
        return nodes.item(0)?.textContent.orEmpty()
    }

    private fun parseRfc2822Date(raw: String): Long {
        if (raw.isBlank()) return 0L
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "dd MMM yyyy HH:mm:ss Z",
        )
        for (fmt in formats) {
            runCatching {
                val sdf = SimpleDateFormat(fmt, Locale.US)
                sdf.parse(raw)?.time?.let { if (it > 0L) return it }
            }
        }
        return 0L
    }

    private fun parseTwitterLegacyDate(raw: String): Long {
        if (raw.isBlank()) return 0L
        return runCatching {
            SimpleDateFormat("EEE MMM dd HH:mm:ss Z yyyy", Locale.US).parse(raw)?.time ?: 0L
        }.getOrDefault(0L)
    }

    private fun cleanRssCaption(raw: String): String =
        raw.replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("\\s+"), " ")
            .trim()
}
