package id.rakeepsake.net

import id.rakeepsake.shared.net.SharedTiktokAccount
import id.rakeepsake.shared.net.SharedTiktokResolver
import kotlinx.coroutines.runBlocking

/** Adapter blocking Android untuk [SharedTiktokResolver] lintas platform. */
object TiktokResolver {
    fun isTiktokUrl(raw: String): Boolean = SharedTiktokResolver.isTiktokUrl(raw)

    fun extractUrl(raw: String): String = SharedTiktokResolver.extractUrl(raw)

    fun extractAuthorHandle(url: String): String? = SharedTiktokResolver.extractAuthorHandle(url)

    fun videoIdFrom(url: String): String? = SharedTiktokResolver.videoIdFrom(url)

    fun normalize(raw: String): String = runBlocking { SharedTiktokResolver.normalize(raw) }

    fun resolve(rawUrl: String, relayUrl: String = "", cookie: String? = null): ResolvedMedia =
        runBlocking { SharedTiktokResolver.resolve(rawUrl, relayUrl, cookie) }
}

/** Validasi akun TikTok: mendelegasikan ke [SharedTiktokAccount]. */
object TiktokAccount {
    fun check(handle: String): Pair<String, String?> = runBlocking { SharedTiktokAccount.check(handle) }
}
