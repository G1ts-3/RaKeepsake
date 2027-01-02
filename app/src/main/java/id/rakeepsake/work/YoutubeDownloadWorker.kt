package id.rakeepsake.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

/**
 * Worker unduhan YouTube khusus untuk Android 13 ke bawah (atau fallback latar belakang di Android 14+)
 * yang berjalan sebagai foreground service `dataSync` dan mendukung resume `-c`.
 */
class YoutubeDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val postId = inputData.getString(DownloadWorker.KEY_POST_ID)?.trim().orEmpty()
        val url = inputData.getString(DownloadWorker.KEY_URL)?.trim().orEmpty()
        val author = inputData.getString(DownloadWorker.KEY_AUTHOR)?.trim().orEmpty().ifBlank { "video" }
        val accountId = inputData.getLong(DownloadWorker.KEY_ACCOUNT_ID, 0L)
        val sourceUrl = inputData.getString(DownloadWorker.KEY_SOURCE_URL)?.trim().orEmpty().ifBlank { url }
        val wasRequiresUnmetered = inputData.getBoolean(YoutubeDownloadScheduler.KEY_REQUIRES_UNMETERED, true)
        if (postId.isBlank() || url.isBlank()) return Result.failure()

        val notifId = YoutubeDownloadExecutor.notifIdFor(postId)
        val initialNotif = YoutubeDownloadExecutor.buildOngoingNotification(
            applicationContext,
            postId,
            "Mengunduh media",
            "Menyiapkan unduhan…",
            0,
            true,
        )
        runCatching {
            setForeground(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ForegroundInfo(notifId, initialNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                } else {
                    ForegroundInfo(notifId, initialNotif)
                },
            )
        }

        return try {
            val report = YoutubeDownloadExecutor.executeDownload(
                context = applicationContext,
                postId = postId,
                rawUrl = url,
                authorHint = author,
                accountId = accountId,
                sourceUrlHint = sourceUrl,
                isStopped = { isStopped },
                onNotificationUpdate = { notif ->
                    runCatching {
                        setForegroundAsync(
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                            } else {
                                ForegroundInfo(notifId, notif)
                            },
                        )
                    }
                },
            )
            when (report.outcome) {
                YoutubeDownloadExecutor.ExecOutcome.SUCCESS -> Result.success()
                YoutubeDownloadExecutor.ExecOutcome.RETRY -> {
                    if (report.pausedForWifi && !wasRequiresUnmetered) {
                        YoutubeDownloadScheduler.rescheduleForWifiWait(
                            context = applicationContext,
                            postId = postId,
                            url = url,
                            author = author,
                            accountId = accountId,
                            sourceUrl = sourceUrl,
                        )
                        Result.success()
                    } else {
                        Result.retry()
                    }
                }
                YoutubeDownloadExecutor.ExecOutcome.FAILURE,
                YoutubeDownloadExecutor.ExecOutcome.CANCELLED -> Result.failure()
            }
        } catch (ce: CancellationException) {
            YoutubeDownloadExecutor.interruptActiveProcessOnly(postId)
            throw ce
        }
    }

    companion object {
        const val TAG = "youtube-download"
    }
}
