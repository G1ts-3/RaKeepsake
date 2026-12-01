package id.rakeepsake.util

import id.rakeepsake.data.Account

/** Adapter Android [HumanizerCore] yang mempertahankan kompatibilitas model Room [Account] & [Storage.LibEntry]. */
object Humanizer {
    fun mediaTypeOf(entry: Storage.LibEntry): MediaType =
        HumanizerCore.mediaTypeOfRaw(entry.mime, entry.kind)

    fun humanizeEntry(entry: Storage.LibEntry, accountByHandle: Map<String, Account>): HumanMediaInfo =
        humanizeRaw(
            name = entry.name,
            relativeDir = entry.relativeDir,
            dateModified = entry.dateModified,
            mime = entry.mime,
            kind = entry.kind,
            accountByHandle = accountByHandle,
        )

    fun humanizeRaw(
        name: String,
        relativeDir: String,
        dateModified: Long,
        mime: String,
        kind: String,
        accountByHandle: Map<String, Account>,
    ): HumanMediaInfo = HumanizerCore.humanizeRaw(
        name = name,
        relativeDir = relativeDir,
        dateModified = dateModified,
        mime = mime,
        kind = kind,
        displayNameByHandle = accountByHandle.mapValues { (_, acc) -> acc.displayName },
    )

    fun formatDateSectionHeader(epochSeconds: Long): String =
        HumanizerCore.formatDateSectionHeader(epochSeconds)

    fun formatRelativeLastLive(lastLiveAtMs: Long): String =
        HumanizerCore.formatRelativeLastLive(lastLiveAtMs)

    fun formatElapsedDuration(ms: Long): String =
        HumanizerCore.formatElapsedDuration(ms)

    fun formatLongHoursMinutes(totalMs: Long): String =
        HumanizerCore.formatLongHoursMinutes(totalMs)
}
