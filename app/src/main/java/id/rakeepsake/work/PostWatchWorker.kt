package id.rakeepsake.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import id.rakeepsake.RaApp
import id.rakeepsake.data.Account
import id.rakeepsake.data.AppContainer
import id.rakeepsake.data.AppDatabase
import id.rakeepsake.data.Platform
import id.rakeepsake.data.Post
import id.rakeepsake.net.InstagramResolver
import id.rakeepsake.net.PlatformApi
import id.rakeepsake.net.TiktokResolver
import id.rakeepsake.net.TwitterResolver
import id.rakeepsake.shared.net.SharedDirectVideoResolver
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.util.Storage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Pemantau postingan dan story baru TikTok per akun (FR-14): bandingkan id terbaru dengan
 * lastPostId, antrekan DownloadWorker untuk yang baru, perbarui lastPostId.
 */
class PostWatchWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as RaApp).container
        checkAccounts(applicationContext, container)
        return Result.success()
    }

    companion object {
        private val checkMutex = kotlinx.coroutines.sync.Mutex()
        @Volatile
        private var lastCheckFinishedAt = 0L

        suspend fun checkSingleAccount(
            context: Context,
            container: AppContainer,
            account: Account,
            sessionCookie: String? = null,
            twitterCookie: String? = null,
            instagramCookie: String? = null,
        ): Int {
            val isTwitter = account.platform == Platform.TWITTER.name
            val isInstagram = account.platform == Platform.INSTAGRAM.name
            if (!isTwitter && !isInstagram && account.platform != Platform.TIKTOK.name) return 0
            val cookie = if (!isTwitter && !isInstagram) {
                sessionCookie ?: runCatching { container.settings.tiktokSession.first() }.getOrNull()
            } else null
            val twCookie = if (isTwitter) {
                twitterCookie ?: runCatching { container.settings.twitterSession.first() }.getOrNull()
            } else null
            val igCookie = if (isInstagram) {
                instagramCookie ?: runCatching { container.settings.instagramSession.first() }.getOrNull()
            } else null
            val downloadAudioAlso = if (!isTwitter) {
                runCatching { container.settings.audioOnly.first() }.getOrDefault(false)
            } else false
            android.util.Log.d("RaPostWatch", "Memeriksa akun (${account.platform}): ${account.handle}")
            val posts = when {
                isTwitter -> PlatformApi.twitterRecentPosts(account.handle, limit = 12, sessionCookie = twCookie)
                isInstagram -> PlatformApi.instagramRecentPosts(account.handle, limit = 15, sessionCookie = igCookie)
                else -> PlatformApi.tiktokRecentPosts(account.handle, limit = 12, cookie = cookie)
            }
            android.util.Log.d("RaPostWatch", "Akun ${account.handle} dapat ${posts.size} item")
            if (posts.isEmpty()) return 0

            var newCount = 0
            val newest = posts.maxByOrNull { it.createdAt } ?: return 0
            val now = System.currentTimeMillis()
            for (ref in posts) {
                val postId = when {
                    isTwitter -> "tw_${account.handle}_${ref.id}"
                    isInstagram -> "ig_${account.handle}_${ref.id}"
                    else -> "tt_${account.handle}_${ref.id}"
                }
                val exists = container.db.posts().byPostId(postId)
                android.util.Log.d("RaPostWatch", "Post $postId exists=${exists != null} status=${exists?.status} isStory=${ref.isStory} createdAt=${ref.createdAt}")
                if (exists == null) {
                    // Unduh otomatis postingan/story baru yang diunggah dalam 24 jam terakhir atau hari ini
                    val ageMs = now - ref.createdAt
                    val isRecentUpload = ref.createdAt > 0L && (ref.isStory || isSameDay(ref.createdAt, now) || ageMs in -60_000L..(24 * 3600_000L))

                    if (!isRecentUpload) {
                        android.util.Log.d("RaPostWatch", "Abaikan postingan lama (>24 jam): $postId (createdAt=${ref.createdAt}, ageMs=$ageMs)")
                        continue
                    }

                    val hasVideoMedia = ref.mediaUrls.any { u ->
                        val lowerPath = u.substringBefore('?').lowercase()
                        !u.contains("pbs.twimg.com", ignoreCase = true) &&
                            !lowerPath.endsWith(".jpg") &&
                            !lowerPath.endsWith(".jpeg") &&
                            !lowerPath.endsWith(".png") &&
                            !lowerPath.endsWith(".webp") &&
                            !lowerPath.endsWith(".heic") &&
                            (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".mov") || lowerPath.endsWith(".webm") ||
                                u.contains(".mp4", ignoreCase = true) ||
                                u.contains("video.twimg.com", ignoreCase = true))
                    }
                    val isPhotoOnly = ref.isPhoto && !hasVideoMedia
                    val type = when {
                        ref.isStory -> "STORY"
                        isPhotoOnly -> "PHOTO"
                        else -> "VIDEO"
                    }
                    val caption = ref.caption.ifBlank { if (ref.isStory) "Story @${account.handle}" else "Postingan @${account.handle}" }
                    val sourcePageUrl = when {
                        isTwitter -> "https://x.com/${account.handle}/status/${ref.id}"
                        isInstagram && ref.isStory -> "https://www.instagram.com/stories/${account.handle}/${ref.id.removePrefix("story_")}/"
                        isInstagram -> "https://www.instagram.com/p/${ref.id}/"
                        ref.isStory -> "https://www.tiktok.com/@${account.handle}/story/${ref.id}"
                        else -> "https://www.tiktok.com/@${account.handle}/video/${ref.id}"
                    }
                    val canonKey = DownloadDeduplicator.canonicalKeyForResolved(account.platform, ref.id, ref.isStory)
                    val conflict = DownloadDeduplicator.findConflictingDoneOrActive(
                        context = context,
                        db = container.db,
                        excludePostId = postId,
                        canonicalKey = canonKey,
                        candidateUrls = listOf(sourcePageUrl),
                    )
                    if (conflict != null) {
                        android.util.Log.d("RaPostWatch", "Lewati duplikat $postId: sudah ada di ${conflict.postId} (${conflict.status})")
                        continue
                    }
                    val cleanMediaUrls = MediaUrlUtil.dedupeMediaUrls(ref.mediaUrls)
                    container.db.posts().insert(
                        Post(
                            postId = postId,
                            accountId = account.id,
                            type = type,
                            caption = caption.take(200),
                            author = account.handle,
                            remoteCreatedAt = ref.createdAt,
                            status = "QUEUED",
                            sourceUrl = sourcePageUrl,
                        ),
                    )
                    val downloadUrl = if (cleanMediaUrls.isNotEmpty()) {
                        cleanMediaUrls.joinToString("\n")
                    } else {
                        sourcePageUrl
                    }
                    val ext = if (type == "PHOTO" || isPhotoOnly) "jpg" else "mp4"
                    android.util.Log.d("RaPostWatch", "Enqueue download untuk $postId url: $downloadUrl")
                    enqueueDownload(
                        context,
                        postId = postId,
                        url = downloadUrl,
                        author = account.handle,
                        caption = caption,
                        accountId = account.id,
                        type = type,
                        ext = ext,
                        audioUrl = ref.audioUrl,
                        audioOnly = downloadAudioAlso,
                        mediaCookies = ref.mediaCookies,
                        sourceUrl = sourcePageUrl,
                        platform = account.platform,
                        requiresUnmetered = runCatching { container.settings.wifiOnly.first() }.getOrDefault(true),
                    )
                    newCount++
                }
            }
            container.db.accounts().setLastPostId(account.id, newest.id)
            return newCount
        }

        suspend fun checkAccounts(context: Context, container: AppContainer) = coroutineScope {
            if (!checkMutex.tryLock()) {
                android.util.Log.d("RaPostWatch", "checkAccounts dilewati: cek sebelumnya masih berjalan")
                return@coroutineScope
            }
            try {
                if (System.currentTimeMillis() - lastCheckFinishedAt < 10_000L) {
                    android.util.Log.d("RaPostWatch", "checkAccounts dilewati: baru saja berjalan")
                    return@coroutineScope
                }
                val sessionCookie = runCatching { container.settings.tiktokSession.first() }.getOrNull()
                val twCookie = runCatching { container.settings.twitterSession.first() }.getOrNull()
                val igCookie = runCatching { container.settings.instagramSession.first() }.getOrNull()
                android.util.Log.d("RaPostWatch", "checkAccounts dipanggil. Sesi cookie: ${sessionCookie?.take(8)}...")
                val accounts = container.db.accounts().allOnce()
                    .filter {
                        it.watchPosts && (
                            it.platform == Platform.TIKTOK.name ||
                                it.platform == Platform.TWITTER.name ||
                                it.platform == Platform.INSTAGRAM.name
                            )
                    }
                android.util.Log.d("RaPostWatch", "Jumlah akun watchPosts: ${accounts.size}")

                val semaphore = Semaphore(2)
                val jobs = accounts.map { account ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            try {
                                checkSingleAccount(context, container, account, sessionCookie, twCookie, igCookie)
                            } catch (e: Exception) {
                                android.util.Log.w("RaPostWatch", "Gagal cek akun ${account.handle}: ${e.message}", e)
                                0
                            }
                        }
                    }
                }
                jobs.awaitAll()
                val latestIgCookie = runCatching { container.settings.instagramSession.first() }.getOrNull()
                if (latestIgCookie == igCookie) {
                    val savedDigest = runCatching { container.settings.dismissedIgWarningDigest.first() }.getOrNull().orEmpty()
                    id.rakeepsake.monitor.LiveStateHolder.seedDismissedIgWarningDigest(savedDigest)
                    val igWarn = if (!igCookie.isNullOrBlank()) {
                        id.rakeepsake.shared.net.SharedInstagramResolver.lastSessionAuthWarning(igCookie)
                    } else null
                    id.rakeepsake.monitor.LiveStateHolder.setIgSessionWarning(igWarn, forSession = igCookie)
                    val suppressed = id.rakeepsake.monitor.LiveStateHolder.shouldSuppressIgWarning(igCookie)
                    if (!suppressed && igWarn != null && id.rakeepsake.monitor.LiveStateHolder.lastIgWarningNotified != igWarn) {
                        id.rakeepsake.monitor.LiveStateHolder.lastIgWarningNotified = igWarn
                        Notifier.notify(
                            context,
                            Notifier.CH_DOWNLOAD,
                            998,
                            "Session Instagram kedaluwarsa",
                            igWarn,
                            openTab = 4,
                        )
                    }
                }
            } finally {
                lastCheckFinishedAt = System.currentTimeMillis()
                checkMutex.unlock()
            }
        }
        const val KEY_REQUIRES_UNMETERED = "requires_unmetered"

        fun enqueueDownload(
            context: Context,
            postId: String,
            url: String,
            author: String,
            caption: String,
            accountId: Long = 0,
            type: String = "VIDEO",
            ext: String = "mp4",
            audioUrl: String? = null,
            audioOnly: Boolean = false,
            mediaCookies: String? = null,
            sourceUrl: String = "",
            platform: String = Platform.TIKTOK.name,
            replaceExisting: Boolean = false,
            requiresUnmetered: Boolean = true,
        ) {
            val data = Data.Builder()
                .putString(DownloadWorker.KEY_POST_ID, postId)
                .putString(DownloadWorker.KEY_URL, url)
                .putString(DownloadWorker.KEY_AUTHOR, author)
                .putString(DownloadWorker.KEY_CAPTION, caption)
                .putLong(DownloadWorker.KEY_ACCOUNT_ID, accountId)
                .putString(DownloadWorker.KEY_TYPE, type)
                .putString(DownloadWorker.KEY_EXT, ext)
                .putString(DownloadWorker.KEY_PLATFORM, platform)
                .apply {
                    audioUrl?.let { putString(DownloadWorker.KEY_AUDIO_URL, it) }
                    putBoolean(DownloadWorker.KEY_AUDIO_ONLY, audioOnly)
                    if (!mediaCookies.isNullOrBlank()) putString(DownloadWorker.KEY_MEDIA_COOKIES, mediaCookies)
                    if (sourceUrl.isNotBlank()) putString(DownloadWorker.KEY_SOURCE_URL, sourceUrl)
                    putBoolean(KEY_REQUIRES_UNMETERED, requiresUnmetered)
                }
                .build()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (requiresUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(data)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15L, TimeUnit.SECONDS)
                .addTag(DownloadWorker.TAG)
                .build()
            DownloadProgressHolder.onQueued(postId)
            WorkManager.getInstance(context).enqueueUniqueWork(
                "dl-$postId",
                if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun rescheduleForWifiWait(
            context: Context,
            postId: String,
            url: String,
            author: String,
            caption: String,
            accountId: Long,
            type: String,
            ext: String,
            audioUrl: String?,
            audioOnly: Boolean,
            mediaCookies: String?,
            sourceUrl: String,
            platform: String,
        ) {
            val appCtx = context.applicationContext
            CoroutineScope(Dispatchers.IO).launch {
                delay(300L)
                enqueueDownload(
                    context = appCtx,
                    postId = postId,
                    url = url,
                    author = author,
                    caption = caption,
                    accountId = accountId,
                    type = type,
                    ext = ext,
                    audioUrl = audioUrl,
                    audioOnly = audioOnly,
                    mediaCookies = mediaCookies,
                    sourceUrl = sourceUrl,
                    platform = platform,
                    replaceExisting = true,
                    requiresUnmetered = true,
                )
            }
        }

        suspend fun reapplyWifiPolicy(
            context: Context,
            db: id.rakeepsake.data.AppDatabase,
            wifiOnly: Boolean,
        ) {
            val appCtx = context.applicationContext
            val queued = runCatching { db.posts().byStatus("QUEUED") }.getOrDefault(emptyList())
                .filter { !it.postId.startsWith("manual_yt_") && it.sourceUrl.isNotBlank() }
            if (queued.isEmpty()) return
            val audioOnly = runCatching {
                id.rakeepsake.data.SettingsStore(appCtx).audioOnly.first()
            }.getOrDefault(false)
            for (post in queued) {
                val platform = detectPostPlatform(post, post.sourceUrl)
                enqueueDownload(
                    context = appCtx,
                    postId = post.postId,
                    url = post.sourceUrl,
                    author = post.author,
                    caption = post.caption,
                    accountId = post.accountId,
                    type = post.type,
                    ext = if (post.type == "PHOTO") "jpg" else "mp4",
                    audioOnly = audioOnly && platform != Platform.TWITTER.name,
                    sourceUrl = post.sourceUrl,
                    platform = platform,
                    replaceExisting = true,
                    requiresUnmetered = wifiOnly,
                )
            }
        }

        data class RetryCandidate(
            val post: Post,
            val url: String,
            val platform: String,
        )

        data class FailedRetryPlan(
            val retryable: List<RetryCandidate>,
            val skippedCount: Int,
        )

        data class RetryAllResult(
            val totalFailed: Int,
            val queuedCount: Int,
            val skippedCount: Int,
        )

        fun resolvePostShareUrl(post: Post): String {
            val canonicalStored = MediaUrlUtil.canonicalizePostUrl(post.sourceUrl).ifBlank { post.sourceUrl.trim() }
            if (canonicalStored.isNotBlank() && (
                TiktokResolver.isTiktokUrl(canonicalStored) ||
                    TwitterResolver.isTwitterUrl(canonicalStored) ||
                    InstagramResolver.isInstagramUrl(canonicalStored) ||
                    YoutubeUrlHelper.isYoutubeUrl(canonicalStored) ||
                    SharedDirectVideoResolver.isSupportedUrl(canonicalStored)
                )
            ) {
                return canonicalStored
            }
            val isTwitterPost = post.postId.startsWith("tw_") || post.postId.startsWith("manual_tw_")
            val isInstagramPost = post.postId.startsWith("ig_") || post.postId.startsWith("manual_ig_")
            val isYoutubePost = post.postId.startsWith("yt_") || post.postId.startsWith("manual_yt_")
            val rawTwId = post.postId.removePrefix("tw_${post.author}_")
            val rawIgId = post.postId.removePrefix("ig_${post.author}_")
            val rawYtId = post.postId.removePrefix("yt_${post.author}_").removePrefix("yt_")
            val rawTtId = post.postId.removePrefix("tt_${post.author}_")
            val isStory = !isTwitterPost && !isYoutubePost && (post.type == "STORY" || post.caption.contains("story", ignoreCase = true))
            return when {
                TwitterResolver.isTwitterUrl(post.caption) -> TwitterResolver.extractUrl(post.caption)
                InstagramResolver.isInstagramUrl(post.caption) -> InstagramResolver.extractUrl(post.caption)
                YoutubeUrlHelper.isYoutubeUrl(post.caption) -> YoutubeUrlHelper.extractUrl(post.caption)
                TiktokResolver.isTiktokUrl(post.caption) -> TiktokResolver.extractUrl(post.caption)
                SharedDirectVideoResolver.isSupportedUrl(post.caption) -> SharedDirectVideoResolver.extractUrl(post.caption)
                isTwitterPost && !post.postId.startsWith("manual_") && rawTwId.all { it.isDigit() } && rawTwId.isNotBlank() ->
                    "https://x.com/${post.author}/status/$rawTwId"
                isInstagramPost && !post.postId.startsWith("manual_") && rawIgId != post.postId && rawIgId.startsWith("story_") ->
                    "https://www.instagram.com/stories/${post.author}/${rawIgId.removePrefix("story_")}/"
                isInstagramPost && !post.postId.startsWith("manual_") && rawIgId != post.postId && rawIgId.isNotBlank() ->
                    "https://www.instagram.com/p/$rawIgId/"
                isYoutubePost && !post.postId.startsWith("manual_") && rawYtId.length == 11 ->
                    YoutubeUrlHelper.canonicalVideoUrl(rawYtId)
                !post.postId.startsWith("manual_") && rawTtId.all { it.isDigit() } && rawTtId.isNotBlank() ->
                    if (isStory) "https://www.tiktok.com/@${post.author}/story/$rawTtId"
                    else "https://www.tiktok.com/@${post.author}/video/$rawTtId"
                else -> canonicalStored
            }
        }

        fun detectPostPlatform(post: Post, resolvedUrl: String = post.sourceUrl): String = when {
            post.postId.startsWith("tw_") ||
                post.postId.startsWith("manual_tw_") ||
                TwitterResolver.isTwitterUrl(post.sourceUrl) ||
                TwitterResolver.isTwitterUrl(resolvedUrl) -> Platform.TWITTER.name
            post.postId.startsWith("ig_") ||
                post.postId.startsWith("manual_ig_") ||
                InstagramResolver.isInstagramUrl(post.sourceUrl) ||
                InstagramResolver.isInstagramUrl(resolvedUrl) -> Platform.INSTAGRAM.name
            post.postId.startsWith("yt_") ||
                post.postId.startsWith("manual_yt_") ||
                YoutubeUrlHelper.isYoutubeUrl(post.sourceUrl) ||
                YoutubeUrlHelper.isYoutubeUrl(resolvedUrl) -> YoutubeUrlHelper.PLATFORM_NAME
            post.postId.startsWith("ext_") ||
                post.postId.startsWith("manual_ext_") ||
                SharedDirectVideoResolver.isSupportedUrl(post.sourceUrl) ||
                SharedDirectVideoResolver.isSupportedUrl(resolvedUrl) -> SharedDirectVideoResolver.PLATFORM_NAME
            else -> Platform.TIKTOK.name
        }

        fun buildFailedRetryPlan(posts: List<Post>): FailedRetryPlan {
            val failed = posts.filter { it.status == "FAILED" }
            val retryable = ArrayList<RetryCandidate>(failed.size)
            var skipped = 0
            for (post in failed) {
                val url = resolvePostShareUrl(post)
                if (url.isBlank()) {
                    skipped++
                } else {
                    retryable.add(RetryCandidate(post, url, detectPostPlatform(post, url)))
                }
            }
            return FailedRetryPlan(retryable, skipped)
        }

        internal fun isPermanentPostFailureMessage(error: String?): Boolean {
            val msg = error.orEmpty().lowercase()
            return msg.contains("watermark") ||
                msg.contains("hanya versi") ||
                msg.contains("tidak didukung") ||
                msg.contains("tautan tidak") ||
                msg.contains("video is unavailable") ||
                msg.contains("video unavailable") ||
                msg.contains("private video") ||
                msg.contains("has been removed") ||
                msg.contains("dibatalkan oleh pengguna") ||
                msg.contains("ruang penyimpanan tidak cukup")
        }

        internal fun filterAutoRetryCandidates(
            plan: FailedRetryPlan,
            attemptCounts: Map<String, Int>,
            maxAutoAttempts: Int = FailedDownloadRetryCoordinator.MAX_AUTO_RETRY_ATTEMPTS_PER_POST,
        ): List<RetryCandidate> = plan.retryable.filter { cand ->
            !isPermanentPostFailureMessage(cand.post.error) &&
                (attemptCounts[cand.post.postId] ?: 0) < maxAutoAttempts
        }

        internal fun enqueueRetryCandidate(
            context: Context,
            candidate: RetryCandidate,
            audioOnly: Boolean,
            requiresUnmetered: Boolean = true,
            preferUidtJob: Boolean = false,
        ) {
            val post = candidate.post
            if (candidate.platform == YoutubeUrlHelper.PLATFORM_NAME) {
                YoutubeDownloadScheduler.enqueue(
                    context = context,
                    postId = post.postId,
                    url = candidate.url,
                    author = post.author,
                    accountId = post.accountId,
                    sourceUrl = candidate.url,
                    replaceExisting = true,
                    requiresUnmetered = requiresUnmetered,
                    preferUidtJob = preferUidtJob,
                )
                return
            }
            enqueueDownload(
                context = context,
                postId = post.postId,
                url = candidate.url,
                author = post.author,
                caption = post.caption,
                accountId = post.accountId,
                type = post.type,
                ext = if (post.type == "PHOTO") "jpg" else "mp4",
                audioOnly = audioOnly && candidate.platform != Platform.TWITTER.name,
                sourceUrl = candidate.url,
                platform = candidate.platform,
                replaceExisting = true,
                requiresUnmetered = requiresUnmetered,
            )
        }

        suspend fun retryFailedPost(
            context: Context,
            db: AppDatabase,
            post: Post,
            audioOnly: Boolean,
        ): Boolean {
            val url = resolvePostShareUrl(post)
            if (url.isBlank()) return false
            val candidate = RetryCandidate(post, url, detectPostPlatform(post, url))
            FailedDownloadRetryCoordinator.resetAttempts(listOf(post.postId))
            db.posts().requeueForRetry(listOf(post.postId))
            enqueueRetryCandidate(context, candidate, audioOnly, preferUidtJob = true)
            return true
        }

        suspend fun retryAllFailedPosts(
            context: Context,
            db: AppDatabase,
            audioOnly: Boolean,
        ): RetryAllResult {
            val failed = db.posts().byStatus("FAILED")
            if (failed.isEmpty()) return RetryAllResult(0, 0, 0)
            val plan = buildFailedRetryPlan(failed)
            val ids = plan.retryable.map { it.post.postId }
            FailedDownloadRetryCoordinator.resetAttempts(ids)
            ids.chunked(200).forEach { batch ->
                db.posts().requeueForRetry(batch)
            }
            for (candidate in plan.retryable) {
                enqueueRetryCandidate(context, candidate, audioOnly, preferUidtJob = true)
            }
            return RetryAllResult(
                totalFailed = failed.size,
                queuedCount = plan.retryable.size,
                skippedCount = plan.skippedCount,
            )
        }

        fun isSameDay(time1: Long, time2: Long): Boolean {
            if (time1 <= 0L || time2 <= 0L) return false
            val c1 = java.util.Calendar.getInstance().apply { timeInMillis = time1 }
            val c2 = java.util.Calendar.getInstance().apply { timeInMillis = time2 }
            return c1.get(java.util.Calendar.ERA) == c2.get(java.util.Calendar.ERA) &&
                   c1.get(java.util.Calendar.YEAR) == c2.get(java.util.Calendar.YEAR) &&
                   c1.get(java.util.Calendar.DAY_OF_YEAR) == c2.get(java.util.Calendar.DAY_OF_YEAR)
        }

        fun isSameHour(time1: Long, time2: Long): Boolean {
            if (time1 <= 0L || time2 <= 0L) return false
            val c1 = java.util.Calendar.getInstance().apply { timeInMillis = time1 }
            val c2 = java.util.Calendar.getInstance().apply { timeInMillis = time2 }
            return isSameDay(time1, time2) &&
                   c1.get(java.util.Calendar.HOUR_OF_DAY) == c2.get(java.util.Calendar.HOUR_OF_DAY)
        }
    }
}

