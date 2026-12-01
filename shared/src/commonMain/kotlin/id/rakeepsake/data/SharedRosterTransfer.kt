package id.rakeepsake.data

import id.rakeepsake.shared.net.KtorHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Pengimpor dan pengeksport daftar akun/roster idol lintas platform (Android & iOS).
 * Mendukung format roster dyrecord (`members.json`), preset.id, crstlnz API, dan list akun sederhana.
 */
object SharedRosterTransfer {
    const val DEFAULT_PRESET_URL = "https://api.crstlnz.my.id/api/member?group=jkt48"

    data class MemberEntry(
        val name: String,
        val fullName: String = "",
        val showroomKey: String = "",
        val idnUser: String = "",
        val tiktokUser: String = "",
        val twitterUser: String = "",
        val instagramUser: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; prettyPrint = true }

    private fun JsonObject.str(key: String, default: String = ""): String =
        (this[key] as? JsonPrimitive)?.contentOrNull ?: default

    suspend fun fetchFromUrl(url: String, bundledFallback: () -> List<MemberEntry> = { emptyList() }): List<MemberEntry> {
        return try {
            val jsonStr = KtorHttp.getText(url.trim())
            val parsed = parseJson(jsonStr)
            parsed.ifEmpty { bundledFallback() }
        } catch (e: Exception) {
            val fallback = bundledFallback()
            if (fallback.isNotEmpty()) fallback else throw e
        }
    }

