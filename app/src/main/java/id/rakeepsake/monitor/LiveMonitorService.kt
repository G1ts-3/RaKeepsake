package id.rakeepsake.monitor

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import id.rakeepsake.RaApp
import id.rakeepsake.cloud.work.CloudUploadScheduler
import id.rakeepsake.data.Platform
import id.rakeepsake.data.Account
import id.rakeepsake.data.Recording
import id.rakeepsake.net.LiveStatus
import id.rakeepsake.net.PlatformApi
import id.rakeepsake.data.ScheduleWindow
import id.rakeepsake.util.Storage
import id.rakeepsake.work.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground service pemantau live. Konstanta mengikuti pola dyrecord yang terverifikasi:
 * interval aktif = pollSeconds (default 60 dtk), idle = max(poll, 180), grace offline akun
 * 5 menit setelah live berakhir, wakelock 12 jam diperpanjang 15 menit sebelum habis.
 */
class LiveMonitorService : LifecycleService() {

    private val tickMutex = Mutex()
    private val active = ConcurrentHashMap<Long, ActiveRec>()
    private val pendingResume = ConcurrentHashMap<Long, PendingResume>()
    private val seen = ConcurrentHashMap<String, Long>() // key -> waktu live terakhir berakhir
    private var settingsSnap: id.rakeepsake.data.SettingsStore.Snapshot? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeUntil: Long = 0
    private var lastPostCheckAt: Long = 0
    private var recoveryJob: Job? = null
    @Volatile private var lastNotifText: String? = null
    private val timeoutHandled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val lastStreamUrls = ConcurrentHashMap<Long, String>()
    private val notifiedLive = ConcurrentHashMap.newKeySet<Long>()

    data class PendingResume(
        val meta: ActiveRecordingMeta,
        val file: File,
        val audioFile: File? = null,
        val detectedAt: Long = System.currentTimeMillis(),
    )

