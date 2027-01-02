package id.rakeepsake.work

/** Utilitas deteksi dan ekstraksi tautan YouTube khusus Android (`youtubedl-android`). */
object YoutubeUrlHelper {
    const val PLATFORM_NAME = "YOUTUBE"

    private val URL_SCAN_REGEX = Regex(
        """(?:https?://)?(?:www\.|m\.|music\.)?(?:youtube\.com|youtube-nocookie\.com|youtu\.be)/[^\s<>"'()\[\]{}]+""",
        RegexOption.IGNORE_CASE,
    )

    private val YOUTUBE_HOSTS = setOf(
        "youtube.com",
        "www.youtube.com",
        "m.youtube.com",
        "music.youtube.com",
        "youtube-nocookie.com",
        "www.youtube-nocookie.com",
        "youtu.be",
        "www.youtu.be",
    )

    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")

    fun isYoutubeUrl(rawText: String): Boolean {
        val candidate = extractUrl(rawText)
        if (candidate.isBlank()) return false
        val host = extractHostLower(candidate)
        return host in YOUTUBE_HOSTS ||
            (host.endsWith(".youtube.com") && !host.startsWith("studio."))
    }

    fun extractUrl(rawText: String): String {
        val trimmed = rawText.trim()
        val match = URL_SCAN_REGEX.find(trimmed)?.value ?: trimmed
        val clean = match.trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '\'', '"')
        if (clean.isBlank()) return ""
        return if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            clean
        } else {
            "https://$clean"
        }
    }

    fun canonicalVideoUrl(videoId: String): String =
        "https://www.youtube.com/watch?v=$videoId"

    fun extractVideoId(rawUrl: String): String? {
        val url = extractUrl(rawUrl)
        if (url.isBlank() || !isYoutubeUrl(url)) return null
        val host = extractHostLower(url)
        val afterScheme = url.substringAfter("://", url)
        val pathAndQuery = if (afterScheme.contains("/")) "/" + afterScheme.substringAfter("/") else "/"
        val withoutFragment = pathAndQuery.substringBefore("#")
        val path = withoutFragment.substringBefore("?")
        val query = withoutFragment.substringAfter("?", "")
        val segments = path.split('/').filter { it.isNotBlank() }

        if (path.startsWith("/attribution_link", ignoreCase = true)) {
            val encodedU = queryParam(query, "u")?.let(::percentDecode)
            if (!encodedU.isNullOrBlank()) {
                val nested = if (encodedU.startsWith("/")) "https://www.youtube.com$encodedU" else encodedU
                extractVideoId(nested)?.let { return it }
            }
        }

        if (host == "youtu.be" || host == "www.youtu.be") {
            val id = segments.firstOrNull()?.takeIf { isValidVideoId(it) }
            if (id != null) return id
        }

        if (segments.size >= 2 && segments[0].lowercase() in setOf("shorts", "live", "embed", "v", "e")) {
            val id = segments[1].takeIf { isValidVideoId(it) }
            if (id != null) return id
        }

        val v = queryParam(query, "v")?.takeIf { isValidVideoId(it) }
        if (v != null) return v

        return null
    }

    fun isValidVideoId(candidate: String): Boolean = VIDEO_ID_REGEX.matches(candidate)

    private fun extractHostLower(url: String): String {
        val noScheme = url.substringAfter("://", url)
        return noScheme.substringBefore("/").substringBefore("?").substringBefore("#").lowercase()
    }

    private fun queryParam(query: String, name: String): String? {
        if (query.isBlank()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            if (pair.substring(0, eq).equals(name, ignoreCase = true)) {
                return pair.substring(eq + 1)
            }
        }
        return null
    }

    private fun percentDecode(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hex = raw.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    sb.append(hex.toChar())
                    i += 3
                    continue
                }
            } else if (c == '+') {
                sb.append(' ')
                i++
                continue
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }
}
