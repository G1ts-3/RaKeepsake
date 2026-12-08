package id.rakeepsake.monitor

import android.util.Log
import id.rakeepsake.net.DashTrackSegments
import id.rakeepsake.net.Http
import id.rakeepsake.net.InstagramResolver
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

/**
 * Perekam siaran langsung MPEG-DASH (.mpd) untuk Instagram Live:
 * memantau manifest .mpd secara berkala, mengunduh segmen inisialisasi dan chunk fMP4
 * untuk trek video ke [videoFile] serta trek audio ke [audioFile] guna diremux ke satu MP4.
 */
class DashLiveRecorder(
    private val urlProvider: suspend () -> String?,
    private val videoFile: File,
    private val audioFile: File,
    private val minFreeBytes: Long,
    private val quality: String = "ASLI",
    private val sessionCookie: String? = null,
    private val onProgress: (bytes: Long) -> Unit = {},
) : LiveStreamRecorder {
    private val stopRequested = AtomicBoolean(false)
    @Volatile private var activeCall: okhttp3.Call? = null
    @Volatile override var lastError: String? = null
        private set
    override var outcome: String = "FAILED"
        private set

    private val igSession by lazy { InstagramResolver.parseSession(sessionCookie) }

    override fun requestStop() {
        stopRequested.set(true)
        outcome = "STOPPED_MANUAL"
        runCatching { activeCall?.cancel() }
    }

    override fun run() {
        val videoState = TrackDownloadState(videoFile).apply {
            if (videoFile.exists() && videoFile.length() > 0L) initWritten = true
        }
        val audioState = TrackDownloadState(audioFile).apply {
            if (audioFile.exists() && audioFile.length() > 0L) initWritten = true
        }
        var manifestUrl: String? = null
        var lastGoodAt = System.currentTimeMillis()
        var noNewSegmentsSince = 0L
        var consecutiveFail = 0
        val startedAt = System.currentTimeMillis()

        try {
            while (!stopRequested.get()) {
                val freeSpace = checkFreeSpace()
                if (freeSpace in 1 until minFreeBytes) {
                    outcome = "STOPPED_LOW_SPACE"
                    lastError = "Ruang penyimpanan tersisa hanya ${freeSpace / (1024 * 1024)} MB; rekaman dihentikan."
                    break
                }

                if (manifestUrl.isNullOrBlank()) {
                    manifestUrl = runCatching { kotlinx.coroutines.runBlocking { urlProvider() } }.getOrNull()
                    if (manifestUrl.isNullOrBlank()) {
                        consecutiveFail++
                        if (offlineTooLong(lastGoodAt)) {
                            Log.i(TAG, "URL manifest DASH kosong melampaui grace offline; selesaikan rekaman.")
                            outcome = if (videoFile.length() > 0L) "DONE_ENDLIST" else "FAILED_OFFLINE"
                            break
                        }
                        sleepMs(2_000L)
                        continue
                    }
                }

                val currentUrl = manifestUrl ?: continue
                val mpdXml = if (currentUrl.trimStart().startsWith("<MPD", ignoreCase = true)) {
                    currentUrl
                } else {
                    fetchText(currentUrl)
                }
                if (mpdXml.isNullOrBlank()) {
                    consecutiveFail++
                    if (consecutiveFail >= 3) manifestUrl = null
                    if (offlineTooLong(lastGoodAt)) {
                        outcome = if (videoFile.length() > 0L) "DONE_ENDLIST" else "FAILED_OFFLINE"
                        break
                    }
                    sleepMs(2_000L)
                    continue
                }

                val plan = runCatching {
                    InstagramResolver.parseDashManifest(mpdXml, currentUrl, quality)
                }.getOrNull()
                if (plan == null || (plan.video == null && plan.audio == null)) {
                    consecutiveFail++
                    if (consecutiveFail >= 3) manifestUrl = null
                    if (offlineTooLong(lastGoodAt)) {
                        outcome = if (videoFile.length() > 0L) "DONE_ENDLIST" else "FAILED_OFFLINE"
                        break
                    }
                    sleepMs(2_000L)
                    continue
                }

                consecutiveFail = 0
                lastGoodAt = System.currentTimeMillis()

                var appendedThisPass = 0L
                appendedThisPass += downloadTrackChunkBatch(plan.video, videoState)
                appendedThisPass += downloadTrackChunkBatch(plan.audio, audioState)

                val totalBytes = (videoFile.length() + audioFile.length())
                if (appendedThisPass > 0L) {
                    noNewSegmentsSince = 0L
                    onProgress(totalBytes)
                } else {
                    if (noNewSegmentsSince == 0L) noNewSegmentsSince = System.currentTimeMillis()
                    val latestUrl = runCatching { kotlinx.coroutines.runBlocking { urlProvider() } }.getOrNull()
                    if (latestUrl.isNullOrBlank() &&
                        System.currentTimeMillis() - noNewSegmentsSince >= HlsRecorder.END_CONFIRM_CHECKS * HlsRecorder.END_CONFIRM_MS
                    ) {
                        outcome = "DONE_ENDLIST"
                        break
                    } else if (!latestUrl.isNullOrBlank() && latestUrl != currentUrl) {
                        manifestUrl = latestUrl
                    }
                    if (!plan.isDynamic && appendedThisPass == 0L && totalBytes > 0L) {
                        outcome = "DONE_ENDLIST"
                        break
                    }
                    if (offlineTooLong(noNewSegmentsSince.coerceAtLeast(startedAt))) {
                        outcome = if (totalBytes > 0L) "DONE_ENDLIST" else "FAILED_OFFLINE"
                        break
                    }
                }

                if (stopRequested.get()) break
                sleepMs(POLL_DASH_MS)
            }
            if (stopRequested.get()) outcome = "STOPPED_MANUAL"
        } catch (t: Throwable) {
            if (stopRequested.get()) {
                outcome = "STOPPED_MANUAL"
            } else {
                lastError = t.message ?: t.javaClass.simpleName
                outcome = if (videoFile.length() > 0L) "DONE_PARTIAL" else "FAILED"
                Log.w(TAG, "DashLiveRecorder error: $lastError", t)
            }
        } finally {
            if (outcome == "FAILED" && videoFile.length() > 0L) {
                outcome = "DONE_PARTIAL"
            }
        }
    }

    private class TrackDownloadState(val file: File) {
        var initWritten = false
        val downloadedKeys = HashSet<String>()
        val recentCrcs = LinkedHashSet<Long>()
    }

    private fun downloadTrackChunkBatch(track: DashTrackSegments?, state: TrackDownloadState): Long {
        if (track == null || stopRequested.get()) return 0L
        var totalAppended = 0L
        val initUrl = track.initializationUrl
        if (!state.initWritten && !initUrl.isNullOrBlank()) {
            val initBytes = fetchBytes(initUrl)
            if (initBytes != null && initBytes.isNotEmpty()) {
                state.file.parentFile?.mkdirs()
                FileOutputStream(state.file, true).use { it.write(initBytes) }
                state.initWritten = true
                totalAppended += initBytes.size
            }
        }
        for (seg in track.segments) {
            if (stopRequested.get()) break
            if (state.downloadedKeys.contains(seg.key)) continue
            val bytes = fetchBytes(seg.url) ?: continue
            if (bytes.isEmpty()) continue
            val crc = CRC32().apply { update(bytes) }.value
            if (state.recentCrcs.contains(crc)) {
                state.downloadedKeys.add(seg.key)
                continue
            }
            if (state.recentCrcs.size > 200) {
                val first = state.recentCrcs.first()
                state.recentCrcs.remove(first)
            }
            state.recentCrcs.add(crc)
            state.downloadedKeys.add(seg.key)
            state.file.parentFile?.mkdirs()
            FileOutputStream(state.file, true).use { it.write(bytes) }
            totalAppended += bytes.size
        }
        return totalAppended
    }

    private fun buildRequest(url: String): Request {
        val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", Http.UA_WEB)
            .header("Referer", "https://www.instagram.com/")
        val sess = igSession
        if (sess != null && InstagramResolver.isInstagramHost(host)) {
            builder.header("Cookie", sess.cookieHeader())
        }
        return builder.build()
    }

    private fun fetchText(url: String): String? = try {
        val call = Http.client.newCall(buildRequest(url))
        activeCall = call
        call.execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    } catch (_: Throwable) {
        null
    } finally {
        activeCall = null
    }

    private fun fetchBytes(url: String): ByteArray? = try {
        val call = Http.downloadClient.newCall(buildRequest(url))
        activeCall = call
        call.execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.bytes()
        }
    } catch (_: Throwable) {
        null
    } finally {
        activeCall = null
    }

    private fun checkFreeSpace(): Long {
        val dir = videoFile.parentFile ?: videoFile
        return runCatching { dir.usableSpace }.getOrDefault(Long.MAX_VALUE)
    }

    private fun offlineTooLong(sinceMs: Long): Boolean =
        System.currentTimeMillis() - sinceMs >= HlsRecorder.OFFLINE_GRACE_MS

    private fun sleepMs(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }

    companion object {
        private const val TAG = "DashLiveRecorder"
        private const val POLL_DASH_MS = 2_500L
    }
}
