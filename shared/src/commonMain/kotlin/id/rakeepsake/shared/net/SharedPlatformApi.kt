package id.rakeepsake.shared.net

import id.rakeepsake.data.Platform
import id.rakeepsake.net.AccountCheck
import id.rakeepsake.net.LiveStatus
import id.rakeepsake.net.PlatformException
import id.rakeepsake.net.PostRef
import id.rakeepsake.net.ResolvedAccountInfo
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.TimeUtil
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class TikTokWebProfile(
    val uniqueId: String,
    val nickname: String,
    val userId: String?,
    val secUid: String?,
    val avatarUrl: String?,
)

data class TikTokHtmlParseResult(
    val profile: TikTokWebProfile?,
    val statusCode: Int?,
)

/** API platform lintas-OS (TikTok, X/Twitter, Instagram, SHOWROOM, IDN) murni Kotlin. */
object SharedPlatformApi {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val expiresRegex = Regex("""(?:^|[?&])x-expires=(\d+)""", RegexOption.IGNORE_CASE)
    private val terminalMissingCodes = setOf(10203, 10204, 10221, 10223)
    private val cacheMutex = Mutex()
    private val tiktokUserCache = mutableMapOf<String, Pair<String, String>>()

    fun isAvatarUrlExpiredOrBlank(url: String?, nowEpochSec: Long = TimeUtil.currentTimeMillis() / 1000L): Boolean {
        if (url.isNullOrBlank()) return true
        val exp = expiresRegex.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false
        return nowEpochSec >= exp - 3600L
    }

    private fun isPreferredAvatarFormat(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return !path.endsWith(".heic") && !path.endsWith(".heif") && !path.endsWith(".avif")
    }

