package id.rakeepsake.util

import androidx.compose.runtime.Immutable
import id.rakeepsake.shared.util.TimeUtil

enum class MediaType { LIVE, STORY, POST, PHOTO, AUDIO }

@Immutable
data class HumanMediaInfo(
    val title: String,
    val creatorHandle: String,
    val creatorLabel: String,
    val versionTag: String?,
    val dateTimeLabel: String,
    val platformLabel: String,
    val mediaType: MediaType,
)

/** Penamaan berkas standar & metadata ekstensi/MIME lintas platform (Android & iOS). */
object StorageNaming {
    const val APP_DIR = "RaKeepsake"
    const val POST_DIR = "Postingan"
    const val STORY_DIR = "Story"
    const val REC_DIR = "Rekaman"

    fun detectKind(relativeDir: String, name: String): String {
        val r = relativeDir.lowercase()
        val n = name.lowercase()
        return when {
            n.contains("_story_") || r.contains("story") -> "STORY"
            n.contains("_live_") || r.contains("rekaman") || r.contains("live") -> "LIVE"
            n.contains("_post_") || r.contains("postingan") -> "POSTINGAN"
            else -> "POSTINGAN"
        }
    }

    private val PLACEHOLDER_TAG_CAPTION_REGEX = Regex("^(Postingan|Story)\\s+@\\S+$", RegexOption.IGNORE_CASE)
    private val PLACEHOLDER_EXT_CAPTION_REGEX = Regex("^Video\\s+(?:ext_[0-9a-zA-Z_-]+|[0-9a-f]{8,})$", RegexOption.IGNORE_CASE)
    private val URL_IN_CAPTION_REGEX = Regex("\\b(?:https?://|t\\.co/)\\S+", RegexOption.IGNORE_CASE)
    private val FORBIDDEN_CAPTION_CHARS_REGEX = Regex("[\\\\/:*?\"<>|#%\\u0000-\\u001F\\u007F_]+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    /**
     * Membersihkan kalimat caption postingan agar aman disematkan di akhir nama berkas
     * lintas sistem berkas (Android MediaStore/FUSE & iOS APFS) tanpa melampaui batas byte.
     */
    fun sanitizeCaptionSegment(
        raw: String?,
        maxLen: Int = 55,
        maxUtf8Bytes: Int = 110,
    ): String {
        val initial = raw?.trim().orEmpty()
        if (initial.isEmpty()) return ""
        if (initial.equals("Mengambil info media...", ignoreCase = true) ||
            initial.equals("Mengambil info media", ignoreCase = true) ||
            PLACEHOLDER_TAG_CAPTION_REGEX.matches(initial) ||
            PLACEHOLDER_EXT_CAPTION_REGEX.matches(initial)
        ) {
            return ""
        }

        val cleaned = initial
            .replace(URL_IN_CAPTION_REGEX, " ")
            .replace(FORBIDDEN_CAPTION_CHARS_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim { it.isWhitespace() || it == '.' || it == '-' || it == '_' || it == ',' || it == ';' || it == ':' }
        if (cleaned.isEmpty()) return ""

        val capped = trimToLimits(cleaned, maxLen, maxUtf8Bytes)
            .trim { it.isWhitespace() || it == '.' || it == '-' || it == '_' || it == ',' || it == ';' || it == ':' }
        if (capped.isEmpty()) return ""
        if (PLACEHOLDER_TAG_CAPTION_REGEX.matches(capped) || PLACEHOLDER_EXT_CAPTION_REGEX.matches(capped)) {
            return ""
        }
        return capped
    }

    private fun trimToLimits(text: String, maxChars: Int, maxUtf8Bytes: Int): String {
        if (text.length <= maxChars && utf8Length(text) <= maxUtf8Bytes) return text
        var chars = 0
        var bytes = 0
        var lastSpaceEnd = 0
        var idx = 0
        while (idx < text.length) {
            val ch = text[idx]
            val stepChars: Int
            val stepBytes: Int
            if (ch.isHighSurrogate() && idx + 1 < text.length && text[idx + 1].isLowSurrogate()) {
                stepChars = 2
                stepBytes = 4
            } else if (ch.isHighSurrogate() || ch.isLowSurrogate()) {
                // Lewati surrogate yatim agar tidak merusak nama berkas UTF-8.
                idx++
                continue
            } else {
                stepChars = 1
                val code = ch.code
                stepBytes = when {
                    code < 0x80 -> 1
                    code < 0x800 -> 2
                    else -> 3
                }
            }
            if (chars + stepChars > maxChars || bytes + stepBytes > maxUtf8Bytes) break
            chars += stepChars
            bytes += stepBytes
            if (ch == ' ') {
                lastSpaceEnd = idx
            }
            idx += stepChars
        }
        if (idx < text.length && text[idx] != ' ' && lastSpaceEnd >= idx / 2 && lastSpaceEnd > 0) {
            return text.substring(0, lastSpaceEnd)
        }
        return text.substring(0, idx)
    }

    private fun utf8Length(text: String): Int {
        var bytes = 0
        var idx = 0
        while (idx < text.length) {
            val ch = text[idx]
            if (ch.isHighSurrogate() && idx + 1 < text.length && text[idx + 1].isLowSurrogate()) {
                bytes += 4
                idx += 2
            } else {
                val code = ch.code
                bytes += when {
                    code < 0x80 -> 1
                    code < 0x800 -> 2
                    else -> 3
                }
                idx++
            }
        }
        return bytes
    }

    fun buildFileName(
        platform: String,
        type: String,
        handle: String,
        timestampMs: Long = TimeUtil.currentTimeMillis(),
        ext: String = "mp4",
        index: Int? = null,
        suffix: String? = null,
        caption: String? = null,
    ): String {
        val plat = when (platform.uppercase()) {
            "TIKTOK" -> "tt"
            "TWITTER" -> "tw"
            "INSTAGRAM" -> "ig"
            "IDN" -> "idn"
            "SHOWROOM" -> "sr"
            "YOUTUBE" -> "yt"
            "EXTERNAL" -> "ext"
            else -> platform.lowercase().take(5)
        }
        val typ = when (type.uppercase()) {
            "STORY" -> "story"
            "LIVE" -> "live"
            else -> "post"
        }
        val cleanHandle = handle.removePrefix("@").trim().lowercase().replace(Regex("[^a-z0-9._-]"), "_")
        val hari = TimeUtil.dayOfWeekId(timestampMs)
        val tgl = TimeUtil.formatDdMmYyyy(timestampMs)
        val base = "${plat}_${typ}_${cleanHandle}_${hari}_${tgl}"
        val cleanCap = sanitizeCaptionSegment(caption)

        val stem = buildString {
            append(base)
            when {
                index != null -> append("_${TimeUtil.pad2(index)}")
                !suffix.isNullOrBlank() -> append("_$suffix")
            }
            if (cleanCap.isNotBlank()) {
                append("_$cleanCap")
            }
        }
        return "$stem.$ext"
    }

    fun mimeFor(ext: String): String = when (ext.lowercase()) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    fun sanitize(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifBlank { "file" }
}

/** Utilitas pemformatan judul manusiawi, grup tanggal, dan durasi rekaman lintas platform. */
object HumanizerCore {
    private val STD_REGEX = Regex(
        "^(tt|tw|ig|idn|sr|yt|ext)_(live|story|post)_(.+?)_(minggu|senin|selasa|rabu|kamis|jumat|sabtu)_(\\d{2}-\\d{2}-\\d{4})(?:_(.+))?$",
        RegexOption.IGNORE_CASE,
    )
    private val DUP_PAREN_REGEX = Regex("\\((\\d+)\\)$")
    private val TAIL_NUM_REGEX = Regex("(?:^|_)(\\d{2})$")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    fun mediaTypeOfRaw(mime: String, kind: String): MediaType = when {
        mime.startsWith("audio/") -> MediaType.AUDIO
        mime.startsWith("image/") -> MediaType.PHOTO
        kind == "LIVE" -> MediaType.LIVE
        kind == "STORY" -> MediaType.STORY
        else -> MediaType.POST
    }

    fun humanizeRaw(
        name: String,
        relativeDir: String,
        dateModified: Long,
        mime: String,
        kind: String,
        displayNameByHandle: Map<String, String>,
    ): HumanMediaInfo {
        val mediaType = mediaTypeOfRaw(mime, kind)
        val rawStem = name.substringBeforeLast('.').trim()

        val dupMatch = DUP_PAREN_REGEX.find(rawStem)
        var versionTag: String? = dupMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { "Versi ${it + 1}" }
        val cleanStem = rawStem.replace(DUP_PAREN_REGEX, "").trim()

        val timeFormatted = TimeUtil.formatDdMmmHm(dateModified)

        val std = STD_REGEX.find(cleanStem)
        if (std != null) {
            val platCode = std.groupValues[1].lowercase()
            val typeCode = std.groupValues[2].lowercase()
            val handle = std.groupValues[3]
            val extra = std.groupValues[6].trim()

            val platformLabel = when (platCode) {
                "tt" -> "TikTok"
                "tw" -> "Twitter / X"
                "ig" -> "Instagram"
                "sr" -> "SHOWROOM"
                "idn" -> "IDN Live"
                "yt" -> "YouTube"
                "ext" -> "Video"
                else -> "Lainnya"
            }

            val mappedName = displayNameByHandle[handle.lowercase()]
                ?: displayNameByHandle.entries.firstOrNull { it.key.equals(handle, ignoreCase = true) }?.value
            val creatorLabel = mappedName?.takeIf { it.isNotBlank() } ?: "@$handle"

            val extraTokens = extra.split('_').filter { it.isNotBlank() }
            val firstToken = extraTokens.firstOrNull().orEmpty()
            val isAudio = mime.startsWith("audio/") ||
                firstToken.equals("audio", ignoreCase = true) ||
                (!mime.startsWith("video/") && !mime.startsWith("image/") && extra.contains("audio", ignoreCase = true))
            val isPhoto = mime.startsWith("image/")

            val leadNum = firstToken.takeIf { it.length == 2 && it.all(Char::isDigit) }?.toIntOrNull()
            val trailNum = if (extraTokens.size >= 2) {
                extraTokens.last().takeIf { it.length == 2 && it.all(Char::isDigit) }?.toIntOrNull()
            } else {
                TAIL_NUM_REGEX.find(extra)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
            val tailNum = leadNum ?: trailNum
            if (versionTag == null && tailNum != null) {
                versionTag = if (isPhoto) "Foto #$tailNum" else "Bagian #$tailNum"
            }

            val baseVerb = when {
                isAudio && typeCode == "story" -> "Audio Story"
                isAudio -> "Audio Postingan"
                typeCode == "live" -> "Live"
                typeCode == "story" -> "Story"
                isPhoto -> "Foto"
                else -> "Postingan"
            }

            val dayWord = std.groupValues[4].replaceFirstChar { it.uppercase() }
            val dateParts = std.groupValues[5].split("-")
            val shortDate = if (dateParts.size == 3) {
                val monthName = TimeUtil.monthShortId(dateParts[1].toIntOrNull() ?: 1)
                "${dateParts[0].toIntOrNull() ?: dateParts[0]} $monthName"
            } else ""

            val title = buildString {
                append("$baseVerb $creatorLabel")
                if (shortDate.isNotBlank()) append(" · $dayWord, $shortDate")
            }

            return HumanMediaInfo(
                title = title,
                creatorHandle = handle,
                creatorLabel = creatorLabel,
                versionTag = versionTag,
                dateTimeLabel = timeFormatted,
                platformLabel = platformLabel,
                mediaType = mediaType,
            )
        }

        val folderHandle = relativeDir
            .trimEnd('/')
            .substringAfterLast('/')
            .takeIf {
                it.isNotBlank() &&
                    !it.equals(StorageNaming.APP_DIR, true) &&
                    !it.equals(StorageNaming.REC_DIR, true)
            }
            ?: ""
        val mappedFolderName = displayNameByHandle[folderHandle.lowercase()]
        val creatorLabel = mappedFolderName?.takeIf { it.isNotBlank() }
            ?: if (folderHandle.isNotBlank()) "@$folderHandle" else "Arsip"

        val title = cleanStem
            .replace('_', ' ')
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .ifBlank { name }

        return HumanMediaInfo(
            title = title,
            creatorHandle = folderHandle,
            creatorLabel = creatorLabel,
            versionTag = versionTag,
            dateTimeLabel = timeFormatted,
            platformLabel = if (kind == "LIVE") "Live" else "TikTok",
            mediaType = mediaType,
        )
    }

    fun formatDateSectionHeader(epochSeconds: Long): String =
        TimeUtil.formatDateSectionHeader(epochSeconds)

    fun formatRelativeLastLive(lastLiveAtMs: Long): String =
        TimeUtil.formatRelativeLastLive(lastLiveAtMs)

    fun formatElapsedDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        val hh = h.toInt().let(TimeUtil::pad2)
        val mm = TimeUtil.pad2(m.toInt())
        val ss = TimeUtil.pad2(s.toInt())
        return if (h > 0) "$hh:$mm:$ss" else "$mm:$ss"
    }

    fun formatLongHoursMinutes(totalMs: Long): String {
        val mins = (totalMs / 60_000L).coerceAtLeast(0L)
        val h = mins / 60
        val m = mins % 60
        return when {
            h > 0 && m > 0 -> "$h jam $m mnt"
            h > 0 -> "$h jam"
            m > 0 -> "$m mnt"
            else -> "< 1 mnt"
        }
    }
}
