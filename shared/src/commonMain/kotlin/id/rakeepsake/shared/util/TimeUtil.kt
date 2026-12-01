package id.rakeepsake.shared.util

import kotlinx.datetime.Clock
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/** Utilitas waktu & pemformatan tanggal Indonesia murni Kotlin (aman untuk Android & iOS). */
object TimeUtil {
    fun currentTimeMillis(): Long = Clock.System.now().toEpochMilliseconds()

    fun localDateTime(epochMs: Long): LocalDateTime =
        Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault())

    fun pad2(n: Int): String = n.coerceAtLeast(0).toString().padStart(2, '0')

    fun dayNameId(dow: DayOfWeek, capitalized: Boolean = false): String {
        val base = when (dow) {
            DayOfWeek.SUNDAY -> "minggu"
            DayOfWeek.MONDAY -> "senin"
            DayOfWeek.TUESDAY -> "selasa"
            DayOfWeek.WEDNESDAY -> "rabu"
            DayOfWeek.THURSDAY -> "kamis"
            DayOfWeek.FRIDAY -> "jumat"
            DayOfWeek.SATURDAY -> "sabtu"
            else -> "senin"
        }
        return if (capitalized) base.replaceFirstChar { it.uppercase() } else base
    }

    fun monthShortId(month1To12: Int): String = when (month1To12) {
        1 -> "Jan"
        2 -> "Feb"
        3 -> "Mar"
        4 -> "Apr"
        5 -> "Mei"
        6 -> "Jun"
        7 -> "Jul"
        8 -> "Agu"
        9 -> "Sep"
        10 -> "Okt"
        11 -> "Nov"
        12 -> "Des"
        else -> ""
    }

    fun dayOfWeekId(epochMs: Long): String = dayNameId(localDateTime(epochMs).dayOfWeek)

    fun formatDdMmYyyy(epochMs: Long): String {
        val ldt = localDateTime(epochMs)
        return "${pad2(ldt.dayOfMonth)}-${pad2(ldt.monthNumber)}-${ldt.year}"
    }

    fun formatDdMmmHm(epochSeconds: Long): String {
        val ldt = localDateTime(epochSeconds * 1000L)
        return "${pad2(ldt.dayOfMonth)} ${monthShortId(ldt.monthNumber)} · ${pad2(ldt.hour)}:${pad2(ldt.minute)}"
    }

    fun formatDayMonth(epochMs: Long): String {
        val ldt = localDateTime(epochMs)
        return "${ldt.dayOfMonth} ${monthShortId(ldt.monthNumber)}"
    }

    fun formatDateSectionHeader(epochSeconds: Long, nowMs: Long = currentTimeMillis()): String {
        if (epochSeconds <= 0L) return "Tanggal Tidak Diketahui"
        val tz = TimeZone.currentSystemDefault()
        val itemDate = Instant.fromEpochMilliseconds(epochSeconds * 1000L).toLocalDateTime(tz).date
        val today = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(tz).date
        if (itemDate == today) return "Hari ini"
        val yesterday = today.minus(1, DateTimeUnit.DAY)
        if (itemDate == yesterday) return "Kemarin"
        val dayLabel = dayNameId(itemDate.dayOfWeek, capitalized = true)
        return "$dayLabel, ${itemDate.dayOfMonth} ${monthShortId(itemDate.monthNumber)} ${itemDate.year}"
    }

    fun formatRelativeLastLive(lastLiveAtMs: Long, nowMs: Long = currentTimeMillis()): String {
        if (lastLiveAtMs <= 0L) return "Offline"
        val diffMs = nowMs - lastLiveAtMs
        if (diffMs < 60_000L) return "Offline · baru saja live"
        val mins = diffMs / 60_000L
        if (mins < 60) return "Offline · live $mins mnt lalu"
        val hours = mins / 60
        if (hours < 24) return "Offline · live $hours jam lalu"
        val days = hours / 24
        if (days == 1L) return "Offline · live kemarin"
        if (days < 7) return "Offline · live $days hari lalu"
        return "Offline · live ${formatDayMonth(lastLiveAtMs)}"
    }

    private fun parseMonthEn(name: String): Int? = when (name.lowercase()) {
        "jan" -> 1
        "feb" -> 2
        "mar" -> 3
        "apr" -> 4
        "may" -> 5
        "jun" -> 6
        "jul" -> 7
        "aug" -> 8
        "sep" -> 9
        "oct" -> 10
        "nov" -> 11
        "dec" -> 12
        else -> null
    }

    /** Parse tanggal RFC 2822 (`Mon, 25 Nov 2026 10:15:30 +0000` atau tanpa koma/GMT) ke epoch ms. */
    fun parseRfc2822ToMillis(raw: String): Long {
        if (raw.isBlank()) return 0L
        val cleaned = raw.trim().substringAfter(", ", raw.trim())
        val parts = cleaned.split(Regex("\\s+"))
        if (parts.size < 4) return 0L
        val day = parts[0].toIntOrNull() ?: return 0L
        val month = parseMonthEn(parts[1]) ?: return 0L
        val year = parts[2].toIntOrNull() ?: return 0L
        val hms = parts[3].split(':')
        if (hms.size < 2) return 0L
        val hour = hms[0].toIntOrNull() ?: return 0L
        val minute = hms[1].toIntOrNull() ?: return 0L
        val second = hms.getOrNull(2)?.toIntOrNull() ?: 0
        val offsetSec = parseZoneOffsetSeconds(parts.getOrNull(4).orEmpty())
        return toUtcMillis(year, month, day, hour, minute, second, offsetSec)
    }

    /** Parse tanggal klasik X/Twitter (`Mon Nov 25 10:15:30 +0000 2026`) ke epoch ms. */
    fun parseTwitterLegacyDate(raw: String): Long {
        if (raw.isBlank()) return 0L
        val parts = raw.trim().split(Regex("\\s+"))
        if (parts.size < 6) return 0L
        val month = parseMonthEn(parts[1]) ?: return 0L
        val day = parts[2].toIntOrNull() ?: return 0L
        val hms = parts[3].split(':')
        if (hms.size < 2) return 0L
        val hour = hms[0].toIntOrNull() ?: return 0L
        val minute = hms[1].toIntOrNull() ?: return 0L
        val second = hms.getOrNull(2)?.toIntOrNull() ?: 0
        val offsetSec = parseZoneOffsetSeconds(parts[4])
        val year = parts[5].toIntOrNull() ?: return 0L
        return toUtcMillis(year, month, day, hour, minute, second, offsetSec)
    }

    private fun parseZoneOffsetSeconds(tzToken: String): Int {
        val m = Regex("^([+-])(\\d{2}):?(\\d{2})$").find(tzToken.trim()) ?: return 0
        val sign = if (m.groupValues[1] == "-") -1 else 1
        val hh = m.groupValues[2].toIntOrNull() ?: 0
        val mm = m.groupValues[3].toIntOrNull() ?: 0
        return sign * (hh * 3600 + mm * 60)
    }

    private fun toUtcMillis(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int,
        offsetSeconds: Int,
    ): Long = runCatching {
        val ldt = LocalDateTime(year, month, day, hour, minute, second)
        ldt.toInstant(TimeZone.UTC).toEpochMilliseconds() - offsetSeconds * 1000L
    }.getOrDefault(0L)
}
