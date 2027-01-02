package id.rakeepsake

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import id.rakeepsake.cloud.work.CloudUploadScheduler
import id.rakeepsake.monitor.LiveMonitorService
import id.rakeepsake.shared.ui.SharedLaunchSplashOverlay
import id.rakeepsake.ui.RaKeepsakeTheme
import id.rakeepsake.ui.RaScaffold
import id.rakeepsake.work.DownloadDeduplicator
import id.rakeepsake.work.PostWatchWorker
import id.rakeepsake.work.Scheduling
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val container by lazy { (application as RaApp).container }
    private val appScope by lazy { (application as RaApp).appScope }
    private val scope = CoroutineScope(Dispatchers.Main)
    private var pollJob: Job? = null

    private var pendingLink by mutableStateOf<String?>(null)
    private var startTab by mutableStateOf(2)
    private var tabRequestNonce by mutableStateOf(0)
    private var showLaunchSplash by mutableStateOf(false)

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        var hasDirectLinkLaunch = false
        if (savedInstanceState == null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            hasDirectLinkLaunch = hasSupportedIncomingLink(intent)
            handleIntent(intent)
        }
        showLaunchSplash = savedInstanceState == null && !hasDirectLinkLaunch
        requestNotifIfNeeded()
        schedulePostWatch()
        resumeMonitorIfWanted()
        scope.launch(Dispatchers.IO) {
            // Tunda sinkronisasi avatar jaringan agar frame pertama saat startup tetap 60 fps mulus
            delay(1800L)
            container.syncAvatarsInternal()
        }
        scope.launch(Dispatchers.IO) {
            delay(3500L)
            runCatching { container.updater.checkIfDue() }
        }
        scope.launch(Dispatchers.IO) {
            delay(2500L)
            runCatching { CloudUploadScheduler.enqueueCleanupIfDoneLocalFilesRemain(applicationContext) }
        }
        setContent {
            RaKeepsakeTheme {
                var mainUiMounted by remember { mutableStateOf(!showLaunchSplash) }
                LaunchedEffect(showLaunchSplash, pendingLink) {
                    if (!showLaunchSplash || pendingLink != null) {
                        mainUiMounted = true
                    } else if (!mainUiMounted) {
                        // Tunda komposisi layar utama sebentar ke jeda statis kipas kartu agar animasi pembuka 60fps
                        delay(260L)
                        mainUiMounted = true
                    }
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    if (mainUiMounted) {
                        RaScaffold(
                            container = container,
                            initialTab = startTab,
                            pendingLink = pendingLink,
                            onLinkConsumed = { pendingLink = null },
                            onRequestNotif = { requestNotifIfNeeded() },
                            tabRequestNonce = tabRequestNonce,
                        )
                    }
                    if (showLaunchSplash) {
                        SharedLaunchSplashOverlay(
                            onFinished = {
                                showLaunchSplash = false
                                mainUiMounted = true
                            },
                        )
                    }
                }
            }
        }
    }

    private fun hasSupportedIncomingLink(intent: Intent?): Boolean {
        val raw = extractSharedTextFromIntent(intent) ?: return false
        return extractSupportedLink(raw) != null
    }

    override fun onResume() {
        super.onResume()
        container.refreshLibrary()
        startForegroundPolling()
    }

    override fun onPause() {
        super.onPause()
        stopForegroundPolling()
    }

    private fun startForegroundPolling() {
        pollJob?.cancel()
        pollJob = scope.launch(Dispatchers.IO) {
            delay(2500L) // Biarkan UI selesai merender layar awal tanpa beban DB/jaringan
            while (isActive) {
                try {
                    PostWatchWorker.checkAccounts(applicationContext, container)
                } catch (e: Exception) {
                    android.util.Log.w("MainActivity", "Auto check accounts gagal: ${e.message}")
                }
                delay(30_000L) // Cek otomatis setiap 30 detik selama aplikasi dibuka
            }
        }
    }

    private fun stopForegroundPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun extractSharedTextFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        val candidates = ArrayList<String>(4)
        when (intent.action) {
            Intent.ACTION_SEND -> {
                intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                intent.clipData?.let { cd ->
                    for (i in 0 until cd.itemCount) {
                        cd.getItemAt(i)?.coerceToText(this)?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                    }
                }
                intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.forEach { cs ->
                    cs?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                }
                intent.clipData?.let { cd ->
                    for (i in 0 until cd.itemCount) {
                        cd.getItemAt(i)?.coerceToText(this)?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                    }
                }
            }
            Intent.ACTION_VIEW -> intent.data?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        }
        return candidates.joinToString("\n").trim().takeIf { it.isNotBlank() }
    }

    private fun extractSupportedLink(rawText: String): String? {
        if (id.rakeepsake.net.TwitterResolver.isTwitterUrl(rawText)) {
            return id.rakeepsake.net.TwitterResolver.extractUrl(rawText)
        }
        if (id.rakeepsake.net.InstagramResolver.isInstagramUrl(rawText)) {
            return id.rakeepsake.net.InstagramResolver.extractUrl(rawText)
        }
        if (id.rakeepsake.net.TiktokResolver.isTiktokUrl(rawText)) {
            return id.rakeepsake.net.TiktokResolver.extractUrl(rawText)
        }
        if (id.rakeepsake.work.YoutubeUrlHelper.isYoutubeUrl(rawText)) {
            return id.rakeepsake.work.YoutubeUrlHelper.extractUrl(rawText)
        }
        if (id.rakeepsake.shared.net.SharedDirectVideoResolver.isSupportedUrl(rawText)) {
            return id.rakeepsake.shared.net.SharedDirectVideoResolver.extractUrl(rawText)
        }
        if (
            rawText.contains("showroom-live.com", ignoreCase = true) ||
            rawText.contains("idn.app", ignoreCase = true)
        ) {
            return Regex("https?://\\S+").find(rawText)?.value ?: rawText
        }
        return Regex("https?://\\S+").findAll(rawText).map { it.value }.firstOrNull()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val extraTab = intent.getIntExtra("tab", -1)
        if (extraTab in 0..4) {
            startTab = extraTab
            tabRequestNonce++
        }
        if (intent.getBooleanExtra(EXTRA_INTENT_CONSUMED, false)) return

        val rawShared = extractSharedTextFromIntent(intent) ?: return
        val link = extractSupportedLink(rawShared) ?: return
        intent.putExtra(EXTRA_INTENT_CONSUMED, true)

        startTab = 0
        tabRequestNonce++
        val isProfileOnly = id.rakeepsake.shared.net.SharedPlatformApi.detectBulkProfileTarget(link) != null
        if (
            !isProfileOnly && (
                id.rakeepsake.net.TiktokResolver.isTiktokUrl(link) ||
                    id.rakeepsake.net.TwitterResolver.isTwitterUrl(link) ||
                    id.rakeepsake.net.InstagramResolver.isInstagramUrl(link) ||
                    id.rakeepsake.work.YoutubeUrlHelper.isYoutubeUrl(link) ||
                    id.rakeepsake.shared.net.SharedDirectVideoResolver.isSupportedUrl(link)
                )
        ) {
            pendingLink = null
            appScope.launch(NonCancellable) { enqueue(link) }
        } else {
            pendingLink = link
        }
    }

    private suspend fun showToast(msg: String) {
        withContext(Dispatchers.Main) {
            runCatching { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    private suspend fun enqueue(link: String) {
        val wifiOnlyPolicy = runCatching { container.settings.wifiOnly.first() }.getOrDefault(true)
        if (id.rakeepsake.net.InstagramResolver.isInstagramUrl(link)) {
            val rawCleanUrl = id.rakeepsake.net.InstagramResolver.extractUrl(link)
            val author = id.rakeepsake.net.InstagramResolver.extractAuthorHandle(rawCleanUrl) ?: "instagram"
            val initType = if (rawCleanUrl.contains("/stories/", ignoreCase = true)) "STORY" else "VIDEO"
            val audioAlso = runCatching { container.settings.audioOnly.first() }.getOrDefault(false)
            val plan = DownloadDeduplicator.prepareManualEnqueue(
                context = applicationContext,
                db = container.db,
                rawCleanUrl = rawCleanUrl,
                platform = id.rakeepsake.data.Platform.INSTAGRAM.name,
                newPostId = "manual_ig_${System.currentTimeMillis()}",
            )
            when (plan) {
                is DownloadDeduplicator.EnqueuePlan.AlreadyDone -> showToast("Postingan Instagram ini sudah tersimpan.")
                is DownloadDeduplicator.EnqueuePlan.AlreadyInProgress -> showToast("Unduhan Instagram ini sudah ada di antrean.")
                is DownloadDeduplicator.EnqueuePlan.EnqueueNew,
                is DownloadDeduplicator.EnqueuePlan.ReuseExisting -> {
                    val targetPostId = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.postId else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).postId
                    val cleanUrl = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.cleanUrl else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).cleanUrl
                    if (plan is DownloadDeduplicator.EnqueuePlan.EnqueueNew) {
                        container.db.posts().insert(
                            id.rakeepsake.data.Post(
                                postId = targetPostId,
                                type = initType,
                                caption = cleanUrl.take(200),
                                author = author,
                                status = "QUEUED",
                                sourceUrl = cleanUrl,
                            ),
                        )
                    }
                    PostWatchWorker.enqueueDownload(
                        applicationContext,
                        postId = targetPostId,
                        url = cleanUrl,
                        author = author,
                        caption = "",
                        type = initType,
                        audioOnly = audioAlso,
                        sourceUrl = cleanUrl,
                        platform = id.rakeepsake.data.Platform.INSTAGRAM.name,
                        replaceExisting = plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                        requiresUnmetered = wifiOnlyPolicy,
                    )
                    showToast("Mengunduh media Instagram…")
                }
            }
            return
        }
        if (id.rakeepsake.net.TwitterResolver.isTwitterUrl(link)) {
            val rawCleanUrl = id.rakeepsake.net.TwitterResolver.extractUrl(link)
            val author = id.rakeepsake.net.TwitterResolver.extractAuthorHandle(rawCleanUrl) ?: "twitter"
            val plan = DownloadDeduplicator.prepareManualEnqueue(
                context = applicationContext,
                db = container.db,
                rawCleanUrl = rawCleanUrl,
                platform = id.rakeepsake.data.Platform.TWITTER.name,
                newPostId = "manual_tw_${System.currentTimeMillis()}",
            )
            when (plan) {
                is DownloadDeduplicator.EnqueuePlan.AlreadyDone -> showToast("Postingan X/Twitter ini sudah tersimpan.")
                is DownloadDeduplicator.EnqueuePlan.AlreadyInProgress -> showToast("Unduhan X/Twitter ini sudah ada di antrean.")
                is DownloadDeduplicator.EnqueuePlan.EnqueueNew,
                is DownloadDeduplicator.EnqueuePlan.ReuseExisting -> {
                    val targetPostId = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.postId else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).postId
                    val cleanUrl = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.cleanUrl else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).cleanUrl
                    if (plan is DownloadDeduplicator.EnqueuePlan.EnqueueNew) {
                        container.db.posts().insert(
                            id.rakeepsake.data.Post(
                                postId = targetPostId,
                                type = "VIDEO",
                                caption = cleanUrl.take(200),
                                author = author,
                                status = "QUEUED",
                                sourceUrl = cleanUrl,
                            ),
                        )
                    }
                    PostWatchWorker.enqueueDownload(
                        applicationContext,
                        postId = targetPostId,
                        url = cleanUrl,
                        author = author,
                        caption = "",
                        type = "VIDEO",
                        audioOnly = false,
                        sourceUrl = cleanUrl,
                        platform = id.rakeepsake.data.Platform.TWITTER.name,
                        replaceExisting = plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                        requiresUnmetered = wifiOnlyPolicy,
                    )
                    showToast("Mengunduh media X/Twitter…")
                }
            }
            return
        }
        if (id.rakeepsake.work.YoutubeUrlHelper.isYoutubeUrl(link)) {
            val rawCleanUrl = id.rakeepsake.work.YoutubeUrlHelper.extractUrl(link)
            if (id.rakeepsake.work.YoutubeUrlHelper.extractVideoId(rawCleanUrl) == null) {
                showToast("Tautan video tidak valid.")
                return
            }
            val wifiOnly = runCatching { container.settings.wifiOnly.first() }.getOrDefault(true)
            val plan = DownloadDeduplicator.prepareManualEnqueue(
                context = applicationContext,
                db = container.db,
                rawCleanUrl = rawCleanUrl,
                platform = id.rakeepsake.work.YoutubeUrlHelper.PLATFORM_NAME,
                newPostId = "manual_yt_${System.currentTimeMillis()}",
            )
            when (plan) {
                is DownloadDeduplicator.EnqueuePlan.AlreadyDone -> showToast("Media ini sudah tersimpan.")
                is DownloadDeduplicator.EnqueuePlan.AlreadyInProgress -> showToast("Unduhan media ini sudah ada di antrean.")
                is DownloadDeduplicator.EnqueuePlan.EnqueueNew,
                is DownloadDeduplicator.EnqueuePlan.ReuseExisting -> {
                    val targetPostId = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.postId else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).postId
                    val cleanUrl = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.cleanUrl else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).cleanUrl
                    if (plan is DownloadDeduplicator.EnqueuePlan.EnqueueNew) {
                        container.db.posts().insert(
                            id.rakeepsake.data.Post(
                                postId = targetPostId,
                                type = "VIDEO",
                                caption = "",
                                author = "video",
                                status = "QUEUED",
                                sourceUrl = cleanUrl,
                            ),
                        )
                    }
                    id.rakeepsake.work.YoutubeDownloadScheduler.enqueue(
                        context = applicationContext,
                        postId = targetPostId,
                        url = cleanUrl,
                        author = "video",
                        sourceUrl = cleanUrl,
                        replaceExisting = plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                        requiresUnmetered = wifiOnly,
                        preferUidtJob = true,
                    )
                    showToast("Mengunduh media…")
                }
            }
            return
        }
        if (id.rakeepsake.shared.net.SharedDirectVideoResolver.isSupportedUrl(link)) {
            val rawCleanUrl = id.rakeepsake.shared.net.SharedDirectVideoResolver.extractUrl(link)
            if (id.rakeepsake.shared.net.SharedDirectVideoResolver.extractVideoKey(rawCleanUrl) == null) {
                showToast("Tautan video tidak valid.")
                return
            }
            val plan = DownloadDeduplicator.prepareManualEnqueue(
                context = applicationContext,
                db = container.db,
                rawCleanUrl = rawCleanUrl,
                platform = id.rakeepsake.shared.net.SharedDirectVideoResolver.PLATFORM_NAME,
                newPostId = "manual_ext_${System.currentTimeMillis()}",
            )
            when (plan) {
                is DownloadDeduplicator.EnqueuePlan.AlreadyDone -> showToast("Media ini sudah tersimpan.")
                is DownloadDeduplicator.EnqueuePlan.AlreadyInProgress -> showToast("Unduhan media ini sudah ada di antrean.")
                is DownloadDeduplicator.EnqueuePlan.EnqueueNew,
                is DownloadDeduplicator.EnqueuePlan.ReuseExisting -> {
                    val targetPostId = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.postId else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).postId
                    val cleanUrl = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.cleanUrl else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).cleanUrl
                    if (plan is DownloadDeduplicator.EnqueuePlan.EnqueueNew) {
                        container.db.posts().insert(
                            id.rakeepsake.data.Post(
                                postId = targetPostId,
                                type = "VIDEO",
                                caption = "",
                                author = "video",
                                status = "QUEUED",
                                sourceUrl = cleanUrl,
                            ),
                        )
                    }
                    PostWatchWorker.enqueueDownload(
                        applicationContext,
                        postId = targetPostId,
                        url = cleanUrl,
                        author = "video",
                        caption = "",
                        type = "VIDEO",
                        audioOnly = false,
                        sourceUrl = cleanUrl,
                        platform = id.rakeepsake.shared.net.SharedDirectVideoResolver.PLATFORM_NAME,
                        replaceExisting = plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                        requiresUnmetered = wifiOnlyPolicy,
                    )
                    showToast("Mengunduh media…")
                }
            }
            return
        }
        val rawCleanUrl = id.rakeepsake.net.TiktokResolver.extractUrl(link)
        if (id.rakeepsake.net.TiktokResolver.isTiktokUrl(rawCleanUrl)) {
            val author = id.rakeepsake.net.TiktokResolver.extractAuthorHandle(rawCleanUrl) ?: "tiktok"
            val initType = if (rawCleanUrl.contains("/story/", ignoreCase = true)) "STORY" else "VIDEO"
            val audioAlso = runCatching { container.settings.audioOnly.first() }.getOrDefault(false)
            val plan = DownloadDeduplicator.prepareManualEnqueue(
                context = applicationContext,
                db = container.db,
                rawCleanUrl = rawCleanUrl,
                platform = id.rakeepsake.data.Platform.TIKTOK.name,
                newPostId = "manual_${System.currentTimeMillis()}",
            )
            android.util.Log.i("RaShare", "TikTok enqueue plan=${plan::class.simpleName} url=$rawCleanUrl")
            when (plan) {
                is DownloadDeduplicator.EnqueuePlan.AlreadyDone -> showToast("Postingan TikTok ini sudah tersimpan.")
                is DownloadDeduplicator.EnqueuePlan.AlreadyInProgress -> showToast("Unduhan TikTok ini sudah ada di antrean.")
                is DownloadDeduplicator.EnqueuePlan.EnqueueNew,
                is DownloadDeduplicator.EnqueuePlan.ReuseExisting -> {
                    val targetPostId = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.postId else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).postId
                    val cleanUrl = if (plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.cleanUrl else (plan as DownloadDeduplicator.EnqueuePlan.EnqueueNew).cleanUrl
                    if (plan is DownloadDeduplicator.EnqueuePlan.EnqueueNew) {
                        container.db.posts().insert(
                            id.rakeepsake.data.Post(
                                postId = targetPostId,
                                type = initType,
                                caption = cleanUrl.take(200),
                                author = author,
                                status = "QUEUED",
                                sourceUrl = cleanUrl,
                            ),
                        )
                    }
                    PostWatchWorker.enqueueDownload(
                        applicationContext,
                        postId = targetPostId,
                        url = cleanUrl,
                        author = author,
                        caption = "",
                        type = initType,
                        audioOnly = audioAlso,
                        sourceUrl = cleanUrl,
                        replaceExisting = plan is DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                        requiresUnmetered = wifiOnlyPolicy,
                    )
                    showToast("Mengunduh media TikTok…")
                }
            }
        }
    }

    companion object {
        private const val EXTRA_INTENT_CONSUMED = "ra_intent_consumed"
    }

    private fun requestNotifIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun resumeMonitorIfWanted() {
        scope.launch {
            delay(500L)
            val wanted = runCatching {
                container.settings.monitorWanted.first()
            }.getOrDefault(false)
            if (wanted) {
                id.rakeepsake.monitor.MonitorSurvivalHelper.scheduleWatchdog(this@MainActivity)
                LiveMonitorService.start(this@MainActivity)
            }
        }
    }

    private fun schedulePostWatch() {
        scope.launch(Dispatchers.Default) {
            delay(1800L)
            Scheduling.schedulePostWatch(this@MainActivity)
        }
    }
}
