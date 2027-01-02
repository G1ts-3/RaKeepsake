package id.rakeepsake.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import id.rakeepsake.MainActivity
import id.rakeepsake.RaApp
import id.rakeepsake.cloud.work.CloudUploadScheduler
import id.rakeepsake.data.Platform
import id.rakeepsake.data.Post
import id.rakeepsake.monitor.DashToMp4Remuxer
import id.rakeepsake.monitor.LiveStateHolder
import id.rakeepsake.monitor.TsRemuxer
import id.rakeepsake.net.Http
import id.rakeepsake.net.InstagramResolver
import id.rakeepsake.net.ResolveException
import id.rakeepsake.net.TiktokResolver
import id.rakeepsake.net.TwitterResolver
import id.rakeepsake.shared.net.HlsPlaylistParser
import id.rakeepsake.shared.net.SharedDirectVideoResolver
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.util.Storage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

@Immutable
data class DownloadProgress(
    val postId: String,
    val currentFile: Int,
    val totalFiles: Int,
    val bytesRead: Long,
    val totalBytes: Long,
    val stage: String = "Mengunduh",
    val speedBytesPerSec: Long = -1L,
    val cancellable: Boolean = false,
)

@Immutable
data class DownloadBatchProgress(
    val completed: Int = 0,
    val total: Int = 0,
)

/** Menyimpan progres unduhan per-post dan ringkasan antrean secara real-time di memori untuk UI. */
object DownloadProgressHolder {
    private val lock = Any()
    private val map = HashMap<String, DownloadProgress>()
    private val trackedIds = HashSet<String>()
    private val completedIds = HashSet<String>()

    private val _progress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<String, DownloadProgress>> = _progress.asStateFlow()

    private val _batch = MutableStateFlow(DownloadBatchProgress())
    val batch: StateFlow<DownloadBatchProgress> = _batch.asStateFlow()

    fun onQueued(postId: String) {
        synchronized(lock) {
            if (trackedIds.isNotEmpty() && completedIds.size >= trackedIds.size && map.isEmpty()) {
                trackedIds.clear()
                completedIds.clear()
            }
            trackedIds.add(postId)
            completedIds.remove(postId)
            _batch.value = DownloadBatchProgress(completedIds.size, trackedIds.size)
        }
    }

    fun update(item: DownloadProgress) {
        synchronized(lock) {
            val added = trackedIds.add(item.postId)
            val reopened = completedIds.remove(item.postId)
            if (added || reopened) {
                _batch.value = DownloadBatchProgress(completedIds.size, trackedIds.size)
            }
            map[item.postId] = item
            _progress.value = map.toMap()
        }
    }

    fun finish(postId: String) {
        synchronized(lock) {
            map.remove(postId)
            _progress.value = map.toMap()
            if (trackedIds.contains(postId)) {
                completedIds.add(postId)
                _batch.value = DownloadBatchProgress(completedIds.size, trackedIds.size)
            }
        }
    }
}

/**
 * Unduh URL media ke MediaStore dengan resume (Range) dan dedupe via tabel Post.
 * Input data:
 *   postId (String), url (String), audioUrl (String, opsional), author, caption,
 *   type (VIDEO|PHOTO), extension, accountId.
 */
class DownloadWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val container = (applicationContext as RaApp).container
        val db = container.db
        val settings = container.settings

        val postId = inputData.getString(KEY_POST_ID) ?: return@withContext Result.failure()
        var url = inputData.getString(KEY_URL) ?: return@withContext Result.failure()
        var author = inputData.getString(KEY_AUTHOR) ?: "tiktok"
        var caption = inputData.getString(KEY_CAPTION) ?: ""
        var type = inputData.getString(KEY_TYPE) ?: "VIDEO"
        var ext = inputData.getString(KEY_EXT) ?: "mp4"
        var audioUrl = inputData.getString(KEY_AUDIO_URL)
        val accountId = inputData.getLong(KEY_ACCOUNT_ID, 0L)
        var mediaCookies = inputData.getString(KEY_MEDIA_COOKIES)
        var muxAudioWithVideo = false
        var customUserAgent: String? = null
        val downloadAudioAlso = if (inputData.keyValueMap.containsKey(KEY_AUDIO_ONLY)) {
            inputData.getBoolean(KEY_AUDIO_ONLY, false)
        } else {
            runCatching { settings.audioOnly.first() }.getOrDefault(false)
        }
        val platform = inputData.getString(KEY_PLATFORM)?.takeIf { it.isNotBlank() } ?: when {
            TwitterResolver.isTwitterUrl(url) || postId.startsWith("tw_") || postId.startsWith("manual_tw_") -> Platform.TWITTER.name
            InstagramResolver.isInstagramUrl(url) || postId.startsWith("ig_") || postId.startsWith("manual_ig_") -> Platform.INSTAGRAM.name
            SharedDirectVideoResolver.isSupportedUrl(url) || postId.startsWith("ext_") || postId.startsWith("manual_ext_") -> SharedDirectVideoResolver.PLATFORM_NAME
            else -> Platform.TIKTOK.name
        }
        val isTwitter = platform == Platform.TWITTER.name || TwitterResolver.isTwitterUrl(url)
        val isInstagram = platform == Platform.INSTAGRAM.name || InstagramResolver.isInstagramUrl(url)
        val isExternal = platform == SharedDirectVideoResolver.PLATFORM_NAME ||
            (!isTwitter && !isInstagram && SharedDirectVideoResolver.isSupportedUrl(url))
        val cookie = if (!isTwitter && !isInstagram && !isExternal) runCatching { settings.tiktokSession.first() }.getOrNull() else null
        val twitterCookie = if (isTwitter) runCatching { settings.twitterSession.first() }.getOrNull() else null
        val instagramCookie = if (isInstagram) runCatching { settings.instagramSession.first() }.getOrNull() else null

        // Tautan halaman postingan TikTok, Twitter/X, Instagram, atau media eksternal: resolve dulu sebelum unduh.
        val isTwitterPageLink = isTwitter && !url.contains("twimg.com", ignoreCase = true) &&
            (TwitterResolver.tweetIdFrom(url) != null || TwitterResolver.isTwitterUrl(url))
        val isInstagramPageLink = isInstagram && !InstagramResolver.isInstagramCdnHost(runCatching { Uri.parse(url).host }.getOrNull()) &&
            InstagramResolver.isInstagramUrl(url)
        val isExternalPageLink = isExternal && SharedDirectVideoResolver.isSupportedUrl(url)
        val isTiktokPageLink = !isTwitter && !isInstagram && !isExternal && (
            Regex("/video/\\d{10,}").containsMatchIn(url) ||
                Regex("/photo/\\d{10,}").containsMatchIn(url) ||
                Regex("/story/\\d{10,}").containsMatchIn(url) ||
                url.contains("vm.tiktok.com", ignoreCase = true) ||
                url.contains("vt.tiktok.com", ignoreCase = true) ||
                url.contains("lite.tiktok.com", ignoreCase = true) ||
                url.contains("tiktok.app", ignoreCase = true) ||
                url.contains("/t/") ||
                postId.startsWith("manual_") ||
                TiktokResolver.isTiktokUrl(url) && !url.contains("tiktokcdn", ignoreCase = true)
            )
        val isPageLink = isTwitterPageLink || isInstagramPageLink || isExternalPageLink || isTiktokPageLink || postId.startsWith("manual_")

        var sourceUrl = MediaUrlUtil.canonicalizePostUrl(
            inputData.getString(KEY_SOURCE_URL)?.trim().orEmpty().ifBlank {
                if (isPageLink) url else ""
            },
        )

        val existing = db.posts().byPostId(postId)
        if (existing?.status == "DELETED") {
            DownloadProgressHolder.finish(postId)
            return@withContext Result.success()
        }
        if (existing?.status == "DONE" && DownloadDeduplicator.hasAnyExistingMediaFile(applicationContext, existing.filePaths)) {
            DownloadProgressHolder.finish(postId)
            return@withContext Result.success()
        }
        val preConflict = DownloadDeduplicator.findConflictingDoneOrActive(
            context = applicationContext,
            db = db,
            excludePostId = postId,
            canonicalKey = DownloadDeduplicator.canonicalKeyForUrl(sourceUrl, platform),
            candidateUrls = listOf(sourceUrl),
        )
        if (preConflict != null) {
            android.util.Log.i(LOG_TAG, "Lewati duplikat awal $postId -> sudah ada ${preConflict.postId} (${preConflict.status})")
            if (postId.startsWith("manual_") && existing != null) {
                db.posts().deleteByPostId(postId)
            } else if (preConflict.status == "DONE") {
                db.posts().updateResult(postId, "DONE", null, preConflict.filePaths, preConflict.downloadedAt)
            }
            DownloadProgressHolder.finish(postId)
            return@withContext Result.success()
        }
        if (existing == null) {
            db.posts().insert(
                Post(
                    postId = postId,
                    accountId = accountId,
                    type = type,
                    caption = caption.take(200),
                    author = author,
                    status = "QUEUED",
                    sourceUrl = sourceUrl,
                ),
            )
        }

        if (!Network.isOnline(applicationContext)) {
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            return@withContext Result.retry()
        }

        val wifiOnly = settings.wifiOnly.first()
        if (wifiOnly && !Network.isUnmetered(applicationContext)) {
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            return@withContext Result.retry()
        }

        val minFreeBytes = settings.minFreeMb.first() * 1024L * 1024L
        if (Storage.freeBytes() < minFreeBytes) {
            db.posts().updateResult(
                postId, "FAILED",
                "Ruang penyimpanan kurang dari ${settings.minFreeMb.first()} MB",
                "", System.currentTimeMillis(),
            )
            DownloadProgressHolder.finish(postId)
            return@withContext Result.failure()
        }

        // Angkat worker menjadi foreground service dataSync agar unduhan tidak diputus/ditahan saat user di luar app.
        runCatching {
            setForeground(createForegroundInfo(postId, author))
        }

        db.posts().setStatus(postId, "DOWNLOADING")

        if (isPageLink) {
            DownloadProgressHolder.update(
                DownloadProgress(postId, currentFile = 0, totalFiles = 1, bytesRead = 0L, totalBytes = -1L, stage = "Menyiapkan tautan…"),
            )
            val relay = settings.relayUrl.first()
            val resolved = try {
                when {
                    isTwitter -> TwitterResolver.resolve(url, twitterCookie)
                    isInstagram -> InstagramResolver.resolve(url, instagramCookie)
                    isExternal -> SharedDirectVideoResolver.resolve(url, settings.quality.first())
                    else -> TiktokResolver.resolve(url, relay, cookie)
                }
            } catch (e: ResolveException) {
                android.util.Log.w(LOG_TAG, "resolve gagal utk $postId: ${e.message}")
                if (isInstagram && !instagramCookie.isNullOrBlank() && settings.instagramSession.first() == instagramCookie) {
                    InstagramResolver.lastSessionAuthWarning(instagramCookie)?.let { warn ->
                        LiveStateHolder.setIgSessionWarning(warn, forSession = instagramCookie)
                    }
                }
                val errMsg = if (e.watermarkOnly) "Hanya versi ber-watermark tersedia. Belum disimpan (kebijakan tanpa watermark)."
                else e.message ?: e.javaClass.simpleName
                if (runAttemptCount < MAX_TRANSIENT_WORK_RETRIES && isTransientDownloadFailure(e, errMsg)) {
                    db.posts().setStatus(postId, "QUEUED")
                    DownloadProgressHolder.finish(postId)
                    return@withContext Result.retry()
                }
                db.posts().updateResult(postId, "FAILED", errMsg, "", System.currentTimeMillis())
                DownloadProgressHolder.finish(postId)
                Notifier.downloadFailed(applicationContext, author, e.message ?: "resolve gagal")
                return@withContext Result.failure()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val errMsg = e.message ?: e.javaClass.simpleName
                android.util.Log.w(LOG_TAG, "resolve error non-ResolveException utk $postId: $errMsg")
                if (runAttemptCount < MAX_TRANSIENT_WORK_RETRIES && isTransientDownloadFailure(e, errMsg)) {
                    db.posts().setStatus(postId, "QUEUED")
                    DownloadProgressHolder.finish(postId)
                    return@withContext Result.retry()
                }
                db.posts().updateResult(postId, "FAILED", errMsg, "", System.currentTimeMillis())
                DownloadProgressHolder.finish(postId)
                Notifier.downloadFailed(applicationContext, author, errMsg)
                return@withContext Result.failure()
            }
            author = resolved.author.ifBlank { author }
            caption = resolved.caption
            audioUrl = resolved.audioUrl
            mediaCookies = resolved.mediaCookies
            muxAudioWithVideo = resolved.muxAudioWithVideo
            customUserAgent = resolved.userAgent
            val dedupedUrls = MediaUrlUtil.dedupeMediaUrls(resolved.mediaUrls)
            url = dedupedUrls.joinToString("\n")
            val resolvedIsStory = resolved.via.startsWith("story", ignoreCase = true) ||
                sourceUrl.contains("/story/", ignoreCase = true) ||
                sourceUrl.contains("/stories/", ignoreCase = true)
            val resolvedExt = resolved.extension.lowercase().ifBlank { "mp4" }
            val resolvedIsImage = Storage.isImageExtension(resolvedExt)
            type = when {
                resolvedIsStory -> "STORY"
                resolvedIsImage -> "PHOTO"
                else -> "VIDEO"
            }
            ext = resolvedExt
            val resolvedStoryFlag = type == "STORY" ||
                resolved.via.startsWith("story", ignoreCase = true) ||
                sourceUrl.contains("/story/", ignoreCase = true) ||
                sourceUrl.contains("/stories/", ignoreCase = true)
            val canonPageUrl = DownloadDeduplicator.buildCanonicalPageUrl(platform, author, resolved.postId, resolvedStoryFlag)
            sourceUrl = canonPageUrl.ifBlank { sourceUrl }

            val postResolveConflict = DownloadDeduplicator.findConflictingDoneOrActive(
                context = applicationContext,
                db = db,
                excludePostId = postId,
                canonicalKey = DownloadDeduplicator.canonicalKeyForResolved(platform, resolved.postId, resolvedStoryFlag),
                candidateUrls = listOf(sourceUrl, canonPageUrl),
            )
            if (postResolveConflict != null) {
                android.util.Log.i(LOG_TAG, "Duplikat pasca-resolve $postId -> sudah ada ${postResolveConflict.postId} (${postResolveConflict.status})")
                if (postId.startsWith("manual_")) {
                    db.posts().deleteByPostId(postId)
                } else if (postResolveConflict.status == "DONE") {
                    db.posts().updateResult(postId, "DONE", null, postResolveConflict.filePaths, postResolveConflict.downloadedAt)
                }
                DownloadProgressHolder.finish(postId)
                return@withContext Result.success()
            }

            db.posts().updateResolvedMeta(
                postId = postId,
                accountId = accountId,
                type = type,
                caption = caption.take(200),
                author = author,
                sourceUrl = sourceUrl.ifBlank { url },
            )
        }

        val timestamp = existing?.remoteCreatedAt?.takeIf { it > 0L } ?: System.currentTimeMillis()
        val isStory = type == "STORY" ||
            postId.contains("story", ignoreCase = true) ||
            sourceUrl.contains("/story/", ignoreCase = true) ||
            sourceUrl.contains("/stories/", ignoreCase = true)

        val originReferer = when {
            isExternal && sourceUrl.isNotBlank() ->
                runCatching { Uri.parse(sourceUrl).host }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "https://$it/" }
            else -> null
        }

        val publishedSoFar = mutableListOf<MediaDownloadExecutor.PublishedMediaItem>()
        val shouldPauseForWifiLambda: () -> Boolean = {
            runCatching {
                kotlinx.coroutines.runBlocking { settings.wifiOnly.first() } &&
                    !Network.isUnmetered(applicationContext)
            }.getOrDefault(false)
        }
        try {
            val res = MediaDownloadExecutor.executeMediaDownload(
                context = applicationContext,
                platform = platform,
                postId = postId,
                mediaUrlsRaw = url,
                audioSrc = audioUrl,
                author = author,
                isStory = isStory,
                isPhotoMedia = (type == "PHOTO" || Storage.isImageExtension(ext)),
                ext = ext,
                timestamp = timestamp,
                downloadAudioAlso = downloadAudioAlso && !isTwitter && !isExternal,
                cookie = cookie,
                mediaCookies = mediaCookies,
                referer = originReferer,
                caption = caption.ifBlank { existing?.caption.orEmpty() },
                publishedTracker = publishedSoFar,
                activeTempFileNames = activeTempFileNames,
                shouldStop = { isStopped },
                shouldPauseForWifi = shouldPauseForWifiLambda,
                muxAudioWithVideo = muxAudioWithVideo,
                customUserAgent = customUserAgent,
            )
            db.posts().updateResult(postId, "DONE", null, res.joinedPaths, System.currentTimeMillis())
            MediaDownloadExecutor.enqueuePublishedForCloud(applicationContext, res.publishedItems)
            container.refreshLibrary()
            Notifier.downloadDone(applicationContext, author, caption)
            Result.success()
        } catch (_: MediaDownloadExecutor.WifiRequiredPauseException) {
            if (publishedSoFar.isNotEmpty()) {
                val stalePaths = publishedSoFar.joinToString("\n") { it.uri.toString() }
                runCatching { Storage.deletePostMediaFiles(applicationContext, stalePaths) }
                publishedSoFar.clear()
            }
            db.posts().setStatus(postId, "QUEUED")
            DownloadProgressHolder.finish(postId)
            val wasUnmetered = inputData.getBoolean(PostWatchWorker.KEY_REQUIRES_UNMETERED, true)
            if (!wasUnmetered) {
                PostWatchWorker.rescheduleForWifiWait(
                    context = applicationContext,
                    postId = postId,
                    url = sourceUrl.ifBlank { url },
                    author = author,
                    caption = caption,
                    accountId = accountId,
                    type = type,
                    ext = ext,
                    audioUrl = audioUrl,
                    audioOnly = downloadAudioAlso,
                    mediaCookies = mediaCookies,
                    sourceUrl = sourceUrl,
                    platform = platform,
                )
                return@withContext Result.success()
            }
            Result.retry()
        } catch (e: Exception) {
            if (publishedSoFar.isNotEmpty()) {
                // Bersihkan berkas setengah terbit sebelum mencoba fallback agar tidak menggandakan "(1) / Versi 2".
                val stalePaths = publishedSoFar.joinToString("\n") { it.uri.toString() }
                runCatching { Storage.deletePostMediaFiles(applicationContext, stalePaths) }
                publishedSoFar.clear()
            }
            // Fallback: resolusi ulang via resolver asli jika URL CDN 403/kadaluarsa
            val fallbackUrl = sourceUrl.ifBlank {
                val rawTwId = if (postId.startsWith("tw_${author}_")) postId.removePrefix("tw_${author}_") else ""
                val rawIgId = if (postId.startsWith("ig_${author}_")) postId.removePrefix("ig_${author}_") else ""
                val rawTtId = if (postId.startsWith("tt_${author}_")) postId.removePrefix("tt_${author}_") else ""
                when {
                    isTwitter && rawTwId.isNotBlank() && rawTwId.all { it.isDigit() } ->
                        "https://x.com/$author/status/$rawTwId"
                    isInstagram && rawIgId.startsWith("story_") ->
                        "https://www.instagram.com/stories/$author/${rawIgId.removePrefix("story_")}/"
                    isInstagram && rawIgId.isNotBlank() ->
                        "https://www.instagram.com/p/$rawIgId/"
                    rawTtId.length >= 10 && rawTtId.all { it.isDigit() } ->
                        if (isStory) "https://www.tiktok.com/@$author/story/$rawTtId"
                        else "https://www.tiktok.com/@$author/video/$rawTtId"
                    else -> ""
                }
            }
            if (fallbackUrl.isNotBlank()) {
                try {
                    DownloadProgressHolder.update(
                        DownloadProgress(postId, currentFile = 0, totalFiles = 1, bytesRead = 0L, totalBytes = -1L, stage = "Mencoba sumber cadangan…"),
                    )
                    val resolved = when {
                        isTwitter || TwitterResolver.isTwitterUrl(fallbackUrl) -> {
                            val twAuth = twitterCookie ?: runCatching { settings.twitterSession.first() }.getOrNull()
                            TwitterResolver.resolve(fallbackUrl, twAuth)
                        }
                        isInstagram || InstagramResolver.isInstagramUrl(fallbackUrl) -> {
                            val igAuth = instagramCookie ?: runCatching { settings.instagramSession.first() }.getOrNull()
                            InstagramResolver.resolve(fallbackUrl, igAuth)
                        }
                        isExternal || SharedDirectVideoResolver.isSupportedUrl(fallbackUrl) -> {
                            SharedDirectVideoResolver.resolve(fallbackUrl, settings.quality.first())
                        }
                        else -> TiktokResolver.resolve(fallbackUrl, settings.relayUrl.first(), cookie)
                    }
                    if (resolved.mediaUrls.isNotEmpty()) {
                        val nextAuthor = resolved.author.ifBlank { author }
                        val nextExt = resolved.extension.lowercase().ifBlank { "mp4" }
                        val nextType = when {
                            isStory || resolved.via.startsWith("story", ignoreCase = true) -> "STORY"
                            Storage.isImageExtension(nextExt) -> "PHOTO"
                            else -> "VIDEO"
                        }
                        db.posts().updateResolvedMeta(
                            postId = postId,
                            accountId = accountId,
                            type = nextType,
                            caption = resolved.caption.take(200),
                            author = nextAuthor,
                            sourceUrl = fallbackUrl,
                        )
                        val res = MediaDownloadExecutor.executeMediaDownload(
                            context = applicationContext,
                            platform = platform,
                            postId = postId,
                            mediaUrlsRaw = resolved.mediaUrls.joinToString("\n"),
                            audioSrc = resolved.audioUrl ?: audioUrl,
                            author = nextAuthor,
                            isStory = isStory,
                            isPhotoMedia = (nextType == "PHOTO" || Storage.isImageExtension(nextExt)),
                            ext = nextExt,
                            timestamp = timestamp,
                            downloadAudioAlso = downloadAudioAlso && !isTwitter && !isExternal,
                            cookie = cookie,
                            mediaCookies = resolved.mediaCookies ?: mediaCookies,
                            referer = originReferer,
                            caption = resolved.caption,
                            publishedTracker = publishedSoFar,
                            activeTempFileNames = activeTempFileNames,
                            muxAudioWithVideo = resolved.muxAudioWithVideo,
                            customUserAgent = resolved.userAgent,
                        )
                        db.posts().updateResult(postId, "DONE", null, res.joinedPaths, System.currentTimeMillis())
                        MediaDownloadExecutor.enqueuePublishedForCloud(applicationContext, res.publishedItems)
                        container.refreshLibrary()
                        Notifier.downloadDone(applicationContext, nextAuthor, resolved.caption)
                        return@withContext Result.success()
                    }
                } catch (re: Exception) {
                    android.util.Log.w(LOG_TAG, "Fallback resolver juga gagal untuk $postId: ${re.message}")
                }
            }
            val msg = e.message ?: e.javaClass.simpleName
            android.util.Log.w(LOG_TAG, "unduhan gagal utk $postId: $msg")
            if (runAttemptCount < MAX_TRANSIENT_WORK_RETRIES && isTransientDownloadFailure(e, msg)) {
                db.posts().setStatus(postId, "QUEUED")
                Result.retry()
            } else {
                db.posts().updateResult(postId, "FAILED", msg, "", System.currentTimeMillis())
                Notifier.downloadFailed(applicationContext, author, msg)
                Result.failure()
            }
        } finally {
            DownloadProgressHolder.finish(postId)
            runCatching {
                Storage.cleanupStaleTempDownloads(
                    applicationContext,
                    excludeFileNames = activeTempFileNames.toSet(),
                )
            }
        }
    }

    private fun createForegroundInfo(postId: String, author: String): ForegroundInfo {
        val notifId = Notifier.ID_DOWNLOAD_FOREGROUND_BASE + (postId.hashCode() and 0x3FF)
        val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("tab", 0)
        }
        val pi = PendingIntent.getActivity(
            applicationContext,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val label = author.removePrefix("@").takeIf { it.isNotBlank() }?.let { "@$it" } ?: "Postingan"
        val notif = Notifier.styledBuilder(applicationContext, Notifier.CH_DOWNLOAD_PROGRESS)
            .setContentTitle("Mengunduh media")
            .setContentText("Menyimpan konten dari $label")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, 0, true)
            .setContentIntent(pi)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }

    companion object {
        const val MAX_TRANSIENT_WORK_RETRIES = 3

        internal fun isTransientDownloadFailure(err: Throwable?, message: String? = err?.message): Boolean {
            if (err is kotlinx.coroutines.CancellationException) return false
            if (err is ResolveException && err.watermarkOnly) return false
            val msg = (message ?: err?.message).orEmpty().lowercase()
            if (msg.contains("tidak didukung") ||
                msg.contains("tidak ditemukan") ||
                msg.contains("dihapus") ||
                msg.contains("terhapus") ||
                msg.contains("hanya versi") ||
                msg.contains("watermark") ||
                msg.contains("tautan tidak") ||
                msg.contains("ruang penyimpanan kurang") ||
                msg.contains("ruang penyimpanan tidak cukup")
            ) {
                return false
            }
            if (err is java.io.IOException) return true
            return msg.contains("timeout") ||
                msg.contains("timed out") ||
                msg.contains("unable to resolve host") ||
                msg.contains("no address associated") ||
                msg.contains("reset") ||
                msg.contains("broken pipe") ||
                msg.contains("eof") ||
                msg.contains("connection") ||
                msg.contains("koneksi") ||
                msg.contains("jaringan") ||
                msg.contains("network") ||
                msg.contains("http 403") ||
                msg.contains("http 408") ||
                msg.contains("http 429") ||
                msg.contains("http 500") ||
                msg.contains("http 502") ||
                msg.contains("http 503") ||
                msg.contains("http 504") ||
                msg.contains("gagal menghubungi") ||
                msg.contains("terputus") ||
                msg.contains("sertifikat") ||
                msg.contains("ssl")
        }
        const val KEY_POST_ID = "post_id"
        const val KEY_URL = "url"
        const val KEY_AUDIO_URL = "audio_url"
        const val KEY_AUTHOR = "author"
        const val KEY_CAPTION = "caption"
        const val KEY_TYPE = "type"
        const val KEY_EXT = "ext"
        const val KEY_ACCOUNT_ID = "account_id"
        const val KEY_AUDIO_ONLY = "audio_only"
        const val KEY_MEDIA_COOKIES = "media_cookies"
        const val KEY_SOURCE_URL = "source_url"
        const val KEY_PLATFORM = "platform"
        const val TAG = "download"
        private const val LOG_TAG = "RaDownload"
        internal val activeTempFileNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }
}

