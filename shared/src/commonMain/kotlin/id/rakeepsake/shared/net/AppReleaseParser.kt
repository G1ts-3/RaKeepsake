package id.rakeepsake.shared.net

import androidx.compose.runtime.Immutable
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.XmlParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

@Immutable
data class ReleaseInfo(
    val versionName: String,
    val versionCode: Int?,
    val tagName: String,
    val changelog: String,
    val apkUrl: String,
    val apkFileName: String,
    val sizeBytes: Long,
    val htmlUrl: String,
)

sealed interface ReleaseFetchOutcome {
    data class Found(val info: ReleaseInfo) : ReleaseFetchOutcome
    data object NoReleaseYet : ReleaseFetchOutcome
    data class MissingAsset(val tagName: String) : ReleaseFetchOutcome
}

sealed interface ReleaseSourceSpec {
    data class GitHub(val ownerRepo: String) : ReleaseSourceSpec
    data class JsonManifest(val url: String) : ReleaseSourceSpec
}

/** Parser rilis GitHub & manifest JSON murni Kotlin untuk Android (.apk) dan iOS (.ipa). */
object AppReleaseParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val githubUrlRegex = Regex(
        """^(?:https?://)?(?:www\.)?github\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+?)(?:\.git|/releases.*)?$""",
        RegexOption.IGNORE_CASE,
    )
    private val ownerRepoRegex = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""")

    fun parseSource(raw: String): ReleaseSourceSpec? {
        val trimmed = raw.trim().removeSuffix("/")
        if (trimmed.isBlank()) return null
        githubUrlRegex.matchEntire(trimmed)?.groupValues?.getOrNull(1)?.let { ownerRepo ->
            return ReleaseSourceSpec.GitHub(ownerRepo)
        }
        if (ownerRepoRegex.matches(trimmed)) {
            return ReleaseSourceSpec.GitHub(trimmed.removeSuffix(".git"))
        }
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            return ReleaseSourceSpec.JsonManifest(trimmed)
        }
        return null
    }

    fun parseTagVersionAndCode(rawTag: String): Pair<String, Int?> {
        val trimmed = rawTag.trim().removePrefix("v").removePrefix("V")
        val plusIdx = trimmed.indexOf('+')
        if (plusIdx > 0) {
            val verPart = trimmed.substring(0, plusIdx).trim()
            val codePart = trimmed.substring(plusIdx + 1).trim().toIntOrNull()
            return verPart to codePart
        }
        return trimmed to null
    }

    fun isRemoteNewer(
        info: ReleaseInfo,
        currentVersionCode: Int,
        currentVersionName: String,
    ): Boolean {
        val remoteTuple = parseSemverTuple(info.versionName)
        val currentTuple = parseSemverTuple(currentVersionName)

        if (remoteTuple.isNotEmpty() && currentTuple.isNotEmpty()) {
            val maxLen = maxOf(remoteTuple.size, currentTuple.size)
            for (i in 0 until maxLen) {
                val r = remoteTuple.getOrElse(i) { 0 }
                val c = currentTuple.getOrElse(i) { 0 }
                if (r > c) return true
                if (r < c) return false
            }
            val remoteHasPre = info.versionName.contains('-')
            val currentHasPre = currentVersionName.contains('-')
            if (currentHasPre && !remoteHasPre) return true
            if (!currentHasPre && remoteHasPre) return false
            return info.versionCode != null && info.versionCode > currentVersionCode
        }

        if (info.versionCode != null) {
            return info.versionCode > currentVersionCode
        }
        val cleanRemote = info.versionName.trim().removePrefix("v").removePrefix("V")
        val cleanCurrent = currentVersionName.trim().removePrefix("v").removePrefix("V")
        return cleanRemote.isNotBlank() && !cleanRemote.equals(cleanCurrent, ignoreCase = true)
    }

    private fun parseSemverTuple(version: String): List<Int> {
        val core = version.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('+')
            .substringBefore('-')
        if (core.isBlank()) return emptyList()
        val parts = core.split('.')
        val out = mutableListOf<Int>()
        for (p in parts) {
            val digits = p.takeWhile { it.isDigit() }.toIntOrNull() ?: return emptyList()
            out.add(digits)
        }
        return out
    }

    suspend fun fetchLatestRelease(
        rawSource: String,
        assetExtension: String = ".apk",
    ): ReleaseFetchOutcome? {
        val source = parseSource(rawSource) ?: return null
        return when (source) {
            is ReleaseSourceSpec.GitHub -> fetchGitHubRelease(source.ownerRepo, assetExtension)
            is ReleaseSourceSpec.JsonManifest -> fetchJsonManifest(source.url, assetExtension)
        }
    }

    suspend fun fetchGitHubRelease(ownerRepo: String, assetExtension: String = ".apk"): ReleaseFetchOutcome {
        val apiUrl = "https://api.github.com/repos/$ownerRepo/releases/latest"
        val apiRaw = runCatching {
            KtorHttp.getRaw(
                apiUrl,
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_WEB,
                    "Accept" to "application/vnd.github+json",
                ),
            )
        }.getOrNull()

        if (apiRaw != null) {
            when {
                apiRaw.statusCode == 404 -> return fetchGitHubReleaseListFallback(ownerRepo, assetExtension)
                apiRaw.isSuccessful -> {
                    val obj = json.parseToJsonElement(apiRaw.body) as? JsonObject
                    if (obj != null) return parseGitHubReleaseObject(obj, assetExtension)
                }
                apiRaw.statusCode == 403 || apiRaw.statusCode == 429 -> {
                    return fetchGitHubLatestFromHtml(ownerRepo, assetExtension)
                }
            }
        }
        return fetchGitHubLatestFromHtml(ownerRepo, assetExtension)
    }

    private suspend fun fetchGitHubReleaseListFallback(
        ownerRepo: String,
        assetExtension: String,
    ): ReleaseFetchOutcome {
        val raw = runCatching {
            KtorHttp.getRaw(
                "https://api.github.com/repos/$ownerRepo/releases?per_page=5",
                headers = mapOf(
                    "User-Agent" to KtorHttp.UA_WEB,
                    "Accept" to "application/vnd.github+json",
                ),
            )
        }.getOrNull() ?: return fetchGitHubLatestFromHtml(ownerRepo, assetExtension)
        if (raw.statusCode == 404) return ReleaseFetchOutcome.NoReleaseYet
        if (raw.statusCode == 403 || raw.statusCode == 429) return fetchGitHubLatestFromHtml(ownerRepo, assetExtension)
        if (!raw.isSuccessful) return fetchGitHubLatestFromHtml(ownerRepo, assetExtension)
        val arr = json.parseToJsonElement(raw.body) as? JsonArray ?: return ReleaseFetchOutcome.NoReleaseYet
        val nonDraft = arr.firstOrNull { el ->
            (el as? JsonObject)?.get("draft")?.jsonPrimitive?.contentOrNull != "true"
        } as? JsonObject ?: return ReleaseFetchOutcome.NoReleaseYet
        return parseGitHubReleaseObject(nonDraft, assetExtension)
    }

    private suspend fun fetchGitHubLatestFromHtml(
        ownerRepo: String,
        assetExtension: String,
    ): ReleaseFetchOutcome {
        val webUrl = "https://github.com/$ownerRepo/releases/latest"
        val raw = KtorHttp.getRaw(
            webUrl,
            headers = mapOf(
                "User-Agent" to KtorHttp.UA_WEB,
                "Cache-Control" to "no-cache",
            ),
        )
        if (raw.statusCode == 404) return ReleaseFetchOutcome.NoReleaseYet
        if (!raw.isSuccessful) error("GitHub halaman rilis HTTP ${raw.statusCode}")

        val finalUrl = raw.finalUrl
        if (!finalUrl.contains("/releases/tag/")) return ReleaseFetchOutcome.NoReleaseYet
        val rawTag = finalUrl.substringAfter("/releases/tag/").substringBefore("?").substringBefore("#")
        val tagName = TextCodec.decodeUrlParam(rawTag)
        if (tagName.isBlank()) return ReleaseFetchOutcome.NoReleaseYet

        val expandedUrl = "https://github.com/$ownerRepo/releases/expanded_assets/$rawTag"
        val expandedHtml = runCatching {
            KtorHttp.getText(expandedUrl, referer = finalUrl, headers = mapOf("X-Requested-With" to "XMLHttpRequest"))
        }.getOrElse { raw.body }

        val escapedExt = Regex.escape(assetExtension)
        val hrefRegex = Regex("""href="(/[^"]+/releases/download/[^"]+$escapedExt)"""", RegexOption.IGNORE_CASE)
        val candidates = hrefRegex.findAll(expandedHtml).map { it.groupValues[1] }.toList()
        val pickedHref = candidates.firstOrNull {
            it.contains("release", ignoreCase = true) && !it.contains("debug", ignoreCase = true)
        } ?: candidates.firstOrNull {
            !it.contains("debug", ignoreCase = true)
        } ?: candidates.firstOrNull()
            ?: return ReleaseFetchOutcome.MissingAsset(tagName)

        val assetUrl = "https://github.com$pickedHref"
        val fileName = TextCodec.decodeUrlParam(pickedHref.substringAfterLast('/'))
        val parsedTag = parseTagVersionAndCode(tagName)
        val rawBodyHtml = Regex("""data-test-selector="body-content"[^>]*>(.*?)</div>""", setOf(RegexOption.DOT_MATCHES_ALL))
            .find(raw.body)?.groupValues?.getOrNull(1).orEmpty()
        val parsedChangelog = XmlParser.decodeXmlEntities(rawBodyHtml.replace(Regex("<[^>]+>"), " "))
            .replace(Regex("\\s+"), " ").trim()
        val bodyCode = Regex("""versionCode\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find(parsedChangelog)?.groupValues?.getOrNull(1)?.toIntOrNull()

        return ReleaseFetchOutcome.Found(
            ReleaseInfo(
                versionName = parsedTag.first,
                versionCode = parsedTag.second ?: bodyCode,
                tagName = tagName,
                changelog = parsedChangelog.ifBlank { "Pembaruan versi ${parsedTag.first} tersedia di GitHub Releases." },
                apkUrl = assetUrl,
                apkFileName = fileName,
                sizeBytes = 0L,
                htmlUrl = finalUrl,
            ),
        )
    }

    fun parseGitHubReleaseObject(
        obj: JsonObject,
        assetExtension: String = ".apk",
    ): ReleaseFetchOutcome {
        val tagName = obj["tag_name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val releaseName = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val bodyText = obj["body"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val htmlUrl = obj["html_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val assets = obj["assets"] as? JsonArray

        if (tagName.isBlank()) return ReleaseFetchOutcome.NoReleaseYet

        val matchingAssets = assets?.mapNotNull { el ->
            val asset = el as? JsonObject ?: return@mapNotNull null
            val name = asset["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val dlUrl = asset["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!name.endsWith(assetExtension, ignoreCase = true) || dlUrl.isBlank()) return@mapNotNull null
            val size = asset["size"]?.jsonPrimitive?.longOrNull ?: 0L
            Triple(name, dlUrl, size)
        }.orEmpty()

        val chosen = matchingAssets.firstOrNull { (name, _, _) ->
            name.contains("release", ignoreCase = true) && !name.contains("debug", ignoreCase = true)
        } ?: matchingAssets.firstOrNull { (name, _, _) ->
            !name.contains("debug", ignoreCase = true)
        } ?: matchingAssets.firstOrNull()
            ?: return ReleaseFetchOutcome.MissingAsset(tagName)

        val (parsedVer, tagCode) = parseTagVersionAndCode(tagName.ifBlank { releaseName })
        val bodyCode = Regex("""versionCode\s*[:=]\s*(\d+)""", RegexOption.IGNORE_CASE)
            .find("$releaseName\n$bodyText")
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        return ReleaseFetchOutcome.Found(
            ReleaseInfo(
                versionName = parsedVer,
                versionCode = tagCode ?: bodyCode,
                tagName = tagName,
                changelog = bodyText.ifBlank { "Pembaruan versi $parsedVer tersedia." },
                apkUrl = chosen.second,
                apkFileName = chosen.first,
                sizeBytes = chosen.third,
                htmlUrl = htmlUrl,
            ),
        )
    }

    suspend fun fetchJsonManifest(url: String, assetExtension: String = ".apk"): ReleaseFetchOutcome {
        val body = KtorHttp.getText(url, headers = mapOf("Cache-Control" to "no-cache"))
        val obj = json.parseToJsonElement(body) as? JsonObject ?: return ReleaseFetchOutcome.NoReleaseYet
        val assetUrl = if (assetExtension.equals(".ipa", ignoreCase = true)) {
            obj["ipaUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { obj["downloadUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
                .ifBlank { obj["apkUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
        } else {
            obj["apkUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { obj["downloadUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }
        }.ifBlank { obj["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty() }

        if (assetUrl.isBlank()) return ReleaseFetchOutcome.NoReleaseYet

        val rawVer = obj["versionName"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: obj["version"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: obj["tag"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: ""
        val (cleanVer, tagCode) = parseTagVersionAndCode(rawVer)
        val verCode = obj["versionCode"]?.jsonPrimitive?.intOrNull
        val changelog = obj["changelog"]?.jsonPrimitive?.contentOrNull
            ?: obj["notes"]?.jsonPrimitive?.contentOrNull
            ?: "Pembaruan versi $cleanVer tersedia."
        val size = obj["sizeBytes"]?.jsonPrimitive?.longOrNull ?: 0L
        val fileName = assetUrl.substringBefore('?').substringAfterLast('/')
            .takeIf { it.endsWith(assetExtension, true) }
            ?: "RaKeepsake-v$cleanVer$assetExtension"

        return ReleaseFetchOutcome.Found(
            ReleaseInfo(
                versionName = cleanVer.ifBlank { "baru" },
                versionCode = verCode ?: tagCode,
                tagName = rawVer.ifBlank { cleanVer },
                changelog = changelog,
                apkUrl = assetUrl,
                apkFileName = fileName,
                sizeBytes = size,
                htmlUrl = url,
            ),
        )
    }
}
