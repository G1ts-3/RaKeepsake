package id.rakeepsake.shared.util

/**
 * Utilitas murni Kotlin untuk normalisasi URL postingan dan deduplikasi URL media CDN
 * agar satu postingan tidak diunduh berulang kali sebagai "Versi 2" atau "Bagian #2".
 */
object MediaUrlUtil {
    private val TRACKING_PARAMS = setOf(
        "igsh",
        "igshid",
        "is_from_webapp",
        "sender_device",
        "sender_web_id",
        "_t",
        "_r",
        "u_code",
        "checksum",
        "preview_pb",
        "language",
        "share_app_id",
        "share_item_id",
        "share_link_id",
        "social_sharing",
        "tt_from",
        "s",
        "t",
        "ref_src",
        "ref_url",
        "utm_source",
        "utm_medium",
        "utm_campaign",
        "utm_content",
        "utm_term",
        "fbclid",
    )

    /**
     * Menghapus parameter pelacakan umum sambil mempertahankan identitas postingan kanonis
     * (huruf kecil untuk scheme/host, tanpa trailing slash).
     */
    fun canonicalizePostUrl(rawUrl: String): String {
        val cleaned = rawUrl
            .replace("\u200B", "")
            .replace("\u200C", "")
            .replace("\u200D", "")
            .replace("\uFEFF", "")
            .trim()
            .trimEnd('.', ',', ')', ']', '!', '?', ';', ':', '\'', '"')
        if (cleaned.isBlank()) return ""

        val schemeEnd = cleaned.indexOf("://")
        val withScheme = if (schemeEnd > 0) cleaned else "https://$cleaned"
        val afterScheme = withScheme.substringAfter("://")
        val scheme = withScheme.substringBefore("://").lowercase()
        val hostPart = afterScheme.substringBefore("/").substringBefore("?").substringBefore("#").lowercase()
        val normHost = when (hostPart) {
            "twitter.com", "mobile.twitter.com", "www.twitter.com", "mobile.x.com" -> "x.com"
            else -> hostPart
        }
        val rest = if (afterScheme.contains("/")) "/" + afterScheme.substringAfter("/") else ""
        val withoutFragment = rest.substringBefore("#")
        val path = withoutFragment.substringBefore("?").trimEnd('/').ifEmpty { "" }
        val queryRaw = withoutFragment.substringAfter("?", "")
        if (queryRaw.isBlank()) return "$scheme://$normHost$path"

        val keptParams = queryRaw.split("&").mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val key = pair.substringBefore("=").lowercase()
            if (key in TRACKING_PARAMS || key.startsWith("utm_") || key.startsWith("sec_user")) null else pair
        }
        return if (keptParams.isEmpty()) {
            "$scheme://$normHost$path"
        } else {
            "$scheme://$normHost$path?${keptParams.joinToString("&")}"
        }
    }

    /** Mengekstrak pengenal postingan kanonis (jika sudah ada di URL), tanpa tergantung shortlink. */
    fun extractCanonicalPostKey(rawUrl: String, platformHint: String = ""): String? {
        val url = canonicalizePostUrl(rawUrl)
        if (url.isBlank()) return null
        val lower = url.lowercase()
        val isTw = platformHint.equals("TWITTER", true) || lower.contains("x.com/") || lower.contains("twitter.com/")
        if (isTw) {
            val tid = Regex("""/(?:status|statuses)/(\d{10,})""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1)
            if (!tid.isNullOrBlank()) return "tw:$tid"
        }
        val isIg = platformHint.equals("INSTAGRAM", true) || lower.contains("instagram.com/") || lower.contains("instagr.am/")
        if (isIg) {
            val storyPk = Regex("""/stories/[A-Za-z0-9_.]{1,40}/(\d{6,30})""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1)
            if (!storyPk.isNullOrBlank()) return "ig_story:$storyPk"
            val code = Regex("""/(?:p|reel|reels|tv)/([A-Za-z0-9_-]{5,32})""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1)
            if (!code.isNullOrBlank()) return "ig:$code"
        }
        val isTt = platformHint.equals("TIKTOK", true) ||
            lower.contains("tiktok.com/") ||
            lower.contains("tiktokv.com/") ||
            lower.contains("tiktok.app/")
        if (isTt && !lower.contains("vt.tiktok.com") && !lower.contains("vm.tiktok.com") && !lower.contains("/t/")) {
            val ttId = Regex("""/(?:video|photo|story|v)/(\d{10,})""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1)
                ?: Regex("""(?:item_id=|/|^)(\d{17,21})(?:[/?&]|$)""").find(url)?.groupValues?.getOrNull(1)
            if (!ttId.isNullOrBlank()) return "tt:$ttId"
        }
        val isExternal = platformHint.equals("EXTERNAL", true) ||
            id.rakeepsake.shared.net.SharedDirectVideoResolver.isSupportedUrl(url)
        if (isExternal) {
            id.rakeepsake.shared.net.SharedDirectVideoResolver.extractVideoKey(url)?.let { return "ext:$it" }
        }
        return null
    }

    /**
     * Menghapus duplikat URL CDN (termasuk mirror host berbeda dengan path objek yang identik)
     * tanpa menggabungkan slide carousel yang berbeda.
     */
    fun dedupeMediaUrls(urls: List<String>): List<String> {
        if (urls.size <= 1) return urls
        val out = ArrayList<String>(urls.size)
        val seenKeys = HashSet<String>()
        for (raw in urls) {
            val clean = raw.trim()
            if (clean.isBlank()) continue
            val afterScheme = clean.substringAfter("://", clean)
            val pathNoQuery = afterScheme.substringAfter("/", "").substringBefore("?").substringBefore("#")
            val fileLeaf = pathNoQuery.substringAfterLast("/")
            val dedupKey = when {
                // Path panjang yang spesifik (hash/ID objek CDN): abaikan beda subdomain/token query
                pathNoQuery.length >= 16 && fileLeaf.length >= 8 &&
                    !fileLeaf.equals("videoplayback", ignoreCase = true) &&
                    !fileLeaf.equals("play", ignoreCase = true) &&
                    !fileLeaf.equals("index.m3u8", ignoreCase = true) -> pathNoQuery
                else -> clean
            }
            if (seenKeys.add(dedupKey)) {
                out.add(clean)
            }
        }
        return out
    }
}
