package id.rakeepsake.shared.util

import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import io.ktor.http.takeFrom

/** Utilitas encoding, URI resolution, base64-to-decimal besar, dan ekstraksi metadata HTML murni Kotlin. */
object TextCodec {
    fun encodeUrlParam(value: String): String = value.encodeURLParameter()

    fun decodeUrlParam(value: String): String = runCatching {
        value.decodeURLQueryComponent()
    }.getOrDefault(value)

    fun urlHostLower(url: String): String = runCatching {
        Url(url).host.lowercase()
    }.getOrDefault("")

    /** Menggabungkan `baseUrl` dan referensi URI relatif maupun absolut (menggantikan java.net.URI / OkHttp HttpUrl.resolve). */
    fun resolveUri(baseUrl: String, ref: String): String {
        val clean = ref.trim()
        if (clean.isEmpty()) return baseUrl
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            return clean
        }
        return runCatching {
            val base = Url(baseUrl)
            if (clean.startsWith("//")) {
                "${base.protocol.name}:$clean"
            } else {
                URLBuilder(base).takeFrom(clean).buildString()
            }
        }.getOrElse {
            if (clean.startsWith("/")) {
                val protoEnd = baseUrl.indexOf("://")
                val rootEnd = if (protoEnd >= 0) baseUrl.indexOf('/', protoEnd + 3) else -1
                val origin = if (rootEnd > 0) baseUrl.substring(0, rootEnd) else baseUrl
                "$origin$clean"
            } else {
                val baseDir = baseUrl.substringBefore('?').substringBeforeLast('/') + "/"
                "$baseDir$clean"
            }
        }
    }

    /** Konversi string base-64 Instagram shortcode menjadi decimal string (mendukung panjang arbitrari tanpa BigInteger). */
    fun base64AlphabetToDecimalString(input: String, alphabet: String): String? {
        val clean = input.trim()
        if (clean.isEmpty()) return null
        val digits = ArrayList<Int>().apply { add(0) } // little-endian base-10 digits
        for (ch in clean) {
            val idx = alphabet.indexOf(ch)
            if (idx < 0) return null
            var carry = idx
            for (i in digits.indices) {
                val v = digits[i] * 64 + carry
                digits[i] = v % 10
                carry = v / 10
            }
            while (carry > 0) {
                digits.add(carry % 10)
                carry /= 10
            }
        }
        return buildString(digits.size) {
            for (i in digits.lastIndex downTo 0) append(('0'.code + digits[i]).toChar())
        }
    }

    fun extractMetaContent(html: String, key: String): String? {
        val escaped = Regex.escape(key)
        val p1 = Regex(
            """<meta[^>]+(?:property|name)\s*=\s*["']$escaped["'][^>]+content\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        val p2 = Regex(
            """<meta[^>]+content\s*=\s*["']([^"']+)["'][^>]+(?:property|name)\s*=\s*["']$escaped["']""",
            RegexOption.IGNORE_CASE,
        )
        val raw = p1.find(html)?.groupValues?.getOrNull(1)
            ?: p2.find(html)?.groupValues?.getOrNull(1)
            ?: return null
        return XmlParser.decodeXmlEntities(raw).trim().takeIf { it.isNotBlank() }
    }
}
