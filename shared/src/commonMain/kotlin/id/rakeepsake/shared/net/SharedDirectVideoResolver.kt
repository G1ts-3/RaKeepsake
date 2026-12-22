package id.rakeepsake.shared.net

import id.rakeepsake.net.ResolveException
import id.rakeepsake.net.ResolvedMedia
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.XmlParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Resolver video eksternal lintas platform murni Kotlin (MP4 langsung & HLS VOD). */
object SharedDirectVideoResolver {
    const val PLATFORM_NAME = "EXTERNAL"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun decodeCodes(codes: IntArray): String = buildString(codes.size) {
        for (c in codes) append(c.toChar())
    }

    private val HOST_SUFFIXES: List<String> by lazy {
        listOf(
            decodeCodes(intArrayOf(112, 111, 114, 110, 104, 117, 98, 46, 99, 111, 109)),
            decodeCodes(intArrayOf(112, 111, 114, 110, 104, 117, 98, 46, 111, 114, 103)),
            decodeCodes(intArrayOf(112, 111, 114, 110, 104, 117, 98, 112, 114, 101, 109, 105, 117, 109, 46, 99, 111, 109)),
        )
    }

    private val INITIAL_PAGE_COOKIE: String by lazy {
        decodeCodes(
            intArrayOf(
                97, 99, 99, 101, 115, 115, 65, 103, 101, 68, 105, 115, 99, 108, 97, 105, 109, 101,
                114, 80, 72, 61, 49, 59, 32, 112, 108, 97, 116, 102, 111, 114, 109, 61, 112, 99,
            ),
        )
    }

    private val REMOTE_MEDIA_PATH_HINT: String by lazy {
        decodeCodes(intArrayOf(47, 118, 105, 100, 101, 111, 47, 103, 101, 116, 95, 109, 101, 100, 105, 97))
    }

    private val VIEWKEY_REGEX = Regex("""(?:[?&]viewkey=|/(?:embed|shorties)/)([A-Za-z0-9_-]{4,48})""", RegexOption.IGNORE_CASE)
    private val QUALITY_INT_REGEX = Regex("""(\d{3,4})""")

    data class DirectVideoCandidate(
        val url: String,
        val format: String,
        val quality: Int,
        val isRemoteLookup: Boolean = false,
    )

    data class ParsedPageMedia(
        val title: String,
        val author: String,
        val candidates: List<DirectVideoCandidate>,
    )

    fun isSupportedHost(host: String?): Boolean {
        val clean = host?.trim()?.lowercase().orEmpty()
        if (clean.isBlank()) return false
        return HOST_SUFFIXES.any { suffix -> clean == suffix || clean.endsWith(".$suffix") }
    }

    fun extractUrl(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'', '<', '>')
        val withScheme = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
            .findAll(trimmed)
            .map { it.value.trimEnd('.', ',', ')', ']', ';', '"', '\'') }
            .firstOrNull { isSupportedHost(TextCodec.urlHostLower(it)) }
        if (withScheme != null) return withScheme

        val noScheme = Regex("""(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,10}/[^\s"'<>]*""", RegexOption.IGNORE_CASE)
            .findAll(trimmed)
            .map { "https://" + it.value.trimEnd('.', ',', ')', ']', ';', '"', '\'') }
            .firstOrNull { isSupportedHost(TextCodec.urlHostLower(it)) }
        if (noScheme != null) return noScheme

