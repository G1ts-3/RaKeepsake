package id.rakeepsake.work

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

/**
 * Penjadwal unduhan YouTube terpisah:
 * - Android 14+ (API 34+): memprioritaskan User-Initiated Data Transfer Job (`JobService`).
 * - Android 13 ke bawah (atau fallback latar belakang): menjalankan `YoutubeDownloadWorker` (`dataSync` FGS).
 */
object YoutubeDownloadScheduler {
    private const val TAG = "RaYtScheduler"
    const val KEY_REQUIRES_UNMETERED = "requires_unmetered"
    private const val JOB_ID_BASE = 840_000
    private const val DEFAULT_ESTIMATED_DOWNLOAD_BYTES = 100L * 1024L * 1024L

    fun uniqueWorkName(postId: String): String = "ytdl-$postId"

    fun jobIdFor(postId: String): Int = JOB_ID_BASE + (postId.hashCode() and 0x7FFF)

    fun enqueue(
        context: Context,
        postId: String,
        url: String,
        author: String = "video",
        accountId: Long = 0L,
        sourceUrl: String = url,
        replaceExisting: Boolean = false,
        requiresUnmetered: Boolean = true,
        preferUidtJob: Boolean = true,
    ) {
        val appCtx = context.applicationContext
        DownloadProgressHolder.onQueued(postId)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && preferUidtJob) {
            val scheduled = tryScheduleUidtJob(
                context = appCtx,
                postId = postId,
                url = url,
                author = author,
                accountId = accountId,
                sourceUrl = sourceUrl,
                replaceExisting = replaceExisting,
                requiresUnmetered = requiresUnmetered,
            )
            if (scheduled) return
        }

        enqueueWorker(
            context = appCtx,
            postId = postId,
            url = url,
            author = author,
            accountId = accountId,
            sourceUrl = sourceUrl,
            replaceExisting = replaceExisting,
            requiresUnmetered = requiresUnmetered,
        )
    }

    private fun tryScheduleUidtJob(
        context: Context,
        postId: String,
        url: String,
        author: String,
        accountId: Long,
        sourceUrl: String,
        replaceExisting: Boolean,
        requiresUnmetered: Boolean,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
        val jobId = jobIdFor(postId)
        if (!replaceExisting && js.getPendingJob(jobId) != null) {
            return true
        }
        val extras = PersistableBundle().apply {
            putString(YoutubeDownloadJobService.KEY_POST_ID, postId)
            putString(YoutubeDownloadJobService.KEY_URL, url)
            putString(YoutubeDownloadJobService.KEY_AUTHOR, author)
            putLong(YoutubeDownloadJobService.KEY_ACCOUNT_ID, accountId)
            putString(YoutubeDownloadJobService.KEY_SOURCE_URL, sourceUrl)
            putInt(KEY_REQUIRES_UNMETERED, if (requiresUnmetered) 1 else 0)
        }
        val netType = if (requiresUnmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
        val jobInfo = JobInfo.Builder(jobId, ComponentName(context, YoutubeDownloadJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetworkType(netType)
            .setEstimatedNetworkBytes(DEFAULT_ESTIMATED_DOWNLOAD_BYTES, 0L)
            .setExtras(extras)
            .build()
        return try {
            val res = js.schedule(jobInfo)
            val ok = res == JobScheduler.RESULT_SUCCESS
            Log.i(TAG, "UIDT Job schedule [$postId] jobId=$jobId ok=$ok res=$res")
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "UIDT Job fallback ke YoutubeDownloadWorker untuk $postId: ${t.message}")
            false
        }
    }

    private fun enqueueWorker(
        context: Context,
        postId: String,
        url: String,
        author: String,
        accountId: Long,
        sourceUrl: String,
        replaceExisting: Boolean,
        requiresUnmetered: Boolean,
    ) {
        val data = Data.Builder()
            .putString(DownloadWorker.KEY_POST_ID, postId)
            .putString(DownloadWorker.KEY_URL, url)
            .putString(DownloadWorker.KEY_AUTHOR, author)
            .putLong(DownloadWorker.KEY_ACCOUNT_ID, accountId)
            .putString(DownloadWorker.KEY_SOURCE_URL, sourceUrl)
            .putString(DownloadWorker.KEY_PLATFORM, YoutubeUrlHelper.PLATFORM_NAME)
            .putBoolean(KEY_REQUIRES_UNMETERED, requiresUnmetered)
            .build()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (requiresUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .build()
        val req = OneTimeWorkRequestBuilder<YoutubeDownloadWorker>()
            .setInputData(data)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 15L, TimeUnit.SECONDS)
            .addTag(YoutubeDownloadWorker.TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            uniqueWorkName(postId),
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            req,
        )
        Log.i(TAG, "YoutubeDownloadWorker enqueued [$postId]")
    }

    fun isActiveOrScheduled(context: Context, postId: String): Boolean {
        val appCtx = context.applicationContext
        val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        if (js != null) {
            val job = runCatching { js.getPendingJob(jobIdFor(postId)) }.getOrNull()
            if (job != null && job.extras.getString(YoutubeDownloadJobService.KEY_POST_ID) == postId) {
                return true
            }
        }
        return runCatching {
            val infos = WorkManager.getInstance(appCtx).getWorkInfosForUniqueWork(uniqueWorkName(postId)).get()
            infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        }.getOrDefault(false)
    }

    fun rescheduleForWifiWait(
        context: Context,
        postId: String,
        url: String,
        author: String,
        accountId: Long,
        sourceUrl: String,
    ) {
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            kotlinx.coroutines.delay(300L)
            enqueue(
                context = appCtx,
                postId = postId,
                url = url,
                author = author,
                accountId = accountId,
                sourceUrl = sourceUrl,
                replaceExisting = true,
                requiresUnmetered = true,
            )
        }
    }

    suspend fun onWifiPolicyChanged(
        context: Context,
        db: id.rakeepsake.data.AppDatabase,
        wifiOnly: Boolean,
    ) {
        val appCtx = context.applicationContext
        val allPosts = runCatching { db.posts().allOnce() }.getOrDefault(emptyList())
        val queuedYt = allPosts.filter { p ->
            p.status == "QUEUED" && p.postId.startsWith("manual_yt_") && p.sourceUrl.isNotBlank()
        }
        for (post in queuedYt) {
            enqueue(
                context = appCtx,
                postId = post.postId,
                url = post.sourceUrl,
                author = post.author.ifBlank { "video" },
                accountId = post.accountId,
                sourceUrl = post.sourceUrl,
                replaceExisting = true,
                requiresUnmetered = wifiOnly,
            )
        }
        PostWatchWorker.reapplyWifiPolicy(appCtx, db, wifiOnly)
    }

    fun cancel(context: Context, postId: String) {
        val appCtx = context.applicationContext
        val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        runCatching { js?.cancel(jobIdFor(postId)) }
        runCatching { WorkManager.getInstance(appCtx).cancelUniqueWork(uniqueWorkName(postId)) }
        CoroutineScope(Dispatchers.IO).launch {
            YoutubeDownloadExecutor.cancelByUser(appCtx, postId)
        }
    }
}