    fun extractAvatarUrl(obj: JsonObject?): String? {
        if (obj == null) return null
        val keys = listOf("avatarLarger", "avatarMedium", "avatarThumb", "avatar_large", "avatar_medium", "avatar_thumb", "avatar")
        val candidates = mutableListOf<String>()
        for (k in keys) {
            val el = obj[k] ?: continue
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) }?.let { candidates.add(it) }
                is JsonObject -> (el["url_list"] as? JsonArray ?: el["urlList"] as? JsonArray)?.forEach { item ->
                    (item as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) }?.let { candidates.add(it) }
                }
                is JsonArray -> el.forEach { item ->
                    (item as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) }?.let { candidates.add(it) }
                }
                else -> Unit
            }
        }
        return candidates.firstOrNull { isPreferredAvatarFormat(it) } ?: candidates.firstOrNull()
    }

    fun parseTikTokOpenGraphFromHtml(html: String, expectedHandle: String): TikTokWebProfile? {
        val rawImage = TextCodec.extractMetaContent(html, "og:image")
            ?: TextCodec.extractMetaContent(html, "twitter:image")
            ?: return null
        if (!rawImage.startsWith("http", ignoreCase = true)) return null
        val lowerImg = rawImage.lowercase()
        if (
            lowerImg.contains("tiktok-web-common") ||
            lowerImg.contains("poster-square") ||
            lowerImg.contains("tiktok-logo") ||
            lowerImg.contains("/obj/tiktok-web")
        ) return null

        val appLink = TextCodec.extractMetaContent(html, "al:android:url") ?: TextCodec.extractMetaContent(html, "al:ios:url")
        if (appLink != null && appLink.contains("://feed", ignoreCase = true) && !appLink.contains("user/profile/", ignoreCase = true)) {
            return null
        }
        val userId = appLink?.let { Regex("""user/profile/(\d+)""").find(it)?.groupValues?.getOrNull(1) }

        val ogUrl = TextCodec.extractMetaContent(html, "og:url")
        val urlHandle = ogUrl?.let { Regex("""/@([a-zA-Z0-9._]+)""").find(it)?.groupValues?.getOrNull(1) }
        if (urlHandle != null && !urlHandle.equals(expectedHandle, ignoreCase = true)) return null

        val rawTitle = TextCodec.extractMetaContent(html, "og:title")
            ?: Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)?.trim()
        if (rawTitle != null && (
                rawTitle.startsWith("Visit TikTok", ignoreCase = true) ||
                    rawTitle.startsWith("Kunjungi TikTok", ignoreCase = true) ||
                    rawTitle.equals("TikTok", ignoreCase = true)
                )
        ) return null

        val cleanNick = rawTitle
            ?.replace(Regex("""\s+(?:on|di)\s+TikTok\s*$""", RegexOption.IGNORE_CASE), "")
            ?.trim()?.takeIf { it.isNotBlank() } ?: (urlHandle ?: expectedHandle)

        return TikTokWebProfile(urlHandle ?: expectedHandle, cleanNick, userId, null, rawImage)
    }

    fun parseTikTokUserDetailFromHtml(html: String, expectedHandle: String): TikTokHtmlParseResult {
        val marker = "__UNIVERSAL_DATA_FOR_REHYDRATION__"
        val start = html.indexOf(marker)
        if (start < 0) return TikTokHtmlParseResult(null, null)
        val first = html.indexOf('>', start)
        if (first < 0) return TikTokHtmlParseResult(null, null)
        val last = html.indexOf("</script>", first)
        if (last <= first + 1) return TikTokHtmlParseResult(null, null)

        return runCatching {
            val payload = html.substring(first + 1, last)
            val root = json.parseToJsonElement(payload).jsonObject
            val userDetail = (root["__DEFAULT_SCOPE__"] as? JsonObject)?.get("webapp.user-detail") as? JsonObject
            val statusCode = userDetail?.get("statusCode")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val userObj = (userDetail?.get("userInfo") as? JsonObject)?.get("user") as? JsonObject
                ?: return@runCatching TikTokHtmlParseResult(null, statusCode)

            val uniqueId = userObj["uniqueId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (uniqueId.isBlank() || !uniqueId.equals(expectedHandle, ignoreCase = true)) {
                return@runCatching TikTokHtmlParseResult(null, statusCode)
            }
            val id = userObj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val secUid = userObj["secUid"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val nickname = userObj["nickname"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: uniqueId
            val avatar = extractAvatarUrl(userObj)
            TikTokHtmlParseResult(TikTokWebProfile(uniqueId, nickname, id, secUid, avatar), statusCode)
        }.getOrElse { TikTokHtmlParseResult(null, null) }
    }

    suspend fun tiktokLive(handle: String, cookie: String? = null): LiveStatus {
        val h = handle.removePrefix("@").trim()
        val cookieHeader = cookie?.let { c -> if (c.contains("=")) c else "sessionid=$c; sessionid_ss=$c; sid_tt=$c" }
        val url = "https://www.tiktok.com/api-live/user/room/?aid=1988&app_name=tiktok_web" +
            "&device_platform=web_pc&uniqueId=$h&sourceType=54"
        val headers = mutableMapOf("User-Agent" to KtorHttp.UA_WEB, "Referer" to "https://www.tiktok.com/@$h/live", "Accept" to "*/*")
        if (!cookieHeader.isNullOrBlank()) headers["Cookie"] = cookieHeader

        val body = try {
            KtorHttp.getText(url, referer = "https://www.tiktok.com/@$h/live", headers = headers)
        } catch (_: Exception) {
            return LiveStatus(false)
        }

        return try {
            val root = json.parseToJsonElement(body).jsonObject
            val data = root["data"] as? JsonObject ?: return LiveStatus(false)
            val liveRoom = data["liveRoom"] as? JsonObject
            val user = data["user"] as? JsonObject
            val status = liveRoom?.get("status")?.jsonPrimitive?.content?.toIntOrNull()
                ?: user?.get("status")?.jsonPrimitive?.content?.toIntOrNull()
                ?: data["status"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: 0
            val userAvatar = extractAvatarUrl(user)
            if (status != 2) return LiveStatus(false, avatarUrl = userAvatar)

            val title = liveRoom?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: "${user?.get("nickname")?.jsonPrimitive?.content ?: h} Live"
            val viewers = (liveRoom?.get("liveRoomStats") as? JsonObject)?.get("userCount")?.jsonPrimitive?.content?.toLongOrNull()
                ?: (data["stats"] as? JsonObject)?.get("followerCount")?.jsonPrimitive?.content?.toLongOrNull()
            val streamUrl = extractTiktokLiveStream(liveRoom, data)
                ?: throw PlatformException("Live terdeteksi pada @$h tapi URL stream tidak tersedia.")
            LiveStatus(true, streamUrl, title, viewers, userAvatar)
        } catch (_: Exception) {
            LiveStatus(false)
        }
    }

    private fun extractTiktokLiveStream(liveRoom: JsonObject?, data: JsonObject?): String? {
        if (liveRoom != null) {
            val streamDataObj = (liveRoom["streamData"] as? JsonObject) ?: (liveRoom["hevcStreamData"] as? JsonObject)
            val streamDataRaw = (streamDataObj?.get("pull_data") as? JsonObject)?.get("stream_data")?.jsonPrimitive?.content
            if (!streamDataRaw.isNullOrBlank()) {
                runCatching {
                    val sdData = json.parseToJsonElement(streamDataRaw).jsonObject["data"] as? JsonObject
                    if (sdData != null) {
                        val preferredQualities = listOf("hd", "origin", "uhd_60", "hd_60", "sd", "ld", "auto")
                        val streamSources = listOf("main", "backup")
                        for (q in preferredQualities) {
                            val qObj = sdData[q] as? JsonObject ?: continue
                            for (src in streamSources) {
                                (qObj[src] as? JsonObject)?.get("hls")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
                            }
                        }
                        for ((_, qElem) in sdData) {
                            val qObj = qElem as? JsonObject ?: continue
                            for (src in streamSources) {
                                (qObj[src] as? JsonObject)?.get("hls")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
                            }
                        }
                        val sUrl = (liveRoom["streamUrl"] as? JsonObject) ?: (liveRoom["stream_url"] as? JsonObject)
                        sUrl?.get("hls_pull_url")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
                        for (q in preferredQualities) {
                            val qObj = sdData[q] as? JsonObject ?: continue
                            for (src in streamSources) {
                                (qObj[src] as? JsonObject)?.get("flv")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
                            }
                        }
                    }
                }
            }
            val sUrl = (liveRoom["streamUrl"] as? JsonObject) ?: (liveRoom["stream_url"] as? JsonObject)
            streamUrlFrom(sUrl)?.let { return it }
        }
        return streamUrlFrom(data?.get("stream_url") as? JsonObject)
    }

    private fun streamUrlFrom(o: JsonObject?): String? {
        if (o == null) return null
        o["hls_pull_url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
        (o["flv_pull_url"] as? JsonObject)?.values?.firstOrNull()?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
        o["flv_pull_url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { return it }
        return o["rtmp_pull_url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
    }

    suspend fun fetchAccountAvatar(
        platform: String,
        handle: String,
        twitterCookie: String? = null,
        instagramCookie: String? = null,
    ): String? = when (platform.uppercase()) {
        "TIKTOK" -> tiktokCheck(handle).avatarUrl
        "SHOWROOM" -> showroomCheck(handle).avatarUrl
        "IDN" -> idnCheck(handle).avatarUrl
        "TWITTER" -> twitterCheck(handle, twitterCookie).avatarUrl
        "INSTAGRAM" -> instagramCheck(handle, instagramCookie).avatarUrl
        else -> null
    }

    private suspend fun fetchTikTokWebProfile(
        handle: String,
        cookieHeader: String? = null,
        allowCookieFallback: Boolean = false,
    ): Pair<TikTokHtmlParseResult, String> {
        val h = handle.removePrefix("@").trim()
        val baseHeaders = mapOf(
            "User-Agent" to KtorHttp.UA_MOBILE,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Referer" to "https://www.tiktok.com/",
        )
        var cookies = ""
        var result = TikTokHtmlParseResult(null, null)

        runCatching {
            val fetched = KtorHttp.getTextWithCookies("https://www.tiktok.com/@$h", referer = "https://www.tiktok.com/", headers = baseHeaders)
            cookies = KtorHttp.mergeCookies(cookies, fetched.cookies)
            result = parseTikTokUserDetailFromHtml(fetched.body, h)
        }
        if (result.profile == null && result.statusCode !in terminalMissingCodes) {
            runCatching {
                val webHeaders = baseHeaders.toMutableMap().apply { put("User-Agent", KtorHttp.UA_WEB) }
                val fetched = KtorHttp.getTextWithCookies("https://www.tiktok.com/@$h", referer = "https://www.tiktok.com/", headers = webHeaders)
                cookies = KtorHttp.mergeCookies(cookies, fetched.cookies)
                result = parseTikTokUserDetailFromHtml(fetched.body, h)
            }
        }
        if (result.profile == null && allowCookieFallback && !cookieHeader.isNullOrBlank() && result.statusCode !in terminalMissingCodes) {
            runCatching {
                val authHeaders = baseHeaders.toMutableMap().apply { put("Cookie", cookieHeader) }
                val fetched = KtorHttp.getTextWithCookies("https://www.tiktok.com/@$h", referer = "https://www.tiktok.com/", headers = authHeaders)
                cookies = KtorHttp.mergeCookies(cookies, fetched.cookies)
                result = parseTikTokUserDetailFromHtml(fetched.body, h)
            }
        }
        result.profile?.let { prof ->
            if (!prof.userId.isNullOrBlank() && !prof.secUid.isNullOrBlank()) {
                cacheMutex.withLock { tiktokUserCache[h.lowercase()] = prof.userId to prof.secUid }
            }
        }
        return result to cookies
    }

    private fun buildTikTokApiHeaders(referer: String, cookies: String = ""): Map<String, String> = buildMap {
        put("User-Agent", KtorHttp.UA_WEB)
        put("Referer", referer)
        put("Accept", "*/*")
        if (cookies.isNotBlank()) put("Cookie", cookies)
    }

    private suspend fun fetchTikTokOpenGraphProfile(handle: String): TikTokWebProfile? {
        val h = handle.removePrefix("@").trim()
        for (ua in listOf("WhatsApp/2.23.20.0", "facebookexternalhit/1.1")) {
            val profile = runCatching {
                val html = KtorHttp.getText(
                    "https://www.tiktok.com/@${h.lowercase()}",
                    headers = mapOf("User-Agent" to ua, "Accept-Language" to "en-US,en;q=0.9", "Accept" to "text/html,*/*"),
                )
                parseTikTokOpenGraphFromHtml(html, h)
            }.getOrNull()
            if (profile != null) return profile
        }
        return null
    }

    suspend fun tiktokCheck(handle: String): AccountCheck {
        val h = handle.removePrefix("@").trim()
        if (h.isBlank()) throw PlatformException("Username TikTok tidak boleh kosong.")

        var bestHandle = h
        var bestNick: String? = null
        var webSecUid: String? = null

        val (webRes, webCookies) = fetchTikTokWebProfile(h)
        webRes.profile?.let { prof ->
            bestHandle = prof.uniqueId.ifBlank { h }
            bestNick = prof.nickname
            webSecUid = prof.secUid
            if (!prof.avatarUrl.isNullOrBlank()) return AccountCheck(bestHandle, prof.nickname, prof.avatarUrl)
        }

        runCatching {
            val url = "https://www.tiktok.com/api-live/user/room/?aid=1988&app_name=tiktok_web&device_platform=web_pc&uniqueId=$h&sourceType=54"
            val referer = "https://www.tiktok.com/@$h/live"
            val body = KtorHttp.getText(url, referer = referer, headers = buildTikTokApiHeaders(referer, webCookies))
            val user = (json.parseToJsonElement(body).jsonObject["data"] as? JsonObject)?.get("user") as? JsonObject
            if (user != null) {
                val nickname = user["nickname"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: bestNick ?: h
                val avatar = extractAvatarUrl(user)
                if (bestNick == null) bestNick = nickname
                if (!avatar.isNullOrBlank()) return AccountCheck(bestHandle, nickname, avatar)
            }
        }

        val cachedSecUid = webSecUid ?: cacheMutex.withLock { tiktokUserCache[h.lowercase()]?.second }
        if (!cachedSecUid.isNullOrBlank()) {
            runCatching {
                val creatorUrl = "https://www.tiktok.com/api/creator/item_list/?aid=1988&app_language=en&app_name=tiktok_web&count=1&cursor=0&device_platform=web_pc&secUid=$cachedSecUid&type=1"
                val referer = "https://www.tiktok.com/@$h"
                val body = KtorHttp.getText(creatorUrl, referer = referer, headers = buildTikTokApiHeaders(referer, webCookies))
                val author = ((json.parseToJsonElement(body).jsonObject["itemList"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("author") as? JsonObject
                if (author != null) {
                    val nickname = author["nickname"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: bestNick ?: h
                    val avatar = extractAvatarUrl(author)
                    if (bestNick == null) bestNick = nickname
                    if (!avatar.isNullOrBlank()) return AccountCheck(bestHandle, nickname, avatar)
                }
            }
        }

        fetchTikTokOpenGraphProfile(h)?.let { og ->
            val nickname = og.nickname.ifBlank { bestNick ?: h }
            if (bestNick == null) bestNick = nickname
            if (!og.avatarUrl.isNullOrBlank()) return AccountCheck(bestHandle, nickname, og.avatarUrl)
        }

        runCatching {
            val infoBody = KtorHttp.getText("https://www.tikwm.com/api/user/info?unique_id=$h", referer = "https://www.tikwm.com/")
            val infoRoot = json.parseToJsonElement(infoBody).jsonObject
            if (infoRoot["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() == 0) {
                val uObj = (infoRoot["data"] as? JsonObject)?.get("user") as? JsonObject
                if (uObj != null) {
                    val nickname = uObj["nickname"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: bestNick ?: h
                    val avatar = extractAvatarUrl(uObj)
                    if (bestNick == null) bestNick = nickname
                    if (!avatar.isNullOrBlank()) return AccountCheck(bestHandle, nickname, avatar)
                }
            }
        }

        runCatching {
            val postsBody = KtorHttp.getText("https://www.tikwm.com/api/user/posts?unique_id=$h&count=1", referer = "https://www.tikwm.com/")
            val postsRoot = json.parseToJsonElement(postsBody).jsonObject
            if (postsRoot["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() == 0) {
                val author = (((postsRoot["data"] as? JsonObject)?.get("videos") as? JsonArray)?.firstOrNull() as? JsonObject)?.get("author") as? JsonObject
                val nickname = author?.get("nickname")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: bestNick ?: h
                val avatar = extractAvatarUrl(author)
                if (bestNick == null) bestNick = nickname
                if (!avatar.isNullOrBlank()) return AccountCheck(bestHandle, nickname, avatar)
            }
        }

        runCatching {
            val body = KtorHttp.getText("https://www.tiktok.com/oembed?url=https://www.tiktok.com/@${h.lowercase()}")
            val name = json.parseToJsonElement(body).jsonObject["author_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: bestNick ?: h
            return AccountCheck(bestHandle, name, null)
        }

        if (bestNick != null) return AccountCheck(bestHandle, bestNick!!, null)

        try {
            val (h2, name) = SharedTiktokAccount.check(h)
            return AccountCheck(h2, name ?: h2, null)
        } catch (_: Exception) {
            throw PlatformException("Akun TikTok @$h tidak ditemukan.")
        }
    }

    suspend fun tiktokRecentPosts(handle: String, limit: Int = 15, cookie: String? = null): List<PostRef> {
        val h = handle.removePrefix("@").trim()
        val cacheKey = h.lowercase()
        val cookieHeader = cookie?.let { c -> if (c.contains("=")) c else "sessionid=$c; sessionid_ss=$c; sid_tt=$c" }

        val items = mutableListOf<PostRef>()
        var webChainCookies = ""
        val cached = cacheMutex.withLock { tiktokUserCache[cacheKey] }
        var userId: String? = cached?.first
        var secUid: String? = cached?.second

        if (userId.isNullOrBlank() || secUid.isNullOrBlank()) {
            val (webRes, scrapedCookies) = fetchTikTokWebProfile(h, cookieHeader, allowCookieFallback = true)
            webChainCookies = KtorHttp.mergeCookies(webChainCookies, scrapedCookies)
            webRes.profile?.let { prof ->
                userId = prof.userId
                secUid = prof.secUid
            }
        }

        if (!userId.isNullOrBlank()) {
            runCatching {
                val storyUrl = "https://www.tiktok.com/api/story/item_list/?aid=1988&app_language=en&app_name=tiktok_web" +
                    "&device_platform=web_pc&cursor=0&authorId=$userId&loadBackward=false&count=20"
                val storyHeaders = buildTikTokApiHeaders("https://www.tiktok.com/@$h", cookieHeader.orEmpty())
                val storyFetched = KtorHttp.getTextWithCookies(storyUrl, referer = "https://www.tiktok.com/@$h", headers = storyHeaders)
                val storyCookies = KtorHttp.mergeCookies(webChainCookies, storyFetched.cookies).ifBlank { null }
                val itemList = json.parseToJsonElement(storyFetched.body).jsonObject["itemList"] as? JsonArray
                itemList?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    val authorUniqueId = (obj["author"] as? JsonObject)?.get("uniqueId")?.jsonPrimitive?.content
                    if (authorUniqueId != null && !authorUniqueId.equals(h, ignoreCase = true)) return@forEach
                    val storyId = obj["id"]?.jsonPrimitive?.content ?: return@forEach
                    val desc = obj["desc"]?.jsonPrimitive?.content ?: ""
                    val createTime = (obj["createTime"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0) * 1000
                    val imgPost = obj["imagePost"] as? JsonObject
                    val isPhoto = imgPost != null
                    val mediaUrls = extractTikTokItemMediaUrls(obj, imgPost, isPhoto)
                    val audioUrl = (obj["music"] as? JsonObject)?.get("playUrl")?.jsonPrimitive?.content
                    items.add(PostRef(storyId, if (desc.isNotBlank()) desc else "Story @$h", createTime, true, isPhoto, mediaUrls, audioUrl, storyCookies))
                }
            }
        }

        if (!secUid.isNullOrBlank()) {
            runCatching {
                val rndDeviceId = (7000000000000000000L..7999999999999999999L).random().toString()
                val cursor = TimeUtil.currentTimeMillis()
                val creatorUrl = "https://www.tiktok.com/api/creator/item_list/?aid=1988&app_language=en&app_name=tiktok_web" +
                    "&count=$limit&cursor=$cursor&device_id=$rndDeviceId&device_platform=web_pc&secUid=$secUid&type=1"
                val creatorHeaders = buildTikTokApiHeaders("https://www.tiktok.com/@$h", cookieHeader.orEmpty())
                val respFetched = KtorHttp.getTextWithCookies(creatorUrl, referer = "https://www.tiktok.com/@$h", headers = creatorHeaders)
                val creatorCookies = KtorHttp.mergeCookies(webChainCookies, respFetched.cookies).ifBlank { null }
                val itemList = json.parseToJsonElement(respFetched.body).jsonObject["itemList"] as? JsonArray
                itemList?.forEach { el ->
                    val obj = el as? JsonObject ?: return@forEach
                    val authorUniqueId = (obj["author"] as? JsonObject)?.get("uniqueId")?.jsonPrimitive?.content
                    if (authorUniqueId != null && !authorUniqueId.equals(h, ignoreCase = true)) return@forEach
                    val postId = obj["id"]?.jsonPrimitive?.content ?: return@forEach
                    val desc = obj["desc"]?.jsonPrimitive?.content ?: ""
                    val createTime = (obj["createTime"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0) * 1000
                    val imgPost = obj["imagePost"] as? JsonObject
                    val isPhoto = imgPost != null
                    val mediaUrls = extractTikTokItemMediaUrls(obj, imgPost, isPhoto)
                    val audioUrl = (obj["music"] as? JsonObject)?.get("playUrl")?.jsonPrimitive?.content
                    items.add(PostRef(postId, if (desc.isNotBlank()) desc else "Postingan @$h", createTime, false, isPhoto, mediaUrls, audioUrl, creatorCookies))
                }
            }
        }

        if (items.none { !it.isStory }) {
            runCatching {
                val body = KtorHttp.getText("https://www.tikwm.com/api/user/posts?unique_id=$h&count=$limit", referer = "https://www.tikwm.com/")
                val root = json.parseToJsonElement(body).jsonObject
                if ((root["code"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1) == 0) {
                    val videos = root["data"]?.jsonObject?.get("videos") as? JsonArray
                    videos?.forEach { el ->
                        val v = el as? JsonObject ?: return@forEach
                        val authorUniqueId = (v["author"] as? JsonObject)?.get("unique_id")?.jsonPrimitive?.content
                        if (authorUniqueId != null && !authorUniqueId.equals(h, ignoreCase = true)) return@forEach
                        val id = v["video_id"]?.jsonPrimitive?.content ?: return@forEach
                        items.add(PostRef(id, v["title"]?.jsonPrimitive?.content ?: "", (v["create_time"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0) * 1000))
                    }
                }
            }
        }

        return items.distinctBy { it.id }.sortedByDescending { it.createdAt }
    }

    private fun extractTikTokItemMediaUrls(obj: JsonObject, imgPost: JsonObject?, isPhoto: Boolean): List<String> {
        val mediaUrls = mutableListOf<String>()
        if (isPhoto) {
            (imgPost?.get("images") as? JsonArray)?.forEach { im ->
                val uList = ((im as? JsonObject)?.get("imageURL") as? JsonObject)?.get("urlList") as? JsonArray
                uList?.firstOrNull()?.jsonPrimitive?.content?.let { mediaUrls.add(it) }
            }
            if (mediaUrls.isEmpty()) {
                val uList = ((imgPost?.get("cover") as? JsonObject)?.get("imageURL") as? JsonObject)?.get("urlList") as? JsonArray
                uList?.firstOrNull()?.jsonPrimitive?.content?.let { mediaUrls.add(it) }
            }
        } else {
            val vid = obj["video"] as? JsonObject
            val url = vid?.get("playAddr")?.jsonPrimitive?.content ?: vid?.get("downloadAddr")?.jsonPrimitive?.content
            if (!url.isNullOrBlank()) mediaUrls.add(url)
        }
        return mediaUrls
    }

    fun detectPlatformHint(input: String): Platform? {
        val s = input.trim().lowercase()
        return when {
            s.contains("tiktok.com") || s.contains("vt.tiktok") || s.contains("vm.tiktok") -> Platform.TIKTOK
            s.contains("x.com/") || s.contains("twitter.com/") || s.contains("fxtwitter.com/") ||
                s.contains("vxtwitter.com/") || s.contains("fixupx.com/") || s.contains("t.co/") ||
                s == "x.com" || s == "twitter.com" -> Platform.TWITTER
            s.contains("instagram.com/") || s.contains("instagr.am/") || s == "instagram.com" -> Platform.INSTAGRAM
            s.contains("showroom-live.com") -> Platform.SHOWROOM
            s.contains("idn.app") || s.contains("idntimes.com") -> Platform.IDN
            else -> null
        }
    }

    suspend fun resolveAccountInput(
        rawInput: String,
        fallbackPlatform: Platform = Platform.TIKTOK,
        twitterCookie: String? = null,
        instagramCookie: String? = null,
    ): ResolvedAccountInfo {
        val input = rawInput.trim().trim('"', '\'', '<', '>')
        if (input.isBlank()) throw PlatformException("Tautan atau username tidak boleh kosong")

        val isHttp = input.startsWith("http://", ignoreCase = true) || input.startsWith("https://", ignoreCase = true)
        val hasDomain = input.contains("tiktok.com", ignoreCase = true) ||
            input.contains("instagram.com", ignoreCase = true) ||
            input.contains("instagr.am", ignoreCase = true) ||
            input.contains("showroom-live.com", ignoreCase = true) ||
            input.contains("idn.app", ignoreCase = true) ||
            input.contains("idntimes.com", ignoreCase = true) ||
            input.contains("x.com", ignoreCase = true) ||
            input.contains("twitter.com", ignoreCase = true) ||
            input.contains("fxtwitter.com", ignoreCase = true) ||
            input.contains("vxtwitter.com", ignoreCase = true) ||
            input.contains("fixupx.com", ignoreCase = true) ||
            input.contains("t.co/", ignoreCase = true)

        if (isHttp || hasDomain) {
            var url = if (!isHttp) "https://$input" else input

            if (url.contains("tiktok.com", ignoreCase = true)) {
                if (url.contains("vt.tiktok.com") || url.contains("vm.tiktok.com") || url.contains("/t/")) {
                    url = SharedTiktokResolver.normalize(url)
                }
                val handle = Regex("@([a-zA-Z0-9._]+)").find(url)?.groupValues?.get(1)
                    ?: url.substringAfter("tiktok.com/").substringBefore("?").removePrefix("@").substringBefore("/")
                        .takeIf { it.isNotBlank() && it.matches(Regex("[a-zA-Z0-9._]+")) }
                    ?: throw PlatformException("Tidak dapat menemukan username TikTok dari tautan tersebut.")
                val check = tiktokCheck(handle)
                return ResolvedAccountInfo(Platform.TIKTOK, check.handle, check.displayName, check.avatarUrl)
            }

            if (SharedTwitterResolver.isTwitterUrl(url)) {
                val normalized = SharedTwitterResolver.normalize(url)
                val handle = SharedTwitterResolver.extractAuthorHandle(normalized)
                    ?: throw PlatformException("Tidak dapat menemukan username X/Twitter dari tautan tersebut.")
                val check = twitterCheck(handle, twitterCookie)
                return ResolvedAccountInfo(Platform.TWITTER, check.handle, check.displayName, check.avatarUrl)
            }

            if (SharedInstagramResolver.isInstagramUrl(url)) {
                val normalized = SharedInstagramResolver.normalize(url, instagramCookie)
                val handle = SharedInstagramResolver.extractAuthorHandle(normalized)
                    ?: throw PlatformException("Tidak dapat menemukan username Instagram dari tautan tersebut.")
                val check = instagramCheck(handle, instagramCookie)
                return ResolvedAccountInfo(Platform.INSTAGRAM, check.handle, check.displayName, check.avatarUrl)
            }

            if (url.contains("showroom-live.com", ignoreCase = true)) {
                val key = url.substringAfter("showroom-live.com/").substringBefore("?").removePrefix("r/").trim('/')
                if (key.isBlank()) throw PlatformException("Tautan SHOWROOM tidak valid.")
                val check = showroomCheck(key)
                return ResolvedAccountInfo(Platform.SHOWROOM, check.handle, check.displayName, check.avatarUrl)
            }

            if (url.contains("idn.app", ignoreCase = true) || url.contains("idntimes.com", ignoreCase = true)) {
                val slug = url.substringAfterLast("/").substringBefore("?").removePrefix("@").trim('/')
                if (slug.isBlank()) throw PlatformException("Tautan IDN tidak valid.")
                val check = idnCheck(slug)
                return ResolvedAccountInfo(Platform.IDN, check.handle, check.displayName, check.avatarUrl)
            }
        }

        val clean = input.removePrefix("@").trim()
        return when (fallbackPlatform) {
            Platform.TWITTER -> twitterCheck(clean, twitterCookie).let { ResolvedAccountInfo(Platform.TWITTER, it.handle, it.displayName, it.avatarUrl) }
            Platform.INSTAGRAM -> instagramCheck(clean, instagramCookie).let { ResolvedAccountInfo(Platform.INSTAGRAM, it.handle, it.displayName, it.avatarUrl) }
            Platform.SHOWROOM -> showroomCheck(clean).let { ResolvedAccountInfo(Platform.SHOWROOM, it.handle, it.displayName, it.avatarUrl) }
            Platform.IDN -> idnCheck(clean).let { ResolvedAccountInfo(Platform.IDN, it.handle, it.displayName, it.avatarUrl) }
            Platform.TIKTOK -> tiktokCheck(clean).let { ResolvedAccountInfo(Platform.TIKTOK, it.handle, it.displayName, it.avatarUrl) }
        }
    }

    suspend fun twitterCheck(handle: String, sessionCookie: String? = null): AccountCheck =
        SharedTwitterAccount.check(handle, sessionCookie)

    suspend fun twitterRecentPosts(handle: String, limit: Int = 12, sessionCookie: String? = null): List<PostRef> =
        SharedTwitterResolver.fetchRecentMediaPosts(handle, limit, sessionCookie)

    suspend fun instagramCheck(handle: String, sessionCookie: String? = null): AccountCheck =
        SharedInstagramAccount.check(handle, sessionCookie)

    suspend fun instagramRecentPosts(handle: String, limit: Int = 15, sessionCookie: String? = null): List<PostRef> =
        SharedInstagramResolver.fetchRecentMedia(handle, limit, sessionCookie)

    suspend fun instagramLive(handle: String, sessionCookie: String? = null): LiveStatus =
        SharedInstagramResolver.checkLive(handle, sessionCookie)

    suspend fun showroomLive(roomKey: String): LiveStatus {
        val body = try {
            KtorHttp.getText("https://www.showroom-live.com/api/room/status?room_url_key=$roomKey")
        } catch (_: Exception) {
            return LiveStatus(false)
        }
        val root = json.parseToJsonElement(body).jsonObject
        val room = root["room"] as? JsonObject
        val liveStatus = room?.get("live_status")?.jsonPrimitive?.content?.toIntOrNull()
            ?: root["live_status"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        if (liveStatus != 2) return LiveStatus(false)
        val roomId = room?.get("room_id")?.jsonPrimitive?.content?.toLongOrNull()
            ?: root["room_id"]?.jsonPrimitive?.content?.toLongOrNull()
            ?: throw PlatformException("room_id kosong")
        val title = room?.get("room_name")?.jsonPrimitive?.content ?: root["room_name"]?.jsonPrimitive?.content
        val streams = KtorHttp.getText("https://www.showroom-live.com/api/live/streaming_url?room_id=$roomId")
        val hls = (json.parseToJsonElement(streams).jsonObject["live_streaming_url"]?.jsonObject?.get("hls_all") as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.get("url")?.jsonPrimitive?.content }
            ?.firstOrNull { it.isNotBlank() }
            ?: throw PlatformException("SHOWROOM live tanpa URL HLS")
        return LiveStatus(true, hls, title)
    }

    suspend fun showroomCheck(roomKey: String): AccountCheck {
        val clean = roomKey.trim()
        if (clean.isBlank()) throw PlatformException("Room key SHOWROOM tidak boleh kosong.")
        val body = try {
            KtorHttp.getText("https://www.showroom-live.com/api/room/status?room_url_key=$clean")
        } catch (_: Exception) {
            throw PlatformException("Room SHOWROOM '$clean' tidak ditemukan.")
        }
        val root = json.parseToJsonElement(body).jsonObject
        val errors = root["errors"] as? JsonArray
        if (errors != null && errors.isNotEmpty()) throw PlatformException("Room SHOWROOM '$clean' tidak ditemukan.")
        val room = root["room"] as? JsonObject
        val roomId = room?.get("room_id")?.jsonPrimitive?.content?.toLongOrNull()
            ?: root["room_id"]?.jsonPrimitive?.content?.toLongOrNull()
        if (roomId == null || roomId <= 0) throw PlatformException("Room SHOWROOM '$clean' tidak ditemukan.")
        val name = room?.get("main_name")?.jsonPrimitive?.content
            ?: room?.get("room_name")?.jsonPrimitive?.content
            ?: root["room_name"]?.jsonPrimitive?.content
            ?: clean
        val avatar = room?.get("image")?.jsonPrimitive?.content ?: root["image_s"]?.jsonPrimitive?.content
        return AccountCheck(clean, name, avatar)
    }

    private const val IDN_CLIENT_ID = "7b414850-3e65-4a46-8e89-c0fa9e275915"
    private const val IDN_QUERY = "{\"query\":\"query{getLivestreams{slug playback_url status live_type title creator{username name avatar}}}\"}"

    suspend fun idnLive(slugOrUser: String): LiveStatus {
        val target = slugOrUser.trim().lowercase().removePrefix("@")
        val body = KtorHttp.postJson("https://api.idn.app/graphql", IDN_QUERY, mapOf("Client-ID" to IDN_CLIENT_ID))
        val list = json.parseToJsonElement(body).jsonObject["data"]?.jsonObject?.get("getLivestreams") as? JsonArray
            ?: return LiveStatus(false)
        val mine = list.firstOrNull { el ->
            val obj = el as? JsonObject ?: return@firstOrNull false
            val slug = obj["slug"]?.jsonPrimitive?.content?.lowercase() ?: ""
            val creatorUser = obj["creator"]?.jsonObject?.get("username")?.jsonPrimitive?.content?.lowercase() ?: ""
            slug == target || creatorUser == target || slug.contains(target) || creatorUser.contains(target)
        } as? JsonObject ?: return LiveStatus(false)

        val st = mine["status"]?.jsonPrimitive?.content ?: ""
        val live = (st.contains("LIVE", ignoreCase = true) || st.contains("on_air", ignoreCase = true) || st.contains("streaming", ignoreCase = true)) &&
            !st.contains("END", ignoreCase = true)
        if (!live) return LiveStatus(false)
        val url = mine["playback_url"]?.jsonPrimitive?.content ?: throw PlatformException("IDN live tanpa playback_url")
        return LiveStatus(true, url, mine["title"]?.jsonPrimitive?.content)
    }

    suspend fun idnCheck(slug: String): AccountCheck {
        val clean = slug.trim().lowercase().removePrefix("@")
        if (clean.isBlank()) throw PlatformException("Username IDN tidak boleh kosong.")

        runCatching {
            val q = "{\"query\":\"query(\$u:String!){getPublicProfileByUsername(username:\$u){username name avatar}}\",\"variables\":{\"u\":\"$clean\"}}"
            val body = KtorHttp.postJson("https://api.idn.app/graphql", q, mapOf("Client-ID" to IDN_CLIENT_ID))
            val prof = (json.parseToJsonElement(body).jsonObject["data"] as? JsonObject)?.get("getPublicProfileByUsername") as? JsonObject
            if (prof != null) {
                val username = prof["username"]?.jsonPrimitive?.content ?: clean
                val name = prof["name"]?.jsonPrimitive?.content ?: username
                val avatar = prof["avatar"]?.jsonPrimitive?.content
                return AccountCheck(username, name, avatar)
            }
        }

        runCatching {
            val body = KtorHttp.getText("https://mobile-api.idntimes.com/v3.1.1/livestream/$clean")
            val data = json.parseToJsonElement(body).jsonObject["data"] as? JsonObject
            if (data != null) {
                val name = data["title"]?.jsonPrimitive?.content ?: data["creatorName"]?.jsonPrimitive?.content ?: clean
                val avatar = data["creatorPhoto"]?.jsonPrimitive?.content ?: data["image"]?.jsonPrimitive?.content
                return AccountCheck(clean, name, avatar)
            }
        }

        throw PlatformException("Akun IDN '@$clean' tidak ditemukan.")
    }
}
