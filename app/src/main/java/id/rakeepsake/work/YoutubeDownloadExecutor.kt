package id.rakeepsake.work

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import id.rakeepsake.MainActivity
import id.rakeepsake.RaApp
import id.rakeepsake.cloud.work.CloudUploadScheduler
import id.rakeepsake.data.Post
import id.rakeepsake.util.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong

internal object YoutubeDownloadExecutor {
    private const val TAG = "RaYtDl"
    private const val EXTRA_HEADROOM_BYTES = 256L * 1024L * 1024L
    private const val MIN_MERGE_HEADROOM_BYTES = 512L * 1024L * 1024L

    private val activeProcesses = ConcurrentHashMap<String, String>() // postId -> processId
    private val userCancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val metaJson = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true; explicitNulls = false }

    private val DL_PROGRESS_REGEX = Regex(
        """\[download\]\s+(\d+(?:\.\d+)?)%\s+of\s+~?\s*([0-9.]+\s*[KMGTP]?i?B)\s+at\s+([^\s]+)""",
        RegexOption.IGNORE_CASE,
    )

    @Serializable
    internal data class YtdlpFormatJson(
        @SerialName("format_id") val formatId: String? = null,
        val ext: String? = null,
        val vcodec: String? = null,
        val acodec: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val fps: Double? = null,
        val tbr: Double? = null,
        val filesize: Long? = null,
        @SerialName("filesize_approx") val filesizeApprox: Long? = null,
    )

    @Serializable
    internal data class YtdlpDumpJson(
        val id: String? = null,
        val title: String? = null,
        val fulltitle: String? = null,
        val uploader: String? = null,
        @SerialName("uploader_id") val uploaderId: String? = null,
        val channel: String? = null,
        val duration: Double? = null,
        val width: Int? = null,
        val height: Int? = null,
        val ext: String? = null,
        val filesize: Long? = null,
        @SerialName("filesize_approx") val filesizeApprox: Long? = null,
        @SerialName("requested_formats") val requestedFormats: List<YtdlpFormatJson> = emptyList(),
    )

    @Serializable
    internal data class CachedYtMeta(
        val videoId: String = "",
        val title: String = "",
        val author: String = "",
        val durationSec: Long = 0L,
        val estimatedBytes: Long = 0L,
        val formatSummary: String = "",
        val clientInfo: String = "",
    )

    enum class ExecOutcome {
        SUCCESS,
        RETRY,
        FAILURE,
        CANCELLED,
    }

    internal data class ExecutionReport(
        val outcome: ExecOutcome,
        val message: String? = null,
        val clientUsed: String = "",
        val estimatedBytes: Long = 0L,
        val pausedForWifi: Boolean = false,
    )

    internal data class ParsedProgressLine(
        val percent: Float,
        val totalBytes: Long,
        val downloadedBytes: Long,
        val speedBytesPerSec: Long,
        val stageLabel: String,
    )

    fun notifIdFor(postId: String): Int =
        Notifier.ID_DOWNLOAD_FOREGROUND_BASE + 200 + (postId.hashCode() and 0x1FF)

    fun videoKeyFor(postId: String, rawUrl: String): String {
        YoutubeUrlHelper.extractVideoId(rawUrl)?.let { return "yt_$it" }
        val pid = postId.trim()
        if (pid.startsWith("yt_") && pid.length > 3 && !pid.startsWith("yt_hash_")) {
            return Storage.sanitize(pid, 48)
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawUrl.trim().toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "yt_hash_$digest"
    }

    fun workDirFor(context: Context, videoKey: String): File =
        File(context.getExternalFilesDir(null), "yt_dl/${Storage.sanitize(videoKey, 64)}").apply { mkdirs() }

    /** Hentikan proses yt-dlp sementara saat OS membatalkan worker/job TANPA menghapus file parsial `.part`. */
    fun interruptActiveProcessOnly(postId: String) {
        val procId = activeProcesses.remove(postId) ?: return
        runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
    }

    /** Pembatalan eksplisit oleh pengguna: hentikan proses & hapus file parsial. */
    suspend fun cancelByUser(context: Context, postId: String, rawUrl: String = "") {
        userCancelledIds.add(postId)
        interruptActiveProcessOnly(postId)
        val app = context.applicationContext as? RaApp
        val db = app?.container?.db
        val storedUrl = rawUrl.ifBlank {
            runCatching { db?.posts()?.byPostId(postId)?.sourceUrl }.getOrNull().orEmpty()
        }
        if (storedUrl.isNotBlank() || postId.isNotBlank()) {
            val key = videoKeyFor(postId, storedUrl)
            val dir = File(context.getExternalFilesDir(null), "yt_dl/${Storage.sanitize(key, 64)}")
            runCatching { dir.deleteRecursively() }
        }
        if (db != null) {
            runCatching {
                val existing = db.posts().byPostId(postId)
                if (existing != null && existing.status != "DONE" && existing.status != "DELETED") {
                    db.posts().updateResult(postId, "FAILED", "Unduhan dibatalkan oleh pengguna", "", System.currentTimeMillis())
                }
            }
        }
        DownloadProgressHolder.finish(postId)
        Notifier.cancel(context, notifIdFor(postId))
    }

    internal fun buildCoreYtdlpOptions(): List<Pair<String, String?>> = listOf(
        "-f" to "bv*+ba/b",
        "-S" to "res,fps,vcodec:h264,acodec:aac",
        "--merge-output-format" to "mp4",
        "--remux-video" to "mp4",
        "-c" to null,
        "--no-playlist" to null,
        "--newline" to null,
        "--verbose" to null,
        "--retries" to "10",
        "--fragment-retries" to "10",
        "--file-access-retries" to "5",
        "--extractor-retries" to "5",
        "--retry-sleep" to "fragment:exp=1:16",
        "--socket-timeout" to "30",
    )

    internal fun buildDownloadRequest(canonicalUrl: String, workDir: File, cacheDir: File? = null): YoutubeDLRequest =
        YoutubeDLRequest(canonicalUrl).apply {
            for ((opt, arg) in buildCoreYtdlpOptions()) {
                if (arg == null) addOption(opt) else addOption(opt, arg)
            }
            if (cacheDir != null) {
                addOption("--cache-dir", cacheDir.apply { mkdirs() }.absolutePath)
            }
            addOption("-o", File(workDir, "video.%(ext)s").absolutePath)
        }

    internal fun buildInfoRequest(canonicalUrl: String, cacheDir: File? = null): YoutubeDLRequest =
        YoutubeDLRequest(canonicalUrl).apply {
            addOption("-f", "bv*+ba/b")
            addOption("-S", "res,fps,vcodec:h264,acodec:aac")
            addOption("--merge-output-format", "mp4")
            addOption("--remux-video", "mp4")
            addOption("--no-playlist")
            addOption("--verbose")
            addOption("--dump-json")
            if (cacheDir != null) {
                addOption("--cache-dir", cacheDir.apply { mkdirs() }.absolutePath)
            }
        }

    internal fun requiredFreeBytesForWork(
        estimatedTotalBytes: Long,
        alreadyInWorkDirBytes: Long,
        minFreeBytes: Long,
    ): Long {
        if (estimatedTotalBytes <= 0L) return minFreeBytes
        val peakTwoX = estimatedTotalBytes * 2L - alreadyInWorkDirBytes.coerceAtLeast(0L)
        val remainingPlusMerge = (estimatedTotalBytes - alreadyInWorkDirBytes.coerceAtLeast(0L)).coerceAtLeast(0L) + MIN_MERGE_HEADROOM_BYTES
        return maxOf(peakTwoX, remainingPlusMerge, MIN_MERGE_HEADROOM_BYTES) + minFreeBytes + EXTRA_HEADROOM_BYTES / 4L
    }

    internal fun parseHumanSizeBytes(raw: String): Long {
        val m = Regex("""([0-9]+(?:\.[0-9]+)?)\s*([KMGTP]?i?B)""", RegexOption.IGNORE_CASE).find(raw.trim())
            ?: return -1L
        val num = m.groupValues[1].toDoubleOrNull() ?: return -1L
        val unit = m.groupValues[2].uppercase(Locale.US)
        val mul = when (unit) {
            "B" -> 1.0
            "KIB" -> 1024.0
            "KB" -> 1000.0
            "MIB" -> 1024.0 * 1024.0
            "MB" -> 1000.0 * 1000.0
            "GIB" -> 1024.0 * 1024.0 * 1024.0
            "GB" -> 1000.0 * 1000.0 * 1000.0
            "TIB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            "TB" -> 1000.0 * 1000.0 * 1000.0 * 1000.0
            else -> return -1L
        }
        return (num * mul).roundToLong()
    }

    internal fun parseProgressLine(line: String): ParsedProgressLine? {
        val m = DL_PROGRESS_REGEX.find(line) ?: return null
        val pct = m.groupValues[1].toFloatOrNull()?.coerceIn(0f, 100f) ?: return null
        val total = parseHumanSizeBytes(m.groupValues[2])
        val speedRaw = m.groupValues[3].removeSuffix("/s").trim()
        val speed = parseHumanSizeBytes(speedRaw)
        val downloaded = if (total > 0L) ((total.toDouble() * pct) / 100.0).roundToLong().coerceIn(0L, total) else -1L
        val speedPart = if (speed > 0L) "${formatSpeedCompact(speed)}" else ""
        val stage = if (speedPart.isNotBlank()) "Mengunduh ${pct.toInt()}% · $speedPart" else "Mengunduh ${pct.toInt()}%"
        return ParsedProgressLine(
            percent = pct,
            totalBytes = total,
            downloadedBytes = downloaded,
            speedBytesPerSec = speed,
            stageLabel = stage,
        )
    }

    internal fun formatSpeedCompact(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024L -> "%.1f MB/s".format(Locale.US, bytesPerSec / (1024.0 * 1024.0))
        bytesPerSec >= 1024L -> "%.0f KB/s".format(Locale.US, bytesPerSec / 1024.0)
        bytesPerSec > 0L -> "$bytesPerSec B/s"
        else -> ""
    }

    private fun extractEstimatedSize(info: YtdlpDumpJson): Long {
        val reqSum = info.requestedFormats.sumOf { f ->
            val fs = f.filesize ?: 0L
            val fsa = f.filesizeApprox ?: 0L
            when {
                fs > 0L -> fs
                fsa > 0L -> fsa
                else -> 0L
            }
        }
        if (reqSum > 0L) return reqSum
        val infoFs = info.filesize ?: 0L
        if (infoFs > 0L) return infoFs
        val infoFsa = info.filesizeApprox ?: 0L
        if (infoFsa > 0L) return infoFsa
        val dur = info.duration ?: 0.0
        if (dur > 0.0) {
            val tbrSum = info.requestedFormats.sumOf { (it.tbr ?: 0.0).coerceAtLeast(0.0) }
            if (tbrSum > 0.0) {
                return ((dur * tbrSum * 1000.0) / 8.0).roundToLong()
            }
        }
        return 0L
    }

    private fun sanitizeAuthorHandle(info: YtdlpDumpJson?, fallback: String): String {
        val raw = info?.uploaderId?.removePrefix("@")
            ?.takeIf { it.isNotBlank() }
            ?: info?.uploader?.takeIf { it.isNotBlank() }
            ?: info?.channel?.takeIf { it.isNotBlank() }
            ?: fallback
        return Storage.sanitize(raw.trim().lowercase().replace(Regex("[^a-z0-9._-]"), "_"), 48)
            .ifBlank { "video" }
    }

    internal fun findCompletedOutputFile(workDir: File): File? {
        val files = workDir.listFiles()?.filter { it.isFile && it.length() > 0L } ?: return null
        val ignored = setOf("meta.json", "last_verbose.log")
        val finalCandidates = files.filter { f ->
            val lower = f.name.lowercase(Locale.US)
            lower !in ignored &&
                !lower.endsWith(".part") &&
                !lower.endsWith(".ytdl") &&
                !lower.endsWith(".temp.mkv") &&
                !lower.endsWith(".temp.mp4") &&
                !Regex("""\.f\d+\.""").containsMatchIn(lower)
        }
        return finalCandidates.firstOrNull { it.name.equals("video.mp4", ignoreCase = true) }
            ?: finalCandidates.firstOrNull { it.extension.equals("mp4", ignoreCase = true) }
            ?: finalCandidates.firstOrNull { it.extension.equals("mkv", ignoreCase = true) || it.extension.equals("webm", ignoreCase = true) }
    }

    internal fun isTransientFailure(t: Throwable, message: String, verboseTail: String): Boolean {
        if (t is IOException) return true
        val combined = "$message\n$verboseTail".lowercase(Locale.US)
        if (combined.contains("http error 403") || combined.contains("403: forbidden")) return false
        if (combined.contains("ruang penyimpanan tidak cukup")) return false
        if (combined.contains("private video") || combined.contains("video unavailable") || combined.contains("has been removed")) return false
        return combined.contains("timed out") ||
            combined.contains("timeout") ||
            combined.contains("connection reset") ||
            combined.contains("broken pipe") ||
            combined.contains("network is unreachable") ||
            combined.contains("temporary failure in name resolution") ||
            combined.contains("unable to resolve host") ||
            combined.contains("incomplete read") ||
            combined.contains("connection aborted") ||
            combined.contains("eof occurred") ||
            combined.contains("http error 5") ||
            combined.contains("http error 429")
    }

    fun buildOngoingNotification(
        context: Context,
        postId: String,
        title: String,
        contentText: String,
        progressPct: Int,
        indeterminate: Boolean,
    ): Notification {
        val notifId = notifIdFor(postId)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("tab", 0)
        }
        val contentPi = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = Intent(context, YoutubeCancelReceiver::class.java).apply {
            action = YoutubeCancelReceiver.ACTION_CANCEL
            putExtra(YoutubeCancelReceiver.EXTRA_POST_ID, postId)
        }
        val cancelPi = PendingIntent.getBroadcast(
            context,
            notifId,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notifier.styledBuilder(context, Notifier.CH_DOWNLOAD_PROGRESS)
            .setContentTitle(title)
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct.coerceIn(0, 100), indeterminate)
            .setContentIntent(contentPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Batalkan", cancelPi)
            .build()
    }

    suspend fun executeDownload(
        context: Context,
        postId: String,
        rawUrl: String,
        authorHint: String,
        accountId: Long,
        sourceUrlHint: String,
        isStopped: () -> Boolean,
        onEstimatedBytesKnown: suspend (Long) -> Unit = {},
        onNotificationUpdate: (Notification) -> Unit = {},
    ): ExecutionReport = withContext(Dispatchers.IO) {
        val app = context.applicationContext as RaApp
        val appCtx = app.applicationContext
        val container = app.container
        val db = container.db
        val settings = container.settings

        userCancelledIds.remove(postId)

        val videoId = YoutubeUrlHelper.extractVideoId(rawUrl)
            ?: YoutubeUrlHelper.extractVideoId(sourceUrlHint)
        val canonicalUrl = videoId?.let { YoutubeUrlHelper.canonicalVideoUrl(it) }
            ?: YoutubeUrlHelper.extractUrl(rawUrl).ifBlank { rawUrl.trim() }

        val existing = db.posts().byPostId(postId)
        if (existing?.status == "DELETED") {
            DownloadProgressHolder.finish(postId)
            return@withContext ExecutionReport(ExecOutcome.CANCELLED, "Sudah dihapus")
        }
        if (existing?.status == "DONE" && DownloadDeduplicator.hasAnyExistingMediaFile(appCtx, existing.filePaths)) {
            DownloadProgressHolder.finish(postId)
            return@withContext ExecutionReport(ExecOutcome.SUCCESS)
        }
        val conflict = DownloadDeduplicator.findConflictingDoneOrActive(
            context = appCtx,
            db = db,
            excludePostId = postId,
            canonicalKey = DownloadDeduplicator.canonicalKeyForUrl(canonicalUrl, YoutubeUrlHelper.PLATFORM_NAME),
            candidateUrls = listOf(canonicalUrl, sourceUrlHint),
        )
        if (conflict != null) {
            if (postId.startsWith("manual_") && existing != null) {
                db.posts().deleteByPostId(postId)
            } else if (conflict.status == "DONE") {
                db.posts().updateResult(postId, "DONE", null, conflict.filePaths, conflict.downloadedAt)
            }
            DownloadProgressHolder.finish(postId)
            return@withContext ExecutionReport(ExecOutcome.SUCCESS)
        }
        if (existing == null) {
            db.posts().insert(
                Post(
                    postId = postId,
                    accountId = accountId,
                    type = "VIDEO",
                    caption = "",
                    author = authorHint.ifBlank { "video" },
                    status = "QUEUED",
                    sourceUrl = canonicalUrl,
                ),
            )
        }

        if (!Network.isOnline(appCtx)) {
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            return@withContext ExecutionReport(ExecOutcome.RETRY, "Menunggu koneksi internet…")
        }
        val wifiOnly = runCatching { settings.wifiOnly.first() }.getOrDefault(true)
        if (wifiOnly && !Network.isUnmetered(appCtx)) {
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            return@withContext ExecutionReport(ExecOutcome.RETRY, "Menunggu Wi-Fi…", pausedForWifi = true)
        }

        val videoKey = videoKeyFor(postId, canonicalUrl)
        val workDir = workDirFor(appCtx, videoKey)
        val metaFile = File(workDir, "meta.json")
        val verboseLogFile = File(workDir, "last_verbose.log")
        val minFreeBytes = runCatching { settings.minFreeMb.first() }.getOrDefault(500).toLong() * 1024L * 1024L

        if (isStopped() || postId in userCancelledIds) {
            if (postId in userCancelledIds) {
                cancelByUser(appCtx, postId, canonicalUrl)
                return@withContext ExecutionReport(ExecOutcome.CANCELLED)
            }
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            return@withContext ExecutionReport(ExecOutcome.RETRY)
        }

        db.posts().setStatus(postId, "DOWNLOADING")
        DownloadProgressHolder.update(
            DownloadProgress(
                postId = postId,
                currentFile = 0,
                totalFiles = 1,
                bytesRead = 0L,
                totalBytes = -1L,
                stage = "Menyiapkan mesin unduhan…",
                cancellable = true,
            ),
        )
        onNotificationUpdate(
            buildOngoingNotification(
                appCtx, postId, "Menyiapkan unduhan", "Menginisialisasi yt-dlp & FFmpeg…", 0, true,
            ),
        )

        val cacheDir = File(appCtx.cacheDir, "ytdlp_cache").apply { mkdirs() }
        var author = authorHint.ifBlank { "video" }
        var title = existing?.caption?.takeIf { it.isNotBlank() } ?: ""
        var estimatedBytes = 0L
        var detectedClient = ""
        val verboseLines = ArrayDeque<String>(240)

        fun appendVerboseLine(line: String) {
            val clean = line.trimEnd()
            if (clean.isBlank()) return
            if (verboseLines.size >= 240) verboseLines.removeFirst()
            verboseLines.addLast(clean)
            if (clean.contains("player API JSON", ignoreCase = true) || clean.contains("[youtube]", ignoreCase = true)) {
                Regex("""Downloading\s+([^\s]+)\s+player\s+API\s+JSON""", RegexOption.IGNORE_CASE)
                    .find(clean)?.groupValues?.getOrNull(1)?.let { c ->
                        if (c.isNotBlank()) detectedClient = c
                    }
            }
        }

        try {
            YtdlpRuntime.ensureInitialized(appCtx)

            // Jika hasil merge MKV sudah utuh di folder kerja (mis. crash tepat saat menyalin ke MediaStore), langsung terbitkan!
            val alreadyMerged = findCompletedOutputFile(workDir)
            var cachedMeta = runCatching {
                if (metaFile.exists()) metaJson.decodeFromString<CachedYtMeta>(metaFile.readText(Charsets.UTF_8)) else null
            }.getOrNull()

            if (alreadyMerged == null) {
                if (cachedMeta == null || cachedMeta.estimatedBytes <= 0L) {
                    DownloadProgressHolder.update(
                        DownloadProgress(
                            postId = postId,
                            currentFile = 0,
                            totalFiles = 1,
                            bytesRead = 0L,
                            totalBytes = -1L,
                            stage = "Mengambil info format & ukuran…",
                            cancellable = true,
                        ),
                    )
                    val infoProcId = "ytinfo_${postId}_${System.currentTimeMillis()}"
                    activeProcesses[postId] = infoProcId
                    try {
                        val infoResp = YoutubeDL.getInstance().execute(
                            buildInfoRequest(canonicalUrl, cacheDir),
                            infoProcId,
                            false,
                        ) { _, _, line ->
                            appendVerboseLine(line)
                        }
                        infoResp.err.lineSequence().forEach { appendVerboseLine(it) }
                        val jsonLine = infoResp.out.lineSequence()
                            .map { it.trim() }
                            .lastOrNull { it.startsWith("{") && it.endsWith("}") }
                        val info = if (!jsonLine.isNullOrBlank()) {
                            runCatching { metaJson.decodeFromString<YtdlpDumpJson>(jsonLine) }
                                .onFailure { Log.w(TAG, "Gagal decode --dump-json: ${it.message}") }
                                .getOrNull()
                        } else null
                        if (info != null) {
                            author = sanitizeAuthorHandle(info, author)
                            title = info.title?.takeIf { it.isNotBlank() } ?: info.fulltitle.orEmpty()
                            estimatedBytes = extractEstimatedSize(info)
                            val fmtNote = info.requestedFormats.joinToString(" + ") {
                                "${it.formatId ?: ""}:${it.width ?: 0}x${it.height ?: 0}@${(it.fps ?: 0.0).toInt()}(${it.vcodec ?: it.acodec ?: ""})"
                            }.ifBlank { "${info.width ?: 0}x${info.height ?: 0} ${info.ext ?: ""}" }
                            cachedMeta = CachedYtMeta(
                                videoId = info.id ?: videoId.orEmpty(),
                                title = title,
                                author = author,
                                durationSec = (info.duration ?: 0.0).toLong(),
                                estimatedBytes = estimatedBytes,
                                formatSummary = fmtNote,
                                clientInfo = detectedClient,
                            )
                            runCatching { metaFile.writeText(metaJson.encodeToString(cachedMeta), Charsets.UTF_8) }
                            Log.i(TAG, "Info YT [$postId]: title='$title' author=$author est=${estimatedBytes / (1024 * 1024)} MiB fmt=$fmtNote client=$detectedClient")
                        }
                    } finally {
                        activeProcesses.remove(postId)
                    }
                } else {
                    author = cachedMeta.author.ifBlank { author }
                    title = cachedMeta.title.ifBlank { title }
                    estimatedBytes = cachedMeta.estimatedBytes
                    if (cachedMeta.clientInfo.isNotBlank()) detectedClient = cachedMeta.clientInfo
                }

                if (isStopped() || postId in userCancelledIds) {
                    if (postId in userCancelledIds) {
                        cancelByUser(appCtx, postId, canonicalUrl)
                        return@withContext ExecutionReport(ExecOutcome.CANCELLED)
                    }
                    db.posts().setStatus(postId, "QUEUED")
                    DownloadProgressHolder.finish(postId)
                    return@withContext ExecutionReport(ExecOutcome.RETRY)
                }

                if (title.isNotBlank() || author.isNotBlank()) {
                    db.posts().updateResolvedMeta(
                        postId = postId,
                        accountId = accountId,
                        type = "VIDEO",
                        caption = title.take(200),
                        author = author,
                        sourceUrl = canonicalUrl,
                    )
                }

                // Cek ruang kosong ~2x ukuran sebelum mulai mengunduh
                val alreadyOnDisk = workDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
                val remainingEstimate = (estimatedBytes - alreadyOnDisk).coerceAtLeast(0L)
                if (estimatedBytes > 0L) {
                    onEstimatedBytesKnown(remainingEstimate.coerceAtLeast(10L * 1024L * 1024L))
                }
                val requiredFree = requiredFreeBytesForWork(estimatedBytes, alreadyOnDisk, minFreeBytes)
                val freeNow = Storage.freeBytes()
                if (freeNow < requiredFree) {
                    val fileGb = "%.2f".format(Locale.US, maxOf(estimatedBytes, minFreeBytes) / (1024.0 * 1024.0 * 1024.0))
                    val needGb = "%.2f".format(Locale.US, requiredFree / (1024.0 * 1024.0 * 1024.0))
                    val freeGb = "%.2f".format(Locale.US, freeNow / (1024.0 * 1024.0 * 1024.0))
                    val msg = "Ruang penyimpanan tidak cukup untuk unduhan ${fileGb} GB (butuh ~${needGb} GB ruang bebas sementara saat memproses, tersisa ${freeGb} GB)."
                    db.posts().updateResult(postId, "FAILED", msg, "", System.currentTimeMillis())
                    DownloadProgressHolder.finish(postId)
                    Notifier.cancel(appCtx, notifIdFor(postId))
                    Notifier.downloadFailed(appCtx, author, msg)
                    return@withContext ExecutionReport(ExecOutcome.FAILURE, msg, detectedClient, estimatedBytes)
                }

                var streamNum = 1
                var expectedFiles = 2
                var lastUiUpdateMs = 0L
                var lastNotifUpdateMs = 0L
                var lastSpaceCheckMs = 0L
                var lowSpaceTriggered = false
                val latestWifiOnly = java.util.concurrent.atomic.AtomicBoolean(wifiOnly)
                val pausedForWifi = java.util.concurrent.atomic.AtomicBoolean(false)
                val lastWifiCheckMs = java.util.concurrent.atomic.AtomicLong(0L)
                val execProcId = "ytdl_${postId}_${System.currentTimeMillis()}"
                activeProcesses[postId] = execProcId
                val wifiWatchScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
                wifiWatchScope.launch {
                    launch {
                        settings.wifiOnly.collect { enabled ->
                            latestWifiOnly.set(enabled)
                            if (enabled && !Network.isUnmetered(appCtx)) {
                                if (pausedForWifi.compareAndSet(false, true)) {
                                    Log.i(TAG, "Jeda YT [$postId]: kebijakan Wi-Fi aktif")
                                    interruptActiveProcessOnly(postId)
                                }
                            }
                        }
                    }
                    while (isActive) {
                        if (latestWifiOnly.get() && !Network.isUnmetered(appCtx)) {
                            if (pausedForWifi.compareAndSet(false, true)) {
                                Log.i(TAG, "Jeda YT [$postId]: berpindah ke data seluler di tengah unduhan")
                                interruptActiveProcessOnly(postId)
                            }
                            break
                        }
                        delay(1000L)
                    }
                }

                try {
                    val req = buildDownloadRequest(canonicalUrl, workDir, cacheDir)
                    val dlResp = YoutubeDL.getInstance().execute(req, execProcId, false) { pct, _, line ->
                        appendVerboseLine(line)
                        if (isStopped() || postId in userCancelledIds) {
                            interruptActiveProcessOnly(postId)
                            return@execute
                        }
                        val wifiTickNow = System.currentTimeMillis()
                        val prevWifiTick = lastWifiCheckMs.get()
                        if (wifiTickNow - prevWifiTick >= 1500L && lastWifiCheckMs.compareAndSet(prevWifiTick, wifiTickNow)) {
                            if (latestWifiOnly.get() && !Network.isUnmetered(appCtx)) {
                                if (pausedForWifi.compareAndSet(false, true)) {
                                    Log.i(TAG, "Jeda YT [$postId]: Wi-Fi terputus pada callback progres")
                                }
                                interruptActiveProcessOnly(postId)
                                return@execute
                            }
                        }

                        if (line.contains("[download] Destination:", ignoreCase = true)) {
                            if (line.contains(".f140", ignoreCase = true) ||
                                line.contains(".m4a", ignoreCase = true) ||
                                line.contains(".webm", ignoreCase = true) && streamNum > 1
                            ) {
                                streamNum = 2
                            }
                            if ((line.endsWith(".mp4", ignoreCase = true) || line.endsWith(".mkv", ignoreCase = true)) && !line.contains(".temp.")) {
                                expectedFiles = 1
                                streamNum = 1
                            }
                        }

                        val isMerging = line.contains("[Merger]", ignoreCase = true) ||
                            line.contains("[Fixup", ignoreCase = true) ||
                            line.contains("Merging formats", ignoreCase = true) ||
                            line.startsWith("size=", ignoreCase = true)

                        val parsed = parseProgressLine(line)
                        val now = System.currentTimeMillis()
                        if (isMerging) {
                            DownloadProgressHolder.update(
                                DownloadProgress(
                                    postId = postId,
                                    currentFile = expectedFiles,
                                    totalFiles = expectedFiles,
                                    bytesRead = -1L,
                                    totalBytes = -1L,
                                    stage = "Menggabungkan audio & video (FFmpeg)…",
                                    speedBytesPerSec = -1L,
                                    cancellable = true,
                                ),
                            )
                            if (now - lastNotifUpdateMs >= 800L) {
                                lastNotifUpdateMs = now
                                val n = buildOngoingNotification(
                                    appCtx,
                                    postId,
                                    title.ifBlank { "Mengunduh media" },
                                    "Menggabungkan audio & video (MP4)…",
                                    99,
                                    true,
                                )
                                onNotificationUpdate(n)
                            }
                        } else if (parsed != null) {
                            if (parsed.totalBytes > 256L * 1024L * 1024L && now - lastSpaceCheckMs >= 15_000L) {
                                lastSpaceCheckMs = now
                                val curDiskFree = Storage.freeBytes()
                                if (curDiskFree < minFreeBytes) {
                                    lowSpaceTriggered = true
                                    interruptActiveProcessOnly(postId)
                                    return@execute
                                }
                            }
                            if (now - lastUiUpdateMs >= 200L || parsed.percent >= 99.9f) {
                                lastUiUpdateMs = now
                                DownloadProgressHolder.update(
                                    DownloadProgress(
                                        postId = postId,
                                        currentFile = streamNum,
                                        totalFiles = expectedFiles,
                                        bytesRead = parsed.downloadedBytes,
                                        totalBytes = parsed.totalBytes,
                                        stage = parsed.stageLabel,
                                        speedBytesPerSec = parsed.speedBytesPerSec,
                                        cancellable = true,
                                    ),
                                )
                            }
                            if (now - lastNotifUpdateMs >= 800L || parsed.percent >= 100f) {
                                lastNotifUpdateMs = now
                                val pctInt = parsed.percent.toInt().coerceIn(0, 100)
                                val spd = formatSpeedCompact(parsed.speedBytesPerSec)
                                val sizeStr = if (parsed.downloadedBytes >= 0L && parsed.totalBytes > 0L) {
                                    "${formatHumanBytes(parsed.downloadedBytes)} / ${formatHumanBytes(parsed.totalBytes)}"
                                } else ""
                                val desc = buildString {
                                    append("$pctInt%")
                                    if (sizeStr.isNotBlank()) append(" · $sizeStr")
                                    if (spd.isNotBlank()) append(" · $spd")
                                }
                                val n = buildOngoingNotification(
                                    appCtx,
                                    postId,
                                    title.ifBlank { "Mengunduh media" },
                                    desc,
                                    pctInt,
                                    false,
                                )
                                onNotificationUpdate(n)
                            }
                        } else if (pct >= 0f && now - lastUiUpdateMs >= 500L) {
                            lastUiUpdateMs = now
                            DownloadProgressHolder.update(
                                DownloadProgress(
                                    postId = postId,
                                    currentFile = streamNum,
                                    totalFiles = expectedFiles,
                                    bytesRead = 0L,
                                    totalBytes = -1L,
                                    stage = "Mengunduh ${pct.toInt()}%…",
                                    cancellable = true,
                                ),
                            )
                        }
                    }
                    dlResp.err.lineSequence().forEach { appendVerboseLine(it) }
                } catch (ce: CancellationException) {
                    if (pausedForWifi.get()) {
                        db.posts().setStatus(postId, "QUEUED")
                        DownloadProgressHolder.finish(postId)
                        Notifier.cancel(appCtx, notifIdFor(postId))
                        return@withContext ExecutionReport(ExecOutcome.RETRY, "Dijeda — menunggu Wi-Fi…", detectedClient, estimatedBytes, pausedForWifi = true)
                    }
                    throw ce
                } catch (ce: YoutubeDL.CanceledException) {
                    if (pausedForWifi.get()) {
                        db.posts().setStatus(postId, "QUEUED")
                        DownloadProgressHolder.finish(postId)
                        Notifier.cancel(appCtx, notifIdFor(postId))
                        return@withContext ExecutionReport(ExecOutcome.RETRY, "Dijeda — menunggu Wi-Fi…", detectedClient, estimatedBytes, pausedForWifi = true)
                    }
                    throw ce
                } catch (t: Throwable) {
                    if (pausedForWifi.get()) {
                        db.posts().setStatus(postId, "QUEUED")
                        DownloadProgressHolder.finish(postId)
                        Notifier.cancel(appCtx, notifIdFor(postId))
                        return@withContext ExecutionReport(ExecOutcome.RETRY, "Dijeda — menunggu Wi-Fi…", detectedClient, estimatedBytes, pausedForWifi = true)
                    }
                    throw t
                } finally {
                    wifiWatchScope.cancel()
                    activeProcesses.remove(postId)
                }

                if (pausedForWifi.get()) {
                    db.posts().setStatus(postId, "QUEUED")
                    DownloadProgressHolder.finish(postId)
                    Notifier.cancel(appCtx, notifIdFor(postId))
                    return@withContext ExecutionReport(ExecOutcome.RETRY, "Dijeda — menunggu Wi-Fi…", detectedClient, estimatedBytes, pausedForWifi = true)
                }

                if (lowSpaceTriggered) {
                    val msg = "Ruang penyimpanan hampir habis di tengah unduhan (< ${settings.minFreeMb.first()} MB). Berkas parsial dipertahankan untuk dilanjutkan nanti."
                    db.posts().updateResult(postId, "FAILED", msg, "", System.currentTimeMillis())
                    DownloadProgressHolder.finish(postId)
                    Notifier.cancel(appCtx, notifIdFor(postId))
                    Notifier.downloadFailed(appCtx, author, msg)
                    return@withContext ExecutionReport(ExecOutcome.FAILURE, msg, detectedClient, estimatedBytes)
                }
            } else if (cachedMeta != null) {
                author = cachedMeta.author.ifBlank { author }
                title = cachedMeta.title.ifBlank { title }
                estimatedBytes = cachedMeta.estimatedBytes
            }

            val outputFile = findCompletedOutputFile(workDir)
                ?: throw IOException("Berkas hasil unduhan tidak ditemukan setelah proses selesai.")

            val sniffed = Storage.inspectMediaFile(outputFile)
            val (outExt, outMime) = when (sniffed) {
                is Storage.SniffedMedia.Video -> sniffed.ext to sniffed.mime
                is Storage.SniffedMedia.Invalid -> throw IOException(sniffed.reason)
                else -> {
                    val ext = outputFile.extension.lowercase(Locale.US).ifBlank { "mp4" }
                    ext to Storage.mimeFor(ext)
                }
            }

            DownloadProgressHolder.update(
                DownloadProgress(
                    postId = postId,
                    currentFile = 1,
                    totalFiles = 1,
                    bytesRead = outputFile.length(),
                    totalBytes = outputFile.length(),
                    stage = "Menyimpan $outExt ke Pustaka…",
                    cancellable = false,
                ),
            )
            onNotificationUpdate(
                buildOngoingNotification(
                    appCtx,
                    postId,
                    title.ifBlank { "Menyimpan media" },
                    "Memindahkan ${formatHumanBytes(outputFile.length())} ke Pustaka…",
                    99,
                    true,
                ),
            )

            val targetDir = "${Storage.APP_DIR}/${Storage.POST_DIR}/$author"
            val nowMs = System.currentTimeMillis()
            lateinit var displayName: String
            val uri = synchronized(Storage.filePublishLock) {
                displayName = Storage.resolveUniqueFileName(
                    context = appCtx,
                    platform = YoutubeUrlHelper.PLATFORM_NAME,
                    type = "post",
                    handle = author,
                    timestampMs = nowMs,
                    ext = outExt,
                    caption = title,
                )
                Storage.publish(appCtx, outputFile, targetDir, displayName, outMime)
            } ?: throw IOException("Gagal menulis berkas $displayName ke MediaStore")

            val pathsJoined = "$uri\n$displayName"
            db.posts().updateResolvedMeta(
                postId = postId,
                accountId = accountId,
                type = "VIDEO",
                caption = title.take(200),
                author = author,
                sourceUrl = canonicalUrl,
            )
            db.posts().updateResult(postId, "DONE", null, pathsJoined, System.currentTimeMillis())
            runCatching { CloudUploadScheduler.enqueueIfAuto(appCtx, uri, displayName, outMime) }
            container.refreshLibrary()

            val publishedSizeBytes = outputFile.length()

            // Hapus folder kerja sementara HANYA setelah berkas final terverifikasi tersimpan ke MediaStore!
            runCatching { workDir.deleteRecursively() }

            DownloadProgressHolder.finish(postId)
            Notifier.cancel(appCtx, notifIdFor(postId))
            Notifier.downloadDone(appCtx, author, title)
            Log.i(TAG, "Selesai YT [$postId]: $displayName ($publishedSizeBytes B -> MediaStore $uri, client=$detectedClient)")
            return@withContext ExecutionReport(ExecOutcome.SUCCESS, displayName, detectedClient, estimatedBytes)
        } catch (ce: CancellationException) {
            if (postId in userCancelledIds) {
                cancelByUser(appCtx, postId, canonicalUrl)
                return@withContext ExecutionReport(ExecOutcome.CANCELLED, "Dibatalkan pengguna", detectedClient, estimatedBytes)
            }
            // Jangan hapus file parsial ketika dihentikan OS/jaringan terputus!
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            Notifier.cancel(appCtx, notifIdFor(postId))
            return@withContext ExecutionReport(ExecOutcome.RETRY, "Dijeda — siap dilanjutkan", detectedClient, estimatedBytes)
        } catch (_: YoutubeDL.CanceledException) {
            if (postId in userCancelledIds) {
                cancelByUser(appCtx, postId, canonicalUrl)
                return@withContext ExecutionReport(ExecOutcome.CANCELLED, "Dibatalkan pengguna", detectedClient, estimatedBytes)
            }
            // Dihentikan oleh isStopped() atau OS timeout -> JANGAN hapus `.part`, lanjut via retry!
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            Notifier.cancel(appCtx, notifIdFor(postId))
            return@withContext ExecutionReport(ExecOutcome.RETRY, "Terhenti sementara — file parsial aman", detectedClient, estimatedBytes)
        } catch (t: Throwable) {
            val rawErr = t.message.orEmpty()
            val tailLog = buildString {
                if (verboseLines.isNotEmpty()) {
                    append(verboseLines.joinToString("\n"))
                }
                if (rawErr.isNotBlank()) {
                    if (isNotEmpty()) append("\n--- STDERR ---\n")
                    append(rawErr)
                }
            }
            runCatching { verboseLogFile.writeText(tailLog, Charsets.UTF_8) }
            Log.e(TAG, "Error YT [$postId] client=$detectedClient: $rawErr\n$tailLog")

            if (postId in userCancelledIds) {
                cancelByUser(appCtx, postId, canonicalUrl)
                return@withContext ExecutionReport(ExecOutcome.CANCELLED, "Dibatalkan pengguna", detectedClient, estimatedBytes)
            }

            // Jangan hapus berkas parsial pada error jaringan atau HTTP apa pun agar `-c` bisa melanjutkan!
            val isTransient = isTransientFailure(t, rawErr, tailLog) || isStopped()
            val errorLine = rawErr.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("ERROR:", ignoreCase = true) }
                ?: rawErr.lineSequence().map { it.trim() }.lastOrNull { it.isNotBlank() && !it.startsWith("File ") && !it.startsWith("raise ") }
            val friendlyMsg = when {
                tailLog.contains("403", ignoreCase = true) ->
                    "Server menolak unduhan (HTTP 403). Log verbose disimpan di ${verboseLogFile.name}."
                !errorLine.isNullOrBlank() -> errorLine.take(280)
                rawErr.isNotBlank() -> rawErr.take(280)
                else -> t.javaClass.simpleName
            }
            DownloadProgressHolder.finish(postId)
            Notifier.cancel(appCtx, notifIdFor(postId))
            return@withContext if (isTransient) {
                db.posts().setStatus(postId, "QUEUED")
                ExecutionReport(ExecOutcome.RETRY, friendlyMsg, detectedClient, estimatedBytes)
            } else {
                db.posts().updateResult(postId, "FAILED", friendlyMsg, "", System.currentTimeMillis())
                Notifier.downloadFailed(appCtx, author, friendlyMsg)
                ExecutionReport(ExecOutcome.FAILURE, friendlyMsg, detectedClient, estimatedBytes)
            }
        }
    }

    private fun formatHumanBytes(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(Locale.US, bytes.toDouble() / (1L shl 30))
        bytes >= 1L shl 20 -> "%.1f MB".format(Locale.US, bytes.toDouble() / (1L shl 20))
        bytes >= 1L shl 10 -> "%.0f KB".format(Locale.US, bytes.toDouble() / (1L shl 10))
        else -> "$bytes B"
    }
}
