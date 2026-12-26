package id.rakeepsake.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import id.rakeepsake.RaApp
import id.rakeepsake.data.Platform
import id.rakeepsake.data.Post
import id.rakeepsake.monitor.LiveStateHolder
import id.rakeepsake.net.InstagramResolver
import id.rakeepsake.net.PlatformApi
import id.rakeepsake.net.TiktokResolver
import id.rakeepsake.net.TwitterResolver
import id.rakeepsake.shared.net.SharedPlatformApi
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.util.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@Immutable
data class MediaBulkState(
    val platform: Platform,
    val handle: String,
    val accountId: Long = 0L,
    val phase: Phase = Phase.SCANNING,
    val pagesScanned: Int = 0,
    val discoveredCount: Int = 0,
    val downloadedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val currentCaption: String = "",
    val error: String? = null,
) {
    enum class Phase {
        SCANNING,
        DOWNLOADING,
        PAUSED_WIFI,
        COMPLETED,
        CANCELLED,
        FAILED,
    }

    val isActive: Boolean
        get() = phase == Phase.SCANNING || phase == Phase.DOWNLOADING || phase == Phase.PAUSED_WIFI
}

/** Menyimpan progres pengarsipan semua postingan (X, TikTok, Instagram) secara real-time untuk UI. */
object MediaBulkProgressHolder {
    private val cancelFlags = ConcurrentHashMap<String, Boolean>()
    private val _state = MutableStateFlow<MediaBulkState?>(null)
    val state: StateFlow<MediaBulkState?> = _state.asStateFlow()

    private fun key(platform: Platform, handle: String): String =
        "${platform.name}:${handle.removePrefix("@").trim().lowercase()}"

    internal fun clearCancel(platform: Platform, handle: String) {
        cancelFlags.remove(key(platform, handle))
    }

    fun requestCancel(platform: Platform, handle: String) {
        cancelFlags[key(platform, handle)] = true
        val cur = _state.value
        if (cur != null && cur.platform == platform && cur.handle.equals(handle, ignoreCase = true) && cur.isActive) {
            _state.value = cur.copy(
                phase = MediaBulkState.Phase.CANCELLED,
                currentCaption = "Menghentikan proses…",
            )
        }
    }

    internal fun isCancelRequested(platform: Platform, handle: String): Boolean =
        cancelFlags[key(platform, handle)] == true

    internal fun update(next: MediaBulkState) {
        _state.value = next
    }

    fun dismissIfFinished() {
        val cur = _state.value ?: return
        if (!cur.isActive) {
            _state.value = null
        }
    }
}

/**
 * Worker terpadu untuk memindai dan mengunduh SELURUH postingan foto, video, Reels, & Story aktif
 * milik sebuah akun (X/Twitter, TikTok, Instagram) halaman demi halaman dalam satu pekerjaan WorkManager.
 */
class PlatformArchiveWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    private class WifiRequiredException : Exception("Menunggu koneksi Wi-Fi.")
    private class StorageLowException(minMb: Int) : Exception("Ruang penyimpanan kurang dari $minMb MB.")

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val platRaw = inputData.getString(KEY_PLATFORM)?.trim().orEmpty().ifBlank { Platform.TWITTER.name }
        val platform = runCatching { Platform.valueOf(platRaw.uppercase()) }.getOrDefault(Platform.TWITTER)
        if (!SharedPlatformApi.supportsBulkArchive(platform)) return@withContext Result.failure()

        val rawHandle = inputData.getString(KEY_HANDLE)?.removePrefix("@")?.trim().orEmpty()
        if (rawHandle.isBlank()) return@withContext Result.failure()
        val accountIdInput = inputData.getLong(KEY_ACCOUNT_ID, 0L)
        val platShort = SharedPlatformApi.bulkPlatformShortName(platform)

        val container = (applicationContext as RaApp).container
        val db = container.db
        val settings = container.settings

        MediaBulkProgressHolder.clearCancel(platform, rawHandle)

        val resolvedAccountId = if (accountIdInput > 0L) accountIdInput else {
            db.accounts().byPlatformAndHandle(platform.name, rawHandle)?.id ?: 0L
        }
        val ttCookie = runCatching { settings.tiktokSession.first() }.getOrNull()
        val twCookie = runCatching { settings.twitterSession.first() }.getOrNull()
        val igCookie = runCatching { settings.instagramSession.first() }.getOrNull()
        val relayUrl = runCatching { settings.relayUrl.first() }.getOrDefault("")
        val downloadAudioAlso = if (platform != Platform.TWITTER) {
            runCatching { settings.audioOnly.first() }.getOrDefault(false)
        } else false
        val minFreeMb = runCatching { settings.minFreeMb.first() }.getOrDefault(500)
        val minFreeBytes = minFreeMb * 1024L * 1024L

        val notifId = NOTIF_ID_BASE + ("${platform.name}:${rawHandle.lowercase()}".hashCode() and 0x1FF)
        runCatching {
            setForeground(buildForegroundInfo(notifId, platShort, rawHandle, "Memindai semua postingan $platShort @$rawHandle…"))
        }

        if (runCatching { settings.wifiOnly.first() }.getOrDefault(false) && !Network.isUnmetered(applicationContext)) {
            MediaBulkProgressHolder.update(
                MediaBulkState(
                    platform = platform,
                    handle = rawHandle,
                    accountId = resolvedAccountId,
                    phase = MediaBulkState.Phase.PAUSED_WIFI,
                    currentCaption = "Menunggu Wi-Fi untuk memulai unduhan semua $platShort.",
                ),
            )
            return@withContext Result.retry()
        }

        if (Storage.freeBytes() < minFreeBytes) {
            val err = "Ruang penyimpanan kurang dari $minFreeMb MB."
            MediaBulkProgressHolder.update(
                MediaBulkState(
                    platform = platform,
                    handle = rawHandle,
                    accountId = resolvedAccountId,
                    phase = MediaBulkState.Phase.FAILED,
                    error = err,
                ),
            )
            return@withContext Result.failure()
        }

        var pagesScanned = 0
        var discoveredCount = 0
        var downloadedCount = 0
        var skippedCount = 0
        var failedCount = 0
        var newestId: String? = null
        var newestCreatedAt = -1L
        var lastNotifUpdateAt = 0L

        fun publishState(phase: MediaBulkState.Phase, caption: String = "", error: String? = null) {
            MediaBulkProgressHolder.update(
                MediaBulkState(
                    platform = platform,
                    handle = rawHandle,
                    accountId = resolvedAccountId,
                    phase = phase,
                    pagesScanned = pagesScanned,
                    discoveredCount = discoveredCount,
                    downloadedCount = downloadedCount,
                    skippedCount = skippedCount,
                    failedCount = failedCount,
                    currentCaption = caption,
                    error = error,
                ),
            )
            if (phase == MediaBulkState.Phase.DOWNLOADING || phase == MediaBulkState.Phase.SCANNING) {
                val now = System.currentTimeMillis()
                if (now - lastNotifUpdateAt >= 600L) {
                    lastNotifUpdateAt = now
                    val line = "$downloadedCount diunduh · $skippedCount ada · Hal. $pagesScanned"
                    runCatching { setForegroundAsync(buildForegroundInfo(notifId, platShort, rawHandle, line)) }
                }
            }
        }

        fun checkCancelled(): Boolean = isStopped || MediaBulkProgressHolder.isCancelRequested(platform, rawHandle)

        publishState(MediaBulkState.Phase.SCANNING, "Memuat indeks arsip & memeriksa postingan $platShort…")

        val postIndex = DownloadDeduplicator.buildExistingPostIndex(applicationContext, db)

        try {
            val summary = PlatformApi.allMediaPostsPaged(
                platform = platform,
                handle = rawHandle,
                tiktokCookie = ttCookie,
                twitterCookie = twCookie,
                instagramCookie = igCookie,
                relayUrl = relayUrl,
                shouldStop = ::checkCancelled,
            ) { pageIndex, posts, _ ->
                pagesScanned = pageIndex
                discoveredCount += posts.size
                publishState(
                    MediaBulkState.Phase.DOWNLOADING,
                    "Halaman $pageIndex · ditemukan ${posts.size} media",
                )

                for (ref in posts) {
                    if (checkCancelled()) break
                    if (ref.createdAt > newestCreatedAt) {
                        newestCreatedAt = ref.createdAt
                        newestId = ref.id
                    }

                    val postId = buildPostId(platform, rawHandle, ref.id)
                    val canonKey = DownloadDeduplicator.canonicalKeyForResolved(platform.name, ref.id, ref.isStory)
                    val sourcePageUrl = DownloadDeduplicator.buildCanonicalPageUrl(platform.name, rawHandle, ref.id, ref.isStory)

                    if (postIndex.isDoneOrActive(canonKey, sourcePageUrl)) {
                        skippedCount++
                        publishState(
                            MediaBulkState.Phase.DOWNLOADING,
                            "Melewati yang sudah tersimpan ($skippedCount ada)",
                        )
                        continue
                    }

                    val wifiOnlyNow = runCatching { settings.wifiOnly.first() }.getOrDefault(false)
                    if (wifiOnlyNow && !Network.isUnmetered(applicationContext)) {
                        throw WifiRequiredException()
                    }
                    if (Storage.freeBytes() < minFreeBytes) {
                        throw StorageLowException(minFreeMb)
                    }

                    val isPhotoOnly = ref.isPhoto && !hasVideoMediaUrl(ref.mediaUrls)
                    val type = when {
                        ref.isStory -> "STORY"
                        isPhotoOnly -> "PHOTO"
                        else -> "VIDEO"
                    }
                    val caption = ref.caption.ifBlank {
                        if (ref.isStory) "Story @$rawHandle" else "Postingan @$rawHandle"
                    }
                    val cleanMediaUrls = MediaUrlUtil.dedupeMediaUrls(ref.mediaUrls)
                    val initialExt = if (isPhotoOnly) "jpg" else "mp4"

                    val existingRow = postIndex.existingRow(postId) ?: db.posts().byPostId(postId)
                    if (existingRow == null) {
                        val rowId = db.posts().insert(
                            Post(
                                postId = postId,
                                accountId = resolvedAccountId,
                                type = type,
                                caption = caption.take(200),
                                author = rawHandle,
                                remoteCreatedAt = ref.createdAt,
                                status = "DOWNLOADING",
                                sourceUrl = sourcePageUrl,
                            ),
                        )
                        if (rowId == -1L) {
                            db.posts().setStatus(postId, "DOWNLOADING")
                            db.posts().updateResolvedMeta(postId, resolvedAccountId, type, caption.take(200), rawHandle, sourcePageUrl)
                        }
                    } else {
                        db.posts().updateResult(postId, "DOWNLOADING", null, "", existingRow.downloadedAt)
                        db.posts().updateResolvedMeta(postId, resolvedAccountId, type, caption.take(200), rawHandle, sourcePageUrl)
                    }

                    publishState(MediaBulkState.Phase.DOWNLOADING, caption.take(80))

                    val publishedSoFar = mutableListOf<MediaDownloadExecutor.PublishedMediaItem>()
                    try {
                        val outcome = downloadWithFallback(
                            platform = platform,
                            postId = postId,
                            accountId = resolvedAccountId,
                            author = rawHandle,
                            caption = caption,
                            sourcePageUrl = sourcePageUrl,
                            ref = ref,
                            cleanMediaUrls = cleanMediaUrls,
                            initialIsPhoto = isPhotoOnly,
                            initialExt = initialExt,
                            timestamp = ref.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                            downloadAudioAlso = downloadAudioAlso,
                            ttCookie = ttCookie,
                            twCookie = twCookie,
                            igCookie = igCookie,
                            relayUrl = relayUrl,
                            publishedSoFar = publishedSoFar,
                            db = db,
                            shouldStop = ::checkCancelled,
                        )
                        db.posts().updateResult(postId, "DONE", null, outcome.joinedPaths, System.currentTimeMillis())
                        MediaDownloadExecutor.enqueuePublishedForCloud(applicationContext, outcome.publishedItems)
                        postIndex.markDone(canonKey, sourcePageUrl)
                        downloadedCount++
                        if (downloadedCount % 4 == 0) {
                            container.refreshLibrary()
                        }
                    } catch (ce: CancellationException) {
                        if (publishedSoFar.isNotEmpty()) {
                            val stale = publishedSoFar.joinToString("\n") { it.uri.toString() }
                            runCatching { Storage.deletePostMediaFiles(applicationContext, stale) }
                        }
                        db.posts().updateResult(postId, "FAILED", "Dibatalkan", "", System.currentTimeMillis())
                        throw ce
                    } catch (e: Exception) {
                        if (publishedSoFar.isNotEmpty()) {
                            val stale = publishedSoFar.joinToString("\n") { it.uri.toString() }
                            runCatching { Storage.deletePostMediaFiles(applicationContext, stale) }
                        }
                        val msg = e.message ?: e.javaClass.simpleName
                        android.util.Log.w(LOG_TAG, "Gagal unduh ${platform.name} post $postId: $msg")
                        db.posts().updateResult(postId, "FAILED", msg, "", System.currentTimeMillis())
                        failedCount++
                    } finally {
                        DownloadProgressHolder.finish(postId)
                    }
                }
            }

            if (resolvedAccountId > 0L && newestId != null) {
                runCatching { db.accounts().setLastPostId(resolvedAccountId, newestId!!) }
            }
            container.refreshLibrary()

            if (checkCancelled()) {
                val msg = "Dihentikan: $downloadedCount diunduh, $skippedCount sudah ada."
                publishState(MediaBulkState.Phase.CANCELLED, msg)
                Notifier.notify(applicationContext, Notifier.CH_DOWNLOAD, notifId, "Arsip $platShort @$rawHandle dihentikan", msg, openTab = 0)
                return@withContext Result.success()
            }

            val finishMsg = buildString {
                append("$downloadedCount diunduh")
                if (skippedCount > 0) append(" · $skippedCount sudah ada")
                if (failedCount > 0) append(" · $failedCount gagal")
                summary.partialError?.let { append("\n$it") }
            }
            publishState(MediaBulkState.Phase.COMPLETED, finishMsg)
            Notifier.notify(
                applicationContext,
                Notifier.CH_DOWNLOAD,
                notifId,
                "Arsip $platShort @$rawHandle selesai",
                finishMsg,
                openTab = 0,
            )
            Result.success()
        } catch (_: CancellationException) {
            container.refreshLibrary()
            val msg = "Dihentikan: $downloadedCount diunduh, $skippedCount sudah ada."
            publishState(MediaBulkState.Phase.CANCELLED, msg)
            Notifier.notify(applicationContext, Notifier.CH_DOWNLOAD, notifId, "Arsip $platShort @$rawHandle dihentikan", msg, openTab = 0)
            Result.success()
        } catch (w: WifiRequiredException) {
            container.refreshLibrary()
            publishState(
                MediaBulkState.Phase.PAUSED_WIFI,
                "Menunggu Wi-Fi ($downloadedCount sudah tersimpan)…",
                w.message,
            )
            Result.retry()
        } catch (s: StorageLowException) {
            container.refreshLibrary()
            val msg = "${s.message} ($downloadedCount berhasil diunduh sebelum berhenti)"
            publishState(MediaBulkState.Phase.FAILED, msg, msg)
            Notifier.notify(applicationContext, Notifier.CH_DOWNLOAD, notifId, "Arsip $platShort @$rawHandle berhenti", msg, openTab = 0)
            Result.failure()
        } catch (e: Exception) {
            container.refreshLibrary()
            val msg = e.message ?: "Gagal mengunduh semua postingan $platShort."
            android.util.Log.w(LOG_TAG, "PlatformArchiveWorker gagal ${platform.name} @$rawHandle: $msg", e)
            publishState(MediaBulkState.Phase.FAILED, msg, msg)
            Notifier.notify(applicationContext, Notifier.CH_DOWNLOAD, notifId, "Arsip $platShort @$rawHandle gagal", msg, openTab = 0)
            Result.failure()
        } finally {
            runCatching {
                Storage.cleanupStaleTempDownloads(
                    applicationContext,
                    excludeFileNames = DownloadWorker.activeTempFileNames.toSet(),
                )
            }
        }
    }

    private suspend fun resolveForPlatform(
        platform: Platform,
        sourcePageUrl: String,
        ttCookie: String?,
        twCookie: String?,
        igCookie: String?,
        relayUrl: String,
    ) = when (platform) {
        Platform.TWITTER -> TwitterResolver.resolve(sourcePageUrl, twCookie)
        Platform.INSTAGRAM -> try {
            InstagramResolver.resolve(sourcePageUrl, igCookie)
        } catch (e: Exception) {
            if (!igCookie.isNullOrBlank()) {
                InstagramResolver.lastSessionAuthWarning(igCookie)?.let { warn ->
                    LiveStateHolder.setIgSessionWarning(warn, forSession = igCookie)
                }
            }
            throw e
        }
        else -> TiktokResolver.resolve(sourcePageUrl, relayUrl, ttCookie)
    }

    private suspend fun downloadWithFallback(
        platform: Platform,
        postId: String,
        accountId: Long,
        author: String,
        caption: String,
        sourcePageUrl: String,
        ref: PlatformApi.PostRef,
        cleanMediaUrls: List<String>,
        initialIsPhoto: Boolean,
        initialExt: String,
        timestamp: Long,
        downloadAudioAlso: Boolean,
        ttCookie: String?,
        twCookie: String?,
        igCookie: String?,
        relayUrl: String,
        publishedSoFar: MutableList<MediaDownloadExecutor.PublishedMediaItem>,
        db: id.rakeepsake.data.AppDatabase,
        shouldStop: () -> Boolean,
    ): MediaDownloadExecutor.DownloadOutcome {
        val platformCookie = when (platform) {
            Platform.TWITTER -> null
            Platform.INSTAGRAM -> igCookie
            else -> ttCookie
        }
        if (cleanMediaUrls.isNotEmpty()) {
            try {
                return MediaDownloadExecutor.executeMediaDownload(
                    context = applicationContext,
                    platform = platform.name,
                    postId = postId,
                    mediaUrlsRaw = cleanMediaUrls.joinToString("\n"),
                    audioSrc = ref.audioUrl,
                    author = author,
                    isStory = ref.isStory,
                    isPhotoMedia = initialIsPhoto,
                    ext = initialExt,
                    timestamp = timestamp,
                    downloadAudioAlso = downloadAudioAlso,
                    cookie = platformCookie,
                    mediaCookies = ref.mediaCookies,
                    caption = caption,
                    publishedTracker = publishedSoFar,
                    activeTempFileNames = DownloadWorker.activeTempFileNames,
                    shouldStop = shouldStop,
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (publishedSoFar.isNotEmpty()) {
                    val stale = publishedSoFar.joinToString("\n") { it.uri.toString() }
                    runCatching { Storage.deletePostMediaFiles(applicationContext, stale) }
                    publishedSoFar.clear()
                }
            }
        }

        val resolved = resolveForPlatform(platform, sourcePageUrl, ttCookie, twCookie, igCookie, relayUrl)
        val resolvedUrls = MediaUrlUtil.dedupeMediaUrls(resolved.mediaUrls)
        if (resolvedUrls.isEmpty()) throw IllegalStateException("Daftar URL media kosong")
        val nextAuthor = resolved.author.ifBlank { author }
        val nextExt = resolved.extension.lowercase().ifBlank { "mp4" }
        val nextIsStory = ref.isStory || resolved.via.startsWith("story", ignoreCase = true)
        val nextPhoto = Storage.isImageExtension(nextExt)
        val nextType = when {
            nextIsStory -> "STORY"
            nextPhoto -> "PHOTO"
            else -> "VIDEO"
        }
        db.posts().updateResolvedMeta(
            postId = postId,
            accountId = accountId,
            type = nextType,
            caption = resolved.caption.ifBlank { caption }.take(200),
            author = nextAuthor,
            sourceUrl = sourcePageUrl,
        )
        return MediaDownloadExecutor.executeMediaDownload(
            context = applicationContext,
            platform = platform.name,
            postId = postId,
            mediaUrlsRaw = resolvedUrls.joinToString("\n"),
            audioSrc = resolved.audioUrl ?: ref.audioUrl,
            author = nextAuthor,
            isStory = nextIsStory,
            isPhotoMedia = nextPhoto,
            ext = nextExt,
            timestamp = timestamp,
            downloadAudioAlso = downloadAudioAlso,
            cookie = platformCookie,
            mediaCookies = resolved.mediaCookies ?: ref.mediaCookies,
            caption = resolved.caption.ifBlank { caption },
            publishedTracker = publishedSoFar,
            activeTempFileNames = DownloadWorker.activeTempFileNames,
            shouldStop = shouldStop,
        )
    }

    private fun buildPostId(platform: Platform, handle: String, refId: String): String = when (platform) {
        Platform.TWITTER -> "tw_${handle}_$refId"
        Platform.INSTAGRAM -> "ig_${handle}_$refId"
        else -> "tt_${handle}_$refId"
    }

    private fun hasVideoMediaUrl(urls: List<String>): Boolean = urls.any { u ->
        val lowerPath = u.substringBefore('?').lowercase()
        !u.contains("pbs.twimg.com", ignoreCase = true) &&
            !Storage.isImageExtension(lowerPath.substringAfterLast('.', "")) &&
            (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".mov") ||
                lowerPath.endsWith(".webm") || lowerPath.endsWith(".m3u8") ||
                u.contains(".mp4", ignoreCase = true) ||
                u.contains("video.twimg.com", ignoreCase = true))
    }

    private fun buildForegroundInfo(
        notifId: Int,
        platformShort: String,
        handle: String,
        subtitle: String,
    ): ForegroundInfo {
        val notif = NotificationCompat.Builder(applicationContext, Notifier.CH_MONITOR)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Arsip $platformShort @$handle")
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }

    companion object {
        const val KEY_PLATFORM = "platform"
        const val KEY_HANDLE = "handle"
        const val KEY_ACCOUNT_ID = "account_id"
        private const val NOTIF_ID_BASE = 700
        private const val LOG_TAG = "RaPlatformArchive"

        fun uniqueWorkName(platform: Platform, handle: String): String =
            "media-archive-${platform.name.lowercase()}-${handle.removePrefix("@").trim().lowercase()}"

        fun enqueue(context: Context, platform: Platform, handle: String, accountId: Long = 0L) {
            if (!SharedPlatformApi.supportsBulkArchive(platform)) return
            val clean = handle.removePrefix("@").trim()
            if (clean.isBlank()) return
            MediaBulkProgressHolder.clearCancel(platform, clean)
            val data = Data.Builder()
                .putString(KEY_PLATFORM, platform.name)
                .putString(KEY_HANDLE, clean)
                .putLong(KEY_ACCOUNT_ID, accountId)
                .build()
            val req = OneTimeWorkRequestBuilder<PlatformArchiveWorker>()
                .setInputData(data)
                .addTag(DownloadWorker.TAG)
                .addTag("media-archive")
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueWorkName(platform, clean),
                ExistingWorkPolicy.KEEP,
                req,
            )
        }

        fun cancel(context: Context, platform: Platform, handle: String) {
            val clean = handle.removePrefix("@").trim()
            if (clean.isBlank()) return
            MediaBulkProgressHolder.requestCancel(platform, clean)
            WorkManager.getInstance(context.applicationContext).cancelUniqueWork(uniqueWorkName(platform, clean))
        }
    }
}