    data class ActiveRec(
        val recordingId: Long,
        val thread: Thread,
        val recorder: LiveStreamRecorder,
        val file: File,
        val audioFile: File? = null,
        val account: Account,
        val startedAt: Long,
    )

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onCreate() {
        super.onCreate()
        running = true
        timeoutHandled.set(false)
        Notifier.ensureChannels(this)
        startInForeground()
        acquireWake()
        recoveryJob = lifecycleScope.launch(Dispatchers.IO) { recoverUnfinishedRecordings() }
        lifecycleScope.launch(Dispatchers.Default) { loop() }
        lifecycleScope.launch(Dispatchers.IO) { retryFailedDownloadsLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        startInForeground()
        val settings = (application as RaApp).container.settings
        lifecycleScope.launch {
            settingsSnap = settings.snapshot()
            if (settingsSnap?.monitorWanted == true) {
                MonitorSurvivalHelper.scheduleWatchdog(this@LiveMonitorService)
                MonitorSurvivalHelper.scheduleAlarmRevive(this@LiveMonitorService, 3 * 60_000L)
            }
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllRecorders()
                lifecycleScope.launch {
                    MonitorSurvivalHelper.cancelWatchdog(this@LiveMonitorService)
                    finalizeAllPendingResumes()
                    settings.setMonitorWanted(false)
                    stopSelf()
                }
            }
            ACTION_STOP_ACCOUNT -> {
                val accountId = intent.getLongExtra(EXTRA_ACCOUNT_ID, -1)
                if (accountId > 0) {
                    val activeRec = active[accountId]
                    if (activeRec != null) {
                        android.util.Log.i("LiveMonitorService", "Permintaan stop rekaman manual untuk @${activeRec.account.handle}")
                        activeRec.recorder.requestStop()
                    }
                    pendingResume.remove(accountId)?.let { pr ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            finalizeRecoveredFile(pr.meta, pr.file, pr.audioFile)
                        }
                    }
                }
            }
            ACTION_RECORD -> {
                val accountId = intent.getLongExtra(EXTRA_ACCOUNT_ID, -1)
                if (accountId > 0) lifecycleScope.launch(Dispatchers.IO) { recordAccountNow(accountId) }
            }
            ACTION_CHECK_NOW -> {
                lifecycleScope.launch(Dispatchers.IO) { tick() }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val wanted = settingsSnap?.monitorWanted ?: true
        if (wanted) {
            MonitorSurvivalHelper.scheduleAlarmRevive(applicationContext, 3_000L)
        }
    }

    private fun startInForeground() {
        val notif = monitorNotification()
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(this, Notifier.ID_MONITOR, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(Notifier.ID_MONITOR, notif)
        }
    }

    private fun buildNotificationText(): String {
        val n = active.size
        val now = LiveStateHolder.liveNow.size
        val totalBytes = LiveStateHolder.recording.values.sumOf { it.sizeBytes }
        return when {
            n > 0 -> "Merekam $n live · ${formatSize(totalBytes)} — ketuk untuk membuka"
            now > 0 -> "$now live berlangsung — dipantau"
            else -> "Pemantau aktif — mencari live"
        }
    }

    private fun monitorNotification(text: String = buildNotificationText()): android.app.Notification {
        val open = Intent(this, id.rakeepsake.MainActivity::class.java)
        return Notifier.styledBuilder(this, Notifier.CH_MONITOR)
            .setContentTitle("RaKeepsake")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this, 0, open,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .addAction(
                android.R.drawable.ic_delete, "Berhenti",
                android.app.PendingIntent.getService(
                    this, 1, Intent(this, LiveMonitorService::class.java).setAction(ACTION_STOP),
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }

    private fun refreshNotification() {
        val text = buildNotificationText()
        if (text == lastNotifText) return
        lastNotifText = text
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(Notifier.ID_MONITOR, monitorNotification(text))
    }

    // ---------- loop utama ----------

    private suspend fun retryFailedDownloadsLoop() {
        val container = (application as RaApp).container
        while (true) {
            delay(id.rakeepsake.work.FailedDownloadRetryCoordinator.AUTO_RETRY_INTERVAL_MS)
            if (container.failedPostsCountFlow.value > 0) {
                runCatching {
                    id.rakeepsake.work.FailedDownloadRetryCoordinator
                        .runRetryPassIfEligible(this@LiveMonitorService, container)
                }
            }
        }
    }

    private suspend fun loop() {
        val container = (application as RaApp).container
        while (true) {
            try {
                renewWakeIfNeeded()
                settingsSnap = container.settings.snapshot()
                val s = settingsSnap ?: continue
                if (!s.monitorWanted) {
                    MonitorSurvivalHelper.cancelWatchdog(this@LiveMonitorService)
                    finalizeAllPendingResumes()
                    stopSelf()
                    return
                }
                MonitorSurvivalHelper.scheduleAlarmRevive(this@LiveMonitorService, 3 * 60_000L)
                tick()
                val intervalSec = maxOf(s.pollSeconds, 20)
                LiveStateHolder.nextCheckAt = System.currentTimeMillis() + intervalSec * 1000
                delay(intervalSec * 1000L)
            } catch (t: Throwable) {
                LiveStateHolder.lastTickError = t.message ?: t.javaClass.simpleName
                delay(10_000L)
            }
        }
    }

    private suspend fun tick() = withContext(Dispatchers.IO) {
        if (!tickMutex.tryLock()) return@withContext
        try {
            runCatching { recoveryJob?.join() }
            val container = (application as RaApp).container
            val accounts = container.db.accounts().allOnce()
            val now = System.currentTimeMillis()
            LiveStateHolder.lastTickAt = now
            val s = settingsSnap
            val inSchedule = if (s != null) ScheduleWindow.inWindow(s.scheduleEnabled, s.scheduleStart, s.scheduleEnd, now) else true
            if (s != null && s.scheduleEnabled && !inSchedule) {
                LiveStateHolder.lastTickError = "Di luar jadwal rekam (${ScheduleWindow.formatMinutes(s.scheduleStart)} - ${ScheduleWindow.formatMinutes(s.scheduleEnd)})"
            }

            // Pertahankan state live untuk seluruh akun yang terdaftar
            val allAccountIds = accounts.map { it.id }.toSet()
            LiveStateHolder.liveNow.keys.retainAll(allAccountIds)
            LiveStateHolder.recording.keys.retainAll(allAccountIds)
            // Selesaikan pendingResume yang akunnya dihapus atau melewati batas tunggu atau di luar jadwal
            for (accId in pendingResume.keys.toList()) {
                val pr = pendingResume[accId] ?: continue
                val acc = accounts.firstOrNull { it.id == accId }
                val expired = (now - pr.detectedAt) >= RecordingContinuity.RESUME_WINDOW_MS
                val disallowed = acc == null || !acc.recordLive || acc.notifyOnly || !(s?.autoRecord ?: true) || !inSchedule
                if (expired || disallowed) {
                    pendingResume.remove(accId)
                    finalizeRecoveredFile(pr.meta, pr.file, pr.audioFile)
                }
            }

            // Pantau postingan & story baru dari akun yang dipantau (tiap ~1 menit di latar belakang secara asinkron tanpa memblokir pemantau live)
            if (now - lastPostCheckAt >= 60_000L && id.rakeepsake.work.Network.isOnline(this@LiveMonitorService)) {
                lastPostCheckAt = now
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        id.rakeepsake.work.PostWatchWorker.checkAccounts(this@LiveMonitorService, container)
                    } catch (_: Throwable) {}
                }
            }

            // Periksa seluruh akun live yang belum aktif direkam (Twitter hanya dipantau postingannya)
            val toCheck = accounts.filter { account ->
                if (account.platform == Platform.TWITTER.name) return@filter false
                val key = "${account.platform}:${account.handle}"
                if (active.containsKey(account.id)) return@filter false
                val cooldownEnd = seen[key] ?: 0
                now >= cooldownEnd
            }

            android.util.Log.d("LiveMonitorService", "tick mulai: ${toCheck.size} akun (inSched=$inSchedule)")
            val sem = Semaphore(4)
            val checkResults = coroutineScope {
                toCheck.map { account ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            val t0 = System.currentTimeMillis()
                            try {
                                val st = withTimeoutOrNull(20_000L) { checkLive(account) }
                                val dt = System.currentTimeMillis() - t0
                                if (st == null) {
                                    android.util.Log.w("LiveMonitorService", "checkLive timeout @${account.handle} (${account.platform}) (${dt}ms)")
                                    null
                                } else {
                                    android.util.Log.d("LiveMonitorService", "check @${account.handle} (${account.platform}) -> live=${st.live} hasUrl=${!st.streamUrl.isNullOrBlank()} rl=${st.rateLimited} (${dt}ms)")
                                    account to st
                                }
                            } catch (t: Throwable) {
                                android.util.Log.w("LiveMonitorService", "checkLive @${account.handle} (${account.platform}) gagal: ${t.message}")
                                null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            android.util.Log.d("LiveMonitorService", "tick selesai ${System.currentTimeMillis() - now}ms (${checkResults.size}/${toCheck.size})")

            for ((account, status) in checkResults) {
                val resolvedAvatar = status.avatarUrl
                if (!resolvedAvatar.isNullOrBlank() && PlatformApi.isAvatarUrlExpiredOrBlank(account.avatarUrl)) {
                    container.db.accounts().setAvatarUrl(account.id, resolvedAvatar)
                }
                if (status.live) {
                    LiveStateHolder.liveNow[account.id] = LiveStateHolder.LiveNow(
                        account.id, account.handle, account.platform, status.title, status.viewers,
                    )
                    container.db.accounts().setLastLiveAt(account.id, now)
                    val shouldRecord = account.recordLive && (s?.autoRecord ?: true) && inSchedule && !account.notifyOnly
                    val hasStreamUrl = !status.streamUrl.isNullOrBlank()
                    android.util.Log.i("LiveMonitorService", "Live terdeteksi @${account.handle}: shouldRecord=$shouldRecord hasUrl=$hasStreamUrl (recLive=${account.recordLive}, autoRec=${s?.autoRecord}, inSched=$inSchedule, notifOnly=${account.notifyOnly})")
                    if (!shouldRecord || !hasStreamUrl) {
                        if (shouldRecord && !hasStreamUrl) {
                            LiveStateHolder.lastTickError = "@${account.handle} sedang live (audio/terproteksi), menunggu URL stream…"
                        }
                        // Notifikasi sekali per deteksi (bukan tiap tick).
                        if (notifiedLive.add(account.id)) {
                            Notifier.notify(
                                this@LiveMonitorService, Notifier.CH_RECORD,
                                Notifier.ID_RECORD_BASE + (account.id % 50).toInt(),
                                "${account.displayName} sedang live!",
                                if (shouldRecord && !hasStreamUrl) {
                                    "Live audio/terproteksi terdeteksi; menunggu URL stream (cek Session ID bila privat)"
                                } else {
                                    status.title ?: "Buka ${account.platform} untuk menonton"
                                },
                            )
                        }
                    } else {
                        // Batas perekaman paralel (mode hemat = 1; default 3) — antre ke tick berikutnya.
                        val maxParallel = s?.maxParallel ?: 3
                        if (active.size >= maxParallel) {
                            LiveStateHolder.lastTickError = "Slot rekam penuh (${maxParallel}); ${account.handle} menunggu."
                        } else {
                            startRecording(account, status)
                        }
                    }
                } else if (!status.rateLimited) {
                    LiveStateHolder.liveNow.remove(account.id)
                    notifiedLive.remove(account.id)
                    pendingResume.remove(account.id)?.let { pr ->
                        android.util.Log.i("LiveMonitorService", "@${account.handle} sudah offline; menyelesaikan rekaman tertunda ${pr.file.name}")
                        finalizeRecoveredFile(pr.meta, pr.file, pr.audioFile)
                    }
                }
            }
            refreshNotification()
        } finally {
            tickMutex.unlock()
        }
    }

    private suspend fun checkLive(account: Account): LiveStatus {
        val container = (application as RaApp).container
        return when (account.platform) {
            Platform.TIKTOK.name -> {
                val cookie = settingsSnap?.tiktokSession?.takeIf { it.isNotBlank() }
                    ?: runCatching { container.settings.tiktokSession.first() }.getOrNull()
                id.rakeepsake.shared.net.SharedPlatformApi.tiktokLive(account.handle, cookie)
            }
            Platform.INSTAGRAM.name -> {
                val igCookie = runCatching { container.settings.instagramSession.first() }.getOrNull()
                id.rakeepsake.shared.net.SharedPlatformApi.instagramLive(account.handle, igCookie)
            }
            Platform.SHOWROOM.name -> id.rakeepsake.shared.net.SharedPlatformApi.showroomLive(account.handle)
            Platform.IDN.name -> id.rakeepsake.shared.net.SharedPlatformApi.idnLive(account.handle)
            else -> LiveStatus(false)
        }
    }

    private suspend fun recordAccountNow(accountId: Long) = withContext(Dispatchers.IO) {
        val container = (application as RaApp).container
        val account = container.db.accounts().byId(accountId) ?: return@withContext
        if (active.containsKey(accountId)) return@withContext
        // Tandai ke UI bahwa rekaman sedang disiapkan
        LiveStateHolder.recording[account.id] = LiveStateHolder.RecState(
            account.id, account.handle, account.platform, -1L, 0L,
        )
        val status = try {
            checkLive(account)
        } catch (t: Throwable) {
            LiveStateHolder.recording.remove(account.id)
            android.util.Log.e("LiveMonitorService", "Manual check live gagal @${account.handle}", t)
            Notifier.notify(this@LiveMonitorService, Notifier.CH_RECORD, 999, "Rekam manual gagal",
                t.message ?: t.javaClass.simpleName)
            return@withContext
        }
        if (!status.live) {
            LiveStateHolder.recording.remove(account.id)
            Notifier.notify(this@LiveMonitorService, Notifier.CH_RECORD, 999, "${account.displayName} tidak sedang live",
                "Coba lagi nanti.")
            return@withContext
        }
        LiveStateHolder.liveNow[account.id] = LiveStateHolder.LiveNow(
            account.id, account.handle, account.platform, status.title, status.viewers,
        )
        if (status.streamUrl.isNullOrBlank()) {
            LiveStateHolder.recording.remove(account.id)
            Notifier.notify(
                this@LiveMonitorService, Notifier.CH_RECORD, 999,
                "${account.displayName} sedang live!",
                "Stream audio/privat belum tersedia untuk rekam; coba isi Session ID di Setelan.",
            )
            return@withContext
        }
        startRecording(account, status)
    }

    // ---------- perekaman ----------

    private fun startRecording(account: Account, status: LiveStatus) {
        val container = (application as RaApp).container
        val minFreeBytes = (settingsSnap?.minFreeMb ?: 500) * 1024L * 1024L
        val recDir = File(getExternalFilesDir(null), "rec").apply { mkdirs() }
        val initialStream = status.streamUrl.orEmpty()
        val isDash = initialStream.contains(".mpd", ignoreCase = true) ||
            (account.platform == Platform.INSTAGRAM.name && !initialStream.contains(".m3u8", ignoreCase = true) && initialStream.isNotBlank())

        val candidateResume = pendingResume.remove(account.id)
        val canResumeExisting = candidateResume != null &&
            candidateResume.meta.isDash == isDash &&
            candidateResume.file.exists() &&
            (!isDash || (candidateResume.audioFile != null && candidateResume.audioFile.exists()))

        val ts = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val baseName = "${Storage.sanitize(account.handle)}_${ts}"
        val file: File
        val audioFile: File?
        val recStartedAt: Long
        var existingRowId: Long
        var existingBytes = 0L

        if (canResumeExisting) {
            file = candidateResume.file
            audioFile = candidateResume.audioFile
            recStartedAt = candidateResume.meta.startedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
            existingRowId = candidateResume.meta.recRowId
            existingBytes = file.length() + (audioFile?.length() ?: 0L)
            android.util.Log.i("LiveMonitorService", "Menyambung rekaman sebelumnya @${account.handle} ke berkas yang sama: ${file.name} (${existingBytes} B)")
        } else {
            if (candidateResume != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    finalizeRecoveredFile(candidateResume.meta, candidateResume.file, candidateResume.audioFile)
                }
            }
            file = File(recDir, if (isDash) "${baseName}_vid.mp4" else "${baseName}.bin")
            audioFile = if (isDash) File(recDir, "${baseName}_aud.mp4") else null
            recStartedAt = System.currentTimeMillis()
            existingRowId = 0L
        }

        val displayTitle = account.displayName.ifBlank { "@${account.handle}" }

        LiveStateHolder.recording[account.id] = LiveStateHolder.RecState(
            account.id, account.handle, account.platform, recStartedAt, existingBytes,
        )
        Notifier.notify(
            this, Notifier.CH_RECORD,
            Notifier.ID_RECORD_BASE + (account.id % 50).toInt(),
            if (canResumeExisting) "$displayTitle melanjutkan rekaman…" else "$displayTitle lagi live! Merekam sekarang…",
            status.title?.takeIf { it.isNotBlank() } ?: "Disimpan otomatis ke Pustaka (${account.platform})",
            openTab = 2,
        )

        lifecycleScope.launch(Dispatchers.IO) {
            val recRowId = if (existingRowId > 0L && container.db.recordings().byId(existingRowId) != null) {
                existingRowId
            } else {
                container.db.recordings().insert(
                    Recording(
                        accountId = account.id,
                        platform = account.platform,
                        handle = account.handle,
                        startedAt = recStartedAt,
                    ),
                )
            }
            RecordingContinuity.writeMeta(
                file,
                ActiveRecordingMeta(
                    accountId = account.id,
                    recRowId = recRowId,
                    platform = account.platform,
                    handle = account.handle,
                    displayName = displayTitle,
                    startedAt = recStartedAt,
                    fileName = file.name,
                    audioFileName = audioFile?.name,
                    isDash = isDash,
                ),
            )

            var lastDbProgressAt = 0L
            var initialUrlConsumed = false
            suspend fun resolveUrl(forceFresh: Boolean): String? {
                if (!forceFresh && !initialUrlConsumed && !status.streamUrl.isNullOrBlank()) {
                    initialUrlConsumed = true
                    return status.streamUrl
                }
                initialUrlConsumed = true
                return try {
                    val st = withTimeoutOrNull(15_000L) { checkLive(account) }
                    when {
                        st == null || (!st.live && st.rateLimited) ->
                            lastStreamUrls[account.id] ?: status.streamUrl
                        !st.live -> {
                            android.util.Log.i("LiveMonitorService", "urlProvider: @${account.handle} terdeteksi offline.")
                            null
                        }
                        else -> {
                            val fresh = st.streamUrl
                            if (!fresh.isNullOrBlank()) {
                                lastStreamUrls[account.id] = fresh
                                fresh
                            } else {
                                lastStreamUrls[account.id] ?: status.streamUrl
                            }
                        }
                    }
                } catch (_: Throwable) {
                    lastStreamUrls[account.id] ?: status.streamUrl
                }
            }

            val provider: suspend () -> String? = { resolveUrl(forceFresh = false) }
            val freshProvider: suspend () -> String? = { resolveUrl(forceFresh = true) }

            val progressCallback: (Long) -> Unit = { bytes ->
                LiveStateHolder.recording[account.id] = LiveStateHolder.RecState(
                    account.id, account.handle, account.platform,
                    recStartedAt, bytes,
                )
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastDbProgressAt >= 2000L) {
                    lastDbProgressAt = nowMs
                    lifecycleScope.launch(Dispatchers.IO) {
                        container.db.recordings().setSize(recRowId, bytes)
                    }
                }
            }
            val recorder: LiveStreamRecorder = if (isDash && audioFile != null) {
                val igCookie = runCatching { container.settings.instagramSession.first() }.getOrNull()
                DashLiveRecorder(
                    urlProvider = provider,
                    videoFile = file,
                    audioFile = audioFile,
                    minFreeBytes = minFreeBytes,
                    quality = settingsSnap?.quality ?: "ASLI",
                    sessionCookie = igCookie,
                    onProgress = progressCallback,
                )
            } else {
                HlsRecorder(
                    quality = settingsSnap?.quality ?: "ASLI",
                    urlProvider = provider,
                    outputFile = file,
                    minFreeBytes = minFreeBytes,
                    onProgress = progressCallback,
                    freshUrlProvider = freshProvider,
                )
            }
            val thread = Thread {
                android.util.Log.i("LiveMonitorService", "Thread rekam dimulai: rec-${account.handle} (dash=$isDash resume=$canResumeExisting)")
                recorder.run()
                finalizeRecording(recRowId, account, file, audioFile, recorder, recStartedAt)
            }
            thread.name = "rec-${account.handle}"
            thread.start()
            active[account.id] = ActiveRec(recRowId, thread, recorder, file, audioFile, account, recStartedAt)
            status.streamUrl?.let { lastStreamUrls[account.id] = it }
            LiveStateHolder.recording[account.id] = LiveStateHolder.RecState(
                account.id, account.handle, account.platform, recStartedAt, existingBytes,
            )
            refreshNotification()
        }
    }

    private fun finalizeRecording(
        recRowId: Long,
        account: Account,
        file: File,
        audioFile: File?,
        recorder: LiveStreamRecorder,
        startedAtMs: Long = 0L,
    ) {
        val app = application as RaApp
        val appCtx = applicationContext
        val container = app.container
        val appScope = app.appScope
        val outcome = recorder.outcome
        val endedAt = System.currentTimeMillis()
        var publishedUri: android.net.Uri? = null
        var publishedName = ""
        var publishedMime = ""
        try {
            val hasData = file.exists() && file.length() > 0L || (audioFile != null && audioFile.exists() && audioFile.length() > 0L)
            if (!hasData) {
                file.delete()
                audioFile?.delete()
                appScope.launch(Dispatchers.IO) {
                    container.db.recordings().finish(
                        recRowId, endedAt, "", 0, "FAILED",
                        recorder.lastError ?: "Tidak ada data terekam",
                    )
                }
                Notifier.notify(
                    appCtx, Notifier.CH_RECORD,
                    Notifier.ID_RECORD_BASE + (account.id % 50).toInt(),
                    "Rekaman ${account.handle} gagal", recorder.lastError ?: "Tidak ada data",
                )
                return
            }
            val (targetFile, ext) = if (audioFile != null) {
                val mergedOut = File(file.parentFile, file.nameWithoutExtension.removeSuffix("_vid") + ".mp4")
                val remuxed = DashToMp4Remuxer.remuxToMp4(file, audioFile, mergedOut)
                if (remuxed != null && remuxed.exists() && remuxed.length() > 0L) {
                    file.delete()
                    audioFile.delete()
                    remuxed to "mp4"
                } else {
                    audioFile.delete()
                    file to "mp4"
                }
            } else {
                remuxRecordingFile(file, sniffExt(file))
            }
            val fileSize = targetFile.length()
            val displayName = Storage.resolveUniqueFileName(
                context = appCtx,
                platform = account.platform,
                type = "live",
                handle = account.handle,
                timestampMs = targetFile.lastModified(),
                ext = ext,
            )
            val relativeDir = "${Storage.APP_DIR}/${Storage.REC_DIR}/${account.platform}/${Storage.sanitize(account.handle)}"
            val mime = Storage.mimeFor(ext)
            val uri = Storage.publish(appCtx, targetFile, relativeDir, displayName, mime)
            targetFile.delete()
            if (uri != null && (outcome.startsWith("DONE") || outcome.startsWith("STOPPED"))) {
                publishedUri = uri
                publishedName = displayName
                publishedMime = mime
            }
            appScope.launch(Dispatchers.IO) {
                container.db.recordings().finish(
                    recRowId, endedAt, uri?.toString() ?: displayName, fileSize,
                    if (outcome.startsWith("DONE") || outcome.startsWith("STOPPED")) "DONE" else "FAILED",
                    recorder.lastError?.takeIf { it.isNotBlank() && !outcome.startsWith("DONE") },
                )
            }
            val durText = if (startedAtMs > 0L) {
                " · ${id.rakeepsake.util.Humanizer.formatLongHoursMinutes(endedAt - startedAtMs)}"
            } else ""
            val displayTitle = account.displayName.ifBlank { "@${account.handle}" }
            Notifier.notify(
                appCtx, Notifier.CH_RECORD,
                Notifier.ID_RECORD_BASE + (account.id % 50).toInt(),
                "Rekaman $displayTitle tersimpan",
                "Tersimpan${durText} · ${formatSize(fileSize)} ($displayName)",
                openTab = 1,
                actionLabel = "Tonton",
            )
            if (settingsSnap?.storageAutoDelete == true) {
                Storage.enforceQuota(
                    appCtx,
                    settingsSnap?.storageMaxGb ?: 20,
                    settingsSnap?.storageMaxDays ?: 7,
                )
            }
        } catch (t: Throwable) {
            appScope.launch(Dispatchers.IO) {
                container.db.recordings().finish(recRowId, endedAt, file.path, file.length(), "FAILED",
                    t.message ?: t.javaClass.simpleName)
            }
            Notifier.notify(appCtx, Notifier.CH_RECORD, Notifier.ID_RECORD_BASE + (account.id % 50).toInt(),
                "Rekaman ${account.handle} gagal disimpan", t.message ?: t.javaClass.simpleName)
        } finally {
            active.remove(account.id)
            LiveStateHolder.recording.remove(account.id)
            LiveStateHolder.liveNow.remove(account.id)
            seen.remove("${account.platform}:${account.handle}")
            RecordingContinuity.deleteMeta(file)
            val protectedNames = (
                active.values.flatMap { listOfNotNull(it.file.name, it.audioFile?.name, RecordingContinuity.metaFileFor(it.file).name) } +
                    pendingResume.values.flatMap { listOfNotNull(it.file.name, it.audioFile?.name, RecordingContinuity.metaFileFor(it.file).name) }
                ).toSet()
            Storage.cleanupTempRaw(appCtx, protectedNames)
            if (!timeoutHandled.get()) {
                refreshNotification()
            }
            publishedUri?.let { uri ->
                appScope.launch(Dispatchers.IO) {
                    runCatching { CloudUploadScheduler.enqueueIfAuto(appCtx, uri, publishedName, publishedMime) }
                }
            }
            if (!timeoutHandled.get() && running) {
                lifecycleScope.launch(Dispatchers.IO) {
                    delay(2000L)
                    tick()
                }
            }
        }
    }

    private suspend fun recoverUnfinishedRecordings() {
        try {
            val recDir = File(getExternalFilesDir(null), "rec")
            if (!recDir.exists()) return
            val files = recDir.listFiles() ?: return
            val rawStems = files
                .filter { it.isFile && (it.name.endsWith(".bin") || it.name.endsWith("_vid.mp4")) }
                .mapTo(mutableSetOf()) { it.nameWithoutExtension.removeSuffix("_vid") }
            val container = (application as RaApp).container
            val accounts = container.db.accounts().allOnce()
            val wanted = runCatching { container.settings.monitorWanted.first() }.getOrDefault(false)
            val nowMs = System.currentTimeMillis()

            for (file in files) {
                if (!file.isFile || file.name.endsWith(RecordingContinuity.META_SUFFIX) || file.name.endsWith("_aud.mp4")) continue
                if (file.name.endsWith(".mp4") && !file.name.endsWith("_vid.mp4") && file.nameWithoutExtension in rawStems) {
                    file.delete()
                    continue
                }
                val meta = RecordingContinuity.readMeta(file)
                val candHandle = meta?.handle?.takeIf { it.isNotBlank() }
                    ?: RecordingContinuity.parseHandleFallback(file.name)
                val matchedAccount = accounts.firstOrNull {
                    (meta != null && meta.accountId > 0L && it.id == meta.accountId) ||
                        it.handle.equals(candHandle, ignoreCase = true)
                }
                val resolvedPlatform = meta?.platform?.takeIf { it.isNotBlank() }
                    ?: matchedAccount?.platform
                    ?: "TIKTOK"
                val resolvedHandle = meta?.handle?.takeIf { it.isNotBlank() }
                    ?: matchedAccount?.handle
                    ?: candHandle
                val resolvedDisplay = meta?.displayName?.takeIf { it.isNotBlank() }
                    ?: matchedAccount?.displayName?.takeIf { it.isNotBlank() }
                    ?: "@$resolvedHandle"
                val audName = meta?.audioFileName
                    ?: "${file.nameWithoutExtension.removeSuffix("_vid")}_aud.mp4".takeIf {
                        file.name.endsWith("_vid.mp4")
                    }
                val audioFile = audName?.let { File(recDir, it) }?.takeIf { it.isFile && it.length() > 0L }
                val hasUsefulData = file.length() >= 100_000L || (audioFile != null && audioFile.length() >= 32_000L)
                if (!hasUsefulData) {
                    file.delete()
                    audioFile?.delete()
                    RecordingContinuity.deleteMeta(file)
                    continue
                }

                val resolvedMeta = meta ?: ActiveRecordingMeta(
                    accountId = matchedAccount?.id ?: 0L,
                    recRowId = 0L,
                    platform = resolvedPlatform,
                    handle = resolvedHandle,
                    displayName = resolvedDisplay,
                    startedAt = file.lastModified() - 60_000L,
                    fileName = file.name,
                    audioFileName = audioFile?.name,
                    isDash = file.name.endsWith("_vid.mp4"),
                )

                val deferForResume = wanted &&
                    matchedAccount != null &&
                    matchedAccount.recordLive &&
                    !matchedAccount.notifyOnly &&
                    !active.containsKey(matchedAccount.id) &&
                    RecordingContinuity.shouldDeferForResume(file.lastModified(), nowMs)

                if (deferForResume) {
                    RecordingContinuity.writeMeta(file, resolvedMeta)
                    pendingResume[matchedAccount.id] = PendingResume(resolvedMeta, file, audioFile, nowMs)
                    android.util.Log.i(
                        "LiveMonitorService",
                        "Rekaman @${resolvedHandle} ditahan untuk disambung ulang (${file.name}, ${file.length()} B)",
                    )
                } else {
                    finalizeRecoveredFile(resolvedMeta, file, audioFile)
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("LiveMonitorService", "Pemulihan rekaman tersisa gagal: ${t.message}")
        }
    }

    private suspend fun finalizeAllPendingResumes() {
        for (key in pendingResume.keys.toList()) {
            val pr = pendingResume.remove(key) ?: continue
            finalizeRecoveredFile(pr.meta, pr.file, pr.audioFile)
        }
    }

    private suspend fun finalizeRecoveredFile(meta: ActiveRecordingMeta, file: File, audioFile: File?) {
        try {
            if (!file.exists() && (audioFile == null || !audioFile.exists())) {
                RecordingContinuity.deleteMeta(file)
                return
            }
            val handle = meta.handle.ifBlank { RecordingContinuity.parseHandleFallback(file.name) }
            val platform = meta.platform.ifBlank { "TIKTOK" }
            android.util.Log.i("LiveMonitorService", "Memulihkan & menyelesaikan rekaman: ${file.name} ($platform @$handle, ${file.length()} B)")

            val (targetFile, ext) = if (audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
                val mergedOut = File(file.parentFile, file.nameWithoutExtension.removeSuffix("_vid") + ".mp4")
                val remuxed = DashToMp4Remuxer.remuxToMp4(file, audioFile, mergedOut)
                if (remuxed != null && remuxed.exists() && remuxed.length() > 0L) {
                    file.delete()
                    audioFile.delete()
                    remuxed to "mp4"
                } else {
                    audioFile.delete()
                    file to "mp4"
                }
            } else {
                val fmt = sniffExt(file)
                if (fmt == "flv") RecordingContinuity.trimFlvToLastCompleteTag(file)
                else if (fmt == "ts") RecordingContinuity.trimTsToPacketBoundary(file)
                remuxRecordingFile(file, fmt)
            }

            val fileSize = targetFile.length()
            val displayName = Storage.resolveUniqueFileName(
                context = this@LiveMonitorService,
                platform = platform,
                type = "live",
                handle = handle,
                timestampMs = targetFile.lastModified(),
                ext = ext,
            )
            val relativeDir = "${Storage.APP_DIR}/${Storage.REC_DIR}/$platform/${Storage.sanitize(handle)}"
            val mime = Storage.mimeFor(ext)
            val uri = Storage.publish(this@LiveMonitorService, targetFile, relativeDir, displayName, mime)
            targetFile.delete()
            RecordingContinuity.deleteMeta(file)
            if (uri != null) {
                runCatching { CloudUploadScheduler.enqueueIfAuto(this@LiveMonitorService, uri, displayName, mime) }
            }
            val container = (application as RaApp).container
            val existingRow = if (meta.recRowId > 0L) container.db.recordings().byId(meta.recRowId) else null
            if (existingRow != null) {
                container.db.recordings().finish(
                    meta.recRowId, System.currentTimeMillis(), uri?.toString() ?: displayName, fileSize, "DONE", null,
                )
            } else {
                container.db.recordings().insert(
                    Recording(
                        accountId = meta.accountId,
                        platform = platform,
                        handle = handle,
                        startedAt = meta.startedAt.takeIf { it > 0L } ?: (file.lastModified() - 60_000L),
                        endedAt = System.currentTimeMillis(),
                        filePath = uri?.toString() ?: displayName,
                        sizeBytes = fileSize,
                        status = "DONE",
                    ),
                )
            }
            android.util.Log.i("LiveMonitorService", "Rekaman tersisa @$handle berhasil dipulihkan: $uri ($fileSize bytes)")
        } catch (t: Throwable) {
            android.util.Log.w("LiveMonitorService", "Gagal menyelesaikan file tersisa ${file.name}: ${t.message}")
        }
    }

    private fun remuxRecordingFile(file: File, initialExt: String): Pair<File, String> {
        if (initialExt == "ts") {
            val mp4File = File(file.parentFile, file.nameWithoutExtension + ".mp4")
            val remuxed = TsRemuxer.remuxToMp4(file, mp4File)
            if (remuxed != null && remuxed.exists() && remuxed.length() > 0L) {
                file.delete()
                return remuxed to "mp4"
            }
        } else if (initialExt == "flv") {
            val mp4File = File(file.parentFile, file.nameWithoutExtension + ".mp4")
            val remuxed = FlvToMp4Remuxer.remuxToMp4(file, mp4File)
            if (remuxed != null && remuxed.exists() && remuxed.length() > 0L) {
                file.delete()
                return remuxed to "mp4"
            }
            val normFlv = File(file.parentFile, file.nameWithoutExtension + "_norm.flv")
            val normalized = FlvRemuxer.normalize(file, normFlv)
            if (normalized != null && normalized.exists() && normalized.length() > 0L) {
                file.delete()
                return normalized to initialExt
            }
        }
        return file to initialExt
    }

    private fun sniffExt(file: File): String = try {
        file.inputStream().use { input ->
            val buf = ByteArray(8)
            val n = input.read(buf)
            if (n > 0 && buf[0] == 0x47.toByte()) "ts"
            else if (n >= 3 && buf[0] == 'F'.code.toByte() && buf[1] == 'L'.code.toByte() && buf[2] == 'V'.code.toByte()) "flv"
            else "mp4"
        }
    } catch (_: Exception) {
        "ts"
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1 shl 30 -> "%.1f GB".format(bytes.toDouble() / (1 shl 30))
        bytes >= 1 shl 20 -> "%.1f MB".format(bytes.toDouble() / (1 shl 20))
        bytes >= 1 shl 10 -> "%.1f KB".format(bytes.toDouble() / (1 shl 10))
        else -> "$bytes B"
    }

    // ---------- wakelock & wifilock ----------

    @Suppress("DEPRECATION")
    private fun acquireWake() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        runCatching { wakeLock?.release() }
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rakeepsake:monitor").apply {
            setReferenceCounted(false)
            acquire(WAKELOCK_MS)
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiLock == null && wm != null) {
            val mode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = runCatching {
                wm.createWifiLock(mode, "rakeepsake:wifi").apply { setReferenceCounted(false) }
            }.getOrNull()
        }
        runCatching { if (wifiLock?.isHeld == false) wifiLock?.acquire() }
        wakeUntil = System.currentTimeMillis() + WAKELOCK_MS
    }

    private fun renewWakeIfNeeded() {
        if (System.currentTimeMillis() > wakeUntil - RENEW_BEFORE_MS) acquireWake()
        else runCatching { if (wifiLock?.isHeld == false) wifiLock?.acquire() }
    }

    private fun stopAllRecorders() {
        active.values.forEach { it.recorder.requestStop() }
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout(startId, null)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout(startId, fgsType)
    }

    private fun handleForegroundTimeout(startId: Int, fgsType: Int?) {
        if (!timeoutHandled.compareAndSet(false, true)) {
            stopSelf(startId)
            return
        }
        val activeCount = active.size
        val pendingCount = pendingResume.size
        android.util.Log.w(
            "LiveMonitorService",
            "OS memicu FGS onTimeout (startId=$startId, fgsType=$fgsType). Mengamankan $activeCount rekaman aktif dan $pendingCount pending resume.",
        )
        running = false
        stopAllRecorders()
        if (activeCount > 0 || pendingCount > 0) {
            Notifier.notify(
                applicationContext,
                Notifier.CH_RECORD,
                Notifier.ID_MONITOR + 1,
                "Menyimpan rekaman live",
                "Sistem membatasi layanan latar belakang — menyimpan $activeCount rekaman yang sedang berjalan.",
            )
        }
        val appScope = (application as RaApp).appScope
        if (pendingCount > 0) {
            appScope.launch(Dispatchers.IO) {
                finalizeAllPendingResumes()
            }
        }
        // Pastikan service berhenti segera agar Android 14/15 tidak melempar RemoteServiceException.
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        stopAllRecorders()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        LiveStateHolder.clear()
        val wanted = settingsSnap?.monitorWanted == true
        if (wanted) {
            val reviveDelay = if (timeoutHandled.get()) 15 * 60_000L else 5_000L
            MonitorSurvivalHelper.scheduleAlarmRevive(applicationContext, reviveDelay)
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "id.rakeepsake.action.STOP_MONITOR"
        const val ACTION_STOP_ACCOUNT = "id.rakeepsake.action.STOP_ACCOUNT_RECORDING"
        const val ACTION_RECORD = "id.rakeepsake.action.RECORD_NOW"
        const val ACTION_CHECK_NOW = "id.rakeepsake.action.CHECK_NOW"
        const val EXTRA_ACCOUNT_ID = "account_id"
        const val WAKELOCK_MS = 12 * 60 * 60_000L
        const val RENEW_BEFORE_MS = 15 * 60_000L

        @Volatile
        private var running = false

        fun isServiceRunning(): Boolean = running

        fun start(context: Context) {
            MonitorSurvivalHelper.startMonitorSafely(context, reason = "explicit")
        }

        fun checkNow(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LiveMonitorService::class.java).setAction(ACTION_CHECK_NOW),
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, LiveMonitorService::class.java).setAction(ACTION_STOP),
            )
        }

        fun stopRecording(context: Context, accountId: Long) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LiveMonitorService::class.java)
                    .setAction(ACTION_STOP_ACCOUNT)
                    .putExtra(EXTRA_ACCOUNT_ID, accountId),
            )
        }

        fun recordNow(context: Context, accountId: Long) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, LiveMonitorService::class.java)
                    .setAction(ACTION_RECORD)
                    .putExtra(EXTRA_ACCOUNT_ID, accountId),
            )
        }
    }
}
