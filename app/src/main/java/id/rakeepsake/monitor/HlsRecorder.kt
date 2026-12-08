package id.rakeepsake.monitor

import id.rakeepsake.net.Http
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Perekam HLS: unduh segmen playlist media dan gabungkan (concat) menjadi satu berkas
 * per live. Mengikuti konstanta terbukti dyrecord:
 *  - sambung ulang tiap 10 detik;
 *  - berhenti setelah 5 menit tidak bisa mendapat stream (grace offline);
 *  - konfirmasi akhir live 6× cek @ 3 detik (ENDLIST stabil) sebelum menutup berkas;
 *  - berhenti dengan rapi saat ruang disk di bawah ambang.
 * Output: .ts (MPEG-TS concat) atau .mp4 (fMP4: init segment + segmen .m4s).
 */
/** Kontrak perekam siaran langsung (HLS / FLV / MPEG-DASH). */
interface LiveStreamRecorder {
    val outcome: String
    val lastError: String?
    fun run()
    fun requestStop()
}

class HlsRecorder(
    private val urlProvider: suspend () -> String?,
    private val outputFile: File,
    private val minFreeBytes: Long,
    private val quality: String = "ASLI", // ASLI | 1080 | 720 | 480
    private val onProgress: (bytes: Long) -> Unit = {},
    private val freshUrlProvider: (suspend () -> String?)? = null,
) : LiveStreamRecorder {
    private val stopRequested = AtomicBoolean(false)
    @Volatile private var activeCall: okhttp3.Call? = null
    @Volatile override var lastError: String? = null
        private set

    /** Status keluar: DONE_ENDLIST, STOPPED_LOW_SPACE, FAILED_OFFLINE, STOPPED_MANUAL. */
    override var outcome: String = "FAILED"
        private set

    override fun requestStop() {
        stopRequested.set(true)
        outcome = "STOPPED_MANUAL"
        try {
            activeCall?.cancel()
        } catch (_: Throwable) {}
    }

    /** Jalankan di thread kerja; memblokir hingga selesai. */
    override fun run() {
        val playlist = Playlist()
        val downloadedKeys = HashSet<String>()
        val recentCrcs = LinkedHashSet<Long>()
        var lastSequenceNumber = -1L
        var haveInit = outputFile.exists() && outputFile.length() > 0L
        if (haveInit && outputFile.length() >= 188L && !isFlvFile(outputFile)) {
            RecordingContinuity.trimTsToPacketBoundary(outputFile)
        }
        var endConfirm = 0
        var lastGoodAt = System.currentTimeMillis()
        var noNewSegmentsSince = 0L
        var consecutiveFail = 0
        val startedAt = System.currentTimeMillis()

        var streamUrl: String? = null
        try {
            while (!stopRequested.get()) {
                val freeSpace = Storage_checkFree()
                if (freeSpace in 1 until minFreeBytes) {
                    outcome = "STOPPED_LOW_SPACE"
                    lastError = "Ruang penyimpanan tersisa hanya ${freeSpace / (1024 * 1024)} MB; rekaman dihentikan."
                    break
                }

                // Dapatkan atau perbarui URL stream hanya jika belum ada
                if (streamUrl.isNullOrBlank()) {
                    streamUrl = runCatching {
                        kotlinx.coroutines.runBlocking { (freshUrlProvider ?: urlProvider)() }
                    }.getOrNull()
                    if (streamUrl.isNullOrBlank()) {
                        consecutiveFail++
                        if (offlineTooLong(lastGoodAt)) {
                            android.util.Log.i("HlsRecorder", "URL stream kosong selama grace offline (${OFFLINE_GRACE_MS / 1000}s), menyelesaikan rekaman.")
                            outcome = "DONE_ENDLIST"
                            break
                        }
                        sleepMs(RecordingContinuity.backoffDelayMs(consecutiveFail))
                        continue
                    }
                }

                val currentUrl = streamUrl ?: continue

                // Jika stream langsung (bukan playlist HLS .m3u8)
                if (currentUrl.contains(".flv") || (!currentUrl.contains(".m3u8") && !currentUrl.contains("/hls/"))) {
                    recordDirectStream(currentUrl)
                    return
                }

                val fetched = fetchPlaylist(playlist, currentUrl)
                if (fetched == null) {
                    consecutiveFail++
                    if (consecutiveFail >= 3) {
                        // URL mungkin kadaluarsa, reset agar mencoba meminta URL stream baru
                        streamUrl = null
                    }
                    if (offlineTooLong(lastGoodAt)) {
                        android.util.Log.i("HlsRecorder", "Gagal fetch playlist selama grace offline (${OFFLINE_GRACE_MS / 1000}s), menyelesaikan rekaman.")
                        outcome = "DONE_ENDLIST"
                        break
                    }
                    sleepMs(2_000L)
                    continue
                }
                consecutiveFail = 0
                lastGoodAt = System.currentTimeMillis()

                val (masterUrl, mediaUrl, segments, endList, mapUri, hasMediaSequence) = fetched
                if (!haveInit && mapUri != null) {
                    val init = fetchBytes(resolve(mediaUrl ?: masterUrl, mapUri))
                    if (init != null) {
                        FileOutputStream(outputFile, true).use { it.write(init) }
                        haveInit = true
                    }
                }
                var appended = 0L
                for (seg in segments) {
                    // Cek 1: Jika playlist memiliki #EXT-X-MEDIA-SEQUENCE, lewati segmen lama
                    if (hasMediaSequence && lastSequenceNumber >= 0L && seg.sequenceNumber <= lastSequenceNumber) {
                        continue
                    }
                    // Cek 2: Lewati jika key kanonikal segmen (nama berkas tanpa token dinamis) sudah pernah diunduh
                    if (downloadedKeys.contains(seg.key)) {
                        continue
                    }
                    val baseFilename = seg.uri.substringBefore('?').substringAfterLast('/')
                    if (baseFilename.isNotBlank() && downloadedKeys.contains(baseFilename)) {
                        continue
                    }
                    if (downloadedKeys.contains(seg.uri)) {
                        continue
                    }

                    val targetUrl = resolve(mediaUrl ?: masterUrl, seg.uri)
                    val bytes = fetchBytes(targetUrl) ?: continue

                    // Cek 3: Verifikasi CRC32 konten byte agar tidak ada segmen berulang secara identik
                    val crc = java.util.zip.CRC32().apply { update(bytes) }.value
                    if (recentCrcs.contains(crc)) {
                        android.util.Log.d("HlsRecorder", "Segmen duplikat byte dilewati: ${seg.key} (CRC $crc)")
                        downloadedKeys.add(seg.key)
                        continue
                    }
                    if (recentCrcs.size > 200) {
                        val first = recentCrcs.first()
                        recentCrcs.remove(first)
                    }
                    recentCrcs.add(crc)

                    downloadedKeys.add(seg.key)
                    if (baseFilename.isNotBlank()) downloadedKeys.add(baseFilename)
                    downloadedKeys.add(seg.uri)
                    if (hasMediaSequence && seg.sequenceNumber > lastSequenceNumber) {
                        lastSequenceNumber = seg.sequenceNumber
                    }

                    FileOutputStream(outputFile, true).use { it.write(bytes) }
                    appended += bytes.size
                }
                if (appended > 0) {
                    noNewSegmentsSince = 0L
                    onProgress(outputFile.length())
                } else {
                    if (noNewSegmentsSince == 0L) {
                        noNewSegmentsSince = System.currentTimeMillis()
                    } else if (System.currentTimeMillis() - noNewSegmentsSince > OFFLINE_GRACE_MS) {
                        // Tidak ada segmen baru selama grace period -> siaran selesai
                        android.util.Log.i("HlsRecorder", "Tidak ada segmen baru selama ${OFFLINE_GRACE_MS / 1000}s, siaran selesai.")
                        outcome = "DONE_ENDLIST"
                        break
                    }
                }

                if (endList) {
                    // Konfirmasi akhir: 6 cek @3 dtk agar segmen terakhir tersempurna.
                    if (endConfirm >= END_CONFIRM_CHECKS) { outcome = "DONE_ENDLIST"; break }
                    endConfirm++
                    sleepMs(END_CONFIRM_MS)
                } else {
                    endConfirm = 0
                    sleepMs(POLL_MEDIA_MS)
                }
            }
            if (outcome == "FAILED") outcome = "DONE_ENDLIST"
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            outcome = "FAILED"
        } finally {
            onProgress(outputFile.length())
        }
    }

    private fun recordDirectStream(initialUrl: String) {
        android.util.Log.i("HlsRecorder", "Merekam direct stream: $initialUrl ke ${outputFile.name} (existing=${outputFile.length()} B)")
        if (outputFile.exists() && outputFile.length() > 0L) {
            if (isFlvFile(outputFile)) {
                val cleanLen = RecordingContinuity.trimFlvToLastCompleteTag(outputFile)
                android.util.Log.i("HlsRecorder", "Pemulihan FLV: dipangkas aman ke batas tag utuh $cleanLen B")
            } else {
                RecordingContinuity.trimTsToPacketBoundary(outputFile)
            }
        }
        var currentUrl = initialUrl
        var consecutiveErrors = 0
        var confirmedOfflineChecks = 0
        var needFreshUrl = false
        var lastDataReceivedAt = System.currentTimeMillis()
        var isFirstConnection = (outputFile.length() == 0L)

        while (!stopRequested.get()) {
            val freeSpace = Storage_checkFree()
            if (freeSpace in 1 until minFreeBytes) {
                outcome = "STOPPED_LOW_SPACE"
                lastError = "Ruang penyimpanan tersisa hanya ${freeSpace / (1024 * 1024)} MB; rekaman dihentikan."
                break
            }

            try {
                val req = Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", Http.UA_WEB)
                    .header("Referer", "https://www.tiktok.com/")
                    .build()
                val call = Http.downloadClient.newCall(req)
                activeCall = call
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastError = "HTTP ${resp.code} saat membuka stream langsung"
                            android.util.Log.w("HlsRecorder", lastError!!)
                            consecutiveErrors++
                            if (resp.code == 403 || resp.code == 404 || resp.code == 410) {
                                needFreshUrl = true
                            }
                        } else {
                            val body = resp.body
                            if (body != null) {
                                body.byteStream().use { input ->
                                    val isFlvStream = currentUrl.contains(".flv") || isFlvFile(outputFile)
                                    val tracker = if (isFlvStream) FlvTagBoundaryTracker(outputFile.length()) else null
                                    FileOutputStream(outputFile, true).use { output ->
                                        val buffer = ByteArray(64 * 1024)
                                        var bytesRead: Int
                                        var lastProgress = outputFile.length()

                                        // Jika sambung ulang dan berkas sudah memiliki data, lewati 13-byte FLV header agar berkas valid
                                        if (!isFirstConnection && isFlvStream) {
                                            val skippedHeader = ByteArray(13)
                                            var totalSkipped = 0
                                            while (totalSkipped < 13) {
                                                val r = input.read(skippedHeader, totalSkipped, 13 - totalSkipped)
                                                if (r == -1) break
                                                totalSkipped += r
                                            }
                                            tracker?.onFlvHeaderSkipped()
                                            android.util.Log.i("HlsRecorder", "Sambung ulang FLV: $totalSkipped byte header dilewati.")
                                        }

                                        while (!stopRequested.get()) {
                                            val free = Storage_checkFree()
                                            if (free in 1 until minFreeBytes) {
                                                outcome = "STOPPED_LOW_SPACE"
                                                tracker?.let { tr ->
                                                    output.flush()
                                                    if (tr.lastCleanOffset in 13L until outputFile.length()) {
                                                        output.channel.truncate(tr.lastCleanOffset)
                                                    }
                                                }
                                                return@recordDirectStream
                                            }
                                            bytesRead = input.read(buffer)
                                            if (bytesRead == -1) {
                                                android.util.Log.i("HlsRecorder", "Direct stream koneksi selesai (EOF dari server).")
                                                break
                                            }
                                            output.write(buffer, 0, bytesRead)
                                            tracker?.consume(buffer, bytesRead)
                                            lastDataReceivedAt = System.currentTimeMillis()
                                            consecutiveErrors = 0
                                            confirmedOfflineChecks = 0
                                            needFreshUrl = false
                                            isFirstConnection = false
                                            val cur = outputFile.length()
                                            if (cur - lastProgress >= 128 * 1024) {
                                                lastProgress = cur
                                                onProgress(cur)
                                            }
                                        }
                                        // Jika koneksi putus di tengah tag FLV, potong balik ke batas tag utuh terakhir agar sambung ulang tidak korup
                                        tracker?.let { tr ->
                                            output.flush()
                                            if (tr.lastCleanOffset in 13L until outputFile.length()) {
                                                android.util.Log.i("HlsRecorder", "Memangkas sisa tag FLV tidak utuh (${outputFile.length() - tr.lastCleanOffset} B)")
                                                output.channel.truncate(tr.lastCleanOffset)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    activeCall = null
                }
            } catch (t: Throwable) {
                if (stopRequested.get()) {
                    outcome = "STOPPED_MANUAL"
                    return
                }
                android.util.Log.w("HlsRecorder", "Direct stream koneksi terputus: ${t.message}. Memeriksa status live...")
                consecutiveErrors++
                if (!RecordingContinuity.isTransientNetworkThrowable(t)) {
                    needFreshUrl = true
                }
            }

            if (stopRequested.get()) {
                outcome = "STOPPED_MANUAL"
                break
            }

            // Koneksi terputus: tunggu backoff singkat lalu periksa apakah streamer masih live sebelum mengakhiri rekaman
            sleepMs(RecordingContinuity.backoffDelayMs(consecutiveErrors))
            val lookupProvider = if (needFreshUrl && freshUrlProvider != null) freshUrlProvider else urlProvider
            val freshUrl = runCatching { kotlinx.coroutines.runBlocking { lookupProvider() } }.getOrNull()
            if (!freshUrl.isNullOrBlank()) {
                android.util.Log.i("HlsRecorder", "Streamer masih live, menyambung ulang koneksi stream...")
                currentUrl = freshUrl
                confirmedOfflineChecks = 0
                needFreshUrl = false
                continue
            }

            confirmedOfflineChecks++
            val nowMs = System.currentTimeMillis()
            if (RecordingContinuity.shouldEndDirectStream(
                    nowMs = nowMs,
                    lastDataReceivedAtMs = lastDataReceivedAt,
                    offlineGraceMs = OFFLINE_GRACE_MS,
                    confirmedOfflineChecks = confirmedOfflineChecks,
                )
            ) {
                android.util.Log.i(
                    "HlsRecorder",
                    "Stream offline ($confirmedOfflineChecks cek) atau melampaui grace (${OFFLINE_GRACE_MS / 1000}s), rekaman selesai.",
                )
                outcome = "DONE_ENDLIST"
                break
            }
            sleepMs(3_000L)
        }

        if (outcome == "FAILED") outcome = "DONE_ENDLIST"
        onProgress(outputFile.length())
    }

    private fun isFlvFile(file: File): Boolean = try {
        if (!file.exists() || file.length() < 3L) false
        else file.inputStream().use { inp ->
            val hdr = ByteArray(3)
            inp.read(hdr) == 3 && hdr[0] == 'F'.code.toByte() && hdr[1] == 'L'.code.toByte() && hdr[2] == 'V'.code.toByte()
        }
    } catch (_: Throwable) {
        false
    }

    /** Melacak batas tag FLV yang selesai ditulis ke disk agar sambung ulang bebas potongan tag korup. */
    private class FlvTagBoundaryTracker(initialFileLen: Long) {
        var lastCleanOffset: Long = initialFileLen
            private set
        private var currentOffset: Long = initialFileLen
        private var needHeaderBytes: Int = if (initialFileLen == 0L) 13 else 0
        private var tagHeaderIdx: Int = 0
        private val tagHeader = ByteArray(11)
        private var bodyAndPrevRemaining: Int = 0

        fun onFlvHeaderSkipped() {
            needHeaderBytes = 0
            tagHeaderIdx = 0
            bodyAndPrevRemaining = 0
            lastCleanOffset = currentOffset
        }

        fun consume(buf: ByteArray, len: Int) {
            var i = 0
            while (i < len) {
                if (needHeaderBytes > 0) {
                    val take = minOf(needHeaderBytes, len - i)
                    needHeaderBytes -= take
                    currentOffset += take
                    i += take
                    if (needHeaderBytes == 0) lastCleanOffset = currentOffset
                } else if (bodyAndPrevRemaining > 0) {
                    val take = minOf(bodyAndPrevRemaining, len - i)
                    bodyAndPrevRemaining -= take
                    currentOffset += take
                    i += take
                    if (bodyAndPrevRemaining == 0) {
                        lastCleanOffset = currentOffset
                        tagHeaderIdx = 0
                    }
                } else {
                    while (i < len && tagHeaderIdx < 11) {
                        tagHeader[tagHeaderIdx++] = buf[i++]
                        currentOffset++
                    }
                    if (tagHeaderIdx == 11) {
                        val dataSize = ((tagHeader[1].toInt() and 0xFF) shl 16) or
                            ((tagHeader[2].toInt() and 0xFF) shl 8) or
                            (tagHeader[3].toInt() and 0xFF)
                        bodyAndPrevRemaining = dataSize + 4
                    }
                }
            }
        }
    }

    private fun offlineTooLong(lastGoodAt: Long): Boolean =
        System.currentTimeMillis() - lastGoodAt > OFFLINE_GRACE_MS

    private fun Storage_checkFree(): Long {
        val target = outputFile.parentFile?.takeIf { it.exists() } ?: outputFile
        val usable = target.usableSpace
        return if (usable > 0L) usable else target.freeSpace
    }

    data class SegmentRef(
        val uri: String,
        val sequenceNumber: Long,
        val key: String,
    )

    data class Fetched(
        val masterUrl: String,
        val mediaUrl: String?,
        val segments: List<SegmentRef>,
        val endList: Boolean,
        val mapUri: String?,
        val hasMediaSequence: Boolean,
    )

    /** Ambil playlist; pilih varian ber-bandwidth tertinggi bila master. */
    private fun fetchPlaylist(prev: Playlist, url: String): Fetched? {
        return try {
            val referer = when {
                url.contains("showroom") -> "https://www.showroom-live.com/"
                url.contains("idn") -> "https://www.idn.app/"
                else -> "https://www.tiktok.com/"
            }
            val body = Http.getText(url, referer = referer)
            if (body.contains("#EXT-X-STREAM-INF")) {
                val best = pickVariant(body)
                val variantUrl = resolve(url, best)
                val mediaBody = Http.getText(variantUrl, referer = referer)
                prev.ingest(variantUrl, mediaBody)
            } else {
                prev.ingest(url, body)
            }
        } catch (t: Throwable) {
            lastError = "playlist: ${t.message ?: t.javaClass.simpleName}"
            null
        }
    }

    private fun pickVariant(master: String): String =
        id.rakeepsake.shared.net.HlsPlaylistParser.pickVariant(master, quality)

    private fun resolve(base: String, ref: String): String =
        id.rakeepsake.shared.net.HlsPlaylistParser.resolveSegmentUri(base, ref)

    private fun fetchBytes(url: String): ByteArray? = try {
        Http.client.newCall(
            Request.Builder()
                .url(url)
                .header("User-Agent", Http.UA_WEB)
                .header("Referer", "https://www.tiktok.com/")
                .build(),
        ).execute().use { resp ->
            if (resp.isSuccessful) {
                resp.body?.bytes()
            } else {
                lastError = "HTTP ${resp.code} saat unduh segmen: $url"
                android.util.Log.w("HlsRecorder", "Gagal unduh segmen: code=${resp.code}, url=$url")
                null
            }
        }
    } catch (t: Throwable) {
        lastError = "segmen: ${t.message ?: t.javaClass.simpleName}"
        android.util.Log.w("HlsRecorder", "Error fetchBytes $url: ${t.message}")
        null
    }

    private fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Parser playlist media: mendelegasikan ke [id.rakeepsake.shared.net.HlsPlaylistParser]. */
    class Playlist {
        fun ingest(baseUrl: String, body: String): Fetched {
            val parsed = id.rakeepsake.shared.net.HlsPlaylistParser.ingestMediaPlaylist(baseUrl, body)
            return Fetched(
                masterUrl = parsed.masterUrl,
                mediaUrl = parsed.mediaUrl,
                segments = parsed.segments.map { SegmentRef(it.uri, it.sequenceNumber, it.key) },
                endList = parsed.endList,
                mapUri = parsed.mapUri,
                hasMediaSequence = parsed.hasMediaSequence,
            )
        }
    }

    companion object {
        const val RECONNECT_MS = 10_000L
        const val OFFLINE_GRACE_MS = 5 * 60_000L
        const val END_CONFIRM_CHECKS = 6
        const val END_CONFIRM_MS = 3_000L
        const val POLL_MEDIA_MS = 3_000L
    }
}
