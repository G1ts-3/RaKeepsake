package id.rakeepsake.work

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import id.rakeepsake.RaApp
import id.rakeepsake.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Mengelola inisialisasi native (Python/QuickJS/FFmpeg/yt-dlp) serta pembaruan berkala kanal NIGHTLY. */
object YtdlpRuntime {
    private const val TAG = "RaYtdlp"
    private const val PERIODIC_WORK_NAME = "ytdlp-nightly-update"
    private val initMutex = Mutex()
    private val updateMutex = Mutex()
    @Volatile private var initialized = false

    data class UpdateResult(
        val updated: Boolean,
        val upToDate: Boolean,
        val version: String,
        val message: String,
    )

    suspend fun ensureInitialized(context: Context) {
        if (initialized) return
        val appCtx = context.applicationContext
        initMutex.withLock {
            if (initialized) return@withLock
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(appCtx)
                FFmpeg.getInstance().init(appCtx)
                initialized = true
            }
        }
    }

    suspend fun installedVersion(context: Context): String {
        val appCtx = context.applicationContext
        val stored = YoutubeDL.getInstance().versionName(appCtx)
            ?: YoutubeDL.getInstance().version(appCtx)
        if (!stored.isNullOrBlank()) return stored
        return runCatching {
            ensureInitialized(appCtx)
            withContext(Dispatchers.IO) {
                val req = YoutubeDLRequest(emptyList()).apply { addOption("--version") }
                YoutubeDL.getInstance().execute(req, null, null).out.trim()
            }
        }.getOrDefault("")
    }

    suspend fun updateNightly(context: Context, settings: SettingsStore? = null): UpdateResult {
        val appCtx = context.applicationContext
        return updateMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    ensureInitialized(appCtx)
                    val status = YoutubeDL.getInstance().updateYoutubeDL(appCtx, YoutubeDL.UpdateChannel.NIGHTLY)
                    val ver = installedVersion(appCtx)
                    val now = System.currentTimeMillis()
                    settings?.setYtdlpUpdateInfo(ver, now)
                    when (status) {
                        YoutubeDL.UpdateStatus.DONE -> {
                            Log.i(TAG, "yt-dlp NIGHTLY diperbarui ke: $ver")
                            UpdateResult(
                                updated = true,
                                upToDate = false,
                                version = ver,
                                message = if (ver.isNotBlank()) "Diperbarui ke $ver (NIGHTLY)" else "Pembaruan NIGHTLY selesai",
                            )
                        }
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE, null -> {
                            Log.i(TAG, "yt-dlp NIGHTLY sudah terbaru: $ver")
                            UpdateResult(
                                updated = false,
                                upToDate = true,
                                version = ver,
                                message = if (ver.isNotBlank()) "Sudah versi NIGHTLY terbaru ($ver)" else "Sudah versi NIGHTLY terbaru",
                            )
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Gagal memperbarui yt-dlp NIGHTLY: ${t.message}", t)
                    UpdateResult(
                        updated = false,
                        upToDate = false,
                        version = YoutubeDL.getInstance().version(appCtx).orEmpty(),
                        message = "Gagal memperbarui: ${t.message ?: t.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun schedulePeriodicNightlyUpdate(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = PeriodicWorkRequestBuilder<YtdlpUpdateWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .addTag(PERIODIC_WORK_NAME)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            req,
        )
    }
}

class YtdlpUpdateWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val settings = (applicationContext as? RaApp)?.container?.settings
        val res = YtdlpRuntime.updateNightly(applicationContext, settings)
        return if (res.updated || res.upToDate) Result.success() else Result.retry()
    }
}
