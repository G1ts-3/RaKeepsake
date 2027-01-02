package id.rakeepsake.work

import android.annotation.SuppressLint
import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 14+ (API 34+) User-Initiated Data Transfer (UIDT) JobService untuk unduhan video besar,
 * lengkap dengan notifikasi progres + tombol Batalkan dan resume `-c` ketika terputus.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class YoutubeDownloadJobService : JobService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<Int, Pair<String, Job>>()
    private val stopRequested = ConcurrentHashMap.newKeySet<Int>()

    @SuppressLint("NewApi")
    override fun onStartJob(params: JobParameters): Boolean {
        val extras = params.extras
        val postId = extras.getString(KEY_POST_ID).orEmpty()
        val url = extras.getString(KEY_URL).orEmpty()
        val author = extras.getString(KEY_AUTHOR).orEmpty().ifBlank { "video" }
        val accountId = extras.getLong(KEY_ACCOUNT_ID, 0L)
        val sourceUrl = extras.getString(KEY_SOURCE_URL).orEmpty().ifBlank { url }
        val wasRequiresUnmetered = extras.getInt(YoutubeDownloadScheduler.KEY_REQUIRES_UNMETERED, 1) != 0
        if (postId.isBlank() || url.isBlank()) {
            return false
        }

        val jobId = params.jobId
        stopRequested.remove(jobId)
        val notifId = YoutubeDownloadExecutor.notifIdFor(postId)
        val initialNotif = YoutubeDownloadExecutor.buildOngoingNotification(
            applicationContext,
            postId,
            "Mengunduh media",
            "Menyiapkan transfer data…",
            0,
            true,
        )
        runCatching {
            setNotification(
                params,
                notifId,
                initialNotif,
                JobService.JOB_END_NOTIFICATION_POLICY_REMOVE,
            )
        }

        val job = serviceScope.launch {
            var reschedule = false
            try {
                val report = YoutubeDownloadExecutor.executeDownload(
                    context = applicationContext,
                    postId = postId,
                    rawUrl = url,
                    authorHint = author,
                    accountId = accountId,
                    sourceUrlHint = sourceUrl,
                    isStopped = { jobId in stopRequested },
                    onEstimatedBytesKnown = { estBytes ->
                        if (estBytes > 0L) {
                            runCatching { updateEstimatedNetworkBytes(params, estBytes, 0L) }
                        }
                    },
                    onNotificationUpdate = { notif ->
                        runCatching {
                            setNotification(
                                params,
                                notifId,
                                notif,
                                JobService.JOB_END_NOTIFICATION_POLICY_REMOVE,
                            )
                        }
                    },
                )
                if (report.pausedForWifi && !wasRequiresUnmetered) {
                    reschedule = false
                    YoutubeDownloadScheduler.rescheduleForWifiWait(
                        context = applicationContext,
                        postId = postId,
                        url = url,
                        author = author,
                        accountId = accountId,
                        sourceUrl = sourceUrl,
                    )
                } else {
                    reschedule = report.outcome == YoutubeDownloadExecutor.ExecOutcome.RETRY
                }
            } catch (t: Throwable) {
                Log.w(TAG, "UIDT Job exception [$postId]: ${t.message}")
                reschedule = true
            } finally {
                activeJobs.remove(jobId)
                stopRequested.remove(jobId)
                runCatching { jobFinished(params, reschedule) }
            }
        }
        activeJobs[jobId] = postId to job
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        stopRequested.add(jobId)
        val entry = activeJobs.remove(jobId)
        if (entry != null) {
            val (postId, job) = entry
            YoutubeDownloadExecutor.interruptActiveProcessOnly(postId)
            job.cancel()
        }
        // Kembalikan true agar JobScheduler melanjutkan kembali setelah jaringan/kendala pulih; file .part tetap utuh.
        return true
    }

    override fun onDestroy() {
        for ((_, pair) in activeJobs) {
            YoutubeDownloadExecutor.interruptActiveProcessOnly(pair.first)
        }
        activeJobs.clear()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RaYtUidtJob"
        const val KEY_POST_ID = "post_id"
        const val KEY_URL = "url"
        const val KEY_AUTHOR = "author"
        const val KEY_ACCOUNT_ID = "account_id"
        const val KEY_SOURCE_URL = "source_url"
    }
}
