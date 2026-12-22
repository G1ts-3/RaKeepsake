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

    fun buildFileName(
        platform: String,
        type: String,
        handle: String,
        timestampMs: Long = TimeUtil.currentTimeMillis(),
        ext: String = "mp4",
        index: Int? = null,
        suffix: String? = null,
    ): String {
        val plat = when (platform.uppercase()) {
            "TIKTOK" -> "tt"
            "TWITTER" -> "tw"
            "INSTAGRAM" -> "ig"
            "IDN" -> "idn"
            "SHOWROOM" -> "sr"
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

        return when {
            index != null -> "${base}_${TimeUtil.pad2(index)}.$ext"
            !suffix.isNullOrBlank() -> "${base}_$suffix.$ext"
            else -> "$base.$ext"
        }
    }

    fun mimeFor(ext: String): String = when (ext.lowercase()) {
        "mp4" -> "video/mp4"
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
        "^(tt|tw|ig|idn|sr|ext)_(live|story|post)_(.+?)_(minggu|senin|selasa|rabu|kamis|jumat|sabtu)_(\\d{2}-\\d{2}-\\d{4})(?:_(.+))?$",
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
                "ext" -> "Video"
                else -> "Lainnya"
            }

            val mappedName = displayNameByHandle[handle.lowercase()]
                ?: displayNameByHandle.entries.firstOrNull { it.key.equals(handle, ignoreCase = true) }?.value
            val creatorLabel = mappedName?.takeIf { it.isNotBlank() } ?: "@$handle"

            val isAudio = mime.startsWith("audio/") || extra.contains("audio", ignoreCase = true)
            val isPhoto = mime.startsWith("image/")

            val tailNum = TAIL_NUM_REGEX.find(extra)?.groupValues?.getOrNull(1)?.toIntOrNull()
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
