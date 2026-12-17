package id.rakeepsake.shared.net

import id.rakeepsake.net.AccountCheck
import id.rakeepsake.net.BulkArchiveFetchSummary
import id.rakeepsake.net.MediaArchivePage
import id.rakeepsake.net.PlatformException
import id.rakeepsake.net.PostRef
import id.rakeepsake.net.ResolveException
import id.rakeepsake.net.ResolvedMedia
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.TimeUtil
import id.rakeepsake.shared.util.XmlNode
import id.rakeepsake.shared.util.XmlParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.round
import kotlin.random.Random

/** Sesi login X/Twitter hasil parsing (`auth_token`, optional `ct0`, dan cookie tambahan). */
data class TwitterSession(
    val authToken: String,
    val ct0: String? = null,
    val extraCookie: String = "",
) {
    fun cookieHeader(activeCt0: String): String =
        KtorHttp.mergeCookies(extraCookie, "auth_token=$authToken", "ct0=$activeCt0")
}

object SharedTwitterAccount {
    suspend fun check(handle: String, sessionCookie: String? = null): AccountCheck {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) throw PlatformException("Username Twitter / X tidak boleh kosong.")

        var notFoundSeen = false
        for (attempt in 0 until 2) {
            runCatching {
                val body = KtorHttp.getText("https://api.fxtwitter.com/$clean", referer = "https://x.com/")
                SharedTwitterResolver.parseFxTwitterUser(body, clean)?.let { return it }
            }.onFailure { err ->
                if (err.message?.contains("404") == true) notFoundSeen = true
            }
            if (attempt == 0) delay(250)
        }

        val session = SharedTwitterResolver.parseTwitterSession(sessionCookie)
        if (session != null) {
            runCatching {
                SharedTwitterResolver.fetchAuthenticatedUser(clean, session)?.let { return it }
            }.onFailure { err ->
                if (err.message?.contains("Session ID X/Twitter", ignoreCase = true) == true) {
                    throw PlatformException(err.message ?: "Session ID X/Twitter tidak valid atau kedaluwarsa.")
                }
            }
        }

        SharedTwitterResolver.fetchRssChannelUser(clean)?.let { return it }
        SharedTwitterResolver.fetchGuestUser(clean)?.let { return it }

        if (notFoundSeen) {
            throw PlatformException("Akun X/Twitter @$clean tidak ditemukan.")
        }
        throw PlatformException("Akun X/Twitter @$clean tidak ditemukan atau tidak dapat diakses.")
    }
}

/** Resolver postingan foto, video, dan GIF Twitter/X (publik + sesi X terautentikasi) murni Kotlin. */
object SharedTwitterResolver {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val cacheMutex = Mutex()

    const val X_WEB_BEARER =
        "Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"

    private const val OP_USER_BY_SCREEN_NAME = "UserByScreenName"
    private const val OP_USER_TWEETS = "UserTweets"
    private const val OP_TWEET_RESULT_BY_REST_ID = "TweetResultByRestId"

    private val queryIdCache = mutableMapOf(
        OP_USER_BY_SCREEN_NAME to "Vs4wvILQLHuuofaxvQV6cA",
        OP_USER_TWEETS to "uSCBy-mrv3Uuka3VI-haoA",
        OP_TWEET_RESULT_BY_REST_ID to "-GMof_5oJA0AyqlzZpJS2w",
    )
    private val ct0Cache = mutableMapOf<String, String>()
    private var lastQueryRefreshMs: Long = 0L

    private val TWITTER_HOSTS = setOf(
        "x.com", "www.x.com", "mobile.x.com",
        "twitter.com", "www.twitter.com", "mobile.twitter.com",
        "fxtwitter.com", "www.fxtwitter.com",
        "fixupx.com", "www.fixupx.com",
        "vxtwitter.com", "www.vxtwitter.com",
        "twittpr.com", "t.co",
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
        "status", "statuses", "tos", "privacy", "login", "signup", "logout", "share", "download",
        "bookmarks", "lists", "communities", "premium", "verified", "following", "followers", "likes", "media",
        "highlights", "articles", "jobs", "grok",
    )

    data class GraphQlTweet(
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

        val pairs = KtorHttp.parseCookiePairs(cleaned)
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
        val host = TextCodec.urlHostLower(url)
        if (host.isNotBlank()) return host in TWITTER_HOSTS || host.endsWith(".twitter.com") || host.endsWith(".x.com")
        val lower = url.lowercase()
        return lower.contains("x.com/") || lower.contains("twitter.com/") ||
            lower.contains("fxtwitter.com/") || lower.contains("vxtwitter.com/") ||
            lower.contains("fixupx.com/") || lower.contains("t.co/")
    }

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

