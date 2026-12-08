package id.rakeepsake.monitor

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Metadata sidecar untuk menyambung ulang berkas rekaman aktif lintas restart/gangguan sleep. */
@Serializable
data class ActiveRecordingMeta(
    val accountId: Long = 0L,
    val recRowId: Long = 0L,
    val platform: String = "TIKTOK",
    val handle: String = "",
    val displayName: String = "",
    val startedAt: Long = 0L,
    val fileName: String = "",
    val audioFileName: String? = null,
    val isDash: Boolean = false,
)

/**
 * Utilitas ketahanan & kelanjutan rekaman agar file tidak terpecah saat ponsel sleep,
 * jaringan putus sesaat, atau service dimatikan paksa oleh penghemat daya OEM (MIUI).
 */
object RecordingContinuity {
    const val RESUME_WINDOW_MS = 8 * 60_000L
    const val META_SUFFIX = ".meta"
    private val TIMESTAMP_SUFFIX_REGEX = Regex("""_(\d{8}_\d{4})$""")
    private val json = Json { ignoreUnknownKeys = true }

    fun metaFileFor(primaryFile: File): File = File(primaryFile.parentFile, "${primaryFile.name}$META_SUFFIX")

    fun writeMeta(primaryFile: File, meta: ActiveRecordingMeta) {
        runCatching {
            primaryFile.parentFile?.mkdirs()
            metaFileFor(primaryFile).writeText(json.encodeToString(meta), Charsets.UTF_8)
        }
    }

    fun readMeta(primaryFile: File): ActiveRecordingMeta? {
        val mf = metaFileFor(primaryFile)
        if (!mf.isFile) return null
        return runCatching { json.decodeFromString<ActiveRecordingMeta>(mf.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun deleteMeta(primaryFile: File) {
        runCatching { metaFileFor(primaryFile).delete() }
    }

    /**
     * Parsing aman nama berkas mentah tanpa memotong username yang mengandung garis bawah
     * (mis. `mura_aozura_20261207_0900.bin` -> `mura_aozura`, bukan `mura`).
     */
    fun parseHandleFallback(fileName: String): String {
        val stem = fileName
            .substringBeforeLast('.', fileName)
            .removeSuffix("_vid")
            .removeSuffix("_aud")
        val withoutTs = TIMESTAMP_SUFFIX_REGEX.replace(stem, "")
        return withoutTs.ifBlank { stem.substringBefore('_') }
    }

    fun shouldDeferForResume(
        fileLastModifiedMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        resumeWindowMs: Long = RESUME_WINDOW_MS,
    ): Boolean {
        if (fileLastModifiedMs <= 0L) return false
        val age = nowMs - fileLastModifiedMs
        return age in -60_000L..resumeWindowMs
    }

    /**
     * Memotong ekor berkas FLV yang terhenti mendadak (mis. SIGKILL / mati lampu layar) ke batas
     * tag FLV lengkap terakhir agar penyambungan ulang maupun remux MP4 bebas korup.
     * @return ukuran file baru setelah dipangkas, atau -1L bila berkas bukan FLV valid.
     */
    fun trimFlvToLastCompleteTag(file: File): Long {
        if (!file.exists() || file.length() < 13L) return -1L
        return try {
            RandomAccessFile(file, "rw").use { raf ->
                val len = raf.length()
                val hdr = ByteArray(9)
                raf.seek(0L)
                raf.readFully(hdr)
                if (hdr[0] != 'F'.code.toByte() || hdr[1] != 'L'.code.toByte() || hdr[2] != 'V'.code.toByte()) {
                    return -1L
                }
                val dataOffset = ((hdr[5].toInt() and 0xFF) shl 24) or
                    ((hdr[6].toInt() and 0xFF) shl 16) or
                    ((hdr[7].toInt() and 0xFF) shl 8) or
                    (hdr[8].toInt() and 0xFF)
                val firstTagOffset = dataOffset.toLong() + 4L
                if (dataOffset < 9 || firstTagOffset > len) return -1L

                var lastClean = firstTagOffset
                var pos = firstTagOffset
                val tagHdr = ByteArray(11)
                while (pos + 11L <= len) {
                    raf.seek(pos)
                    raf.readFully(tagHdr)
                    val dataSize = ((tagHdr[1].toInt() and 0xFF) shl 16) or
                        ((tagHdr[2].toInt() and 0xFF) shl 8) or
                        (tagHdr[3].toInt() and 0xFF)
                    val tagEnd = pos + 11L + dataSize.toLong() + 4L
                    if (tagEnd > len || dataSize < 0) break
                    lastClean = tagEnd
                    pos = tagEnd
                }
                if (lastClean < len) {
                    raf.setLength(lastClean)
                }
                lastClean
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    /** Memangkas ekor berkas MPEG-TS agar berakhir di kelipatan utuh 188 byte dari paket sinkron pertama. */
    fun trimTsToPacketBoundary(file: File): Long {
        if (!file.exists() || file.length() < 188L) return -1L
        return try {
            RandomAccessFile(file, "rw").use { raf ->
                val len = raf.length()
                val probeSize = minOf(len, 4096L).toInt()
                val probe = ByteArray(probeSize)
                raf.seek(0L)
                raf.readFully(probe)
                var syncOffset = -1
                for (i in 0 until probeSize) {
                    if (probe[i] == 0x47.toByte() && (i + 188 >= probeSize || probe[i + 188] == 0x47.toByte())) {
                        syncOffset = i
                        break
                    }
                }
                if (syncOffset < 0) return -1L
                val aligned = syncOffset + ((len - syncOffset) / 188L) * 188L
                if (aligned in 188L until len) {
                    raf.setLength(aligned)
                }
                aligned
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    fun isTransientNetworkThrowable(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is SocketTimeoutException ||
                cur is UnknownHostException ||
                cur is ConnectException ||
                cur is NoRouteToHostException ||
                cur is SocketException ||
                cur is SSLException
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Tentukan apakah koneksi direct stream seharusnya selesai (bukan terpotong terlalu cepat saat error jaringan sleep).
     * Mengakhiri hanya jika streamer terkonfirmasi offline berturut-turut, atau batas grace offline terlewati.
     */
    fun shouldEndDirectStream(
        nowMs: Long,
        lastDataReceivedAtMs: Long,
        offlineGraceMs: Long,
        confirmedOfflineChecks: Int,
        requiredOfflineConfirmations: Int = 3,
    ): Boolean {
        if (confirmedOfflineChecks >= requiredOfflineConfirmations) return true
        return (nowMs - lastDataReceivedAtMs) >= offlineGraceMs
    }

    fun backoffDelayMs(consecutiveErrors: Int): Long = when {
        consecutiveErrors <= 1 -> 2_000L
        consecutiveErrors == 2 -> 4_000L
        consecutiveErrors <= 4 -> 6_000L
        else -> 10_000L
    }
}
