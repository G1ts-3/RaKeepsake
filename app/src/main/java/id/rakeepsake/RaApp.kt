package id.rakeepsake

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import id.rakeepsake.data.AppContainer
import id.rakeepsake.work.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

class RaApp : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        Notifier.ensureChannels(this)
        id.rakeepsake.shared.net.SharedInstagramResolver.diagLogger = { msg ->
            android.util.Log.d("RaIg", msg)
        }
        id.rakeepsake.work.FailedDownloadRetryCoordinator.startObserving(this, container, appScope)
        id.rakeepsake.work.YtdlpRuntime.schedulePeriodicNightlyUpdate(this)
        appScope.launch {
            runCatching {
                val snap = container.settings.snapshot()
                id.rakeepsake.monitor.LiveStateHolder.seedDismissedIgWarningDigest(snap.dismissedIgWarningDigest)
                kotlinx.coroutines.delay(2_500L)
                id.rakeepsake.work.YtdlpRuntime.ensureInitialized(this@RaApp)
                val staleAfterMs = 24L * 3600L * 1000L
                val now = System.currentTimeMillis()
                if ((snap.ytdlpLastUpdateAt <= 0L || now - snap.ytdlpLastUpdateAt >= staleAfterMs) &&
                    id.rakeepsake.work.Network.isOnline(this@RaApp)
                ) {
                    id.rakeepsake.work.YtdlpRuntime.updateNightly(this@RaApp, container.settings)
                }
            }
        }
    }

    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient {
                id.rakeepsake.net.Http.client.newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val host = req.url.host.lowercase()
                        val isTikTokCdn = host.contains("tiktokcdn") ||
                            host.contains("ibytedtos") ||
                            host.contains("tiktok") ||
                            host.contains("muscdn")
                        val builder = req.newBuilder()
                        if (req.header("User-Agent").isNullOrBlank()) {
                            builder.header("User-Agent", id.rakeepsake.net.Http.UA_WEB)
                        }
                        if (req.header("Accept").isNullOrBlank()) {
                            builder.header("Accept", "image/webp,image/png,image/jpeg,*/*;q=0.8")
                        }
                        if (isTikTokCdn && req.header("Referer").isNullOrBlank()) {
                            builder.header("Referer", "https://www.tiktok.com/")
                        }
                        chain.proceed(builder.build())
                    }
                    .build()
            }
            .allowRgb565(true)
            .crossfade(false)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.15)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "image_cache"))
                    .maxSizeBytes(32L * 1024L * 1024L)
                    .build()
            }
            .build()
}
