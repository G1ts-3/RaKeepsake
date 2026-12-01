package id.rakeepsake.shared.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.util.concurrent.TimeUnit

actual fun createPlatformHttpClient(followRedirects: Boolean): HttpClient = HttpClient(OkHttp) {
    this.followRedirects = followRedirects
    engine {
        config {
            connectTimeout(10, TimeUnit.SECONDS)
            readTimeout(15, TimeUnit.SECONDS)
            callTimeout(20, TimeUnit.SECONDS)
            followRedirects(followRedirects)
            followSslRedirects(followRedirects)
        }
    }
}