    suspend fun normalize(raw: String): String {
        val url = extractUrl(raw)
        if (!url.contains("t.co/", ignoreCase = true)) return url
        return runCatching {
            KtorHttp.resolveFinalUrl(url, headers = mapOf("User-Agent" to KtorHttp.UA_MOBILE))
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

    fun upgradeAvatarUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return if (rawUrl.contains("pbs.twimg.com/profile_images/", ignoreCase = true)) {
            rawUrl.replace("_normal.", "_400x400.", ignoreCase = true)
                .replace("_200x200.", "_400x400.", ignoreCase = true)
        } else rawUrl
    }

    fun normalizePhotoOrigUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank() || !rawUrl.startsWith("http")) return null
        if (!rawUrl.contains("pbs.twimg.com/media/", ignoreCase = true)) return rawUrl
        return if (rawUrl.contains("name=")) rawUrl else "$rawUrl?name=orig"
    }

    fun parseFxTwitterUser(body: String, expectedHandle: String): AccountCheck? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val user = root["user"] as? JsonObject ?: return null
        val screenName = user["screen_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (screenName.isBlank() || !screenName.equals(expectedHandle, ignoreCase = true)) return null
        val displayName = user["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: screenName
        val avatar = upgradeAvatarUrl(user["avatar_url"]?.jsonPrimitive?.contentOrNull)
        return AccountCheck(screenName, displayName, avatar)
    }

    fun parseGraphQlUserByScreenName(body: String, expectedHandle: String): AccountCheck? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val data = root["data"] as? JsonObject ?: return null
        val result = (data["user_result_by_screen_name"] as? JsonObject)?.get("result") as? JsonObject
            ?: (data["user"] as? JsonObject)?.get("result") as? JsonObject
            ?: return null
        if (result["__typename"]?.jsonPrimitive?.contentOrNull == "UserUnavailable") return null

        val core = result["core"] as? JsonObject
        val legacy = result["legacy"] as? JsonObject
        val screenName = core?.get("screen_name")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            ?: legacy?.get("screen_name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (screenName.isBlank() || !screenName.equals(expectedHandle, ignoreCase = true)) return null

        val displayName = core?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: legacy?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: screenName
        val rawAvatar = (result["avatar"] as? JsonObject)?.get("image_url")?.jsonPrimitive?.contentOrNull
            ?: legacy?.get("profile_image_url_https")?.jsonPrimitive?.contentOrNull
        return AccountCheck(screenName, displayName, upgradeAvatarUrl(rawAvatar))
    }

    suspend fun resolve(rawUrl: String, sessionCookie: String? = null): ResolvedMedia {
        val canonical = normalize(rawUrl)
        val tweetId = tweetIdFrom(canonical)
            ?: throw ResolveException("Tautan X/Twitter harus merujuk ke postingan (/status/...).")
        val screenName = extractAuthorHandle(canonical) ?: "i"
        val errors = mutableListOf<String>()

        runCatching {
            val apiUrl = "https://api.fxtwitter.com/$screenName/status/$tweetId"
            val body = KtorHttp.getText(apiUrl, referer = "https://x.com/")
            return parseFxTwitterTweet(body, tweetId)
        }.onFailure { errors.add("fxtwitter: ${it.message}") }

        runCatching {
            val token = syndicationToken(tweetId)
            val synUrl = "https://cdn.syndication.twimg.com/tweet-result?id=$tweetId&token=$token"
            val body = KtorHttp.getText(synUrl, referer = "https://platform.twitter.com/")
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

    fun syndicationToken(tweetId: String): String {
        val idNum = tweetId.toDoubleOrNull() ?: return "4c"
        val raw = (idNum / 1e15) * PI
        return round(raw * 1e6).toLong().toString(36).replace("0", "").ifBlank { "4c" }
    }

    private fun extractFxTwitterTweetObject(
        tweet: JsonObject,
        fallbackTweetId: String = "",
        includeQuoteFallback: Boolean = false,
    ): GraphQlTweet? {
        val id = tweet["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackTweetId
        if (id.isBlank()) return null
        val author = (tweet["author"] as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: "twitter"
        val text = tweet["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val repostedBy = tweet["reposted_by"]
        val retweetedTweet = tweet["retweeted_tweet"]
        val isRetweet = (repostedBy != null && repostedBy !is JsonNull) ||
            (retweetedTweet != null && retweetedTweet !is JsonNull) ||
            text.startsWith("RT @")

        val createdTimestampSec = tweet["created_timestamp"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        val createdAtMs = when {
            createdTimestampSec != null && createdTimestampSec > 0L -> createdTimestampSec * 1000L
            else -> tweet["created_at"]?.jsonPrimitive?.contentOrNull?.let { TimeUtil.parseTwitterLegacyDate(it) } ?: 0L
        }

        val mediaObj = (tweet["media"] as? JsonObject)
            ?: if (includeQuoteFallback) ((tweet["quote"] as? JsonObject)?.get("media") as? JsonObject) else null

        val photoUrls = mutableListOf<String>()
        val videoUrls = mutableListOf<String>()
        if (mediaObj != null) {
            val allArr = mediaObj["all"] as? JsonArray
            if (allArr != null && allArr.isNotEmpty()) {
                for (el in allArr) {
                    val item = el as? JsonObject ?: continue
                    val itemType = item["type"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
                    if (itemType == "photo") {
                        normalizePhotoOrigUrl(item["url"]?.jsonPrimitive?.contentOrNull)?.let { photoUrls.add(it) }
                    } else if (itemType == "video" || itemType == "gif" || itemType == "animated_gif") {
                        pickBestMp4Variant(item)?.let { videoUrls.add(it) }
                    }
                }
            } else {
                (mediaObj["photos"] as? JsonArray)?.forEach { el ->
                    val u = (el as? JsonObject)?.get("url")?.jsonPrimitive?.contentOrNull
                    normalizePhotoOrigUrl(u)?.let { photoUrls.add(it) }
                }
                (mediaObj["videos"] as? JsonArray)?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    pickBestMp4Variant(obj)?.let { videoUrls.add(it) }
                }
            }
        }

        return GraphQlTweet(
            id = id,
            author = author,
            caption = text.ifBlank { "Postingan @$author" },
            createdAtMs = createdAtMs,
            photoUrls = photoUrls.distinct(),
            videoUrls = videoUrls.distinct(),
            isRetweet = isRetweet,
        )
    }

    fun parseFxTwitterTweet(body: String, fallbackTweetId: String): ResolvedMedia {
        val root = json.parseToJsonElement(body).jsonObject
        val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (code != null && code != 200) {
            throw ResolveException(root["message"]?.jsonPrimitive?.contentOrNull ?: "Status FxTwitter $code")
        }
        val tweet = root["tweet"] as? JsonObject
            ?: throw ResolveException("Data tweet tidak ditemukan pada respons.")
        val parsed = extractFxTwitterTweetObject(tweet, fallbackTweetId, includeQuoteFallback = true)
            ?: throw ResolveException("Data tweet tidak valid pada respons.")
        val allUrls = parsed.allMediaUrls
        if (allUrls.isEmpty()) throw ResolveException("Postingan ini tidak memiliki media foto/video.")
        val onlyPhotos = parsed.onlyPhotos
        return ResolvedMedia(
            postId = parsed.id,
            author = parsed.author,
            caption = parsed.caption,
            mediaUrls = allUrls,
            audioUrl = null,
            extension = if (onlyPhotos) "jpg" else "mp4",
            via = if (onlyPhotos) "fxtwitter-photo" else if (parsed.photoUrls.isNotEmpty()) "fxtwitter-mixed" else "fxtwitter-video",
        )
    }

    fun parseFxTwitterMediaPage(body: String, expectedHandle: String): MediaArchivePage? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (code != null && code != 200) return null
        val results = root["results"] as? JsonArray ?: return null
        val bottomCursor = (root["cursor"] as? JsonObject)
            ?.get("bottom")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val cleanExpected = expectedHandle.removePrefix("@").trim()
        val out = mutableListOf<PostRef>()
        for (el in results) {
            val tweetObj = el as? JsonObject ?: continue
            val parsed = extractFxTwitterTweetObject(tweetObj, includeQuoteFallback = false) ?: continue
            if (parsed.isRetweet) continue
            if (!parsed.author.equals(cleanExpected, ignoreCase = true)) continue
            val urls = parsed.allMediaUrls
            if (urls.isEmpty()) continue
            out.add(
                PostRef(
                    id = parsed.id,
                    caption = parsed.caption.ifBlank { "Postingan @$cleanExpected" },
                    createdAt = parsed.createdAtMs,
                    isStory = false,
                    isPhoto = parsed.onlyPhotos,
                    mediaUrls = urls,
                ),
            )
        }
        return MediaArchivePage(
            posts = out.distinctBy { it.id },
            nextCursor = bottomCursor,
            hasMore = results.isNotEmpty() && bottomCursor != null,
            rawItemCount = results.size,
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
        if (!directUrl.isNullOrBlank() && !directUrl.contains(".m3u8", ignoreCase = true)) return directUrl
        return null
    }

    fun parseSyndicationTweet(body: String, fallbackTweetId: String): ResolvedMedia {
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
        if (allUrls.isEmpty()) throw ResolveException("Postingan ini tidak memiliki media foto/video.")
        val onlyPhotos = photoUrls.isNotEmpty() && videoUrls.isEmpty()
        return ResolvedMedia(id, author, text.ifBlank { "Postingan @$author" }, allUrls, extension = if (onlyPhotos) "jpg" else "mp4", via = "syndication")
    }

    fun parseTweetResultByRestId(body: String, fallbackTweetId: String): ResolvedMedia {
        val root = json.parseToJsonElement(body).jsonObject
        val data = root["data"] as? JsonObject ?: throw ResolveException("Data tweet tidak ditemukan pada respons X.")
        val wrapper = (data["tweet_result_by_rest_id"] as? JsonObject) ?: (data["tweetResult"] as? JsonObject)
            ?: throw ResolveException("Postingan X/Twitter tidak ditemukan.")
        val rawResult = wrapper["result"] as? JsonObject
            ?: throw ResolveException("Postingan X/Twitter tidak tersedia atau berasal dari akun privat.")
        val parsed = extractGraphQlTweetData(rawResult, fallbackTweetId, includeQuoteFallback = true)
            ?: throw ResolveException("Postingan X/Twitter tidak tersedia atau berasal dari akun privat.")
        val allUrls = parsed.allMediaUrls
        if (allUrls.isEmpty()) throw ResolveException("Postingan ini tidak memiliki media foto/video.")
        return ResolvedMedia(
            postId = parsed.id,
            author = parsed.author,
            caption = parsed.caption.ifBlank { "Postingan @${parsed.author}" },
            mediaUrls = allUrls,
            extension = if (parsed.onlyPhotos) "jpg" else "mp4",
            via = if (parsed.onlyPhotos) "x-graphql-photo" else if (parsed.photoUrls.isNotEmpty()) "x-graphql-mixed" else "x-graphql-video",
        )
    }

    fun extractGraphQlTweetData(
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

        val id = tweet["rest_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: legacy?.get("id_str")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: fallbackTweetId
        if (id.isBlank()) return null

        val userResult = ((tweet["core"] as? JsonObject)?.get("user_results") as? JsonObject)?.get("result") as? JsonObject
        val author = (userResult?.get("core") as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (userResult?.get("legacy") as? JsonObject)?.get("screen_name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "twitter"

        val text = details?.get("full_text")?.jsonPrimitive?.contentOrNull
            ?: legacy?.get("full_text")?.jsonPrimitive?.contentOrNull
            ?: ""

        val createdAtMs = details?.get("created_at_ms")?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.takeIf { it > 0L }
            ?: legacy?.get("created_at")?.jsonPrimitive?.contentOrNull?.let { TimeUtil.parseTwitterLegacyDate(it) }
            ?: 0L

        val (photoUrls, videoUrls) = collectGraphQlMedia(tweet)
        val finalPhotos = if (photoUrls.isEmpty() && videoUrls.isEmpty() && includeQuoteFallback) {
            val quoted = (tweet["quoted_tweet_results"] as? JsonObject)?.get("result") as? JsonObject
                ?: (tweet["quoted_status_result"] as? JsonObject)?.get("result") as? JsonObject
            val unwrappedQuote = quoted?.let { (it["tweet"] as? JsonObject) ?: it }
            if (unwrappedQuote != null) collectGraphQlMedia(unwrappedQuote).first else emptyList()
        } else photoUrls
        val finalVideos = if (photoUrls.isEmpty() && videoUrls.isEmpty() && includeQuoteFallback) {
            val quoted = (tweet["quoted_tweet_results"] as? JsonObject)?.get("result") as? JsonObject
                ?: (tweet["quoted_status_result"] as? JsonObject)?.get("result") as? JsonObject
            val unwrappedQuote = quoted?.let { (it["tweet"] as? JsonObject) ?: it }
            if (unwrappedQuote != null) collectGraphQlMedia(unwrappedQuote).second else emptyList()
        } else videoUrls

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
                    m["media_url_https"]?.jsonPrimitive?.contentOrNull ?: m["url"]?.jsonPrimitive?.contentOrNull,
                )?.let { photos.add(it) }
            } else if (type == "video" || type == "animated_gif" || type == "gif") {
                val variants = (m["video_info"] as? JsonObject)?.get("variants") as? JsonArray
                extractBestMp4Variant(variants)?.let { videos.add(it) }
            }
        }
        return photos to videos
    }

    fun parseGraphQlTimeline(body: String, expectedHandle: String): List<PostRef> =
        parseGraphQlTimelinePage(body, expectedHandle).posts

    fun parseGraphQlTimelinePage(body: String, expectedHandle: String): MediaArchivePage {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return MediaArchivePage(emptyList())
        val data = root["data"] as? JsonObject ?: return MediaArchivePage(emptyList())
        val userResult = ((data["user_result_by_screen_name"] as? JsonObject)?.get("result") as? JsonObject)
            ?: ((data["user"] as? JsonObject)?.get("result") as? JsonObject)
            ?: return MediaArchivePage(emptyList())

        val timelineContainers = listOfNotNull(
            (userResult["profile_user_originals_timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["profile_with_replies_timeline_v2"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["profile_user_photo_timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["profile_user_video_timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["timeline_v2"] as? JsonObject)?.get("timeline") as? JsonObject,
            (userResult["timeline"] as? JsonObject)?.get("timeline") as? JsonObject,
        )

        val rawTweets = mutableListOf<JsonObject>()
        var bottomCursor: String? = null
        for (tl in timelineContainers) {
            val instructions = tl["instructions"] as? JsonArray ?: continue
            for (insEl in instructions) {
                val ins = insEl as? JsonObject ?: continue
                (ins["entry"] as? JsonObject)?.let { entry ->
                    extractBottomCursorFromEntry(entry)?.let { bottomCursor = it }
                    collectTweetObjectsFromEntry(entry, rawTweets)
                }
                (ins["entries"] as? JsonArray)?.forEach { eEl ->
                    val entry = eEl as? JsonObject ?: return@forEach
                    extractBottomCursorFromEntry(entry)?.let { bottomCursor = it }
                    collectTweetObjectsFromEntry(entry, rawTweets)
                }
                (ins["moduleItems"] as? JsonArray)?.forEach { mEl ->
                    val mObj = mEl as? JsonObject ?: return@forEach
                    extractTweetResultFromItem(mObj["item"] as? JsonObject)?.let { rawTweets.add(it) }
                }
            }
        }

        val out = mutableListOf<PostRef>()
        for (rawTweet in rawTweets) {
            val parsed = extractGraphQlTweetData(rawTweet, includeQuoteFallback = false) ?: continue
            if (parsed.isRetweet) continue
            if (!parsed.author.equals(expectedHandle, ignoreCase = true)) continue
            val urls = parsed.allMediaUrls
            if (urls.isEmpty()) continue
            out.add(
                PostRef(
                    id = parsed.id,
                    caption = parsed.caption.ifBlank { "Postingan @$expectedHandle" },
                    createdAt = parsed.createdAtMs,
                    isStory = false,
                    isPhoto = parsed.onlyPhotos,
                    mediaUrls = urls,
                ),
            )
        }
        return MediaArchivePage(
            posts = out.distinctBy { it.id },
            nextCursor = bottomCursor,
            hasMore = rawTweets.isNotEmpty() && bottomCursor != null,
            rawItemCount = rawTweets.size,
        )
    }

    private fun extractBottomCursorFromEntry(entry: JsonObject): String? {
        val content = entry["content"] as? JsonObject ?: return null
        val candidates = listOfNotNull(
            content,
            content["itemContent"] as? JsonObject,
            content["item_content"] as? JsonObject,
        )
        for (c in candidates) {
            val cursorType = c["cursorType"]?.jsonPrimitive?.contentOrNull
                ?: c["cursor_type"]?.jsonPrimitive?.contentOrNull
            if (cursorType.equals("Bottom", ignoreCase = true)) {
                return c["value"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            }
        }
        return null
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

    fun extractSsrTimelinePosts(html: String, expectedHandle: String): List<PostRef> {
        if (!html.contains("profile_") && !html.contains("instructions")) return emptyList()
        val results = mutableListOf<PostRef>()
        var searchFrom = 0
        val marker = "value:\""
        while (searchFrom < html.length) {
            val startIdx = html.indexOf(marker, searchFrom)
            if (startIdx < 0) break
            var cursor = startIdx + marker.length
            var escaped = false
            while (cursor < html.length) {
                val ch = html[cursor]
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') break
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

    suspend fun fetchRecentMediaPosts(
        handle: String,
        limit: Int = 12,
        sessionCookie: String? = null,
    ): List<PostRef> {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) return emptyList()

        val rssItems = fetchFromMediaRss(clean) { body ->
            parseFxTwitterMediaRss(body, clean).takeIf { it.isNotEmpty() }
        }.orEmpty()

        if (rssItems.isNotEmpty()) {
            val sorted = rssItems.distinctBy { it.id }.sortedByDescending { it.createdAt }.take(limit)
            val now = TimeUtil.currentTimeMillis()
            var detailBudget = 5

            return sorted.map { ref ->
                val ageMs = now - ref.createdAt
                val shouldResolveDetail = ref.createdAt > 0L && ageMs <= 26 * 3600_000L && detailBudget > 0
                if (!shouldResolveDetail) {
                    ref
                } else {
                    detailBudget--
                    runCatching {
                        val detailed = resolve("https://x.com/$clean/status/${ref.id}", sessionCookie)
                        ref.copy(
                            caption = detailed.caption.ifBlank { ref.caption },
                            isPhoto = detailed.extension == "jpg",
                            mediaUrls = detailed.mediaUrls.ifEmpty { ref.mediaUrls },
                        )
                    }.getOrDefault(ref)
                }
            }
        }

        val session = parseTwitterSession(sessionCookie) ?: return emptyList()
        val authPosts = fetchAuthenticatedTimeline(clean, session)
        if (authPosts.isEmpty()) return emptyList()
        return authPosts.distinctBy { it.id }.sortedByDescending { it.createdAt }.take(limit)
    }

    private suspend inline fun <T> fetchFromMediaRss(
        handle: String,
        count: Int? = null,
        parse: (String) -> T?,
    ): T? {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) return null
        val suffix = if (count != null && count > 0) "?count=$count" else ""
        val feedUrls = listOf(
            "https://fxtwitter.com/$clean/media.xml$suffix",
            "https://fixupx.com/$clean/media.xml$suffix",
        )
        for (feedUrl in feedUrls) {
            for (attempt in 0 until 2) {
                val body = runCatching {
                    KtorHttp.getText(
                        feedUrl,
                        headers = mapOf(
                            "User-Agent" to KtorHttp.UA_WEB,
                            "Accept" to "application/rss+xml,application/xml,text/xml,*/*;q=0.8",
                        ),
                    )
                }.getOrNull()
                if (!body.isNullOrBlank()) {
                    val parsed = runCatching { parse(body) }.getOrNull()
                    if (parsed != null) return parsed
                }
                if (attempt == 0) delay(200)
            }
        }
        return null
    }

    private suspend fun fetchFxTwitterProfileMediaPage(
        handle: String,
        cursor: String?,
        count: Int = 100,
    ): MediaArchivePage? {
        val encodedCursor = cursor?.takeIf { it.isNotBlank() }?.let { "&cursor=${TextCodec.encodeUrlParam(it)}" }.orEmpty()
        val url = "https://api.fxtwitter.com/2/profile/$handle/media?count=$count$encodedCursor"
        val backoffMs = longArrayOf(0L, 1000L, 2400L)
        for (attempt in backoffMs.indices) {
            if (backoffMs[attempt] > 0L) delay(backoffMs[attempt])
            val resp = runCatching {
                KtorHttp.getRaw(
                    url,
                    referer = "https://x.com/",
                    headers = mapOf(
                        "User-Agent" to KtorHttp.UA_WEB,
                        "Accept" to "application/json",
                    ),
                )
            }.getOrNull() ?: continue

            if (resp.statusCode == 404 || resp.statusCode == 401 || resp.statusCode == 403) {
                return null
            }
            if (resp.isSuccessful && resp.body.isNotBlank()) {
                val parsed = parseFxTwitterMediaPage(resp.body, handle)
                if (parsed != null) return parsed
                val jsonCode = runCatching {
                    json.parseToJsonElement(resp.body).jsonObject["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                }.getOrNull()
                if (jsonCode == 404 || jsonCode == 401 || jsonCode == 403) return null
            }
        }
        return null
    }

    private suspend fun fetchAuthenticatedTimelinePage(
        handle: String,
        session: TwitterSession,
        cursor: String? = null,
    ): MediaArchivePage? {
        val vars = linkedMapOf<String, Any?>(
            "screenName" to handle,
            "count" to 40,
            "cursor" to cursor,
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

        val gqlPage = runCatching {
            val body = callGraphQl(OP_USER_TWEETS, session, vars)
            parseGraphQlTimelinePage(body, handle)
        }.getOrElse { err ->
            if (err.message?.contains("Session ID X/Twitter", ignoreCase = true) == true) throw err
            null
        }
        if (gqlPage != null && (gqlPage.rawItemCount > 0 || gqlPage.posts.isNotEmpty() || cursor != null)) {
            return gqlPage
        }
        if (cursor != null) return null

        val cachedCt0 = cacheMutex.withLock { ct0Cache[session.authToken] }
        val activeCt0 = cachedCt0 ?: session.ct0 ?: randomCsrfToken()
        val ssrPosts = runCatching {
            val raw = KtorHttp.getRaw(
                "https://x.com/$handle",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_WEB,
                    "Cookie" to session.cookieHeader(activeCt0),
                    "Accept" to "text/html,application/xhtml+xml",
                ),
            )
            if (!raw.isSuccessful) emptyList() else extractSsrTimelinePosts(raw.body, handle)
        }.getOrDefault(emptyList())
        return if (ssrPosts.isNotEmpty()) MediaArchivePage(posts = ssrPosts, hasMore = false) else null
    }

    /**
     * Memindai dan mengalirkan seluruh postingan foto maupun video akun X/Twitter halaman demi halaman
     * menggunakan API publik FxTwitter (tanpa batas 24 jam) serta fallback GraphQL terautentikasi
     * (untuk akun privat) dan feed RSS 100 item terbaru.
     */
    suspend fun fetchAllMediaPostsPaged(
        handle: String,
        sessionCookie: String? = null,
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, page: MediaArchivePage) -> Unit,
    ): BulkArchiveFetchSummary {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) throw PlatformException("Username Twitter / X tidak boleh kosong.")
        val session = parseTwitterSession(sessionCookie)
        val seenIds = HashSet<String>()
        val seenCursors = HashSet<String>()

        var pagesFetched = 0
        var totalMedia = 0
        var source = "fxtwitter-api"
        var cursor: String? = null
        var exhausted = false
        var partialError: String? = null

        val firstFxPage = fetchFxTwitterProfileMediaPage(clean, cursor = null, count = 100)
        if (firstFxPage != null) {
            var currentPage: MediaArchivePage? = firstFxPage
            var consecutiveNoMedia = 0
            while (currentPage != null && !shouldStop()) {
                pagesFetched++
                val uniquePosts = currentPage.posts.filter { seenIds.add(it.id) }
                totalMedia += uniquePosts.size
                onPage(
                    pagesFetched,
                    currentPage.copy(posts = uniquePosts),
                )
                if (uniquePosts.isEmpty() && currentPage.rawItemCount > 0) consecutiveNoMedia++ else consecutiveNoMedia = 0

                val nextCur = currentPage.nextCursor
                if (!currentPage.hasMore || nextCur == null || !seenCursors.add(nextCur) || consecutiveNoMedia >= 4) {
                    exhausted = true
                    break
                }
                if (pagesFetched >= maxPages) {
                    exhausted = false
                    break
                }
                cursor = nextCur
                delay(550L)
                if (shouldStop()) break
                val nextPage = fetchFxTwitterProfileMediaPage(clean, cursor = cursor, count = 100)
                if (nextPage == null) {
                    partialError = "Pengambilan halaman berikutnya tertahan sementara pada halaman ${pagesFetched + 1}."
                    break
                }
                currentPage = nextPage
            }
            return BulkArchiveFetchSummary(
                pagesFetched = pagesFetched,
                totalMediaPosts = totalMedia,
                exhausted = exhausted,
                source = source,
                partialError = partialError,
            )
        }

        if (session != null) {
            source = "x-graphql"
            var currentPage = fetchAuthenticatedTimelinePage(clean, session, cursor = null)
            var consecutiveEmptyMedia = 0
            while (currentPage != null && !shouldStop()) {
                pagesFetched++
                val uniquePosts = currentPage.posts.filter { seenIds.add(it.id) }
                totalMedia += uniquePosts.size
                onPage(pagesFetched, currentPage.copy(posts = uniquePosts))
                if (uniquePosts.isEmpty()) consecutiveEmptyMedia++ else consecutiveEmptyMedia = 0

                val nextCur = currentPage.nextCursor
                if (!currentPage.hasMore || nextCur == null || !seenCursors.add(nextCur) || consecutiveEmptyMedia >= 6) {
                    exhausted = true
                    break
                }
                if (pagesFetched >= maxPages) break
                delay(650L)
                if (shouldStop()) break
                val nextPage = fetchAuthenticatedTimelinePage(clean, session, cursor = nextCur)
                if (nextPage == null) {
                    partialError = "Timeline X berhenti sementara pada halaman ${pagesFetched + 1}."
                    break
                }
                currentPage = nextPage
            }
            if (pagesFetched > 0) {
                return BulkArchiveFetchSummary(
                    pagesFetched = pagesFetched,
                    totalMediaPosts = totalMedia,
                    exhausted = exhausted,
                    source = source,
                    partialError = partialError,
                )
            }
        }

        // Fallback terakhir: RSS media.xml (maks 100 item terbaru)
        val rssPosts = fetchFromMediaRss(clean, count = 100) { body ->
            parseFxTwitterMediaRss(body, clean).distinctBy { it.id }.takeIf { it.isNotEmpty() }
        }.orEmpty()
        if (rssPosts.isNotEmpty()) {
            onPage(1, MediaArchivePage(posts = rssPosts, nextCursor = null, hasMore = false, rawItemCount = rssPosts.size))
            return BulkArchiveFetchSummary(
                pagesFetched = 1,
                totalMediaPosts = rssPosts.size,
                exhausted = true,
                source = "fxtwitter-rss",
            )
        }

        val hint = if (session == null) {
            " Jika @$clean akun privat, isi Session ID X di Setelan -> Lanjutan terlebih dahulu."
        } else {
            " Pastikan @${clean} benar dan sudah menyetujui follow jika akun privat."
        }
        throw PlatformException("Gagal memuat daftar postingan X/Twitter @$clean.$hint")
    }

    suspend fun fetchRssChannelUser(handle: String): AccountCheck? =
        fetchFromMediaRss(handle) { body -> parseFxTwitterChannelUser(body, handle) }

    private fun userByScreenNameVars(handle: String, isLoggedIn: Boolean): LinkedHashMap<String, Any?> = linkedMapOf(
        "screenName" to handle,
        "withIdentity" to false,
        "__relay_internal__pv__xclientsfeaturesappviewercansendmoneyrelayprovider" to false,
        "__relay_internal__pv__xclientsfeaturesappviewerisloggedinrelayprovider" to isLoggedIn,
    )

    suspend fun fetchAuthenticatedUser(handle: String, session: TwitterSession): AccountCheck? {
        val body = callGraphQl(OP_USER_BY_SCREEN_NAME, session, userByScreenNameVars(handle, isLoggedIn = true))
        return parseGraphQlUserByScreenName(body, handle)
    }

    suspend fun fetchGuestUser(handle: String): AccountCheck? = runCatching {
        val body = callGraphQl(OP_USER_BY_SCREEN_NAME, null, userByScreenNameVars(handle, isLoggedIn = false))
        parseGraphQlUserByScreenName(body, handle)
    }.getOrNull()

    private suspend fun fetchAuthenticatedTimeline(handle: String, session: TwitterSession): List<PostRef> =
        fetchAuthenticatedTimelinePage(handle, session, cursor = null)?.posts.orEmpty()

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

    private suspend fun callGraphQl(
        opName: String,
        session: TwitterSession?,
        initialVars: Map<String, Any?>,
    ): String {
        val vars = LinkedHashMap(initialVars)
        var qid = cacheMutex.withLock { queryIdCache[opName] }
            ?: error("QueryId X untuk $opName tidak tersedia")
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
            val encodedVars = TextCodec.encodeUrlParam(varsJson)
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
                    qid = cacheMutex.withLock { queryIdCache[opName] } ?: qid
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

    private suspend fun executeGuestXGet(url: String): Pair<Int, String> {
        val tokenResp = KtorHttp.postRaw(
            "https://api.x.com/1.1/guest/activate.json",
            body = "",
            headers = mapOf(
                "User-Agent" to KtorHttp.UA_WEB,
                "Authorization" to X_WEB_BEARER,
            ),
        )
        if (!tokenResp.isSuccessful) return tokenResp.statusCode to ""
        val guestToken = runCatching {
            json.parseToJsonElement(tokenResp.body).jsonObject["guest_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: return 403 to ""

        val res = KtorHttp.getRaw(
            url,
            referer = "https://x.com/",
            headers = mapOf(
                "User-Agent" to KtorHttp.UA_WEB,
                "Authorization" to X_WEB_BEARER,
                "x-guest-token" to guestToken,
                "x-twitter-active-user" to "yes",
                "x-twitter-client-language" to "en",
            ),
        )
        return res.statusCode to res.body
    }

    fun extractMissingRelayVariables(errorBody: String): List<String> {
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

    private suspend fun executeAuthenticatedXGet(url: String, session: TwitterSession): Pair<Int, String> {
        var activeCt0 = session.ct0?.takeIf { it.isNotBlank() }
            ?: cacheMutex.withLock { ct0Cache[session.authToken] }
            ?: randomCsrfToken()

        repeat(2) { attempt ->
            val resp = KtorHttp.getRaw(
                url,
                referer = "https://x.com/",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_WEB,
                    "Authorization" to X_WEB_BEARER,
                    "x-twitter-auth-type" to "OAuth2Session",
                    "x-twitter-active-user" to "yes",
                    "x-twitter-client-language" to "en",
                    "x-csrf-token" to activeCt0,
                    "Cookie" to session.cookieHeader(activeCt0),
                    "Origin" to "https://x.com",
                ),
            )
            val setCt0 = extractCt0FromHeaders(resp.setCookies)
            if (!setCt0.isNullOrBlank()) {
                cacheMutex.withLock { ct0Cache[session.authToken] = setCt0 }
            }
            if (resp.statusCode == 403 && attempt == 0 && !setCt0.isNullOrBlank() && setCt0 != activeCt0) {
                activeCt0 = setCt0
                return@repeat
            }
            return resp.statusCode to resp.body
        }
        return 403 to ""
    }

    private fun extractCt0FromHeaders(setCookies: List<String>): String? {
        for (sc in setCookies) {
            val kv = sc.substringBefore(';').trim()
            val eq = kv.indexOf('=')
            if (eq > 0 && kv.substring(0, eq).trim().equals("ct0", ignoreCase = true)) {
                return kv.substring(eq + 1).trim().takeIf { it.isNotBlank() }
            }
        }
        return null
    }

    private fun randomCsrfToken(): String {
        val bytes = Random.nextBytes(16)
        return bytes.joinToString("") { b ->
            val v = b.toInt() and 0xFF
            v.toString(16).padStart(2, '0')
        }
    }

    private suspend fun refreshXWebQueryIds(): Boolean {
        val now = TimeUtil.currentTimeMillis()
        val allowed = cacheMutex.withLock {
            if (now - lastQueryRefreshMs < 5 * 60_000L) false else {
                lastQueryRefreshMs = now
                true
            }
        }
        if (!allowed) return false

        val homeHtml = runCatching { KtorHttp.getText("https://x.com/home", referer = "https://x.com/") }.getOrNull()
            ?: return false
        val entryUrl = ENTRY_JS_REGEX.find(homeHtml)?.value ?: return false
        val baseUrl = entryUrl.substringBeforeLast('/') + "/"
        val entryJs = runCatching { KtorHttp.getText(entryUrl) }.getOrNull() ?: return false

        val chunkUrls = ASSET_CHUNK_REGEX.findAll(entryJs).map { it.value }.toMutableSet()
        val collected = LinkedHashMap<String, String>()
        val scanned = mutableSetOf<String>()

        for (rel in chunkUrls.toList()) {
            if (!scanned.add(rel)) continue
            val js = runCatching { KtorHttp.getText(baseUrl + rel) }.getOrNull() ?: continue
            collected.putAll(parseXWebQueryDefinitions(js))
            if (js.contains("UsernameProfile") || js.contains("TweetResultByRestId") || rel.startsWith("assets/C3m")) {
                REL_CHUNK_REGEX.findAll(js).take(25).forEach { m ->
                    val sub = "assets/${m.groupValues[1]}"
                    if (scanned.add(sub)) {
                        runCatching { KtorHttp.getText(baseUrl + sub) }.getOrNull()?.let {
                            collected.putAll(parseXWebQueryDefinitions(it))
                        }
                    }
                }
            }
        }
        if (collected.isNotEmpty()) {
            cacheMutex.withLock { queryIdCache.putAll(collected) }
            return true
        }
        return false
    }

    fun parseXWebQueryDefinitions(jsText: String): Map<String, String> {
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

    fun parseFxTwitterChannelUser(xml: String, expectedHandle: String): AccountCheck? {
        val trimmed = xml.trim()
        if (!trimmed.contains("<channel", ignoreCase = true)) return null
        val root = XmlParser.parse(trimmed) ?: return null
        val channel = if (root.localName.equals("channel", ignoreCase = true)) {
            root
        } else {
            root.descendants("channel").firstOrNull() ?: return null
        }

        val title = channel.directChildText("title").orEmpty()
        val link = channel.directChildText("link").orEmpty()

        val titleHandle = Regex("""\(@([A-Za-z0-9_]{1,30})\)\s*$""").find(title)?.groupValues?.getOrNull(1)
        val linkHandle = link.takeIf { it.isNotBlank() }?.let { extractAuthorHandle(it) }
        val handle = titleHandle ?: linkHandle ?: return null
        if (!handle.equals(expectedHandle, ignoreCase = true)) return null

        val displayName = title.replace(Regex("""\s*\(@[A-Za-z0-9_]{1,30}\)\s*$"""), "").trim().ifBlank { handle }
        val rawAvatar = channel.firstDirectChild("image")?.directChildText("url")
            ?.takeIf { it.startsWith("http", ignoreCase = true) }

        return AccountCheck(handle, displayName, upgradeAvatarUrl(rawAvatar))
    }

    fun parseFxTwitterMediaRss(xml: String, expectedHandle: String): List<PostRef> {
        val trimmed = xml.trim()
        if (!trimmed.contains("<item", ignoreCase = true)) return emptyList()
        val root = XmlParser.parse(trimmed) ?: return emptyList()
        val items: List<XmlNode> = root.descendants("item")
        val out = mutableListOf<PostRef>()

        for (item in items) {
            val link = childText(item, "link").ifBlank { childText(item, "guid") }.trim()
            val tweetId = tweetIdFrom(link) ?: continue

            val linkAuthor = extractAuthorHandle(link)
            if (linkAuthor != null && !linkAuthor.equals(expectedHandle, ignoreCase = true)) continue

            val title = childText(item, "title").trim()
            val descHtml = childText(item, "description").trim()
            val pubDateStr = childText(item, "pubDate").trim()
            val createdAt = TimeUtil.parseRfc2822ToMillis(pubDateStr)

            val mediaUrls = mutableListOf<String>()
            var hasVideo = false
            for (enc in item.descendants("enclosure")) {
                val url = enc.attr("url").trim()
                val mime = enc.attr("type").trim().lowercase()
                if (url.startsWith("http")) {
                    mediaUrls.add(url)
                    if (mime.contains("video") || url.contains(".mp4", ignoreCase = true)) hasVideo = true
                }
            }
            if (descHtml.isNotBlank()) {
                IMG_SRC_REGEX.findAll(descHtml).forEach { m ->
                    val imgUrl = m.groupValues[1].trim()
                    if (imgUrl.startsWith("http") && imgUrl !in mediaUrls) mediaUrls.add(imgUrl)
                }
            }

            val caption = cleanRssCaption(title.ifBlank { descHtml })
            out.add(
                PostRef(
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

    private fun childText(parent: XmlNode, tagName: String): String =
        parent.directChildText(tagName) ?: parent.descendants(tagName).firstOrNull()?.textContent.orEmpty()

    private fun cleanRssCaption(raw: String): String =
        XmlParser.decodeXmlEntities(raw.replace(Regex("<[^>]+>"), " "))
            .replace(Regex("\\s+"), " ")
            .trim()
}
