package id.rakeepsake.shared.net

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

actual fun createPlatformHttpClient(followRedirects: Boolean): HttpClient = HttpClient(Darwin) {
    this.followRedirects = followRedirects
    engine {
        configureRequest {
            setTimeoutInterval(60.0)
        }
    }
}