internal object MediaDownloadExecutor {
    private const val LOG_TAG = "RaDownload"

    data class PublishedMediaItem(
        val uri: Uri,
        val displayName: String,
        val mimeType: String,
    )

    data class DownloadOutcome(
        val joinedPaths: String,
        val publishedItems: List<PublishedMediaItem>,
    )

    private data class DownloadedPayload(
        val file: File,
        val contentType: String? = null,
    )

    suspend fun enqueuePublishedForCloud(context: Context, items: List<PublishedMediaItem>) {
        for (item in items) {
            runCatching {
                CloudUploadScheduler.enqueueIfAuto(
                    context,
                    item.uri,
                    item.displayName,
                    item.mimeType,
                )
            }
        }
    }

    private fun isImageMediaUrl(url: String, defaultIsPhoto: Boolean): Boolean {
        val lower = url.substringBefore('?').lowercase()
        val query = url.substringAfter('?', "").lowercase()
        return when {
            lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") ||
                url.contains("video.twimg.com", ignoreCase = true) -> false
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                lower.endsWith(".webp") || lower.endsWith(".heic") || lower.endsWith(".avif") ||
                query.contains("format=jpg") || query.contains("format=png") || query.contains("format=webp") ||
                query.contains("dst-jpg") || query.contains("dst-webp") || query.contains("dst-png") ||
                url.contains("pbs.twimg.com/media/", ignoreCase = true) -> true
            else -> defaultIsPhoto
        }
    }

