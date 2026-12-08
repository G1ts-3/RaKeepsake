package id.rakeepsake.shared.net

import id.rakeepsake.shared.util.TextCodec
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType

expect fun createPlatformHttpClient(followRedirects: Boolean = true): HttpClient

data class HttpCookieFetchResult(
    val body: String,
    val cookies: String,
    val finalUrl: String = "",
    val statusCode: Int = 200,
)

data class HttpRawResponse(
    val statusCode: Int,
    val body: String,
    val finalUrl: String,
    val setCookies: List<String>,
    val location: String = "",
) {
    val isSuccessful: Boolean get() = statusCode in 200..299
}

class HttpStatusException(val statusCode: Int, val url: String) : Exception("HTTP $statusCode ($url)")

object KtorHttp {
    const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
    const val UA_EMBED = "Mozilla/5.0"
    const val UA_MOBILE =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1"
    const val UA_ANDROID_CHROME =
        "Mozilla/5.0 (Linux; Android 12; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Mobile Safari/537.36"
    const val UA_GOOGLEBOT =
        "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"
    const val UA_GOOGLEBOT_MOBILE =
        "Mozilla/5.0 (Linux; Android 6.0.1; Nexus 5X Build/MMB29P) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"

    val client: HttpClient by lazy { createPlatformHttpClient(followRedirects = true) }
    private val noRedirectClient: HttpClient by lazy { createPlatformHttpClient(followRedirects = false) }

    fun parseCookiePairs(cookieHeader: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (cookieHeader.isBlank()) return map
        for (part in cookieHeader.split(';', '\n', '\r')) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                val k = trimmed.substring(0, eq).trim()
                val v = trimmed.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
            }
        }
        return map
    }

    fun mergeCookies(vararg headers: String?): String {
        val merged = LinkedHashMap<String, String>()
        for (h in headers) {
            if (!h.isNullOrBlank()) merged.putAll(parseCookiePairs(h))
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun extractSetCookies(resp: HttpResponse): String {
        val raw = resp.headers.getAll(HttpHeaders.SetCookie) ?: return ""
        val pairs = LinkedHashMap<String, String>()
        for (line in raw) {
            val first = line.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq > 0) {
                val k = first.substring(0, eq).trim()
                val v = first.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) pairs[k] = v
            }
        }
        return pairs.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    suspend fun getRaw(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
        followRedirects: Boolean = true,
    ): HttpRawResponse {
        val c = if (followRedirects) client else noRedirectClient
        val resp = c.request(url) {
            method = HttpMethod.Get
            if (!headers.containsKey("User-Agent")) header("User-Agent", UA_WEB)
            if (referer != null && !headers.containsKey("Referer")) header("Referer", referer)
            headers.forEach { (k, v) -> header(k, v) }
        }
        return HttpRawResponse(
            statusCode = resp.status.value,
            body = resp.bodyAsText(),
            finalUrl = resp.request.url.toString(),
            setCookies = resp.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
            location = resp.headers[HttpHeaders.Location].orEmpty(),
        )
    }

    suspend fun getText(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val raw = getRaw(url, referer = referer, headers = headers, followRedirects = true)
        if (!raw.isSuccessful) throw HttpStatusException(raw.statusCode, url)
        return raw.body
    }

    suspend fun getBytes(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): ByteArray? {
        val resp = client.request(url) {
            method = HttpMethod.Get
            if (!headers.containsKey("User-Agent")) header("User-Agent", UA_WEB)
            if (referer != null && !headers.containsKey("Referer")) header("Referer", referer)
            headers.forEach { (k, v) -> header(k, v) }
        }
        if (resp.status.value !in 200..299) return null
        return resp.body<ByteArray>()
    }

    suspend fun getTextWithCookies(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpCookieFetchResult {
        var currentUrl = url
        var cookieJar = headers["Cookie"].orEmpty()
        var lastBody = ""
        var lastCode = 200

        for (hop in 0..6) {
            val resp = noRedirectClient.request(currentUrl) {
                method = HttpMethod.Get
                if (!headers.containsKey("User-Agent")) header("User-Agent", UA_WEB)
                if (referer != null && !headers.containsKey("Referer")) header("Referer", referer)
                headers.forEach { (k, v) ->
                    if (!k.equals("Cookie", ignoreCase = true)) header(k, v)
                }
                if (cookieJar.isNotBlank()) header("Cookie", cookieJar)
            }
            val hopCookies = extractSetCookies(resp)
            if (hopCookies.isNotBlank()) {
                cookieJar = mergeCookies(cookieJar, hopCookies)
            }
            val code = resp.status.value
            lastCode = code
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = resp.headers[HttpHeaders.Location]?.trim()
                if (!loc.isNullOrBlank()) {
                    currentUrl = TextCodec.resolveUri(currentUrl, loc)
                    continue
                }
            }
            lastBody = resp.bodyAsText()
            if (code !in 200..299) throw HttpStatusException(code, currentUrl)
            return HttpCookieFetchResult(
                body = lastBody,
                cookies = cookieJar,
                finalUrl = currentUrl,
                statusCode = code,
            )
        }
        throw HttpStatusException(lastCode, currentUrl)
    }

    suspend fun resolveFinalUrl(
        url: String,
        referer: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val resp = client.request(url) {
            method = HttpMethod.Get
            if (!headers.containsKey("User-Agent")) header("User-Agent", UA_MOBILE)
            if (referer != null && !headers.containsKey("Referer")) header("Referer", referer)
            headers.forEach { (k, v) -> header(k, v) }
        }
        return resp.request.url.toString()
    }

    suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val raw = postRaw(url, jsonBody, headers)
        if (!raw.isSuccessful) throw HttpStatusException(raw.statusCode, url)
        return raw.body
    }

    suspend fun postForm(
        url: String,
        params: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
    ): String {
        val body = params.entries.joinToString("&") { (k, v) ->
            "${TextCodec.encodeUrlParam(k)}=${TextCodec.encodeUrlParam(v)}"
        }
        val raw = postRaw(url, body, headers, ContentType.Application.FormUrlEncoded)
        if (!raw.isSuccessful) throw HttpStatusException(raw.statusCode, url)
        return raw.body
    }

    suspend fun postRaw(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        reqContentType: ContentType = ContentType.Application.Json,
        followRedirects: Boolean = true,
    ): HttpRawResponse {
        val c = if (followRedirects) client else noRedirectClient
        val resp = c.post(url) {
            if (!headers.containsKey("User-Agent")) header("User-Agent", UA_WEB)
            headers.forEach { (k, v) -> header(k, v) }
            if (body.isNotEmpty()) {
                contentType(reqContentType)
                setBody(body)
            }
        }
        return HttpRawResponse(
            statusCode = resp.status.value,
            body = resp.bodyAsText(),
            finalUrl = resp.request.url.toString(),
            setCookies = resp.headers.getAll(HttpHeaders.SetCookie).orEmpty(),
            location = resp.headers[HttpHeaders.Location].orEmpty(),
        )
    }
}

/** Pembungkus [runCatching] yang selalu meneruskan [CancellationException] agar timeout coroutine berhenti segera. */
internal inline fun <T> runCatchingNonCancel(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: kotlin.coroutines.cancellation.CancellationException) {
    throw e
} catch (t: Throwable) {
    Result.failure(t)
}
