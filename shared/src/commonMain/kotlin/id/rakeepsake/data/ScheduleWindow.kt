package id.rakeepsake.data

import id.rakeepsake.shared.util.TimeUtil

/**
 * Pengelola jendela waktu aktif perekaman.
 * Mendukung rentang dalam satu hari (misal 18:00 - 23:00) maupun rentang lintas tengah malam (misal 21:00 - 02:00).
 */
object ScheduleWindow {
    fun contains(startMinutes: Int, endMinutes: Int, currentMinutes: Int): Boolean {
        if (startMinutes == endMinutes) return true
        return if (startMinutes < endMinutes) {
            currentMinutes in startMinutes until endMinutes
        } else {
            currentMinutes >= startMinutes || currentMinutes < endMinutes
        }
    }

    fun inWindow(
        enabled: Boolean,
        startMinutes: Int,
        endMinutes: Int,
        nowMs: Long = TimeUtil.currentTimeMillis(),
    ): Boolean {
        if (!enabled) return true
        val ldt = TimeUtil.localDateTime(nowMs)
        val currentMinutes = ldt.hour * 60 + ldt.minute
        return contains(startMinutes, endMinutes, currentMinutes)
    }

    fun formatMinutes(minutes: Int): String {
        val h = (minutes / 60) % 24
        val m = minutes % 60
        return "${TimeUtil.pad2(h)}:${TimeUtil.pad2(m)}"
    }
}