    private fun inferImageExtension(url: String): String {
        val path = url.substringBefore('?').lowercase()
        val query = url.substringAfter('?', "").lowercase()
        return when {
            query.contains("dst-jpg") || path.endsWith(".jpg") || path.endsWith(".jpeg") -> "jpg"
            path.endsWith(".png") || query.contains("format=png") || query.contains("dst-png") -> "png"
            path.endsWith(".webp") || query.contains("format=webp") || query.contains("dst-webp") -> "webp"
            path.endsWith(".heic") -> "heic"
            else -> "jpg"
        }
    }

    private fun detectMediaTypeFromPayload(
        payload: DownloadedPayload,
        url: String,
        defaultIsPhoto: Boolean,
        defaultExt: String,
    ): Pair<Boolean, String> {
        when (val sniffed = Storage.inspectMediaFile(payload.file)) {
            is Storage.SniffedMedia.Invalid -> {
                payload.file.delete()
                throw java.io.IOException(sniffed.reason)
            }
            is Storage.SniffedMedia.Image -> return true to sniffed.ext
            is Storage.SniffedMedia.Video -> return false to sniffed.ext
            is Storage.SniffedMedia.Audio -> { /* lanjut cek Content-Type / hint */ }
            null -> {}
        }
        val ct = payload.contentType.orEmpty().substringBefore(';').trim().lowercase()
        if (ct.startsWith("image/")) {
            val mimeExt = when (ct) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/heic", "image/heif" -> "heic"
                "image/avif" -> "avif"
                "image/gif" -> "gif"
                else -> "jpg"
            }
            return true to mimeExt
        }
        if (ct.startsWith("video/")) {
            val vidExt = defaultExt.takeIf { it.isNotBlank() && !Storage.isImageExtension(it) } ?: "mp4"
            return false to vidExt
        }
        val urlIsPhoto = isImageMediaUrl(url, defaultIsPhoto)
        val urlExt = if (urlIsPhoto) {
            inferImageExtension(url)
        } else {
            defaultExt.takeIf { it.isNotBlank() && !Storage.isImageExtension(it) } ?: "mp4"
        }
        return urlIsPhoto to urlExt
    }

    class WifiRequiredPauseException : Exception("Dijeda — menunggu Wi-Fi…")

    fun executeMediaDownload(
        context: Context,
        platform: String,
        postId: String,
        mediaUrlsRaw: String,
        audioSrc: String?,
        author: String,
        isStory: Boolean,
        isPhotoMedia: Boolean,
        ext: String,
        timestamp: Long,
        downloadAudioAlso: Boolean,
        cookie: String?,
        mediaCookies: String?,
        referer: String? = null,
        caption: String? = null,
        publishedTracker: MutableList<PublishedMediaItem>? = null,
        activeTempFileNames: MutableSet<String> = DownloadWorker.activeTempFileNames,
        shouldStop: () -> Boolean = { false },
        shouldPauseForWifi: () -> Boolean = { false },
        muxAudioWithVideo: Boolean = false,
        customUserAgent: String? = null,
    ): DownloadOutcome {
        val tmpDir = File(context.getExternalFilesDir(null), "tmp").apply { mkdirs() }
        val subFolder = if (isStory) Storage.STORY_DIR else Storage.POST_DIR
        val targetDir = "${Storage.APP_DIR}/$subFolder/$author"
        val paths = mutableListOf<String>()
        val publishedItems = publishedTracker ?: mutableListOf()

        val mediaUrls = MediaUrlUtil.dedupeMediaUrls(mediaUrlsRaw.split("\n").filter { it.isNotBlank() })
        if (mediaUrls.isEmpty()) throw Exception("Daftar URL media kosong")
        val hasAudio = downloadAudioAlso && !audioSrc.isNullOrBlank()
        val needsMuxAudio = muxAudioWithVideo && !audioSrc.isNullOrBlank()
        val totalFiles = mediaUrls.size + if (needsMuxAudio || hasAudio) 1 else 0
        var currentFileIndex = 0
        var publishedMuxAudio = false

        mediaUrls.forEachIndexed { idx, u ->
            if (shouldStop()) throw kotlinx.coroutines.CancellationException("Unduhan dibatalkan")
            currentFileIndex++
            val fileNum = currentFileIndex
            val initialIsPhoto = isImageMediaUrl(u, isPhotoMedia)
            val tmpPrefix = if (initialIsPhoto) "tmp_img" else "tmp_vid"
            val looksLikeHls = !initialIsPhoto && (
                u.substringBefore('?').lowercase().endsWith(".m3u8") ||
                    u.contains(".m3u8", ignoreCase = true)
                )
            var payload = if (looksLikeHls) {
                val mp4File = downloadHlsVodToMp4(
                    tmpDir = tmpDir,
                    base = "${tmpPrefix}_hls_${System.currentTimeMillis()}-$idx",
                    masterOrMediaUrl = u,
                    referer = referer,
                    mediaCookies = mediaCookies,
                    shouldStop = shouldStop,
                ) { read, total ->
                    DownloadProgressHolder.update(DownloadProgress(postId, fileNum, totalFiles, read, total))
                }
                DownloadedPayload(mp4File, "video/mp4")
            } else {
                downloadTo(
                    tmpDir = tmpDir,
                    base = "${tmpPrefix}_${System.currentTimeMillis()}-$idx",
                    url = u,
                    cookie = cookie,
                    mediaCookies = mediaCookies,
                    referer = referer,
                    customUserAgent = customUserAgent,
                    activeTempFileNames = activeTempFileNames,
                    shouldStop = shouldStop,
                    shouldPauseForWifi = shouldPauseForWifi,
                ) { read, total ->
                    DownloadProgressHolder.update(DownloadProgress(postId, fileNum, totalFiles, read, total))
                }
            }
            if (!looksLikeHls && payloadLooksLikeHlsPlaylist(payload)) {
                payload.file.delete()
                val mp4File = downloadHlsVodToMp4(
                    tmpDir = tmpDir,
                    base = "${tmpPrefix}_hls_${System.currentTimeMillis()}-$idx",
                    masterOrMediaUrl = u,
                    referer = referer,
                    mediaCookies = mediaCookies,
                    shouldStop = shouldStop,
                ) { read, total ->
                    DownloadProgressHolder.update(DownloadProgress(postId, fileNum, totalFiles, read, total))
                }
                payload = DownloadedPayload(mp4File, "video/mp4")
            }
            if (needsMuxAudio && !initialIsPhoto && !looksLikeHls) {
                currentFileIndex++
                val audioFileNum = currentFileIndex
                val audioPayload = downloadTo(
                    tmpDir = tmpDir,
                    base = "${tmpPrefix}_mux_audio_${System.currentTimeMillis()}-$idx",
                    url = audioSrc!!,
                    cookie = cookie,
                    mediaCookies = mediaCookies,
                    referer = referer,
                    customUserAgent = customUserAgent,
                    activeTempFileNames = activeTempFileNames,
                    shouldStop = shouldStop,
                    shouldPauseForWifi = shouldPauseForWifi,
                ) { read, total ->
                    DownloadProgressHolder.update(DownloadProgress(postId, audioFileNum, totalFiles, read, total))
                }
                try {
                    DownloadProgressHolder.update(
                        DownloadProgress(postId, audioFileNum, totalFiles, -1L, -1L, stage = "Menggabungkan audio & video…"),
                    )
                    val mergedMp4 = File(tmpDir, "${tmpPrefix}_muxed_${System.currentTimeMillis()}-$idx.mp4")
                    val remuxed = DashToMp4Remuxer.remuxToMp4(payload.file, audioPayload.file, mergedMp4)
                    payload.file.delete()
                    if (remuxed == null || !remuxed.exists() || remuxed.length() <= 0L) {
                        mergedMp4.delete()
                        throw java.io.IOException("Gagal menggabungkan trek video & audio menjadi MP4")
                    }
                    payload = DownloadedPayload(remuxed, "video/mp4")
                    if (hasAudio && !publishedMuxAudio) {
                        runCatching {
                            lateinit var audioDisplayName: String
                            val pubAudio = synchronized(Storage.filePublishLock) {
                                audioDisplayName = Storage.resolveUniqueFileName(
                                    context, platform, if (isStory) "story" else "post", author,
                                    timestamp, "m4a", suffix = "audio", caption = caption,
                                )
                                Storage.publishAudio(context, audioPayload.file, targetDir, audioDisplayName)
                            }
                            if (pubAudio != null) {
                                publishedItems.add(PublishedMediaItem(pubAudio, audioDisplayName, Storage.mimeFor("m4a")))
                                paths.add(pubAudio.toString())
                                paths.add(audioDisplayName)
                            }
                        }
                        publishedMuxAudio = true
                    }
                } finally {
                    audioPayload.file.delete()
                }
            }
            val (itemIsPhoto, itemExt) = try {
                detectMediaTypeFromPayload(payload, u, initialIsPhoto, ext)
            } catch (e: Exception) {
                payload.file.delete()
                throw e
            }
            try {
                lateinit var displayName: String
                val published = synchronized(Storage.filePublishLock) {
                    displayName = Storage.resolveUniqueFileName(
                        context,
                        platform,
                        if (isStory) "story" else "post",
                        author,
                        timestamp,
                        itemExt,
                        index = if (mediaUrls.size > 1) idx + 1 else null,
                        caption = caption,
                    )
                    if (itemIsPhoto) {
                        Storage.publishImage(context, payload.file, targetDir, displayName)
                    } else {
                        Storage.publish(context, payload.file, targetDir, displayName, Storage.mimeFor(itemExt))
                    }
                }
                if (published != null) {
                    val mime = Storage.mimeFor(itemExt).let {
                        if (itemIsPhoto && !it.startsWith("image/")) "image/jpeg" else it
                    }
                    publishedItems.add(PublishedMediaItem(published, displayName, mime))
                }
                paths.add(published?.toString() ?: "")
                paths.add(displayName)
            } finally {
                payload.file.delete()
            }
        }

        if (hasAudio && !publishedMuxAudio && !shouldStop()) {
            currentFileIndex++
            val fileNum = currentFileIndex
            runCatching {
                val payload = downloadTo(
                    tmpDir = tmpDir,
                    base = "tmp_audio_opt_${System.currentTimeMillis()}",
                    url = audioSrc!!,
                    cookie = cookie,
                    mediaCookies = mediaCookies,
                    referer = referer,
                    customUserAgent = customUserAgent,
                    activeTempFileNames = activeTempFileNames,
                    shouldStop = shouldStop,
                ) { read, total ->
                    DownloadProgressHolder.update(DownloadProgress(postId, fileNum, totalFiles, read, total))
                }
                try {
                    lateinit var audioDisplayName: String
                    val pubAudio = synchronized(Storage.filePublishLock) {
                        audioDisplayName = Storage.resolveUniqueFileName(
                            context, platform, if (isStory) "story" else "post", author,
                            timestamp, "m4a", suffix = "audio", caption = caption,
                        )
                        Storage.publishAudio(context, payload.file, targetDir, audioDisplayName)
                    }
                    if (pubAudio != null) {
                        publishedItems.add(PublishedMediaItem(pubAudio, audioDisplayName, Storage.mimeFor("m4a")))
                        paths.add(pubAudio.toString())
                        paths.add(audioDisplayName)
                    }
                } finally {
                    payload.file.delete()
                }
            }
        }

        return DownloadOutcome(
            joinedPaths = paths.filter { it.isNotBlank() }.joinToString("\n"),
            publishedItems = publishedItems,
        )
    }

    private fun payloadLooksLikeHlsPlaylist(payload: DownloadedPayload): Boolean {
        val ct = payload.contentType.orEmpty().lowercase()
        if (ct.contains("mpegurl")) return true
        if (!payload.file.exists() || payload.file.length() > 2L * 1024L * 1024L) return false
        val head = ByteArray(16)
        val n = runCatching { payload.file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n <= 0) return false
        return String(head, 0, n, Charsets.ISO_8859_1).trimStart().startsWith("#EXTM3U", ignoreCase = true)
    }

    private fun fetchBytesOrText(
        url: String,
        referer: String?,
        mediaCookies: String?,
    ): ByteArray {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", Http.UA_WEB)
        referer?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Referer", it) }
        mediaCookies?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Cookie", it) }
        Http.downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
            check(resp.isSuccessful) { "HTTP ${resp.code} saat mengunduh segmen" }
            return resp.body?.bytes() ?: throw java.io.IOException("Respons segmen kosong")
        }
    }

    private fun parseHexIv16(rawHex: String?, sequenceNumber: Long): ByteArray {
        val clean = rawHex?.trim()?.removePrefix("0x")?.removePrefix("0X").orEmpty()
        if (clean.length == 32) {
            val out = ByteArray(16)
            for (i in 0 until 16) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
        val iv = ByteArray(16)
        var seq = sequenceNumber
        for (i in 15 downTo 8) {
            iv[i] = (seq and 0xFFL).toByte()
            seq = seq ushr 8
        }
        return iv
    }

    private fun downloadHlsVodToMp4(
        tmpDir: File,
        base: String,
        masterOrMediaUrl: String,
        referer: String?,
        mediaCookies: String?,
        shouldStop: () -> Boolean,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ): File {
        var currentUrl = masterOrMediaUrl
        var body = String(fetchBytesOrText(currentUrl, referer, mediaCookies), Charsets.UTF_8)
        for (hop in 0 until 2) {
            if (!body.contains("#EXT-X-STREAM-INF")) break
            val variantRef = HlsPlaylistParser.pickVariant(body, "ASLI")
            currentUrl = TextCodec.resolveUri(currentUrl, variantRef)
            val baseQuery = masterOrMediaUrl.substringAfter('?', "")
            if (baseQuery.isNotBlank() && !currentUrl.contains('?')) {
                currentUrl = "$currentUrl?$baseQuery"
            }
            body = String(fetchBytesOrText(currentUrl, referer, mediaCookies), Charsets.UTF_8)
        }

        val parsed = HlsPlaylistParser.ingestMediaPlaylist(currentUrl, body)
        if (parsed.segments.isEmpty()) throw java.io.IOException("Playlist media kosong")

        var aesKeyBytes: ByteArray? = null
        var aesIvHex: String? = null
        val keyLine = body.lines().firstOrNull { it.trim().startsWith("#EXT-X-KEY:") }
        if (keyLine != null && keyLine.contains("METHOD=AES-128", ignoreCase = true)) {
            val keyUri = Regex("""URI="([^"]+)"""").find(keyLine)?.groupValues?.getOrNull(1)
            aesIvHex = Regex("""IV=(0x[0-9a-fA-F]+)""", RegexOption.IGNORE_CASE).find(keyLine)?.groupValues?.getOrNull(1)
            if (!keyUri.isNullOrBlank()) {
                val resolvedKey = TextCodec.resolveUri(currentUrl, keyUri)
                aesKeyBytes = fetchBytesOrText(resolvedKey, referer, mediaCookies)
            }
        }

        val rawTs = File(tmpDir, "$base.hlsraw")
        val outMp4 = File(tmpDir, "$base.mp4")
        var totalRead = 0L
        var isFmp4 = parsed.mapUri != null
        try {
            java.io.FileOutputStream(rawTs, false).use { out ->
                parsed.mapUri?.let { mapRef ->
                    val mapUrl = HlsPlaylistParser.resolveSegmentUri(currentUrl, mapRef)
                    val initBytes = fetchBytesOrText(mapUrl, referer, mediaCookies)
                    out.write(initBytes)
                    totalRead += initBytes.size
                }
                for (seg in parsed.segments) {
                    if (shouldStop()) throw kotlinx.coroutines.CancellationException("Unduhan dibatalkan")
                    val segUrl = HlsPlaylistParser.resolveSegmentUri(currentUrl, seg.uri)
                    var segBytes: ByteArray? = null
                    var lastErr: Exception? = null
                    for (attempt in 1..3) {
                        try {
                            segBytes = fetchBytesOrText(segUrl, referer, mediaCookies)
                            break
                        } catch (e: Exception) {
                            lastErr = e
                            if (attempt < 3) Thread.sleep(750L * attempt)
                        }
                    }
                    val chunk = segBytes ?: throw (lastErr ?: java.io.IOException("Segmen gagal diunduh"))
                    val payloadBytes = if (aesKeyBytes != null) {
                        val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
                        cipher.init(
                            javax.crypto.Cipher.DECRYPT_MODE,
                            javax.crypto.spec.SecretKeySpec(aesKeyBytes, "AES"),
                            javax.crypto.spec.IvParameterSpec(parseHexIv16(aesIvHex, seg.sequenceNumber)),
                        )
                        cipher.doFinal(chunk)
                    } else chunk
                    if (!isFmp4 && totalRead == 0L && payloadBytes.size >= 8) {
                        if (payloadBytes[4] == 'f'.code.toByte() && payloadBytes[5] == 't'.code.toByte() &&
                            payloadBytes[6] == 'y'.code.toByte() && payloadBytes[7] == 'p'.code.toByte()
                        ) {
                            isFmp4 = true
                        }
                    }
                    out.write(payloadBytes)
                    totalRead += payloadBytes.size
                    onProgress(totalRead, -1L)
                }
                out.flush()
            }
            if (isFmp4) {
                if (outMp4.exists()) outMp4.delete()
                check(rawTs.renameTo(outMp4) || run { rawTs.copyTo(outMp4, overwrite = true); true }) {
                    "Gagal menyiapkan berkas MP4"
                }
                return outMp4
            }
            val remuxed = TsRemuxer.remuxToMp4(rawTs, outMp4)
                ?: throw java.io.IOException("Gagal mengonversi aliran segmen ke MP4")
            return remuxed
        } finally {
            rawTs.delete()
        }
    }

    /** Unduh dengan dukungan resume, Content-Type, dan callback progres byte. */
    private fun downloadTo(
        tmpDir: File,
        base: String,
        url: String,
        cookie: String? = null,
        mediaCookies: String? = null,
        referer: String? = null,
        customUserAgent: String? = null,
        activeTempFileNames: MutableSet<String> = DownloadWorker.activeTempFileNames,
        shouldStop: () -> Boolean = { false },
        shouldPauseForWifi: () -> Boolean = { false },
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): DownloadedPayload {
        val target = File(tmpDir, Storage.sanitize(base) + ".part")
        activeTempFileNames.add(target.name)
        var startFrom = if (target.exists()) target.length() else 0L
        var detectedContentType: String? = null
        val maxAttempts = 5
        var attempt = 0
        val cookieHeader = cookie?.let { if (it.contains("=")) it else "sessionid=$it; sessionid_ss=$it" }

        val parsedHost = runCatching { Uri.parse(url).host.orEmpty().lowercase() }.getOrDefault("")
        val isTikTokDomain = parsedHost == "tiktok.com" || parsedHost.endsWith(".tiktok.com")
        val isTikTokExternalCdn = parsedHost.contains("tiktokcdn.com") ||
            parsedHost.contains("byteoversea.com") || parsedHost.contains("ibytedtos.com") || parsedHost.contains("musical.ly")
        val isTwitterCdn = parsedHost.endsWith("twimg.com") || parsedHost == "x.com" ||
            parsedHost.endsWith(".x.com") || parsedHost.endsWith("twitter.com")
        val isIgCdn = InstagramResolver.isInstagramCdnHost(parsedHost) || InstagramResolver.isInstagramHost(parsedHost)
        val isWebappPrime = parsedHost.contains("webapp") && isTikTokDomain
        val effectiveCookies = when {
            isTwitterCdn || isTikTokExternalCdn || isIgCdn -> null
            isWebappPrime -> mediaCookies?.takeIf { it.isNotBlank() }
            isTikTokDomain -> Http.mergeCookies(cookieHeader, mediaCookies).takeIf { it.isNotBlank() }
            else -> mediaCookies?.takeIf { it.isNotBlank() }
        }
        val refererHeader = when {
            !referer.isNullOrBlank() -> referer
            isTikTokDomain || isTikTokExternalCdn -> "https://www.tiktok.com/"
            isIgCdn -> "https://www.instagram.com/"
            parsedHost == "x.com" || parsedHost.endsWith(".x.com") || parsedHost.endsWith("twitter.com") -> "https://x.com/"
            else -> null
        }
        val chromeAndroidUa = "Mozilla/5.0 (Linux; Android 13; Redmi 9T) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        try {
            var lastWifiCheckAt = 0L
            while (true) {
                if (shouldStop()) {
                    target.delete()
                    throw kotlinx.coroutines.CancellationException("Unduhan dibatalkan")
                }
                if (shouldPauseForWifi()) {
                    throw WifiRequiredPauseException()
                }
                attempt++
                if (attempt > maxAttempts) {
                    target.delete()
                    throw Exception("Unduhan gagal setelah $maxAttempts percobaan: $url")
                }
                val ua = customUserAgent?.takeIf { it.isNotBlank() }
                    ?: if (attempt % 2 == 1) Http.UA_MOBILE else chromeAndroidUa
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                    .apply {
                        refererHeader?.let { header("Referer", it) }
                        if (!effectiveCookies.isNullOrBlank()) {
                            header("Cookie", effectiveCookies)
                        }
                        if (startFrom > 0L) {
                            header("Range", "bytes=$startFrom-")
                        }
                    }
                val req = reqBuilder.build()
                try {
                    Http.downloadClient.newCall(req).execute().use { resp ->
                        resp.header("Content-Type")?.takeIf { it.isNotBlank() }?.let {
                            detectedContentType = it
                        }
                        if (resp.code == 416) {
                            return DownloadedPayload(target, detectedContentType)
                        }
                        check(resp.isSuccessful) { "HTTP ${resp.code} saat mengunduh media" }
                        val body = resp.body ?: throw Exception("Respons kosong saat mengunduh")
                        val appending = resp.code == 206 && startFrom > 0
                        if (!appending) {
                            startFrom = 0
                            target.delete()
                        }
                        val total = body.contentLength()
                        val totalExpected = if (total > 0L) startFrom + total else -1L
                        var readTotal = startFrom
                        var lastReportAt = 0L
                        onProgress(readTotal, totalExpected)
                        val out = java.io.FileOutputStream(target, appending)
                        try {
                            val source = body.byteStream()
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                if (shouldStop()) {
                                    throw kotlinx.coroutines.CancellationException("Unduhan dibatalkan")
                                }
                                val nowWifi = System.currentTimeMillis()
                                if (nowWifi - lastWifiCheckAt >= 1500L) {
                                    lastWifiCheckAt = nowWifi
                                    if (shouldPauseForWifi()) {
                                        throw WifiRequiredPauseException()
                                    }
                                }
                                val n = source.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                readTotal += n
                                val now = System.currentTimeMillis()
                                if (now - lastReportAt >= 80L) {
                                    lastReportAt = now
                                    onProgress(readTotal, totalExpected)
                                }
                            }
                            out.flush()
                            onProgress(readTotal, if (totalExpected > 0L) totalExpected else readTotal)
                        } finally {
                            out.close()
                        }
                    }
                    return DownloadedPayload(target, detectedContentType)
                } catch (e: WifiRequiredPauseException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    target.delete()
                    throw e
                } catch (e: Exception) {
                    if (e is IllegalStateException && e.message?.contains("403") == true && attempt < maxAttempts) {
                        android.util.Log.w(LOG_TAG, "HTTP 403 untuk $url (attempt $attempt), berganti UA dan mencoba kembali...")
                    } else if (e is java.io.IOException) {
                        startFrom = target.length()
                    }
                    if (attempt >= maxAttempts) {
                        target.delete()
                        throw e
                    }
                    Thread.sleep(1500L * attempt)
                }
            }
        } finally {
            activeTempFileNames.remove(target.name)
        }
    }
}

object Network {
    fun isOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun isUnmetered(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}
