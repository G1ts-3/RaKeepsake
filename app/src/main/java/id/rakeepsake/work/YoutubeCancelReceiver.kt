package id.rakeepsake.work

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Menangani tombol Batalkan pada notifikasi unduhan YouTube (JobService & Worker). */
class YoutubeCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_CANCEL) return
        val postId = intent.getStringExtra(EXTRA_POST_ID)?.trim().orEmpty()
        if (postId.isBlank()) return
        val pending = goAsync()
        val appCtx = context.applicationContext
        Thread {
            try {
                YoutubeDownloadScheduler.cancel(appCtx, postId)
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }

    companion object {
        const val ACTION_CANCEL = "id.rakeepsake.action.CANCEL_YOUTUBE_DOWNLOAD"
        const val EXTRA_POST_ID = "post_id"
    }
}