/**
 * Menjadwalkan percobaan ulang otomatis setiap 30 detik apabila terdapat unduhan postingan/story berstatus `FAILED`.
 * Mengamati `failedPostsCountFlow` sehingga 0% pemakaian CPU saat tidak ada unduhan gagal, dan ikut dipicu oleh
 * [id.rakeepsake.monitor.LiveMonitorService] agar tetap berjalan stabil meski pengguna berada di luar aplikasi.
 */
object FailedDownloadRetryCoordinator {
    const val AUTO_RETRY_INTERVAL_MS = 30_000L
    const val MAX_AUTO_RETRY_ATTEMPTS_PER_POST = 15

    private val retryMutex = Mutex()
    private val attemptsByPostId = ConcurrentHashMap<String, Int>()
    @Volatile private var observingStarted = false
    @Volatile private var lastRetryAtMs = 0L

    fun startObserving(context: Context, container: AppContainer, scope: CoroutineScope) {
        if (observingStarted) return
        synchronized(this) {
            if (observingStarted) return
            observingStarted = true
        }
        val appCtx = context.applicationContext
        scope.launch(Dispatchers.IO) {
            container.failedPostsCountFlow.collectLatest { failedCount ->
                if (failedCount <= 0) {
                    pruneResolvedAttempts(container)
                    return@collectLatest
                }
                while (currentCoroutineContext().isActive) {
                    delay(AUTO_RETRY_INTERVAL_MS)
                    runRetryPassIfEligible(appCtx, container)
                }
            }
        }
    }