    fun parseJson(jsonStr: String): List<MemberEntry> {
        val trimmed = jsonStr.trim()
        val list = mutableListOf<MemberEntry>()
        try {
            val parsed = json.parseToJsonElement(trimmed)
            if (parsed is JsonObject) {
                val arr = parsed["members"] as? JsonArray ?: return emptyList()
                for (i in arr.indices) {
                    val m = arr[i] as? JsonObject ?: continue
                    val name = m.str("nama_panggilan").ifBlank {
                        m.str("nama").ifBlank { m.str("nama_lengkap", "Member ${i + 1}") }
                    }
                    val fullName = m.str("nama_lengkap", name).ifBlank { name }

                    var sr = m.str("media_showroom").trim()
                    var idn = m.str("media_idn").trim()
                    var tt = m.str("media_tiktok").trim()
                    var tw = m.str("media_twitter").trim()
                    var ig = m.str("media_instagram").trim()

                    val p = m["platform"] as? JsonObject
                    if (p != null) {
                        if (sr.isBlank()) sr = p.str("Showroom_user").ifBlank { p.str("media_showroom") }.trim()
                        if (idn.isBlank()) idn = p.str("IDN_user").ifBlank { p.str("media_idn") }.trim()
                        if (tt.isBlank()) tt = p.str("TikTok_user").ifBlank { p.str("tiktok_user").ifBlank { p.str("media_tiktok") } }.trim()
                        if (tw.isBlank()) tw = p.str("Twitter_user").ifBlank { p.str("twitter_user").ifBlank { p.str("X_user").ifBlank { p.str("media_twitter") } } }.trim()
                        if (ig.isBlank()) ig = p.str("Instagram_user").ifBlank { p.str("instagram_user").ifBlank { p.str("IG_user").ifBlank { p.str("media_instagram") } } }.trim()
                    }

                    if (sr.contains("/")) sr = sr.substringAfterLast("/").substringAfterLast("=")
                    if (sr.contains("?")) sr = sr.substringBefore("?")
                    idn = idn.removePrefix("@")
                    tt = tt.removePrefix("@")
                    tw = tw.removePrefix("@")
                    ig = ig.removePrefix("@")

                    if (sr.isNotBlank() || idn.isNotBlank() || tt.isNotBlank() || tw.isNotBlank() || ig.isNotBlank()) {
                        list.add(MemberEntry(name, fullName, sr, idn, tt, tw, ig))
                    }
                }
            } else if (parsed is JsonArray) {
                for (i in parsed.indices) {
                    val item = parsed[i] as? JsonObject ?: continue
                    if (item.containsKey("socials") || item.containsKey("idn_username") || item.containsKey("nicknames")) {
                        val graduated = (item["is_graduate"] as? JsonPrimitive)?.booleanOrNull ?: false
                        if (graduated) continue
                        val fullName = item.str("name").trim()
                        val nicks = item["nicknames"] as? JsonArray
                        val nick = (nicks?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                            ?: fullName.substringBefore(' ').ifBlank { "Member ${i + 1}" }
                        var idn = item.str("idn_username").trim().removePrefix("@")
                        var sr = ""
                        var tt = ""
                        var tw = ""
                        var ig = ""
                        val socials = item["socials"] as? JsonArray
                        if (socials != null) {
                            for (el in socials) {
                                val s = el as? JsonObject ?: continue
                                val title = s.str("title").lowercase()
                                val surl = s.str("url").trim()
                                when {
                                    title.contains("tiktok") && tt.isBlank() -> {
                                        tt = Regex("tiktok\\.com/@([^/?#]+)", RegexOption.IGNORE_CASE)
                                            .find(surl)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                                    }
                                    (title.contains("twitter") || title == "x") && tw.isBlank() -> {
                                        tw = Regex("(?:x|twitter)\\.com/@?([A-Za-z0-9_]+)", RegexOption.IGNORE_CASE)
                                            .find(surl)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                                    }
                                    title.contains("instagram") && ig.isBlank() -> {
                                        ig = Regex("instagram\\.com/@?([A-Za-z0-9_.]+)", RegexOption.IGNORE_CASE)
                                            .find(surl)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                                    }
                                    title.contains("showroom") && sr.isBlank() -> {
                                        sr = Regex("showroom-live\\.com/(?:r/)?([^/?#]+)", RegexOption.IGNORE_CASE)
                                            .find(surl)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                                    }
                                    title.contains("idn") && idn.isBlank() -> {
                                        idn = Regex("idn\\.app/([^/?#]+)", RegexOption.IGNORE_CASE)
                                            .find(surl)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                                    }
                                }
                            }
                        }
                        if (sr.isNotBlank() || idn.isNotBlank() || tt.isNotBlank() || tw.isNotBlank() || ig.isNotBlank()) {
                            list.add(MemberEntry(nick, fullName.ifBlank { nick }, sr, idn, tt, tw, ig))
                        }
                    } else {
                        val name = item.str("displayName").ifBlank { item.str("handle", "Akun ${i + 1}") }
                        val platform = item.str("platform").uppercase()
                        val handle = item.str("handle").trim().removePrefix("@")
                        when (platform) {
                            "TIKTOK" -> list.add(MemberEntry(name = name, tiktokUser = handle))
                            "TWITTER", "X" -> list.add(MemberEntry(name = name, twitterUser = handle))
                            "INSTAGRAM", "IG" -> list.add(MemberEntry(name = name, instagramUser = handle))
                            "SHOWROOM" -> list.add(MemberEntry(name = name, showroomKey = handle))
                            "IDN" -> list.add(MemberEntry(name = name, idnUser = handle))
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun toSharedAccounts(entries: List<MemberEntry>): List<SharedAccount> {
        val out = mutableListOf<SharedAccount>()
        for (m in entries) {
            val displayName = m.name.ifBlank { m.fullName }
            if (m.tiktokUser.isNotBlank()) {
                out.add(SharedAccount(platform = Platform.TIKTOK.name, handle = m.tiktokUser, displayName = displayName, recordLive = true, watchPosts = true))
            }
            if (m.twitterUser.isNotBlank()) {
                out.add(SharedAccount(platform = Platform.TWITTER.name, handle = m.twitterUser, displayName = displayName, recordLive = false, watchPosts = true))
            }
            if (m.instagramUser.isNotBlank()) {
                out.add(SharedAccount(platform = Platform.INSTAGRAM.name, handle = m.instagramUser, displayName = displayName, recordLive = true, watchPosts = true))
            }
            if (m.showroomKey.isNotBlank()) {
                out.add(SharedAccount(platform = Platform.SHOWROOM.name, handle = m.showroomKey, displayName = displayName, recordLive = true, watchPosts = false))
            }
            if (m.idnUser.isNotBlank()) {
                out.add(SharedAccount(platform = Platform.IDN.name, handle = m.idnUser, displayName = displayName, recordLive = true, watchPosts = false))
            }
        }
        return out
    }

    fun exportToJson(accounts: List<SharedAccount>): String {
        val grouped = accounts.groupBy { it.displayName.ifBlank { it.handle } }
        val root = buildJsonObject {
            put(
                "members",
                buildJsonArray {
                    for ((displayName, accs) in grouped) {
                        add(
                            buildJsonObject {
                                put("nama_panggilan", displayName)
                                put("nama_lengkap", displayName)
                                val tt = accs.firstOrNull { it.platform.equals("TIKTOK", true) }?.handle
                                val tw = accs.firstOrNull { it.platform.equals("TWITTER", true) }?.handle
                                val ig = accs.firstOrNull { it.platform.equals("INSTAGRAM", true) }?.handle
                                val sr = accs.firstOrNull { it.platform.equals("SHOWROOM", true) }?.handle
                                val idn = accs.firstOrNull { it.platform.equals("IDN", true) }?.handle
                                tt?.let { put("media_tiktok", it) }
                                tw?.let { put("media_twitter", it) }
                                ig?.let { put("media_instagram", it) }
                                sr?.let { put("media_showroom", it) }
                                idn?.let { put("media_idn", it) }
                                put(
                                    "platform",
                                    buildJsonObject {
                                        tt?.let { put("TikTok_user", it) }
                                        tw?.let { put("Twitter_user", it) }
                                        ig?.let { put("Instagram_user", it) }
                                        sr?.let { put("Showroom_user", it) }
                                        idn?.let { put("IDN_user", it) }
                                    },
                                )
                            },
                        )
                    }
                },
            )
        }
        return json.encodeToString(JsonObject.serializer(), root)
    }
}
