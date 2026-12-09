package id.rakeepsake.shared.net

import id.rakeepsake.net.ResolveException
import id.rakeepsake.net.ResolvedMedia
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.XmlParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Rantai resolver tanpa-watermark TikTok (WebPage + Set-Cookie -> Relay/TikWM -> Mobile API -> Story) murni Kotlin. */
object SharedTiktokResolver {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private const val CRAWLER_UA = "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)"

    fun isTiktokUrl(raw: String): Boolean {
        val lower = raw.trim().lowercase()
        return Regex("""(?:https?://)?(?:[a-z0-9-]+\.)?(?:tiktok\.com|tiktokv\.com|tiktok\.app)(?:/|\b)""")
            .containsMatchIn(lower)
    }

    fun extractUrl(raw: String): String {
        val trimmed = raw
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("\uFEFF", "")
            .trim()
            .trim('"', '\'', '<', '>')
        val withScheme = Regex("""https?://[^\s"'<>]*(?:tiktok\.com|tiktokv\.com|tiktok\.app)[^\s"'<>]*""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (withScheme != null) {
            return withScheme.value.trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '\'', '"')
        }
        val noScheme = Regex("""(?:[a-z0-9-]+\.)?(?:tiktok\.com|tiktokv\.com|tiktok\.app)/[^\s"'<>]+""", RegexOption.IGNORE_CASE)
            .find(trimmed)
        if (noScheme != null) {
            return "https://" + noScheme.value.trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '\'', '"')
        }
        return trimmed.trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '\'', '"')
    }

    fun extractAuthorHandle(url: String): String? =
        Regex("@([a-zA-Z0-9._]+)").find(url)?.groupValues?.getOrNull(1)

    fun videoIdFrom(url: String): String? {
        val pathOnly = url.substringBefore('?')
        val regexes = listOf(
            Regex("/video/(\\d+)"),
            Regex("/photo/(\\d+)"),
            Regex("/story/(\\d+)"),
            Regex("/v/(\\d+)"),
            Regex("(?:item_id|aweme_id|share_item_id|video_id|story_id)=(\\d{10,22})"),
        )
        return regexes.firstNotNullOfOrNull { it.find(url)?.groupValues?.get(1) }
            ?: Regex("(\\d{18,20})").find(pathOnly)?.groupValues?.get(1)
    }

    internal fun isShortlinkUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("vm.tiktok.com") ||
            lower.contains("vt.tiktok.com") ||
            lower.contains("lite.tiktok.com") ||
            lower.contains("tiktok.app/") ||
            lower.contains("/t/")
    }

    private fun extractVideoUrlFromHtmlOrQuery(rawUrl: String, html: String): String? {
        // 1. Cek parameter redirect_url / fallback_url jika terbungkus halaman login / intent
        for (param in listOf("redirect_url=", "fallback_url=")) {
            if (rawUrl.contains(param, ignoreCase = true)) {
                val encoded = rawUrl.substringAfter(param).substringBefore('&')
                val decoded = TextCodec.decodeUrlParam(encoded)
                if (videoIdFrom(decoded) != null) return decoded
            }
        }
        if (html.isBlank()) return null
        val canonical = Regex("""<link[^>]+rel=["']canonical["'][^>]+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)
            ?: TextCodec.extractMetaContent(html, "og:url")
        if (!canonical.isNullOrBlank() && (videoIdFrom(canonical) != null || canonical.contains("/t/"))) {
            return XmlParser.decodeXmlEntities(canonical)
        }
        val itemId = Regex(""""(?:itemId|aweme_id|videoId)"\s*:\s*"(\d{18,20})"""").find(html)?.groupValues?.getOrNull(1)
        if (!itemId.isNullOrBlank()) {
            return "https://www.tiktok.com/@tiktok/video/$itemId"
        }
        return null
    }

    suspend fun normalize(raw: String): String {
        val url = extractUrl(raw)
        if (!isShortlinkUrl(url)) {
            return url
        }
        val uaCandidates = listOf(KtorHttp.UA_WEB, KtorHttp.UA_MOBILE, CRAWLER_UA)
        for (ua in uaCandidates) {
            var current = url
            for (hop in 0 until 6) {
                val res = runCatching {
                    KtorHttp.getRaw(
                        current,
                        referer = "https://www.tiktok.com/",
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
                    val lowerLoc = loc.lowercase()
                    if (!lowerLoc.startsWith("http://") && !lowerLoc.startsWith("https://")) {
                        extractVideoUrlFromHtmlOrQuery(loc, "")?.let { return it }
                        break
                    }
                    val nextUrl = TextCodec.resolveUri(current, loc)
                    extractVideoUrlFromHtmlOrQuery(nextUrl, "")?.let { if (videoIdFrom(it) != null) return it }
                    current = nextUrl
                    if (videoIdFrom(current) != null) return current
                    continue
                }
                if (res.isSuccessful && res.body.isNotBlank()) {
                    extractVideoUrlFromHtmlOrQuery(current, res.body)?.let { extracted ->
                        if (videoIdFrom(extracted) != null) return extracted
                        current = extracted
                    }
                }
                break
            }
            if (videoIdFrom(current) != null) return current
        }
        return runCatching {
            KtorHttp.resolveFinalUrl(url, headers = mapOf("User-Agent" to KtorHttp.UA_WEB))
        }.getOrDefault(url)
    }

    suspend fun resolve(rawUrl: String, relayUrl: String = "", cookie: String? = null): ResolvedMedia {
        val canonical = normalize(rawUrl)
        val postId = videoIdFrom(canonical)
        if (postId == null) {
            if (isShortlinkUrl(canonical) || isShortlinkUrl(rawUrl)) {
                val fallbackShort = extractUrl(rawUrl)
                runCatching { resolveViaTikwm(fallbackShort, "", relayUrl) }
                    .onSuccess { return it.withDedupedUrls() }
            }
            throw ResolveException("Tautan TikTok tidak dikenali. Tempel tautan video/foto yang valid.")
        }

        val errors = mutableListOf<String>()
        var unavailableErr: ResolveException? = null

        if (canonical.contains("/story/") || canonical.contains("story")) {
            runCatching { resolveViaStory(canonical, postId, cookie) }
                .onSuccess { return it.withDedupedUrls() }
                .onFailure {
                    if (it is ResolveException && it.unavailable) unavailableErr = it
                    errors.add("Story: ${it.message}")
                }
        }

        if (relayUrl.isNotBlank()) {
            runCatching { resolveViaTikwm(canonical, postId, relayUrl) }
                .onSuccess { return it.withDedupedUrls() }
                .onFailure { errors.add("Relay: ${it.message}") }
        }

        runCatching { resolveViaWebPage(canonical, postId, cookie) }
            .onSuccess { return it.withDedupedUrls() }
            .onFailure {
                if (it is ResolveException && it.unavailable) unavailableErr = it
                errors.add("Web: ${it.message}")
            }

        // Tetap coba fallback lain (TikWM, Mobile API, Story tepat-ID) meski web mengembalikan 10204,
        // karena web SSR TikTok sering mengembalikan 10204 untuk Story, tautan share, atau pembatasan sesi/UA.
        if (relayUrl.isBlank()) {
            runCatching { resolveViaTikwm(canonical, postId, "") }
                .onSuccess { return it.withDedupedUrls() }
                .onFailure { errors.add("A: ${it.message}") }
        }

        runCatching { resolveViaMobileApi(postId) }
            .onSuccess { return it.withDedupedUrls() }
            .onFailure { errors.add("B: ${it.message}") }

        if (!canonical.contains("/story/")) {
            runCatching { resolveViaStory(canonical, postId, cookie, strictMatchId = true) }
                .onSuccess { return it.withDedupedUrls() }
                .onFailure { errors.add("StoryFallback: ${it.message}") }
        }

        unavailableErr?.let { throw it }

        val combined = errors.joinToString("\n")
        if (combined.contains("watermark", ignoreCase = true)) {
            throw ResolveException(
                "Hanya tersedia versi ber-watermark. Tidak disimpan (kebijakan tanpa watermark).",
                watermarkOnly = true,
            )
        }
        val netErr = combined.contains("UnknownHost", ignoreCase = true) ||
            combined.contains("timeout", ignoreCase = true) ||
            combined.contains("Failed to connect", ignoreCase = true) ||
            combined.contains("Network", ignoreCase = true)
        if (netErr) {
            throw ResolveException("Gagal terhubung ke server TikTok. Periksa koneksi internet lalu coba lagi.")
        }
        if (combined.contains("HTTP 403", ignoreCase = true) || combined.contains("HTTP 429", ignoreCase = true)) {
            throw ResolveException("Server TikTok membatasi akses sementara. Tunggu sebentar lalu ketuk Coba Lagi.")
        }
        throw ResolveException("Media tidak dapat diambil. Kemungkinan video sudah dihapus, privat, atau tautan tidak aktif lagi.")
    }

    private val MOBILE_HOSTS = listOf(
        "https://api16-normal-c-useast1a.tiktokv.com",
        "https://api16-normal-c-useast2a.tiktokv.com",
        "https://api22-normal-c-useast1a.tiktokv.com",
        "https://api19-normal-c-useast1a.tiktokv.com",
    )

    private suspend fun resolveViaMobileApi(postId: String): ResolvedMedia {
        val device = (1000000000L..8999999999L).random().toString()
        var lastError: Exception? = null
        for (host in MOBILE_HOSTS) {
            try {
                val url = "$host/aweme/v1/feed/?aweme_id=$postId" +
                    "&version_code=2613&app_name=musical_lyrics&channel=App&device_id=$device&os_version=9"
                return parseMobileFeed(KtorHttp.getText(url), postId)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: Exception("feed API tanpa host yang merespons")
    }

    internal fun parseMobileFeed(body: String, postId: String): ResolvedMedia {
        val root = json.parseToJsonElement(body).jsonObject
        val statusCode = root["status_code"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
        val aweme = (root["aweme_list"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw Exception("feed API status_code=$statusCode tanpa aweme")
        val desc = aweme["desc"]?.jsonPrimitive?.content ?: ""
        val authorObj = aweme["author"] as? JsonObject
        val author = (authorObj?.get("unique_id") ?: authorObj?.get("uniqueId"))?.jsonPrimitive?.content ?: "tiktok"

        val images = runCatching {
            val infos = (aweme["image_post_info"] as? JsonObject)?.get("images") as? JsonArray
                ?: return@runCatching emptyList<String>()
            infos.mapNotNull { info ->
                val urls = (info as? JsonObject)?.get("display_image")?.jsonObject?.get("url_list") as? JsonArray
                urls?.firstNotNullOfOrNull { u ->
                    (u as? JsonPrimitive)?.contentOrNull?.takeIf { it.startsWith("http", ignoreCase = true) }
                }
            }
        }.getOrNull()?.let { MediaUrlUtil.dedupeMediaUrls(it) } ?: emptyList()

        val play = urlListFrom(aweme["video"] as? JsonObject, "play_addr").firstOrNull { it.startsWith("http") }
        val music = urlListFrom(aweme["music"] as? JsonObject, "play_url").firstOrNull { it.startsWith("http") }

        if (images.isNotEmpty()) {
            return ResolvedMedia(postId, author, desc, images, music, "jpg", via = "mobileapi-slideshow")
        }
        if (play.isNullOrBlank()) throw Exception("feed API: play_addr kosong")
        return ResolvedMedia(postId, author, desc, listOf(play), music, "mp4", via = "mobileapi")
    }

    private fun urlListFrom(parent: JsonObject?, addrKey: String): List<String> {
        val list = parent?.get(addrKey)?.jsonObject?.get("url_list") as? JsonArray ?: return emptyList()
        return list.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }

    private suspend fun resolveViaTikwm(canonical: String, postId: String, relayUrl: String): ResolvedMedia {
        val base = if (relayUrl.isNotBlank()) relayUrl.removeSuffix("/") else "https://www.tikwm.com"
        val endpoint = "$base/api/?url=${TextCodec.encodeUrlParam(canonical)}&hd=1"
        val body = KtorHttp.getText(endpoint, referer = "https://www.tikwm.com/")
        val root = json.parseToJsonElement(body).jsonObject
        val code = root["code"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
        if (code != 0) throw Exception(root["msg"]?.jsonPrimitive?.content ?: "tikwm kode $code")
        val data = root["data"]?.jsonObject ?: throw Exception("tikwm: data kosong")

        val author = data["author"]?.jsonObject?.get("unique_id")?.jsonPrimitive?.content ?: "tiktok"
        val resolvedId = data["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: postId
        val caption = data["title"]?.jsonPrimitive?.content ?: ""
        val images = runCatching { data["images"]?.jsonArray?.map { it.jsonPrimitive.content } }.getOrNull() ?: emptyList()
        val play = data["play"]?.jsonPrimitive?.content
        val wmplay = data["wm_play"]?.jsonPrimitive?.content
        val music = data["music"]?.jsonPrimitive?.content

        if (images.isNotEmpty()) {
            return ResolvedMedia(
                postId = resolvedId,
                author = author,
                caption = caption,
                mediaUrls = MediaUrlUtil.dedupeMediaUrls(images.map { absolute(it) }),
                audioUrl = music?.let { absolute(it) },
                extension = "jpg",
                via = "tikwm-slideshow",
            )
        }
        if (play.isNullOrBlank()) {
            if (!wmplay.isNullOrBlank()) throw Exception("hanya tersedia versi watermark")
            throw Exception("tikwm: tanpa URL media")
        }
        return ResolvedMedia(
            postId = resolvedId,
            author = author,
            caption = caption,
            mediaUrls = listOf(absolute(play)),
            audioUrl = music?.let { absolute(it) },
            extension = "mp4",
            via = "tikwm",
        )
    }

    private fun extractScriptJson(html: String, scriptId: String): JsonObject? {
        val needle = "id=\"$scriptId\""
        var idx = html.indexOf(needle)
        if (idx < 0) idx = html.indexOf(scriptId)
        if (idx < 0) return null
        val first = html.indexOf('>', idx)
        if (first < 0) return null
        val last = html.indexOf("</script>", first)
        if (last <= first + 1) return null
        return runCatching { json.parseToJsonElement(html.substring(first + 1, last)).jsonObject }.getOrNull()
    }

    private data class WebPageParseResult(val item: JsonObject?, val statusCode: Int?)

    private fun parseUniversalItem(html: String, postId: String): WebPageParseResult {
        var observedStatus: Int? = null
        extractScriptJson(html, "api-data")?.let { apiRoot ->
            val detail = apiRoot["videoDetail"] as? JsonObject
            val code = detail?.get("statusCode")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != null) observedStatus = code
            deepFindItem(apiRoot, postId)?.let { return WebPageParseResult(it, code) }
        }
        extractScriptJson(html, "__UNIVERSAL_DATA_FOR_REHYDRATION__")?.let { uniRoot ->
            val detail = (uniRoot["__DEFAULT_SCOPE__"] as? JsonObject)?.get("webapp.video-detail") as? JsonObject
            val code = detail?.get("statusCode")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (observedStatus == null && code != null) observedStatus = code
            deepFindItem(uniRoot, postId)?.let { return WebPageParseResult(it, code ?: observedStatus) }
        }
        return WebPageParseResult(null, observedStatus)
    }

    private suspend fun resolveViaWebPage(canonical: String, postId: String, cookie: String? = null): ResolvedMedia {
        val cookieHeader = cookie?.let { if (it.contains("=")) it else "sessionid=$it; sessionid_ss=$it" }
        val baseHeaders = mapOf(
            "User-Agent" to KtorHttp.UA_MOBILE,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "id-ID,id;q=0.9,en-US;q=0.8,en;q=0.7",
            "Referer" to "https://www.tiktok.com/",
        )
        var fetched = KtorHttp.getTextWithCookies(canonical, referer = "https://www.tiktok.com/", headers = baseHeaders)
        var pageCookies = fetched.cookies
        var parsed = parseUniversalItem(fetched.body, postId)
        var observedStatus = parsed.statusCode

        if (parsed.item == null && !cookieHeader.isNullOrBlank()) {
            val authHeaders = baseHeaders.toMutableMap().apply { put("Cookie", cookieHeader) }
            fetched = KtorHttp.getTextWithCookies(canonical, referer = "https://www.tiktok.com/", headers = authHeaders)
            pageCookies = KtorHttp.mergeCookies(fetched.cookies, cookieHeader)
            parsed = parseUniversalItem(fetched.body, postId)
            if (parsed.statusCode != null) observedStatus = parsed.statusCode
        }
        if (parsed.item == null) {
            val chromeHeaders = baseHeaders.toMutableMap().apply {
                put("User-Agent", "Mozilla/5.0 (Linux; Android 13; Redmi 9T) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
            }
            fetched = KtorHttp.getTextWithCookies(canonical, referer = "https://www.tiktok.com/", headers = chromeHeaders)
            pageCookies = fetched.cookies
            parsed = parseUniversalItem(fetched.body, postId)
            if (parsed.statusCode != null) observedStatus = parsed.statusCode
        }
        val item = parsed.item ?: when (observedStatus) {
            10203, 10204, 10221, 10223 -> throw ResolveException(
                "Video tidak tersedia di TikTok — kemungkinan sudah dihapus oleh pemilik atau tautan salah (kode $observedStatus). Bukan error aplikasi.",
                unavailable = true,
            )
            10215, 10216, 10217, 10222, 10231, 10232 -> throw ResolveException(
                "Video tidak dapat diunduh karena bersifat privat atau dibatasi oleh pemilik akun (kode $observedStatus). Bukan error aplikasi.",
                unavailable = true,
            )
            else -> throw Exception(
                if (observedStatus != null) "halaman TikTok status $observedStatus" else "postingan tidak ditemukan di halaman",
            )
        }
        val author = item["author"]?.jsonObject?.get("uniqueId")?.jsonPrimitive?.content ?: "tiktok"
        val caption = item["desc"]?.jsonPrimitive?.content ?: ""
        val video = item["video"]?.jsonObject
        val imageList = runCatching {
            item["imagePost"]?.jsonObject?.get("images")?.jsonArray?.mapNotNull { el ->
                val imgObj = el as? JsonObject ?: return@mapNotNull null
                val imgUrlEl = imgObj["imageURL"]
                (imgUrlEl as? JsonObject)?.get("urlList")?.jsonArray?.firstOrNull()?.jsonPrimitive?.contentOrNull
                    ?: (imgUrlEl as? JsonPrimitive)?.contentOrNull
            }
        }.getOrNull() ?: emptyList()
        val musicUrl = item["music"]?.jsonObject?.get("playUrl")?.jsonPrimitive?.content

        if (imageList.isNotEmpty()) {
            return ResolvedMedia(postId, author, caption, imageList, musicUrl, "jpg", mediaCookies = pageCookies.ifBlank { null }, via = "webpage-slideshow")
        }
        val playAddr = video?.get("playAddr")?.jsonPrimitive?.content
        if (playAddr.isNullOrBlank()) throw Exception("halaman: playAddr kosong")
        return ResolvedMedia(postId, author, caption, listOf(playAddr), musicUrl, "mp4", mediaCookies = pageCookies.ifBlank { null }, via = "webpage")
    }

    private suspend fun resolveHandleFromOembed(postId: String): String? = runCatching {
        val oembedUrl = "https://www.tiktok.com/oembed?url=${TextCodec.encodeUrlParam("https://www.tiktok.com/@tiktok/video/$postId")}"
        val body = KtorHttp.getText(oembedUrl, referer = "https://www.tiktok.com/")
        val root = json.parseToJsonElement(body).jsonObject
        val authorUrl = root["author_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        Regex("@([a-zA-Z0-9._]+)").find(authorUrl)?.groupValues?.getOrNull(1)
            ?.takeUnless { it.equals("tiktok", ignoreCase = true) }
    }.getOrNull()

    private suspend fun resolveViaStory(
        canonical: String,
        postId: String,
        cookie: String?,
        strictMatchId: Boolean = false,
    ): ResolvedMedia {
        val rawHandle = Regex("@([a-zA-Z0-9._]+)").find(canonical)?.groupValues?.get(1)
            ?.takeUnless { it.equals("tiktok", ignoreCase = true) }
        val handle = rawHandle ?: resolveHandleFromOembed(postId)
            ?: throw Exception("Username tidak ditemukan di tautan")
        val cookieHeader = cookie?.let { if (it.contains("=")) it else "sessionid=$it; sessionid_ss=$it" }

        val headers = mutableMapOf(
            "User-Agent" to KtorHttp.UA_MOBILE,
            "Accept" to "*/*",
            "Referer" to "https://www.tiktok.com/@$handle",
        )
        if (!cookieHeader.isNullOrBlank()) headers["Cookie"] = cookieHeader

        val profFetched = KtorHttp.getTextWithCookies("https://www.tiktok.com/@$handle", referer = "https://www.tiktok.com/", headers = headers)
        val uniRoot = extractScriptJson(profFetched.body, "__UNIVERSAL_DATA_FOR_REHYDRATION__")
            ?: throw Exception("Gagal membaca profil TikTok")
        val user = (((uniRoot["__DEFAULT_SCOPE__"] as? JsonObject)?.get("webapp.user-detail") as? JsonObject)
            ?.get("userInfo") as? JsonObject)?.get("user") as? JsonObject
        val userId = user?.get("id")?.jsonPrimitive?.content ?: throw Exception("ID user TikTok tidak ditemukan")

        val storyHeaders = headers.toMutableMap().apply {
            val merged = KtorHttp.mergeCookies(cookieHeader, profFetched.cookies)
            if (merged.isNotBlank()) put("Cookie", merged)
        }
        val storyUrl = "https://www.tiktok.com/api/story/item_list/?aid=1988&app_language=en&app_name=tiktok_web" +
            "&device_platform=web_pc&cursor=0&authorId=$userId&loadBackward=false&count=20"
        val storyFetched = KtorHttp.getTextWithCookies(storyUrl, referer = "https://www.tiktok.com/@$handle", headers = storyHeaders)
        val mergedCookies = KtorHttp.mergeCookies(profFetched.cookies, storyFetched.cookies)
        val sRoot = json.parseToJsonElement(storyFetched.body).jsonObject
        val itemList = sRoot["itemList"] as? JsonArray
            ?: throw ResolveException("Story sudah dihapus atau melewati batas 24 jam (tidak tersedia di TikTok). Bukan error aplikasi.", unavailable = true)

        val exactMatch = itemList.mapNotNull { it as? JsonObject }.firstOrNull {
            it["id"]?.jsonPrimitive?.content == postId
        }
        val matching = exactMatch ?: if (!strictMatchId) {
            itemList.firstOrNull() as? JsonObject
        } else {
            null
        } ?: throw ResolveException("Story tidak ditemukan (kemungkinan sudah kedaluwarsa >24 jam atau dihapus pemilik). Bukan error aplikasi.", unavailable = true)

        val targetId = matching["id"]?.jsonPrimitive?.content ?: postId
        val desc = matching["desc"]?.jsonPrimitive?.content ?: ""
        val imgPost = matching["imagePost"] as? JsonObject
        val mediaUrls = mutableListOf<String>()
        val audioUrl = (matching["music"] as? JsonObject)?.get("playUrl")?.jsonPrimitive?.content

        if (imgPost != null) {
            (imgPost["images"] as? JsonArray)?.forEach { im ->
                val uList = ((im as? JsonObject)?.get("imageURL") as? JsonObject)?.get("urlList") as? JsonArray
                uList?.firstOrNull()?.jsonPrimitive?.content?.let { mediaUrls.add(it) }
            }
            if (mediaUrls.isEmpty()) {
                val uList = ((imgPost["cover"] as? JsonObject)?.get("imageURL") as? JsonObject)?.get("urlList") as? JsonArray
                uList?.firstOrNull()?.jsonPrimitive?.content?.let { mediaUrls.add(it) }
            }
            return ResolvedMedia(targetId, handle, desc, mediaUrls, audioUrl, "jpg", mediaCookies = mergedCookies.ifBlank { null }, via = "story-photo")
        }
        val vid = matching["video"] as? JsonObject
        val play = vid?.get("playAddr")?.jsonPrimitive?.content ?: vid?.get("downloadAddr")?.jsonPrimitive?.content
            ?: throw Exception("URL video story tidak ditemukan")
        return ResolvedMedia(targetId, handle, desc, listOf(play), audioUrl, "mp4", mediaCookies = mergedCookies.ifBlank { null }, via = "story-video")
    }

    private fun deepFindItem(root: JsonObject, postId: String): JsonObject? {
        fun walk(el: kotlinx.serialization.json.JsonElement): JsonObject? {
            if (el is JsonObject) {
                for ((k, v) in el) {
                    if (k == "itemStruct" && v is JsonObject) {
                        if (v["id"]?.jsonPrimitive?.content == postId) return v
                    }
                }
                for (v in el.values) walk(v)?.let { return it }
            } else if (el is JsonArray) {
                for (v in el) walk(v)?.let { return it }
            }
            return null
        }
        return walk(root)
    }

    private fun ResolvedMedia.withDedupedUrls(): ResolvedMedia =
        copy(mediaUrls = MediaUrlUtil.dedupeMediaUrls(mediaUrls))

    private fun absolute(url: String): String =
        if (url.startsWith("http")) url else "https://www.tikwm.com$url"
}

/** Validasi akun TikTok cadangan lintas platform. */
object SharedTiktokAccount {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun check(handle: String): Pair<String, String?> {
        val h = handle.removePrefix("@").trim()
        runCatching {
            val body = KtorHttp.getText("https://www.tikwm.com/api/user/posts?unique_id=$h&count=1", referer = "https://www.tikwm.com/")
            val root = json.parseToJsonElement(body).jsonObject
            val code = root["code"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
            if (code == 0) {
                val videos = root["data"]?.jsonObject?.get("videos") as? JsonArray
                val first = videos?.firstOrNull() as? JsonObject
                val nickname = first?.get("author")?.jsonObject?.get("nickname")?.jsonPrimitive?.content
                return h to nickname
            }
            throw Exception(root["msg"]?.jsonPrimitive?.content ?: "Akun TikTok tidak ditemukan")
        }.onFailure { if (it.message?.contains("ditemukan", ignoreCase = true) == true) throw it }

        val html = KtorHttp.getText("https://www.tiktok.com/@$h")
        if (html.length < 5000 || html.contains("Couldn't find this account", ignoreCase = true)) {
            throw Exception("Akun TikTok tidak ditemukan atau tidak dapat diakses")
        }
        val og = TextCodec.extractMetaContent(html, "og:title")?.let { XmlParser.decodeXmlEntities(it) }
        return h to (og?.takeIf { it.isNotBlank() } ?: h)
    }
}
