package id.rakeepsake.shared.net

import id.rakeepsake.data.Platform
import id.rakeepsake.net.AccountCheck
import id.rakeepsake.net.BulkArchiveFetchSummary
import id.rakeepsake.net.LiveStatus
import id.rakeepsake.net.MediaArchivePage
import id.rakeepsake.net.PlatformException
import id.rakeepsake.net.PostRef
import id.rakeepsake.net.ResolvedAccountInfo
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.TimeUtil
import id.rakeepsake.shared.util.XmlParser
import kotlinx.coroutines.delay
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
    private val tiktokRateMutex = Mutex()
    private val tiktokUserCache = mutableMapOf<String, Pair<String, String>>()
    private var nextTikTokSlotAt: Long = 0L
    private var cachedTikTokGuestCookies: String = ""
    private var cachedTikTokGuestAt: Long = 0L
    private var lastTikTokAnonBlockedAt: Long = 0L

    private suspend fun paceTikTokRequest(spacingMs: Long = 300L) {
        val waitMs = tiktokRateMutex.withLock {
            val now = TimeUtil.currentTimeMillis()
            val slot = maxOf(now, nextTikTokSlotAt)
            nextTikTokSlotAt = slot + spacingMs
            (slot - now).coerceAtLeast(0L)
        }
        if (waitMs > 0L) delay(waitMs)
    }

    private suspend fun getTikTokGuestCookies(forceRefresh: Boolean = false): String {
        val now = TimeUtil.currentTimeMillis()
        val cached = cacheMutex.withLock {
            if (!forceRefresh && cachedTikTokGuestCookies.isNotBlank() && now - cachedTikTokGuestAt < 20 * 60_000L) {
                cachedTikTokGuestCookies
            } else {
                ""
            }
        }
        if (cached.isNotBlank()) return cached
        val fetched = runCatchingNonCancel {
            KtorHttp.getTextWithCookies(
                "https://www.tiktok.com/live",
                referer = "https://www.tiktok.com/",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_MOBILE,
                    "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language" to "en-US,en;q=0.9",
                ),
            ).cookies
        }.getOrNull().orEmpty()
        if (fetched.isNotBlank()) {
            cacheMutex.withLock {
                cachedTikTokGuestCookies = fetched
                cachedTikTokGuestAt = TimeUtil.currentTimeMillis()
            }
        }
        return fetched
    }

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
        val userCookie = cookie?.takeIf { it.isNotBlank() }
            ?.let { c -> if (c.contains("=")) c else "sessionid=$c; sessionid_ss=$c; sid_tt=$c" }
        var mergedCookie = userCookie.orEmpty()
        fun buildMobHeaders(cookies: String = mergedCookie, includeReferer: Boolean = false): Map<String, String> = buildMap {
            put("User-Agent", KtorHttp.UA_MOBILE)
            put("Accept", "*/*")
            put("Accept-Language", "en-US,en;q=0.9")
            if (includeReferer) put("Referer", "https://www.tiktok.com/@$h/live")
            if (cookies.isNotBlank()) put("Cookie", cookies)
        }
        fun buildPcHeaders(cookies: String = mergedCookie): Map<String, String> = buildMap {
            put("User-Agent", KtorHttp.UA_WEB)
            put("Referer", "https://www.tiktok.com/@$h/live")
            put("Accept", "*/*")
            put("Accept-Language", "en-US,en;q=0.9")
            if (cookies.isNotBlank()) put("Cookie", cookies)
        }

        var confirmedLive = false
        var bestTitle: String? = null
        var bestViewers: Long? = null
        var bestAvatar: String? = null
        var bestRoomId: String? = null

        fun mergeMeta(st: LiveStatus, rid: String? = null) {
            if (st.live) confirmedLive = true
            if (bestTitle.isNullOrBlank() && !st.title.isNullOrBlank()) bestTitle = st.title
            if (bestViewers == null && st.viewers != null) bestViewers = st.viewers
            if (bestAvatar.isNullOrBlank() && !st.avatarUrl.isNullOrBlank()) bestAvatar = st.avatarUrl
            if (bestRoomId.isNullOrBlank() && !rid.isNullOrBlank() && rid != "0") bestRoomId = rid
        }

        // 1. Utamakan device_platform=web_mobile + UA_MOBILE (terbukti lolos TLB CDN tanpa 403 Chrome WAF)
        var gotExplicitOffline = false
        var blockedCount = 0
        val mobUrl = "https://www.tiktok.com/api-live/user/room/?aid=1988&app_name=tiktok_web" +
            "&device_platform=web_mobile&uniqueId=$h&sourceType=54"
        paceTikTokRequest(350L)
        runCatchingNonCancel {
            // Gunakan header minimalis seperti browser/HUC agar tidak terpicu 403 TLB
            val raw = KtorHttp.getRaw(
                mobUrl,
                headers = buildMobHeaders(cookies = userCookie.orEmpty(), includeReferer = false),
            )
            if (raw.statusCode == 403 || raw.statusCode == 429) {
                blockedCount++
            } else if (raw.isSuccessful) {
                val outcome = parseTiktokLiveRoomOutcome(raw.body, h)
                mergeMeta(outcome.status, outcome.roomId)
                if (outcome.status.live && !outcome.status.streamUrl.isNullOrBlank()) return outcome.status
                if (outcome.explicitOffline) gotExplicitOffline = true
            }
        }

        if (gotExplicitOffline && !confirmedLive) {
            return LiveStatus(false, avatarUrl = bestAvatar)
        }

        // Jika masih belum berhasil (mis. userCookie ditolak 403 atau butuh web_pc), coba 1x tanpa membanjiri API
        val nowMs = TimeUtil.currentTimeMillis()
        val anonInCooldown = cacheMutex.withLock { nowMs - lastTikTokAnonBlockedAt < 25_000L }
        val shouldRetryMobAnon = blockedCount > 0 && !userCookie.isNullOrBlank() && !anonInCooldown
        val shouldTryWebPc = !confirmedLive && blockedCount == 0 && bestRoomId.isNullOrBlank()
        if (!confirmedLive && (shouldRetryMobAnon || shouldTryWebPc)) {
            val freshGuest = if (shouldTryWebPc) getTikTokGuestCookies(forceRefresh = false) else ""
            mergedCookie = if (shouldTryWebPc) KtorHttp.mergeCookies(freshGuest, userCookie) else ""
            paceTikTokRequest(350L)
            val retryUrl = if (shouldRetryMobAnon) {
                "https://www.tiktok.com/api-live/user/room/?aid=1988&uniqueId=$h&sourceType=54"
            } else {
                "https://www.tiktok.com/api-live/user/room/?aid=1988&app_name=tiktok_web&device_platform=web_pc&uniqueId=$h&sourceType=54"
            }
            val retryHeaders = if (shouldRetryMobAnon) buildMobHeaders(cookies = "", includeReferer = false) else buildPcHeaders()
            runCatchingNonCancel {
                val raw = KtorHttp.getRaw(retryUrl, headers = retryHeaders)
                if (raw.statusCode == 403 || raw.statusCode == 429) {
                    blockedCount++
                    if (shouldRetryMobAnon) cacheMutex.withLock { lastTikTokAnonBlockedAt = TimeUtil.currentTimeMillis() }
                } else if (raw.isSuccessful) {
                    blockedCount = 0
                    val outcome = parseTiktokLiveRoomOutcome(raw.body, h)
                    mergeMeta(outcome.status, outcome.roomId)
                    if (outcome.status.live && !outcome.status.streamUrl.isNullOrBlank()) return outcome.status
                    if (outcome.explicitOffline) gotExplicitOffline = true
                }
            }
        }
        if (gotExplicitOffline && !confirmedLive) {
            return LiveStatus(false, avatarUrl = bestAvatar)
        }
        if (blockedCount > 0 && !confirmedLive) {
            return LiveStatus(false, avatarUrl = bestAvatar, rateLimited = true)
        }

        val baseHeaders = buildPcHeaders()

        // 2. Fallback halaman profil @handle untuk memperoleh roomId bila belum tersedia
        if (bestRoomId.isNullOrBlank()) {
            paceTikTokRequest(250L)
            runCatchingNonCancel {
                val html = KtorHttp.getText(
                    "https://www.tiktok.com/@$h",
                    referer = "https://www.tiktok.com/",
                    headers = baseHeaders + ("Accept" to "text/html,application/xhtml+xml,*/*"),
                )
                Regex(""""roomId"\s*:\s*"(\d{8,})"""").find(html)?.groupValues?.getOrNull(1)?.let { rid ->
                    bestRoomId = rid
                }
            }
        }

        // 3. Fallback webcast room/info (web + mobile API) menggunakan roomId + cookie jika tersedia
        val roomId = bestRoomId
        if (!roomId.isNullOrBlank()) {
            val webcastUrls = listOf(
                "https://webcast.tiktok.com/webcast/room/info/?aid=1988&app_name=tiktok_web&device_platform=web_pc&room_id=$roomId",
                "https://webcast16-normal-c-useast1a.tiktokv.com/webcast/room/info/?aid=1180&room_id=$roomId",
            )
            for (wu in webcastUrls) {
                paceTikTokRequest(200L)
                runCatchingNonCancel {
                    val body = KtorHttp.getText(wu, referer = "https://www.tiktok.com/@$h/live", headers = baseHeaders)
                    val parsed = parseWebcastRoomInfoJson(body, h)
                    mergeMeta(parsed, roomId)
                    if (parsed.live && !parsed.streamUrl.isNullOrBlank()) return parsed
                }
            }
        }

        // 4. Fallback HTML langsung halaman live (@handle/live -> SIGI_STATE / UNIVERSAL / URL pull .flv/.m3u8)
        for (ua in listOf(KtorHttp.UA_WEB, KtorHttp.UA_MOBILE)) {
            paceTikTokRequest(200L)
            runCatchingNonCancel {
                val html = KtorHttp.getText(
                    "https://www.tiktok.com/@$h/live",
                    referer = "https://www.tiktok.com/@$h",
                    headers = baseHeaders + ("User-Agent" to ua) + ("Accept" to "text/html,application/xhtml+xml,*/*"),
                )
                parseTikTokLiveHtmlFallback(html, h)?.let { st ->
                    mergeMeta(st, roomId)
                    if (st.live && !st.streamUrl.isNullOrBlank()) return st
                }
            }
        }

        // Penting: bila status==2 (mis. audio-only/voice room tanpa URL pull publik), tetap laporkan LIVE = true!
        if (confirmedLive) {
            return LiveStatus(
                live = true,
                streamUrl = null,
                title = bestTitle,
                viewers = bestViewers,
                avatarUrl = bestAvatar,
            )
        }
        return LiveStatus(false, avatarUrl = bestAvatar)
    }

    private data class TiktokRoomParseOutcome(
        val status: LiveStatus,
        val roomId: String?,
        val explicitOffline: Boolean,
        val statusCode: Int,
    )

    private fun parseTiktokLiveRoomOutcome(body: String, handle: String): TiktokRoomParseOutcome {
        return try {
            val root = json.parseToJsonElement(body).jsonObject
            val statusCode = root["statusCode"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1
            val data = root["data"] as? JsonObject ?: return TiktokRoomParseOutcome(LiveStatus(false), null, statusCode == 19881007, statusCode)
            val liveRoom = data["liveRoom"] as? JsonObject
            val user = data["user"] as? JsonObject
            val roomId = liveRoom?.get("roomId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "0" }
                ?: user?.get("roomId")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "0" }
            val status = liveRoom?.get("status")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: user?.get("status")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: data["status"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: 0
            val userAvatar = extractAvatarUrl(user)
            if (status != 2 && status != 3) {
                val explicitOffline = statusCode == 0 && user != null && status == 4
                return TiktokRoomParseOutcome(LiveStatus(false, avatarUrl = userAvatar), roomId, explicitOffline, statusCode)
            }

            val rawTitle = liveRoom?.get("title")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val nickname = user?.get("nickname")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: handle
            val title = rawTitle ?: "$nickname Live"
            val viewers = (liveRoom?.get("liveRoomStats") as? JsonObject)?.get("userCount")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?: (data["stats"] as? JsonObject)?.get("followerCount")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val streamUrl = extractTiktokLiveStream(liveRoom, data)
            TiktokRoomParseOutcome(LiveStatus(true, streamUrl, title, viewers, userAvatar), roomId, false, statusCode)
        } catch (_: Exception) {
            TiktokRoomParseOutcome(LiveStatus(false), null, false, -1)
        }
    }

    fun parseTiktokLiveRoomJson(body: String, handle: String): Pair<LiveStatus, String?> {
        val o = parseTiktokLiveRoomOutcome(body, handle)
        return o.status to o.roomId
    }

    fun parseWebcastRoomInfoJson(body: String, handle: String): LiveStatus {
        return try {
            val root = json.parseToJsonElement(body).jsonObject
            val statusCode = root["status_code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1
            if (statusCode != 0) return LiveStatus(false)
            val data = root["data"] as? JsonObject ?: return LiveStatus(false)
            val roomStatus = data["status"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
            val owner = data["owner"] as? JsonObject
            val avatar = extractAvatarUrl(owner)
            if (roomStatus != 2 && roomStatus != 3) return LiveStatus(false, avatarUrl = avatar)
            val title = data["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: "${owner?.get("nickname")?.jsonPrimitive?.contentOrNull ?: handle} Live"
            val viewers = data["user_count"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val streamUrl = streamUrlFrom(data["stream_url"] as? JsonObject)
            LiveStatus(true, streamUrl, title, viewers, avatar)
        } catch (_: Exception) {
            LiveStatus(false)
        }
    }

    fun parseTikTokLiveHtmlFallback(html: String, handle: String): LiveStatus? {
        if (html.isBlank()) return null
        val unescaped = XmlParser.decodeXmlEntities(html.replace("\\u002F", "/").replace("\\u0026", "&").replace("\\/", "/"))

        // Cek JSON tersemat SIGI_STATE atau __UNIVERSAL_DATA_FOR_REHYDRATION__
        for (marker in listOf("__UNIVERSAL_DATA_FOR_REHYDRATION__", "SIGI_STATE")) {
            val start = html.indexOf(marker)
            if (start < 0) continue
            val first = html.indexOf('>', start)
            val last = if (first >= 0) html.indexOf("</script>", first) else -1
            if (first >= 0 && last > first + 1) {
                val payload = html.substring(first + 1, last)
                val parsedObj = runCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull()
                if (parsedObj != null) {
                    val liveRoom = (parsedObj["LiveRoom"] as? JsonObject)?.get("liveRoomUserInfo") as? JsonObject
                        ?: ((parsedObj["__DEFAULT_SCOPE__"] as? JsonObject)?.get("webapp.live-detail") as? JsonObject)?.get("liveRoomUserInfo") as? JsonObject
                    if (liveRoom != null) {
                        val lr = liveRoom["liveRoom"] as? JsonObject
                        val u = liveRoom["user"] as? JsonObject
                        val st = lr?.get("status")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                            ?: u?.get("status")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                        if (st == 2 || st == 3) {
                            val stream = extractTiktokLiveStream(lr, liveRoom)
                            val title = lr?.get("title")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "$handle Live"
                            return LiveStatus(true, stream, title, null, extractAvatarUrl(u))
                        }
                    }
                }
            }
        }

        // Fallback regex langsung terhadap URL stream .flv / .m3u8 (pola tiktok-live-recorder).
        // Pastikan status==2/3 hanya dianggap live bila berada di blok liveRoom akun target (bukan enum "status":2 acak di halaman).
        val cleanHandle = Regex.escape(handle.removePrefix("@").trim())
        val hasTargetHandle = Regex(""""uniqueId"\s*:\s*"$cleanHandle"""", RegexOption.IGNORE_CASE).containsMatchIn(unescaped)
        val hasScopedLiveRoomMarker = hasTargetHandle &&
            Regex(""""liveRoom"\s*:\s*\{[^{}]*"status"\s*:\s*(?:2|3)\b""").containsMatchIn(unescaped)
        val flvs = Regex("""https?://[^\s"'<>\\]+\.flv(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(unescaped).map { it.value }.filter { !it.contains("avatar", true) }.toList()
        val bestFlv = flvs.firstOrNull { it.contains("only_audio=1") || it.contains("_or4") || it.contains("_sd") || it.contains("pull-") }
            ?: flvs.firstOrNull()
        val bestHls = Regex("""https?://[^\s"'<>\\]+\.m3u8(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(unescaped).map { it.value }.firstOrNull()
        val picked = bestHls ?: bestFlv
        if (picked != null || hasScopedLiveRoomMarker) {
            return LiveStatus(true, picked, "$handle Live", null, null)
        }
        return null
    }

    internal fun extractTiktokLiveStream(liveRoom: JsonObject?, data: JsonObject?): String? {
        if (liveRoom != null) {
            for (sdKey in listOf("streamData", "hevcStreamData")) {
                val streamDataObj = liveRoom[sdKey] as? JsonObject ?: continue
                val streamDataRaw = (streamDataObj["pull_data"] as? JsonObject)?.get("stream_data")?.jsonPrimitive?.contentOrNull
                parseStreamDataJsonString(streamDataRaw)?.let { return it }
            }
            val sUrl = (liveRoom["streamUrl"] as? JsonObject) ?: (liveRoom["stream_url"] as? JsonObject)
            streamUrlFrom(sUrl)?.let { return it }
        }
        return streamUrlFrom(data?.get("stream_url") as? JsonObject)
    }

    private fun parseStreamDataJsonString(streamDataRaw: String?): String? {
        if (streamDataRaw.isNullOrBlank()) return null
        val sdData = runCatching { json.parseToJsonElement(streamDataRaw).jsonObject["data"] as? JsonObject }.getOrNull()
            ?: return null
        val preferredVideo = listOf("hd", "origin", "uhd_60", "hd_60", "sd", "ld", "auto", "FULL_HD1", "HD1", "SD2", "SD1", "ORIGION")
        val audioKeys = listOf("ao", "audio", "audio_only", "only_audio")
        val streamSources = listOf("main", "backup")

        fun pickProto(qKey: String, proto: String): String? {
            val qObj = sdData[qKey] as? JsonObject ?: return null
            for (src in streamSources) {
                val url = (qObj[src] as? JsonObject)?.get(proto)?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }
                if (url != null) return url
            }
            return null
        }

        // 1. HLS video kualitas prioritas -> kunci lainnya non-audio -> audio HLS
        for (q in preferredVideo) pickProto(q, "hls")?.let { return it }
        for (k in sdData.keys) if (k !in audioKeys) pickProto(k, "hls")?.let { return it }
        for (q in audioKeys) pickProto(q, "hls")?.let { return it }

        // 2. FLV video kualitas prioritas -> kunci lainnya non-audio -> audio-only ("ao" / "audio" / "?only_audio=1")
        for (q in preferredVideo) pickProto(q, "flv")?.let { return it }
        for (k in sdData.keys) if (k !in audioKeys) pickProto(k, "flv")?.let { return it }
        for (q in audioKeys) pickProto(q, "flv")?.let { return it }
        for (k in sdData.keys) {
            pickProto(k, "lls")?.let { return it }
            pickProto(k, "cmaf")?.let { return it }
        }
        return null
    }

    private fun streamUrlFrom(o: JsonObject?): String? {
        if (o == null) return null
        val sdkRaw = ((o["live_core_sdk_data"] as? JsonObject)?.get("pull_data") as? JsonObject)?.get("stream_data")?.jsonPrimitive?.contentOrNull
        parseStreamDataJsonString(sdkRaw)?.let { return it }
        o["hls_pull_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }?.let { return it }
        (o["hls_pull_url_map"] as? JsonObject)?.values?.firstOrNull()?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }?.let { return it }
        val flvMap = o["flv_pull_url"] as? JsonObject
        if (flvMap != null) {
            for (k in listOf("FULL_HD1", "HD1", "SD2", "SD1", "ORIGION", "ao", "audio")) {
                flvMap[k]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }?.let { return it }
            }
            flvMap.values.firstOrNull()?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }?.let { return it }
        }
        o["flv_pull_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }?.let { return it }
        return o["rtmp_pull_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http", true) }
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

    internal fun parseTikTokCreatorItemListPage(
        body: String,
        expectedHandle: String,
        isStory: Boolean = false,
        mediaCookies: String? = null,
    ): MediaArchivePage? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val statusCode = (root["statusCode"] ?: root["status_code"])?.jsonPrimitive?.contentOrNull?.toIntOrNull()
        if (statusCode != null && statusCode != 0) return null
        val itemList = root["itemList"] as? JsonArray ?: return null

        val cleanHandle = expectedHandle.removePrefix("@").trim()
        val posts = mutableListOf<PostRef>()
        var minCreateTimeSec = Long.MAX_VALUE
        for (el in itemList) {
            val obj = el as? JsonObject ?: continue
            val createSec = obj["createTime"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L
            if (createSec > 0L && createSec < minCreateTimeSec) minCreateTimeSec = createSec

            val authorUniqueId = (obj["author"] as? JsonObject)?.get("uniqueId")?.jsonPrimitive?.contentOrNull
            if (authorUniqueId != null && !authorUniqueId.equals(cleanHandle, ignoreCase = true)) continue
            val postId = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val desc = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val imgPost = obj["imagePost"] as? JsonObject
            val isPhoto = imgPost != null
            val mediaUrls = extractTikTokItemMediaUrls(obj, imgPost, isPhoto)
            val audioUrl = (obj["music"] as? JsonObject)?.get("playUrl")?.jsonPrimitive?.contentOrNull
            val fallbackCap = if (isStory) "Story @$cleanHandle" else "Postingan @$cleanHandle"
            posts.add(
                PostRef(
                    id = postId,
                    caption = desc.ifBlank { fallbackCap },
                    createdAt = if (createSec > 0L) createSec * 1000L else 0L,
                    isStory = isStory,
                    isPhoto = isPhoto,
                    mediaUrls = mediaUrls,
                    audioUrl = audioUrl,
                    mediaCookies = mediaCookies,
                ),
            )
        }
        val hasMorePrev = root["hasMorePrevious"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true ||
            root["hasMore"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        val nextCursor = if (hasMorePrev && minCreateTimeSec in 2L until Long.MAX_VALUE) {
            ((minCreateTimeSec - 1L) * 1000L).toString()
        } else null
        return MediaArchivePage(
            posts = posts.distinctBy { it.id },
            nextCursor = nextCursor,
            hasMore = itemList.isNotEmpty() && nextCursor != null,
            rawItemCount = itemList.size,
        )
    }

    internal fun parseTikWmUserPostsPage(body: String, expectedHandle: String): MediaArchivePage? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: -1
        if (code != 0) return null
        val data = root["data"] as? JsonObject ?: return null
        val videos = data["videos"] as? JsonArray ?: return null
        val cleanHandle = expectedHandle.removePrefix("@").trim()

        val posts = mutableListOf<PostRef>()
        for (el in videos) {
            val v = el as? JsonObject ?: continue
            val authorUniqueId = (v["author"] as? JsonObject)?.get("unique_id")?.jsonPrimitive?.contentOrNull
            if (authorUniqueId != null && !authorUniqueId.equals(cleanHandle, ignoreCase = true)) continue
            val id = v["video_id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val caption = v["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val createTime = (v["create_time"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L) * 1000L
            val images = runCatching {
                (v["images"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { u -> u.isNotBlank() } }
            }.getOrNull().orEmpty()
            val playUrl = v["play"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val musicUrl = v["music"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            val mediaUrls = when {
                images.isNotEmpty() -> MediaUrlUtil.dedupeMediaUrls(images)
                playUrl != null -> listOf(playUrl)
                else -> emptyList()
            }
            posts.add(
                PostRef(
                    id = id,
                    caption = caption.ifBlank { "Postingan @$cleanHandle" },
                    createdAt = createTime,
                    isStory = false,
                    isPhoto = images.isNotEmpty(),
                    mediaUrls = mediaUrls,
                    audioUrl = musicUrl,
                ),
            )
        }
        val hasMore = data["hasMore"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
        val nextCursor = data["cursor"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() && it != "0" }
        return MediaArchivePage(
            posts = posts.distinctBy { it.id },
            nextCursor = if (hasMore) nextCursor else null,
            hasMore = hasMore && videos.isNotEmpty() && nextCursor != null,
            rawItemCount = videos.size,
        )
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
                parseTikTokCreatorItemListPage(storyFetched.body, h, isStory = true, mediaCookies = storyCookies)?.posts?.let {
                    items.addAll(it)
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
                parseTikTokCreatorItemListPage(respFetched.body, h, isStory = false, mediaCookies = creatorCookies)?.posts?.let {
                    items.addAll(it)
                }
            }
        }

        if (items.none { !it.isStory }) {
            runCatching {
                val body = KtorHttp.getText("https://www.tikwm.com/api/user/posts?unique_id=$h&count=$limit", referer = "https://www.tikwm.com/")
                parseTikWmUserPostsPage(body, h)?.posts?.let { items.addAll(it) }
            }
        }

        return items.distinctBy { it.id }.sortedByDescending { it.createdAt }
    }

    /**
     * Memindai dan mengalirkan seluruh postingan foto (slideshow), video, serta story aktif akun TikTok
     * halaman demi halaman lewat `/api/creator/item_list/` dengan fallback `/api/user/posts`.
     */
    suspend fun tiktokAllMediaPostsPaged(
        handle: String,
        cookie: String? = null,
        relayUrl: String = "",
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, page: MediaArchivePage) -> Unit,
    ): BulkArchiveFetchSummary {
        val clean = handle.removePrefix("@").trim()
        if (clean.isBlank()) throw PlatformException("Username TikTok tidak boleh kosong.")

        val cookieHeader = cookie?.let { c -> if (c.contains("=")) c else "sessionid=$c; sessionid_ss=$c; sid_tt=$c" }
        val (webRes, scrapedCookies) = fetchTikTokWebProfile(clean, cookieHeader, allowCookieFallback = true)
        val webChainCookies = KtorHttp.mergeCookies(cookieHeader, scrapedCookies)
        val cached = cacheMutex.withLock { tiktokUserCache[clean.lowercase()] }
        val userId = webRes.profile?.userId ?: cached?.first
        val secUid = webRes.profile?.secUid ?: cached?.second

        val seenIds = HashSet<String>()
        val seenCursors = HashSet<String>()
        var pagesFetched = 0
        var totalPosts = 0
        var exhausted = false
        var partialError: String? = null

        val storyPosts = if (!userId.isNullOrBlank() && !shouldStop()) {
            runCatching {
                val storyUrl = "https://www.tiktok.com/api/story/item_list/?aid=1988&app_language=en&app_name=tiktok_web" +
                    "&device_platform=web_pc&cursor=0&authorId=$userId&loadBackward=false&count=20"
                val storyHeaders = buildTikTokApiHeaders("https://www.tiktok.com/@$clean", webChainCookies)
                val storyFetched = KtorHttp.getTextWithCookies(storyUrl, referer = "https://www.tiktok.com/@$clean", headers = storyHeaders)
                val storyCookies = KtorHttp.mergeCookies(webChainCookies, storyFetched.cookies).ifBlank { null }
                parseTikTokCreatorItemListPage(storyFetched.body, clean, isStory = true, mediaCookies = storyCookies)?.posts.orEmpty()
            }.getOrDefault(emptyList())
        } else emptyList()

        if (storyPosts.isNotEmpty() && !shouldStop()) {
            val uniqueStories = storyPosts.filter { seenIds.add("story_${it.id}") }
            if (uniqueStories.isNotEmpty()) {
                pagesFetched++
                totalPosts += uniqueStories.size
                onPage(pagesFetched, MediaArchivePage(uniqueStories, hasMore = true, rawItemCount = uniqueStories.size))
            }
        }

        if (!secUid.isNullOrBlank() && !shouldStop()) {
            val rndDeviceId = (7000000000000000000L..7999999999999999999L).random().toString()
            var cursor = TimeUtil.currentTimeMillis().toString()
            var creatorSuccess = false
            while (pagesFetched < maxPages && !shouldStop()) {
                var page: MediaArchivePage? = null
                val backoffs = longArrayOf(0L, 1000L, 2200L)
                for (attempt in backoffs.indices) {
                    if (backoffs[attempt] > 0L) delay(backoffs[attempt])
                    if (shouldStop()) break
                    page = runCatching {
                        val creatorUrl = "https://www.tiktok.com/api/creator/item_list/?aid=1988&app_language=en&app_name=tiktok_web" +
                            "&count=15&cursor=$cursor&device_id=$rndDeviceId&device_platform=web_pc&secUid=$secUid&type=1"
                        val creatorHeaders = buildTikTokApiHeaders("https://www.tiktok.com/@$clean", webChainCookies)
                        val respFetched = KtorHttp.getTextWithCookies(creatorUrl, referer = "https://www.tiktok.com/@$clean", headers = creatorHeaders)
                        val creatorCookies = KtorHttp.mergeCookies(webChainCookies, respFetched.cookies).ifBlank { null }
                        parseTikTokCreatorItemListPage(respFetched.body, clean, isStory = false, mediaCookies = creatorCookies)
                    }.getOrNull()
                    if (page != null) break
                }
                if (page == null) {
                    if (creatorSuccess) {
                        partialError = "Pemindaian TikTok tertahan sementara pada halaman ${pagesFetched + 1}."
                    }
                    break
                }
                creatorSuccess = true
                pagesFetched++
                val unique = page.posts.filter { seenIds.add(it.id) }
                totalPosts += unique.size
                onPage(pagesFetched, page.copy(posts = unique))

                val nextCur = page.nextCursor
                if (!page.hasMore || nextCur == null || !seenCursors.add(nextCur) || page.rawItemCount == 0) {
                    exhausted = true
                    break
                }
                cursor = nextCur
                delay(550L)
            }
            if (creatorSuccess) {
                return BulkArchiveFetchSummary(
                    pagesFetched = pagesFetched,
                    totalMediaPosts = totalPosts,
                    exhausted = exhausted,
                    source = "tiktok-creator-api",
                    partialError = partialError,
                )
            }
        }

        // Fallback paginasi lewat relay atau tikwm /api/user/posts
        val baseUrl = if (relayUrl.isNotBlank()) relayUrl.removeSuffix("/") else "https://www.tikwm.com"
        var tikwmCursor = "0"
        var tikwmPages = 0
        while (pagesFetched < maxPages && !shouldStop()) {
            val page = runCatching {
                val url = "$baseUrl/api/user/posts?unique_id=${TextCodec.encodeUrlParam(clean)}&count=30&cursor=${TextCodec.encodeUrlParam(tikwmCursor)}"
                val body = KtorHttp.getText(url, referer = "$baseUrl/")
                parseTikWmUserPostsPage(body, clean)
            }.getOrNull() ?: break
            tikwmPages++
            pagesFetched++
            val unique = page.posts.filter { seenIds.add(it.id) }
            totalPosts += unique.size
            onPage(pagesFetched, page.copy(posts = unique))

            val nextCur = page.nextCursor
            if (!page.hasMore || nextCur == null || !seenCursors.add(nextCur) || page.rawItemCount == 0) {
                exhausted = true
                break
            }
            tikwmCursor = nextCur
            delay(750L)
        }
        if (tikwmPages > 0 || totalPosts > 0) {
            return BulkArchiveFetchSummary(
                pagesFetched = pagesFetched,
                totalMediaPosts = totalPosts,
                exhausted = exhausted,
                source = if (tikwmPages > 0) "tikwm-api" else "tiktok-story",
                partialError = partialError,
            )
        }
        throw PlatformException("Gagal memuat daftar postingan TikTok @$clean. Pastikan akun tidak privat atau isi Session TikTok di Setelan.")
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

    suspend fun twitterAllMediaPostsPaged(
        handle: String,
        sessionCookie: String? = null,
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, page: MediaArchivePage) -> Unit,
    ): BulkArchiveFetchSummary =
        SharedTwitterResolver.fetchAllMediaPostsPaged(
            handle = handle,
            sessionCookie = sessionCookie,
            maxPages = maxPages,
            shouldStop = shouldStop,
            onPage = onPage,
        )

    suspend fun instagramCheck(handle: String, sessionCookie: String? = null): AccountCheck =
        SharedInstagramAccount.check(handle, sessionCookie)

    suspend fun instagramRecentPosts(handle: String, limit: Int = 15, sessionCookie: String? = null): List<PostRef> =
        SharedInstagramResolver.fetchRecentMedia(handle, limit, sessionCookie)

    suspend fun instagramAllMediaPostsPaged(
        handle: String,
        sessionCookie: String? = null,
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, page: MediaArchivePage) -> Unit,
    ): BulkArchiveFetchSummary =
        SharedInstagramResolver.fetchAllMediaPostsPaged(
            handle = handle,
            sessionCookie = sessionCookie,
            maxPages = maxPages,
            shouldStop = shouldStop,
            onPage = onPage,
        )

    suspend fun allMediaPostsPaged(
        platform: Platform,
        handle: String,
        tiktokCookie: String? = null,
        twitterCookie: String? = null,
        instagramCookie: String? = null,
        relayUrl: String = "",
        maxPages: Int = 250,
        shouldStop: () -> Boolean = { false },
        onPage: suspend (pageIndex: Int, page: MediaArchivePage) -> Unit,
    ): BulkArchiveFetchSummary = when (platform) {
        Platform.TWITTER -> twitterAllMediaPostsPaged(handle, twitterCookie, maxPages, shouldStop, onPage)
        Platform.TIKTOK -> tiktokAllMediaPostsPaged(handle, tiktokCookie, relayUrl, maxPages, shouldStop, onPage)
        Platform.INSTAGRAM -> instagramAllMediaPostsPaged(handle, instagramCookie, maxPages, shouldStop, onPage)
        else -> throw PlatformException("Unduh semua postingan tidak didukung untuk ${platform.label}.")
    }

    fun supportsBulkArchive(platform: Platform): Boolean =
        platform == Platform.TWITTER || platform == Platform.TIKTOK || platform == Platform.INSTAGRAM

    fun supportsBulkArchive(platformName: String): Boolean =
        runCatching { supportsBulkArchive(Platform.valueOf(platformName.uppercase())) }.getOrDefault(false)

    fun bulkPlatformShortName(platform: Platform): String = when (platform) {
        Platform.TWITTER -> "X"
        Platform.TIKTOK -> "TikTok"
        Platform.INSTAGRAM -> "Instagram"
        else -> platform.label
    }

    fun bulkPlatformShortName(platformName: String): String =
        runCatching { bulkPlatformShortName(Platform.valueOf(platformName.uppercase())) }.getOrDefault(platformName)

    /** Mendeteksi tautan profil kreator X, TikTok, atau Instagram (bukan tautan postingan/story/live). */
    fun detectBulkProfileTarget(rawUrl: String): Pair<Platform, String>? {
        val raw = rawUrl.trim()
        if (raw.isBlank()) return null
        if (SharedTwitterResolver.isTwitterUrl(raw)) {
            val u = SharedTwitterResolver.extractUrl(raw)
            val lower = u.lowercase()
            if (SharedTwitterResolver.tweetIdFrom(u) == null &&
                !lower.contains("/status/") &&
                !lower.contains("/statuses/") &&
                !lower.contains("t.co/") &&
                !u.substringBefore('?').trimEnd('/').endsWith("/live", ignoreCase = true)
            ) {
                SharedTwitterResolver.extractAuthorHandle(u)?.let { return Platform.TWITTER to it }
            }
            return null
        }
        if (SharedTiktokResolver.isTiktokUrl(raw)) {
            val u = SharedTiktokResolver.extractUrl(raw)
            val lower = u.lowercase()
            if (!SharedTiktokResolver.isShortlinkUrl(u) &&
                SharedTiktokResolver.videoIdFrom(u) == null &&
                !lower.contains("/video/") &&
                !lower.contains("/photo/") &&
                !lower.contains("/story/") &&
                !u.substringBefore('?').trimEnd('/').endsWith("/live", ignoreCase = true)
            ) {
                SharedTiktokResolver.extractAuthorHandle(u)?.let { return Platform.TIKTOK to it }
            }
            return null
        }
        if (SharedInstagramResolver.isInstagramUrl(raw)) {
            val u = SharedInstagramResolver.extractUrl(raw)
            val lower = u.lowercase()
            if (SharedInstagramResolver.shortcodeFrom(u) == null &&
                SharedInstagramResolver.storyIdFrom(u) == null &&
                !lower.contains("/p/") &&
                !lower.contains("/reel/") &&
                !lower.contains("/tv/") &&
                !lower.contains("/stories/") &&
                !lower.contains("/highlights/") &&
                !lower.contains("/share/") &&
                !lower.contains("instagr.am") &&
                !u.substringBefore('?').trimEnd('/').endsWith("/live", ignoreCase = true)
            ) {
                SharedInstagramResolver.extractAuthorHandle(u)?.let { return Platform.INSTAGRAM to it }
            }
            return null
        }
        return null
    }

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