    fun resetAttempts(postIds: Collection<String>? = null) {
        if (postIds == null) attemptsByPostId.clear()
        else postIds.forEach { attemptsByPostId.remove(it) }
    }

    private suspend fun pruneResolvedAttempts(container: AppContainer) {
        if (attemptsByPostId.isEmpty()) return
        val postsById = runCatching { container.db.posts().allOnce().associateBy { it.postId } }
            .getOrNull() ?: return
        for (pid in attemptsByPostId.keys.toList()) {
            val status = postsById[pid]?.status
            if (status == null || status == "DONE" || status == "DELETED") {
                attemptsByPostId.remove(pid)
            }
        }
    }

    suspend fun runRetryPassIfEligible(context: Context, container: AppContainer): Int {
        if (!retryMutex.tryLock()) return 0
        try {
            val now = System.currentTimeMillis()
            if (now - lastRetryAtMs < AUTO_RETRY_INTERVAL_MS - 3_000L) return 0

            val failed = container.db.posts().byStatus("FAILED")
            if (failed.isEmpty()) {
                pruneResolvedAttempts(container)
                return 0
            }
            if (!Network.isOnline(context)) return 0

            val wifiOnly = runCatching { container.settings.wifiOnly.first() }.getOrDefault(true)
            if (wifiOnly && !Network.isUnmetered(context)) return 0

            val minFreeMb = runCatching { container.settings.minFreeMb.first() }.getOrDefault(500)
            if (Storage.freeBytes() < minFreeMb * 1024L * 1024L) return 0

            val plan = PostWatchWorker.buildFailedRetryPlan(failed)
            val eligible = PostWatchWorker.filterAutoRetryCandidates(plan, attemptsByPostId)
            if (eligible.isEmpty()) return 0

            val audioOnly = runCatching { container.settings.audioOnly.first() }.getOrDefault(false)
            val ids = eligible.map { it.post.postId }
            ids.chunked(200).forEach { batch ->
                container.db.posts().requeueForRetry(batch)
            }
            for (candidate in eligible) {
                val pid = candidate.post.postId
                attemptsByPostId[pid] = (attemptsByPostId[pid] ?: 0) + 1
                PostWatchWorker.enqueueRetryCandidate(
                    context = context,
                    candidate = candidate,
                    audioOnly = audioOnly,
                    requiresUnmetered = wifiOnly,
                )
            }
            lastRetryAtMs = now
            android.util.Log.i("RaAutoRetry", "Auto-retry 30s menjadwalkan ulang ${eligible.size} unduhan gagal")
            return eligible.size
        } finally {
            retryMutex.unlock()
        }
    }
}