        return trimmed
    }

    fun isSupportedUrl(raw: String): Boolean {
        val u = extractUrl(raw)
        if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
            return false
        }
        return isSupportedHost(TextCodec.urlHostLower(u))
    }

    fun extractVideoKey(url: String): String? =
        VIEWKEY_REGEX.find(url)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

    private fun buildCandidatePageUrls(cleanUrl: String, key: String): List<String> {
        val host = TextCodec.urlHostLower(cleanUrl).let { h ->
            val primary = HOST_SUFFIXES.first()
            if (h == primary || h.isBlank()) "www.$primary" else h
        }
        val normalizedHost = if (host.startsWith("m.", ignoreCase = true)) {
            "www." + host.drop(2)
        } else {
            host
        }
        return buildList {
            if (cleanUrl.contains("viewkey=", ignoreCase = true) ||
                cleanUrl.contains("/embed/", ignoreCase = true) ||
                cleanUrl.contains("/shorties/", ignoreCase = true)
            ) {
                add(cleanUrl.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://"))
            }
            add("https://$normalizedHost/view_video.php?viewkey=$key")
            add("https://$normalizedHost/embed/$key")
        }.distinct()
    }

    private fun mergeSetCookies(base: String, setCookies: List<String>): String {
        val parts = LinkedHashMap<String, String>()
        parts.putAll(KtorHttp.parseCookiePairs(base))
        for (sc in setCookies) {
            val kv = sc.substringBefore(';').trim()
            val eq = kv.indexOf('=')
            if (eq > 0) {
                val k = kv.substring(0, eq).trim()
                val v = kv.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty() && !v.equals("deleted", ignoreCase = true)) {
                    parts[k] = v
                }
            }
        }
        return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    internal fun parseJsStringVars(scriptText: String): Map<String, String> {
        if (scriptText.isBlank()) return emptyMap()
        val noComments = scriptText.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        val env = LinkedHashMap<String, String>()
        val assignRegex = Regex("""\b(?:var|let|const)?\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;]+);""")

        for (m in assignRegex.findAll(noComments)) {
            val name = m.groupValues[1]
            val rhs = m.groupValues[2].trim()
            if (rhs.startsWith("{") || rhs.startsWith("[") || rhs.startsWith("function")) continue
            val evaluated = evaluateJsConcatRhs(rhs, env)
            if (evaluated != null) {
                env[name] = evaluated
            }
        }
        return env
    }

    private fun evaluateJsConcatRhs(rhs: String, env: Map<String, String>): String? {
        val tokens = splitTopLevelPlus(rhs) ?: return null
        val sb = StringBuilder()
        for (tok in tokens) {
            val t = tok.trim()
            if (t.isEmpty()) return null
            if ((t.startsWith('"') && t.endsWith('"') && t.length >= 2) ||
                (t.startsWith('\'') && t.endsWith('\'') && t.length >= 2)
            ) {
                sb.append(unescapeJsString(t.substring(1, t.length - 1)))
            } else if (t.matches(Regex("""[A-Za-z_][A-Za-z0-9_]*"""))) {
                val resolved = env[t] ?: return null
                sb.append(resolved)
            } else {
                return null
            }
        }
        return sb.toString()
    }

    private fun splitTopLevelPlus(expr: String): List<String>? {
        val parts = mutableListOf<String>()
        val cur = StringBuilder()
        var quoteChar: Char? = null
        var escaped = false
        for (ch in expr) {
            if (quoteChar != null) {
                cur.append(ch)
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quoteChar) {
                    quoteChar = null
                }
            } else {
                when (ch) {
                    '"', '\'' -> {
                        quoteChar = ch
                        cur.append(ch)
                    }
                    '+' -> {
                        parts.add(cur.toString())
                        cur.clear()
                    }
                    '(', ')', '{', '}', '[', ']' -> return null
                    else -> cur.append(ch)
                }
            }
        }
        if (quoteChar != null) return null
        parts.add(cur.toString())
        return parts
    }

    private fun unescapeJsString(raw: String): String =
        raw.replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\'", "'")
            .replace("\\\\", "\\")
            .replace("\\u0026", "&")

    private fun substituteJsIdentifiersInJson(jsonLike: String, vars: Map<String, String>): String {
        if (vars.isEmpty()) return jsonLike
        val out = StringBuilder(jsonLike.length + 64)
        var i = 0
        var inString = false
        var quoteChar = '"'
        var escaped = false
        while (i < jsonLike.length) {
            val ch = jsonLike[i]
            if (inString) {
                out.append(ch)
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == quoteChar) inString = false
                i++
            } else if (ch == '"' || ch == '\'') {
                inString = true
                quoteChar = ch
                out.append(ch)
                i++
            } else if (ch.isLetter() || ch == '_') {
                val start = i
                while (i < jsonLike.length && (jsonLike[i].isLetterOrDigit() || jsonLike[i] == '_')) i++
                val ident = jsonLike.substring(start, i)
                val replacement = vars[ident]
                if (replacement != null) {
                    out.append(JsonPrimitive(replacement).toString())
                } else {
                    out.append(ident)
                }
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    internal fun extractBalancedJsonArray(text: String, openBracketIdx: Int): String? {
        if (openBracketIdx !in text.indices || text[openBracketIdx] != '[') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openBracketIdx until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') inString = false
            } else {
                when (ch) {
                    '"' -> inString = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return text.substring(openBracketIdx, i + 1)
                    }
                }
            }
        }
        return null
    }

    internal fun parseMediaDefinitionJsonArray(jsonArrayStr: String, pageUrl: String): List<DirectVideoCandidate> {
        val arr = runCatching { json.parseToJsonElement(jsonArrayStr) as? JsonArray }.getOrNull() ?: return emptyList()
        val out = mutableListOf<DirectVideoCandidate>()
        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val rawUrl = (obj["videoUrl"] as? JsonPrimitive)?.contentOrNull
                ?.replace("\\/", "/")
                ?.replace("\\u0026", "&")
                ?.trim()
                .orEmpty()
            if (rawUrl.isBlank()) continue
            val fullUrl = XmlParser.decodeXmlEntities(TextCodec.resolveUri(pageUrl, rawUrl))
            if (!fullUrl.startsWith("http://", ignoreCase = true) && !fullUrl.startsWith("https://", ignoreCase = true)) {
                continue
            }
            val fmt = (obj["format"] as? JsonPrimitive)?.contentOrNull?.lowercase()?.trim().orEmpty()
            val inferredFmt = when {
                fmt.isNotBlank() -> fmt
                fullUrl.contains(".m3u8", ignoreCase = true) -> "hls"
                else -> "mp4"
            }
            val qInt = when (val qEl = obj["quality"]) {
                is JsonPrimitive -> qEl.intOrNull
                    ?: QUALITY_INT_REGEX.find(qEl.contentOrNull.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: 0
                is JsonArray -> qEl.mapNotNull { item ->
                    val p = item as? JsonPrimitive
                    p?.intOrNull ?: QUALITY_INT_REGEX.find(p?.contentOrNull.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()
                }.maxOrNull() ?: 0
                else -> 0
            }
            val remote = (obj["remote"] as? JsonPrimitive)?.booleanOrNull == true ||
                fullUrl.contains(REMOTE_MEDIA_PATH_HINT, ignoreCase = true)
            out.add(DirectVideoCandidate(url = fullUrl, format = inferredFmt, quality = qInt, isRemoteLookup = remote))
        }
        return out
    }

    internal fun parsePageCandidates(html: String, pageUrl: String): ParsedPageMedia {
        val rawTitle = Regex(""""video_title"\s*:\s*"((?:[^"\\]|\\.)+)"""")
            .find(html)?.groupValues?.getOrNull(1)
            ?.let { runCatching { (json.parseToJsonElement("\"$it\"") as? JsonPrimitive)?.contentOrNull }.getOrNull() }
            ?: TextCodec.extractMetaContent(html, "og:title")
            ?: Regex("""<title>([^<]+)</title>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
            ?: ""
        var cleanTitle = XmlParser.decodeXmlEntities(rawTitle).trim()
        val tailSite = Regex("""\s+[-|]\s+[^\s-]{3,28}\.[a-z]{2,6}$""", RegexOption.IGNORE_CASE).find(cleanTitle)
        if (tailSite != null) {
            cleanTitle = cleanTitle.substring(0, tailSite.range.first).trim()
        }

        val rawAuthor = Regex(""""author"\s*:\s*"([A-Za-z0-9_.\s-]{2,48})"""")
            .find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""/(?:model|pornstar|channels|users)/([A-Za-z0-9_.-]{2,40})""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.getOrNull(1)
            ?: "video"
        val cleanAuthor = rawAuthor.trim()
            .replace(Regex("""\s+"""), "_")
            .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
            .trim('_')
            .ifBlank { "video" }
            .take(40)

        val candidates = mutableListOf<DirectVideoCandidate>()
        val jsVars = LinkedHashMap<String, String>()

        var scriptFrom = 0
        while (true) {
            val sStart = html.indexOf("<script", scriptFrom, ignoreCase = true)
            if (sStart < 0) break
            val openEnd = html.indexOf('>', sStart)
            if (openEnd < 0) break
            val sEnd = html.indexOf("</script>", openEnd, ignoreCase = true)
            if (sEnd < 0) break
            val scriptBody = html.substring(openEnd + 1, sEnd)
            if (scriptBody.contains("mediaDefinitions", ignoreCase = true) ||
                scriptBody.contains("flashvars", ignoreCase = true) ||
                scriptBody.contains("quality_", ignoreCase = true)
            ) {
                val localVars = parseJsStringVars(scriptBody)
                jsVars.putAll(localVars)

                val keyIdx = scriptBody.indexOf("\"mediaDefinitions\"")
                    .takeIf { it >= 0 }
                    ?: scriptBody.indexOf("mediaDefinitions")
                if (keyIdx >= 0) {
                    val bracketIdx = scriptBody.indexOf('[', keyIdx)
                    if (bracketIdx >= 0) {
                        extractBalancedJsonArray(scriptBody, bracketIdx)?.let { arrRaw ->
                            val resolvedArr = substituteJsIdentifiersInJson(arrRaw, localVars)
                            candidates.addAll(parseMediaDefinitionJsonArray(resolvedArr, pageUrl))
                        }
                    }
                }
            }
            scriptFrom = sEnd + 9
        }

        for ((k, v) in jsVars) {
            if (!v.startsWith("http://", true) && !v.startsWith("https://", true)) continue
            val q = QUALITY_INT_REGEX.find(k)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            if (k.startsWith("quality_", true) || k.startsWith("media_", true)) {
                val fmt = if (v.contains(".m3u8", true)) "hls" else "mp4"
                candidates.add(DirectVideoCandidate(v, fmt, q, isRemoteLookup = v.contains(REMOTE_MEDIA_PATH_HINT, true)))
            }
        }

        if (candidates.isEmpty()) {
            val idxMd = html.indexOf("\"mediaDefinitions\"").takeIf { it >= 0 } ?: html.indexOf("mediaDefinitions")
            if (idxMd >= 0) {
                val bracketIdx = html.indexOf('[', idxMd)
                if (bracketIdx >= 0) {
                    extractBalancedJsonArray(html, bracketIdx)?.let { arrRaw ->
                        val resolvedArr = substituteJsIdentifiersInJson(arrRaw, jsVars)
                        candidates.addAll(parseMediaDefinitionJsonArray(resolvedArr, pageUrl))
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            val unescaped = html.replace("\\u0026", "&").replace("\\/", "/")
            for (m in Regex(""""(?:quality_(\d{3,4})p|contentUrl|video_url)"\s*:\s*"(https?://[^"]+)"""").findAll(unescaped)) {
                val q = m.groupValues[1].toIntOrNull() ?: 0
                val u = XmlParser.decodeXmlEntities(m.groupValues[2])
                val fmt = if (u.contains(".m3u8", true)) "hls" else "mp4"
                candidates.add(DirectVideoCandidate(u, fmt, q))
            }
            TextCodec.extractMetaContent(html, "og:video:url")
                ?.takeIf { it.startsWith("http", true) }
                ?.let { candidates.add(DirectVideoCandidate(it, if (it.contains(".m3u8", true)) "hls" else "mp4", 0)) }
            TextCodec.extractMetaContent(html, "og:video")
                ?.takeIf { it.startsWith("http", true) }
                ?.let { candidates.add(DirectVideoCandidate(it, if (it.contains(".m3u8", true)) "hls" else "mp4", 0)) }
            for (m in Regex("""<source[^>]+src="(https?://[^"]+\.(?:mp4|m3u8)[^"]*)"""", RegexOption.IGNORE_CASE).findAll(unescaped)) {
                val u = XmlParser.decodeXmlEntities(m.groupValues[1])
                candidates.add(DirectVideoCandidate(u, if (u.contains(".m3u8", true)) "hls" else "mp4", 0))
            }
        }

        return ParsedPageMedia(title = cleanTitle, author = cleanAuthor, candidates = candidates.distinctBy { it.url })
    }

    internal fun pickBestCandidate(
        candidates: List<DirectVideoCandidate>,
        qualityPref: String = "ASLI",
    ): DirectVideoCandidate? {
        val direct = candidates.filter {
            !it.isRemoteLookup &&
                it.url.startsWith("http", ignoreCase = true) &&
                !it.url.contains(REMOTE_MEDIA_PATH_HINT, ignoreCase = true)
        }
        if (direct.isEmpty()) return null

        val cap = when (qualityPref.uppercase()) {
            "1080" -> 1080
            "720" -> 720
            "480" -> 480
            else -> Int.MAX_VALUE
        }

        fun pickByCap(list: List<DirectVideoCandidate>): DirectVideoCandidate? {
            if (list.isEmpty()) return null
            val sorted = list.sortedByDescending { it.quality }
            if (cap == Int.MAX_VALUE) return sorted.first()
            return sorted.firstOrNull { it.quality in 1..cap }
                ?: sorted.lastOrNull { it.quality > 0 }
                ?: sorted.first()
        }

        val mp4s = direct.filter { it.format != "hls" && !it.url.substringBefore('?').endsWith(".m3u8", true) }
        val hlss = direct.filter { it.format == "hls" || it.url.substringBefore('?').endsWith(".m3u8", true) }

        val bestMp4 = pickByCap(mp4s)
        val bestHls = pickByCap(hlss)
        return when {
            bestMp4 != null && bestHls == null -> bestMp4
            bestMp4 != null && bestHls != null -> {
                if (bestMp4.quality >= bestHls.quality || bestMp4.quality >= 720) bestMp4 else bestHls
            }
            else -> bestHls
        }
    }

    internal fun isDnsOrCertBlockedError(rawErr: String): Boolean {
        val lower = rawErr.lowercase()
        return lower.contains("certpathvalidatorexception") ||
            lower.contains("trust anchor") ||
            lower.contains("sslhandshake") ||
            lower.contains("unknownhost") ||
            lower.contains("unable to resolve host") ||
            lower.contains("no address associated with hostname") ||
            lower.contains("eai_nodata") ||
            lower.contains("eai_noname")
    }

    suspend fun resolve(rawUrl: String, quality: String = "ASLI"): ResolvedMedia {
        val cleanUrl = extractUrl(rawUrl)
        if (!isSupportedUrl(cleanUrl)) {
            throw ResolveException("Tautan video tidak valid.")
        }
        val key = extractVideoKey(cleanUrl)
            ?: throw ResolveException("Tautan tidak berisi ID video yang valid.", unavailable = true)

        val candidatePages = buildCandidatePageUrls(cleanUrl, key)
        var lastError: String? = null

        for (pageUrl in candidatePages) {
            for (ua in listOf(KtorHttp.UA_WEB, KtorHttp.UA_ANDROID_CHROME)) {
                val res = runCatching {
                    val pageRaw = KtorHttp.getRaw(
                        pageUrl,
                        referer = pageUrl,
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                            "Accept-Language" to "en-US,en;q=0.9,id-ID;q=0.8",
                            "Cookie" to INITIAL_PAGE_COOKIE,
                        ),
                        followRedirects = true,
                    )
                    if (!pageRaw.isSuccessful || pageRaw.body.isBlank()) {
                        lastError = "HTTP ${pageRaw.statusCode}"
                        return@runCatching null
                    }
                    val cookies = mergeSetCookies(INITIAL_PAGE_COOKIE, pageRaw.setCookies)
                    val parsed = parsePageCandidates(pageRaw.body, pageRaw.finalUrl.ifBlank { pageUrl })
                    val allCandidates = parsed.candidates.toMutableList()

                    val remoteLookups = allCandidates.filter {
                        it.isRemoteLookup || it.url.contains(REMOTE_MEDIA_PATH_HINT, ignoreCase = true)
                    }
                    for (remote in remoteLookups) {
                        val apiRaw = runCatching {
                            KtorHttp.getRaw(
                                remote.url,
                                referer = pageRaw.finalUrl.ifBlank { pageUrl },
                                headers = mapOf(
                                    "User-Agent" to ua,
                                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                                    "X-Requested-With" to "XMLHttpRequest",
                                    "Cookie" to cookies,
                                ),
                                followRedirects = true,
                            )
                        }.getOrNull() ?: continue
                        if (apiRaw.isSuccessful && apiRaw.body.trimStart().startsWith("[")) {
                            allCandidates.addAll(parseMediaDefinitionJsonArray(apiRaw.body, pageUrl))
                        }
                    }

                    val chosen = pickBestCandidate(allCandidates, quality) ?: return@runCatching null
                    ResolvedMedia(
                        postId = key,
                        author = parsed.author,
                        caption = parsed.title.ifBlank { "Video $key" },
                        mediaUrls = listOf(chosen.url),
                        extension = "mp4",
                        mediaCookies = cookies.takeIf { it.isNotBlank() },
                        via = "ext",
                    )
                }.onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    lastError = "${e::class.simpleName ?: "Err"}: ${e.message.orEmpty()}".trimEnd(':', ' ')
                }.getOrNull()

                if (res != null) return res
            }
        }

        val rawErr = lastError.orEmpty()
        val msg = if (isDnsOrCertBlockedError(rawErr)) {
            "Koneksi ke server video terblokir DNS/sertifikat ISP. Aktifkan DNS Pribadi atau VPN di perangkat lalu coba lagi."
        } else {
            val suffix = rawErr.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            "Gagal memuat video eksternal$suffix. Pastikan tautan valid dan koneksi jaringan aktif."
        }
        throw ResolveException(msg, unavailable = true)
    }
}
