package id.rakeepsake.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import id.rakeepsake.BuildConfig
import id.rakeepsake.R
import id.rakeepsake.cloud.ui.CloudSettingsSection
import id.rakeepsake.data.AppContainer
import id.rakeepsake.data.ScheduleWindow
import id.rakeepsake.monitor.LiveMonitorService
import id.rakeepsake.monitor.LiveStateHolder
import id.rakeepsake.monitor.MonitorSurvivalHelper
import id.rakeepsake.net.AppUpdater
import id.rakeepsake.net.InstagramResolver
import id.rakeepsake.shared.net.InstagramSessionStatus
import id.rakeepsake.shared.ui.IosFloatingOptionPickerDialog
import id.rakeepsake.shared.ui.IosFloatingPopupDialog
import id.rakeepsake.shared.ui.IosOptionItem
import id.rakeepsake.shared.ui.IosSectionLabel
import id.rakeepsake.shared.ui.IosSettingGroup
import id.rakeepsake.shared.ui.IosSettingInsetDivider
import id.rakeepsake.shared.ui.IosSettingRow
import id.rakeepsake.shared.ui.IosToggleSwitch
import id.rakeepsake.util.Humanizer
import id.rakeepsake.work.YtdlpRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab Setelan:
 * - Kartu Merek "Keepsake" di atas (logo polaroid, versi, statistik kenangan personal)
 * - Pengelompokan prioritas (Perekaman -> Unduhan & Penyimpanan -> Izin & Baterai -> Lanjutan terlipat)
 * - Kartu panduan MIUI dapat dilipat dengan status hijau ✓ jika sudah diatur
 * - Session ID dimaskir default (`••••••••`) + tombol mata/salin + FLAG_SECURE saat dibuka
 * - Penjelasan istilah teknis (Session ID & Relay) lewat ikon `ⓘ`
 */
@Composable
fun SettingsScreen(
    container: AppContainer,
    modifier: Modifier,
    onRequestNotif: () -> Unit,
    isActiveTab: Boolean = true,
    isActiveFlow: StateFlow<Boolean>? = null,
    bottomNavPadding: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = context as? LifecycleOwner

    val settings by container.settingsFlow.collectAsState()
    val monitorWanted = settings.monitorWanted
    val pollSeconds = settings.pollSeconds
    val autoRecord = settings.autoRecord
    val quality = settings.quality
    val maxParallel = settings.maxParallel
    val wifiOnly = settings.wifiOnly
    val audioOnly = settings.audioOnly
    val minFreeMb = settings.minFreeMb
    val showMemberPresets = settings.showMemberPresets

    val scheduleEnabled = settings.scheduleEnabled
    val scheduleStart = settings.scheduleStart
    val scheduleEnd = settings.scheduleEnd

    val storageAutoDelete = settings.storageAutoDelete
    val storageMaxGb = settings.storageMaxGb
    val storageMaxDays = settings.storageMaxDays
    val deleteAfterMove = settings.deleteAfterMove
    val hideSettingsScreenshots = settings.hideSettingsScreenshots

    val tiktokSession = settings.tiktokSession
    var tiktokSessionField by remember(tiktokSession) { mutableStateOf(tiktokSession) }
    var revealSession by remember { mutableStateOf(false) }

    val twitterSession = settings.twitterSession
    var twitterSessionField by remember(twitterSession) { mutableStateOf(twitterSession) }
    var revealTwitterSession by remember { mutableStateOf(false) }

    val instagramSession = settings.instagramSession
    var instagramSessionField by remember(instagramSession) { mutableStateOf(instagramSession) }
    var revealInstagramSession by remember { mutableStateOf(false) }
    val igSessionWarning by LiveStateHolder.igSessionWarning.collectAsState()
    val dismissedIgWarningDigest by LiveStateHolder.dismissedIgWarningDigest.collectAsState()
    var igSessionStatus by remember { mutableStateOf<InstagramSessionStatus?>(null) }
    var igChecking by remember { mutableStateOf(false) }

    fun verifyIgSessionUi(rawInput: String, persist: Boolean, longToast: Boolean = false) {
        val raw = rawInput.trim()
        android.util.Log.d(
            "RaIg",
            "verifyIgSessionUi persist=$persist rawLen=${raw.length} pfx=${raw.take(4)} pct3A=${raw.contains("%3A", true)} colon=${raw.contains(':')} space=${raw.any { it.isWhitespace() }} quote=${raw.contains('"') || raw.contains('\'')}",
        )
        scope.launch {
            val clean = InstagramResolver.normalizeSessionInput(raw)
            LiveStateHolder.clearDismissedIgWarning()
            container.settings.setDismissedIgWarningDigest("")
            if (persist) {
                container.settings.setInstagramSession(clean)
            }
            if (clean.isBlank()) {
                igSessionStatus = null
                LiveStateHolder.clearDismissedIgWarning()
                id.rakeepsake.work.Notifier.cancel(context, 998)
                Toast.makeText(context, "Session ID Instagram dikosongkan", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (persist) instagramSessionField = clean
            igChecking = true
            val res = withContext(Dispatchers.IO) { InstagramResolver.verifySession(clean) }
            igSessionStatus = res
            val nextWarn = if (res.expired || res.challengeRequired) res.message else null
            LiveStateHolder.setIgSessionWarning(nextWarn, forSession = clean, force = true)
            if (nextWarn == null) id.rakeepsake.work.Notifier.cancel(context, 998)
            igChecking = false
            Toast.makeText(context, res.message, if (longToast) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        }
    }

    val igLoginLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        val capturedCookie = result.data?.getStringExtra(InstagramLoginActivity.EXTRA_COOKIE).orEmpty()
        if (capturedCookie.isNotBlank()) {
            verifyIgSessionUi(capturedCookie, persist = true, longToast = true)
        }
    }

    val relayUrl = settings.relayUrl
    var relayField by remember(relayUrl) { mutableStateOf(relayUrl) }

    val autoUpdateCheck = settings.autoUpdateCheck
    val updateState by container.updater.state.collectAsState()
    val openUpdateDialogReq by container.updater.openDialogRequested.collectAsState()

    var showQualityMenu by remember { mutableStateOf(false) }
    var showIntervalMenu by remember { mutableStateOf(false) }
    var showScheduleDialog by remember { mutableStateOf(false) }
    var showRetentionDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }
    var showUpdateDialog by remember { mutableStateOf(false) }
    var waitingInstallPermission by remember { mutableStateOf(false) }
    var infoPopup by remember { mutableStateOf<Pair<String, String>?>(null) }

    var ytdlpUpdating by remember { mutableStateOf(false) }
    var ytdlpLocalVersion by remember(settings.ytdlpVersion) { mutableStateOf(settings.ytdlpVersion) }
    LaunchedEffect(Unit) {
        if (ytdlpLocalVersion.isBlank()) {
            val detected = withContext(Dispatchers.IO) {
                runCatching { YtdlpRuntime.installedVersion(context) }.getOrDefault("")
            }
            if (detected.isNotBlank()) ytdlpLocalVersion = detected
        }
    }

    LaunchedEffect(openUpdateDialogReq) {
        if (openUpdateDialogReq) {
            showUpdateDialog = true
            container.updater.consumeOpenDialogRequest()
        }
    }

    var expandBatteryGuide by rememberSaveable { mutableStateOf(false) }
    var expandAdvanced by rememberSaveable { mutableStateOf(false) }

    val isXiaomi = remember { MonitorSurvivalHelper.isXiaomiDevice() }
    var batteryIgnored by remember { mutableStateOf(true) }
    var hasAllFilesAccess by remember { mutableStateOf(true) }
    var canInstallApks by remember { mutableStateOf(true) }

    suspend fun refreshSystemFlags() {
        val (bat, files, apk) = withContext(Dispatchers.IO) {
            val b = MonitorSurvivalHelper.isIgnoringBatteryOptimizations(context)
            val f = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                android.os.Environment.isExternalStorageManager()
            val a = container.updater.canRequestPackageInstalls(context)
            Triple(b, f, a)
        }
        batteryIgnored = bat
        hasAllFilesAccess = files
        canInstallApks = apk
    }

    LaunchedEffect(Unit) {
        refreshSystemFlags()
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    refreshSystemFlags()
                    if (waitingInstallPermission && canInstallApks) {
                        waitingInstallPermission = false
                        val cur = container.updater.state.value
                        if (cur is AppUpdater.UpdateState.ReadyToInstall) {
                            container.updater.launchInstaller(context, cur.apkFile)
                        }
                    }
                }
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(obs)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(obs) }
    }

    // Aktifkan FLAG_SECURE saat bagian Lanjutan/Session ID dibuka atau pengguna mengaktifkan perlindungan screenshot
    val window = (context as? Activity)?.window
    val secureAppliedRef = remember { booleanArrayOf(false) }
    LaunchedEffect(expandAdvanced, revealSession, revealTwitterSession, revealInstagramSession, hideSettingsScreenshots, isActiveFlow, isActiveTab) {
        val applySecure: (Boolean) -> Unit = { active ->
            val shouldSecure = active && hideSettingsScreenshots &&
                (expandAdvanced || revealSession || revealTwitterSession || revealInstagramSession)
            if (shouldSecure && !secureAppliedRef[0]) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                secureAppliedRef[0] = true
            } else if (!shouldSecure && secureAppliedRef[0]) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                secureAppliedRef[0] = false
            }
        }
        if (isActiveFlow != null) {
            isActiveFlow.collectLatest { active -> applySecure(active) }
        } else {
            applySecure(isActiveTab)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            if (secureAppliedRef[0]) {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                secureAppliedRef[0] = false
            }
        }
    }

    val libraryEntries by container.libraryEntries.collectAsState()
    val freeSpaceBytes by container.freeBytes.collectAsState()
    val totalSpaceBytes by container.totalBytes.collectAsState()
    val internalTemp by container.internalTempBytes.collectAsState()
    val totalMemStats = remember(libraryEntries, freeSpaceBytes) {
        libraryEntries?.let { list ->
            val liveDur = list.filter { it.kind == "LIVE" }.sumOf { it.durationMs }
            Triple(list.size, liveDur, freeSpaceBytes)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = bottomNavPadding + 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "hdr") {
            ScreenHeader("Setelan", "Cara kerja RaKeepsake", null)
        }

        // ---- 1. KARTU MEREK & KENANGAN (dinaikkan ke atas sesuai Audit §4.7 #3) ----
        item(key = "brand") {
            IosSettingGroup {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAboutDialog = true }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(contentAlignment = Alignment.TopCenter) {
                        Image(
                            painter = painterResource(R.drawable.app_logo),
                            contentDescription = "Logo RaKeepsake",
                            modifier = Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)),
                        )
                        Box(
                            Modifier
                                .width(24.dp)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Ra.colors.ribbon),
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("RaKeepsake v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
                            val pendingInfo = when (val st = updateState) {
                                is AppUpdater.UpdateState.Available -> st.info
                                is AppUpdater.UpdateState.ReadyToInstall -> st.info
                                else -> null
                            }
                            if (pendingInfo != null) {
                                Surface(color = Ra.colors.sunSoft, shape = RoundedCornerShape(8.dp)) {
                                    Text(
                                        "Update v${pendingInfo.versionName}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = Ra.colors.sun,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        Text("Penjaga momen live & postingan kreator", style = MaterialTheme.typography.bodySmall, color = Ra.colors.sun)
                        val statsText = totalMemStats?.let { (count, liveDur, _) ->
                            "$count kenangan tersimpan" + if (liveDur > 0) " · ${Humanizer.formatLongHoursMinutes(liveDur)} rekaman live" else ""
                        } ?: "Ketuk untuk lihat ringkasan & statistikmu"
                        Text(statsText, style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp), color = Ra.colors.textMuted)
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "Tentang RaKeepsake",
                        tint = Ra.colors.textMuted.copy(alpha = 0.72f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // ---- 1b. KARTU PEMBARUAN MENONJOL JIKA VERSI BARU TERSEDIA ----
        val bannerUpdateInfo = when (val st = updateState) {
            is AppUpdater.UpdateState.Available -> st.info
            is AppUpdater.UpdateState.ReadyToInstall -> st.info
            is AppUpdater.UpdateState.Downloading -> st.info
            else -> null
        }
        if (bannerUpdateInfo != null) {
            item(key = "update_banner") {
                Surface(
                onClick = { showUpdateDialog = true },
                color = Ra.colors.sunDim,
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.55f)),
                modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = when (updateState) {
                                is AppUpdater.UpdateState.ReadyToInstall -> "Pembaruan v${bannerUpdateInfo.versionName} siap dipasang"
                                is AppUpdater.UpdateState.Downloading -> "Mengunduh pembaruan v${bannerUpdateInfo.versionName}..."
                                else -> "Pembaruan v${bannerUpdateInfo.versionName} tersedia"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = Ra.colors.sun,
                        )
                        val sub = when (val st = updateState) {
                            is AppUpdater.UpdateState.Downloading -> {
                                if (st.totalBytes > 0L) {
                                    val pct = ((st.downloadedBytes * 100L) / st.totalBytes).coerceIn(0L, 100L)
                                    "${formatBytes(st.downloadedBytes)} / ${formatBytes(st.totalBytes)} ($pct%)"
                                } else "${formatBytes(st.downloadedBytes)} diunduh..."
                            }
                            is AppUpdater.UpdateState.ReadyToInstall -> "Ketuk Pasang untuk memperbarui aplikasi sekarang"
                            else -> "Ketuk untuk melihat daftar perubahan & perbarui"
                        }
                        Text(sub, style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Surface(
                        color = Ra.colors.sun,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text(
                            text = when (updateState) {
                                is AppUpdater.UpdateState.ReadyToInstall -> "Pasang"
                                is AppUpdater.UpdateState.Downloading -> "Lihat"
                                else -> "Update"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = Ra.colors.onSun,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        )
                    }
                }
            }
            }
        }

        // ---- 2. RINGKASAN PENYIMPANAN ----
        item(key = "storage") {
            IosSettingGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val total = totalSpaceBytes.takeIf { it > 0L } ?: (64L * 1024L * 1024L * 1024L)
                    val free = freeSpaceBytes.coerceIn(0L, total)
                    val used = (total - free).coerceAtLeast(0L)
                    val usedPct = ((used * 100L) / total).coerceIn(0L, 100L).toInt()
                    val archiveBytes = remember(libraryEntries) { libraryEntries?.sumOf { it.size } ?: 0L }
                    val isLow = free < (minFreeMb * 1024L * 1024L)

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Penyimpanan Arsip",
                            style = MaterialTheme.typography.titleMedium,
                            color = Ra.colors.text,
                        )
                        Surface(
                            color = Ra.colors.sunDim,
                            shape = RoundedCornerShape(9.dp),
                        ) {
                            Text(
                                "${formatBytes(archiveBytes)} arsip",
                                style = MaterialTheme.typography.labelMedium,
                                color = Ra.colors.sun,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }

                    LinearProgressIndicator(
                        progress = { (used.toFloat() / total.toFloat()).coerceIn(0.02f, 1f) },
                        color = if (isLow || usedPct >= 92) Ra.colors.danger else Ra.colors.sun,
                        trackColor = Ra.colors.surfaceHigh,
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
                    )

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${formatBytes(used)} terpakai dari ${formatBytes(total)} ($usedPct%)",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = Ra.colors.textSecondary,
                        )
                        Text(
                            "${formatBytes(free)} bebas",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (isLow) Ra.colors.danger else Ra.colors.sun,
                        )
                    }

                    Text(
                        "Batas aman: berhenti rekam otomatis bila sisa < ${minFreeMb} MB",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = Ra.colors.textMuted,
                    )

                    if (internalTemp.totalBytes > 0L) {
                        HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.35f))
                        Text(
                            "Penyimpanan sementara app: unduhan tertunda ${formatBytes(internalTemp.tmpPartBytes)} · mentah rekaman ${formatBytes(internalTemp.recRawBytes)}",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = Ra.colors.textSecondary,
                        )
                        if (internalTemp.tmpPartBytes > 0L) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val (cnt, freed) = container.cleanupInternalTempFilesNow()
                                        Toast.makeText(
                                            context,
                                            if (cnt > 0) "Dibersihkan $cnt berkas sementara (${formatBytes(freed)})"
                                            else "Tidak ada berkas sementara yang dapat dihapus sekarang",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                            ) {
                                Text("Bersihkan Sisa Unduhan (${formatBytes(internalTemp.tmpPartBytes)})", color = Ra.colors.sun)
                            }
                        }
                    }
                }
            }
        }

        // ---- 2b. PEMBARUAN APLIKASI ----
        item(key = "sec_update") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("PEMBARUAN APLIKASI")
                IosSettingGroup {
                    val updateSubtitle = when (val st = updateState) {
                        is AppUpdater.UpdateState.Checking -> "Memeriksa pembaruan terbaru…"
                        is AppUpdater.UpdateState.Available -> "Versi baru v${st.info.versionName} tersedia · ketuk untuk unduh"
                        is AppUpdater.UpdateState.Downloading -> {
                            if (st.totalBytes > 0L) {
                                val pct = ((st.downloadedBytes * 100L) / st.totalBytes).coerceIn(0L, 100L)
                                "Mengunduh v${st.info.versionName} ($pct% · ${formatBytes(st.downloadedBytes)})"
                            } else "Mengunduh v${st.info.versionName} (${formatBytes(st.downloadedBytes)})"
                        }
                        is AppUpdater.UpdateState.ReadyToInstall -> "v${st.info.versionName} siap dipasang — ketuk untuk instal"
                        is AppUpdater.UpdateState.UpToDate -> st.note ?: "Sudah menggunakan versi terbaru (v${BuildConfig.VERSION_NAME})"
                        is AppUpdater.UpdateState.Error -> st.message
                        AppUpdater.UpdateState.Idle -> "Versi terpasang v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"
                    }
                    val updateActionLabel = when (val st = updateState) {
                        is AppUpdater.UpdateState.Checking -> "Memeriksa…"
                        is AppUpdater.UpdateState.Available -> "Update"
                        is AppUpdater.UpdateState.Downloading -> {
                            if (st.totalBytes > 0L) "${((st.downloadedBytes * 100L) / st.totalBytes).coerceIn(0L, 100L)}%" else "Unduh…"
                        }
                        is AppUpdater.UpdateState.ReadyToInstall -> "Pasang"
                        else -> "Cek"
                    }
                    val updateActionColor = when (updateState) {
                        is AppUpdater.UpdateState.ReadyToInstall -> Ra.colors.postFg
                        else -> Ra.colors.sun
                    }
                    IosSettingRow(
                        title = "Cek Pembaruan",
                        subtitle = updateSubtitle,
                        value = updateActionLabel,
                        valueColor = updateActionColor,
                        showChevron = true,
                        onClick = {
                            val cur = updateState
                            if (cur !is AppUpdater.UpdateState.Available &&
                                cur !is AppUpdater.UpdateState.Downloading &&
                                cur !is AppUpdater.UpdateState.ReadyToInstall &&
                                cur !is AppUpdater.UpdateState.Checking
                            ) {
                                container.updater.checkNowAsync(manual = true)
                            }
                            showUpdateDialog = true
                        },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Cek pembaruan otomatis",
                        subtitle = "Periksa rilis baru secara ringan saat aplikasi dibuka",
                        toggle = true,
                        toggleValue = autoUpdateCheck,
                        onToggle = { on -> scope.launch { container.settings.setAutoUpdateCheck(on) } },
                    )
                }
            }
        }

        // ---- 3. PEREKAMAN & PEMANTAUAN ----
        item(key = "sec_record") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("PEREKAMAN & PEMANTAUAN")
                IosSettingGroup {
                    IosSettingRow(
                        title = "Monitor aktif",
                        subtitle = "Cek status siaran kreator di latar belakang",
                        toggle = true,
                        toggleValue = monitorWanted,
                        onToggle = { on ->
                            scope.launch {
                                container.settings.setMonitorWanted(on)
                                if (on) LiveMonitorService.start(context) else LiveMonitorService.stop(context)
                            }
                        },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Rekam otomatis",
                        subtitle = "Mulai sendiri begitu kreator memulai live",
                        toggle = true,
                        toggleValue = autoRecord,
                        onToggle = { on -> scope.launch { container.settings.setAutoRecord(on) } },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Jadwal rekam",
                        subtitle = if (scheduleEnabled) "${ScheduleWindow.formatMinutes(scheduleStart)} - ${ScheduleWindow.formatMinutes(scheduleEnd)}" else "Sepanjang hari (24 jam) · ketuk atur jam",
                        toggle = true,
                        toggleValue = scheduleEnabled,
                        onToggle = { on -> scope.launch { container.settings.setScheduleEnabled(on) } },
                        onClick = { showScheduleDialog = true },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Interval cek",
                        subtitle = "Frekuensi pengecekan live kreator",
                        value = "$pollSeconds detik",
                        valueColor = Ra.colors.sun,
                        showChevron = true,
                        onClick = { showIntervalMenu = true },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Kualitas rekaman",
                        subtitle = "Resolusi video prioritas saat merekam",
                        value = qualityLabel(quality),
                        valueColor = Ra.colors.sun,
                        showChevron = true,
                        onClick = { showQualityMenu = true },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Mode hemat HP low-end",
                        subtitle = "Batasi perekaman paralel menjadi 1 stream",
                        toggle = true,
                        toggleValue = maxParallel <= 1,
                        onToggle = { on -> scope.launch { container.settings.setMaxParallel(if (on) 1 else 3) } },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Daftar preset member",
                        subtitle = "Tampilkan pilihan cepat daftar member idol di menu Tambah Akun",
                        toggle = true,
                        toggleValue = showMemberPresets,
                        onToggle = { on -> scope.launch { container.settings.setShowMemberPresets(on) } },
                    )
                }
            }
        }

        // ---- 4. UNDUHAN & PENYIMPANAN ----
        item(key = "sec_download") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("UNDUHAN & PENYIMPANAN")
                IosSettingGroup {
                    IosSettingRow(
                        title = "Izinkan unduh lewat data seluler",
                        subtitle = if (!wifiOnly) {
                            "Aktif — unduhan berjalan via Wi-Fi maupun data seluler"
                        } else {
                            "Nonaktif — unduh lewat Wi-Fi saja (dijeda saat pindah ke seluler)"
                        },
                        toggle = true,
                        toggleValue = !wifiOnly,
                        onToggle = { allowCellular ->
                            val nextWifiOnly = !allowCellular
                            scope.launch {
                                container.settings.setWifiOnly(nextWifiOnly)
                                id.rakeepsake.work.YoutubeDownloadScheduler.onWifiPolicyChanged(
                                    context = container.appContext,
                                    db = container.db,
                                    wifiOnly = nextWifiOnly,
                                )
                            }
                        },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Download Audio juga",
                        subtitle = "Ikut mengunduh berkas audio (.m4a) di setiap postingan & story",
                        toggle = true,
                        toggleValue = audioOnly,
                        onToggle = { on -> scope.launch { container.settings.setAudioOnly(on) } },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Retensi otomatis",
                        subtitle = if (storageAutoDelete) "Maksimal ${storageMaxGb} GB atau > ${storageMaxDays} hari · ketuk ubah" else "Nonaktif (simpan semua) · ketuk atur batas",
                        toggle = true,
                        toggleValue = storageAutoDelete,
                        onToggle = { on -> scope.launch { container.settings.setStorageAutoDelete(on) } },
                        onClick = { showRetentionDialog = true },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Hapus setelah dipindah",
                        subtitle = "Hapus berkas asli saat dipindah ke kartu SD / folder lain",
                        toggle = true,
                        toggleValue = deleteAfterMove,
                        onToggle = { on -> scope.launch { container.settings.setDeleteAfterMove(on) } },
                    )
                    IosSettingInsetDivider()
                    val ytdlpSub = when {
                        ytdlpUpdating -> "Mengunduh pembaruan kanal NIGHTLY…"
                        ytdlpLocalVersion.isNotBlank() && settings.ytdlpLastUpdateAt > 0L ->
                            "Versi $ytdlpLocalVersion · diperbarui ${Humanizer.formatRelativeLastLive(settings.ytdlpLastUpdateAt)}"
                        ytdlpLocalVersion.isNotBlank() ->
                            "Versi $ytdlpLocalVersion · pembaruan otomatis harian aktif"
                        else -> "Kanal NIGHTLY · diperbarui berkala otomatis"
                    }
                    IosSettingRow(
                        title = "Perbarui yt-dlp (NIGHTLY)",
                        subtitle = ytdlpSub,
                        value = if (ytdlpUpdating) "Proses…" else "Perbarui",
                        valueColor = Ra.colors.sun,
                        showChevron = !ytdlpUpdating,
                        onClick = {
                            if (!ytdlpUpdating) {
                                ytdlpUpdating = true
                                scope.launch {
                                    val res = YtdlpRuntime.updateNightly(context, container.settings)
                                    if (res.version.isNotBlank()) ytdlpLocalVersion = res.version
                                    ytdlpUpdating = false
                                    Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                    )
                }
            }
        }

        // ---- 4b. CLOUD (GOOGLE DRIVE) ----
        item(key = "sec_cloud") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CloudSettingsSection(container = container)
            }
        }

        // ---- 5. NOTIFIKASI & IZIN + KETAHANAN LATAR BELAKANG ----
        item(key = "sec_notif") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("NOTIFIKASI & KETAHANAN")
                IosSettingGroup {
                    IosSettingRow(
                        title = "Izin notifikasi",
                        subtitle = "Beritahu saat live mulai & unduhan selesai",
                        showChevron = true,
                        onClick = { onRequestNotif() },
                    )
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        IosSettingInsetDivider()
                        IosSettingRow(
                            title = "Akses Semua Berkas (Storage)",
                            subtitle = if (hasAllFilesAccess) "Diizinkan (hapus & pindah langsung tanpa pop-up sistem)" else "Belum aktif (ketuk untuk beri izin penuh)",
                            value = if (hasAllFilesAccess) "✓ Aktif" else "Perlu Izin",
                            valueColor = if (hasAllFilesAccess) Ra.colors.postFg else Ra.colors.sun,
                            showChevron = !hasAllFilesAccess,
                            onClick = {
                                if (!hasAllFilesAccess) {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                                                .setData(Uri.parse("package:${context.packageName}")),
                                        )
                                    }.onFailure {
                                        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                                    }
                                }
                            },
                        )
                    }
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Optimasi Baterai",
                        subtitle = "Cegah sistem mematikan pemantau di latar belakang",
                        value = if (batteryIgnored) "✓ Tidak dibatasi" else "Dibatasi",
                        valueColor = if (batteryIgnored) Ra.colors.postFg else Ra.colors.sun,
                        showChevron = true,
                        onClick = { MonitorSurvivalHelper.openBatteryOptimizationSettings(context) },
                    )

                    if (isXiaomi) {
                        IosSettingInsetDivider()
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { expandBatteryGuide = !expandBatteryGuide }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Panduan MIUI (Xiaomi / Redmi)", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = Ra.colors.text)
                                    if (batteryIgnored) {
                                        Icon(Icons.Filled.CheckCircle, "Aman", tint = Ra.colors.postFg, modifier = Modifier.size(16.dp))
                                    }
                                }
                                Text(
                                    if (expandBatteryGuide) "Ketuk untuk tutup panduan" else "Langkah agar pemantau tidak dimatikan MIUI saat sleep",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Ra.colors.textMuted,
                                )
                            }
                            Icon(
                                imageVector = if (expandBatteryGuide) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null,
                                tint = Ra.colors.textSecondary,
                            )
                        }
                        if (expandBatteryGuide) {
                            Column(
                                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "1. Penghemat baterai: Set ke Tanpa pembatasan (wajib di MIUI agar tidak dipotong saat layar mati).\n" +
                                        "2. Aktifkan Autostart untuk RaKeepsake.\n" +
                                        "3. Di layar Recent Apps, tahan kartu RaKeepsake lalu aktifkan ikon gembok.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Ra.colors.textMuted,
                                )
                                OutlinedButton(
                                    onClick = { MonitorSurvivalHelper.openMiuiBatterySaverSettings(context) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("Penghemat baterai MIUI (Tanpa pembatasan)", color = Ra.colors.sun) }
                                OutlinedButton(
                                    onClick = { MonitorSurvivalHelper.openMiuiAutostartSettings(context) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("Buka pengaturan Autostart", color = Ra.colors.textSecondary) }
                            }
                        }
                    }
                }
            }
        }

        // ---- 6. LANJUTAN (Dilipat default dengan perlindungan Session ID - Audit §3.5 S1, §4.7 #1 & #2) ----
        item(key = "sec_adv") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("LANJUTAN")
                IosSettingGroup {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { expandAdvanced = !expandAdvanced }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Pengaturan Mahir & Keamanan", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = Ra.colors.text)
                            Text(
                                if (expandAdvanced) "Session ID tersembunyi · FLAG_SECURE aktif" else "Untuk pengguna mahir (Session ID, Relay cadangan)",
                                style = MaterialTheme.typography.bodySmall,
                                color = Ra.colors.textMuted,
                            )
                        }
                        Icon(
                            imageVector = if (expandAdvanced) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (expandAdvanced) "Tutup bagian lanjutan" else "Buka bagian lanjutan",
                            tint = Ra.colors.textSecondary,
                        )
                    }

            if (expandAdvanced) {
                HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.4f))
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // SecretField dengan masking default (`••••••••`) + Eye & Copy
                    SecretField(
                        value = tiktokSessionField,
                        onValueChange = { tiktokSessionField = it },
                        label = "TikTok Session ID",
                        placeholder = "Isi cookie sessionid...",
                        revealed = revealSession,
                        onToggleReveal = { revealSession = !revealSession },
                        onInfoClick = {
                            infoPopup = "Apa itu Session ID?" to
                                "Cookie sesi akun TikTok (`sessionid`) dipakai agar aplikasi bisa mengunduh Story dan mengakses live yang dibatasi wilayah/usia. Jaga kerahasiaannya seperti kata sandi dan jangan dibagikan dalam tangkapan layar."
                        },
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch { container.settings.setTiktokSession(tiktokSessionField) }
                            val msg = if (tiktokSessionField.isBlank()) {
                                "Session ID TikTok dikosongkan"
                            } else {
                                "Session ID TikTok disimpan dengan aman"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Simpan Session TikTok", color = Ra.colors.sun)
                    }

                    SecretField(
                        value = twitterSessionField,
                        onValueChange = { twitterSessionField = it },
                        label = "Twitter / X Session ID",
                        placeholder = "Isi cookie auth_token...",
                        revealed = revealTwitterSession,
                        onToggleReveal = { revealTwitterSession = !revealTwitterSession },
                        onInfoClick = {
                            infoPopup = "Apa itu Session ID X / Twitter?" to
                                "Cookie sesi akun X (`auth_token` saja, atau string cookie `auth_token=...; ct0=...`) dipakai agar aplikasi bisa mengunduh foto/video dari akun privat yang sudah Anda follow dan disetujui. Ambil nilai cookie dari x.com di browser, kosongkan jika tidak diperlukan, dan jaga kerahasiaannya seperti kata sandi."
                        },
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch { container.settings.setTwitterSession(twitterSessionField) }
                            val msg = if (twitterSessionField.isBlank()) {
                                "Session ID X dikosongkan"
                            } else {
                                "Session ID X disimpan dengan aman"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Simpan Session X", color = Ra.colors.sun)
                    }

                    SecretField(
                        value = instagramSessionField,
                        onValueChange = {
                            instagramSessionField = it
                            igSessionStatus = null
                        },
                        label = "Instagram Session ID",
                        placeholder = "Isi cookie sessionid atau Login IG...",
                        revealed = revealInstagramSession,
                        onToggleReveal = { revealInstagramSession = !revealInstagramSession },
                        onInfoClick = {
                            infoPopup = "Apa itu Session ID Instagram?" to
                                "Cookie sesi akun Instagram (`sessionid` atau string cookie lengkap) dipakai agar aplikasi bisa mengunduh Story, merekam Live, dan mengambil postingan akun privat yang sudah Anda follow dan disetujui (acc). Gunakan tombol Login Instagram agar lebih praktis atau tempel nilai cookie dari instagram.com, dan jaga kerahasiaannya seperti kata sandi."
                        },
                    )
                    val curSessionDigest = remember(instagramSessionField, settings.instagramSession) {
                        LiveStateHolder.sessionDigest(instagramSessionField.ifBlank { settings.instagramSession })
                    }
                    val igDangerDismissed = dismissedIgWarningDigest.isNotBlank() &&
                        dismissedIgWarningDigest == curSessionDigest
                    val activeDangerBanner = igSessionWarning
                        ?: igSessionStatus?.takeIf { !it.valid && (it.expired || it.challengeRequired) && !igDangerDismissed }?.message
                    val activeSoftWarn = igSessionStatus?.takeIf { !it.valid && !it.expired && !it.challengeRequired }?.message
                    if (activeDangerBanner != null && instagramSessionField.isNotBlank()) {
                        DismissibleNoticeBanner(
                            text = activeDangerBanner,
                            accentColor = Ra.colors.danger,
                            onDismiss = {
                                val curSession = instagramSessionField.ifBlank { settings.instagramSession }
                                igSessionStatus = null
                                LiveStateHolder.dismissIgSessionWarning(curSession)
                                id.rakeepsake.work.Notifier.cancel(context, 998)
                                scope.launch {
                                    container.settings.setDismissedIgWarningDigest(
                                        LiveStateHolder.sessionDigest(curSession),
                                    )
                                }
                            },
                        )
                    } else if (activeSoftWarn != null && instagramSessionField.isNotBlank()) {
                        DismissibleNoticeBanner(
                            text = activeSoftWarn,
                            accentColor = Ra.colors.sun,
                            onDismiss = { igSessionStatus = null },
                        )
                    } else if (igSessionStatus?.valid == true) {
                        DismissibleNoticeBanner(
                            text = igSessionStatus!!.message,
                            accentColor = Ra.colors.postFg,
                            onDismiss = { igSessionStatus = null },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                val resetCookies = igSessionWarning != null || igSessionStatus?.expired == true
                                android.util.Log.d("RaIgWebView", "Tombol Login Instagram diklik (launch InstagramLoginActivity resetCookies=$resetCookies)")
                                runCatching {
                                    igLoginLauncher.launch(InstagramLoginActivity.createIntent(context, resetCookies))
                                }.onFailure { err ->
                                    android.util.Log.e("RaIgWebView", "Gagal membuka InstagramLoginActivity: ${err.message}", err)
                                    Toast.makeText(
                                        context,
                                        "Gagal membuka halaman login WebView (${err.message}). Membuka browser eksternal…",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.instagram.com/accounts/login/")),
                                        )
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text("Login Instagram", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            enabled = !igChecking,
                            onClick = { verifyIgSessionUi(instagramSessionField, persist = true) },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text(
                                if (instagramSessionField.isBlank()) "Kosongkan" else if (igChecking) "Menguji…" else "Simpan & Tes",
                                color = Ra.colors.sun,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    OutlinedButton(
                        enabled = !igChecking && instagramSessionField.isNotBlank(),
                        onClick = { verifyIgSessionUi(instagramSessionField, persist = false) },
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text(if (igChecking) "Memeriksa Session IG…" else "Tes Session Sekarang", color = Ra.colors.textSecondary)
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Blokir screenshot di menu ini", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.textSecondary)
                            Text("Mencegah Session ID terekam oleh aplikasi rekam layar", style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp), color = Ra.colors.textMuted)
                        }
                        IosToggleSwitch(
                            checked = hideSettingsScreenshots,
                            onCheckedChange = { on -> scope.launch { container.settings.setHideSettingsScreenshots(on) } },
                            labelDesc = "Blokir screenshot",
                        )
                    }

                    HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.35f))

                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Relay cadangan (opsional)", style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
                        IconButton(
                            onClick = {
                                infoPopup = "Apa itu Relay Cadangan?" to
                                    "Server proxy Cloudflare Worker pribadi (opsional) yang dapat dipakai jika jaringan/ISP membatasi akses langsung ke API publik TikTok. Kosongkan jika koneksi normal lancar."
                            },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(Icons.Rounded.Info, "Penjelasan Relay", tint = Ra.colors.sun, modifier = Modifier.size(20.dp))
                        }
                    }
                    OutlinedTextField(
                        value = relayField,
                        onValueChange = { relayField = it },
                        placeholder = { Text("https://relaymu.workers.dev", color = Ra.colors.textMuted) },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Ra.colors.text,
                            unfocusedTextColor = Ra.colors.text,
                            focusedBorderColor = Ra.colors.sun,
                            unfocusedBorderColor = Ra.colors.outline,
                            focusedContainerColor = Ra.colors.surfaceAlt,
                            unfocusedContainerColor = Ra.colors.surfaceAlt,
                            cursorColor = Ra.colors.sun,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = {
                            scope.launch { container.settings.setRelayUrl(relayField) }
                            Toast.makeText(context, "Relay cadangan disimpan", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Simpan Relay", color = Ra.colors.sun)
                    }
                }
            }
        }
            }
        }
    }

    // Popup Interval Cek ala iOS
    if (showIntervalMenu) {
        val intervalOptions = remember {
            listOf(
                IosOptionItem(30, "30 detik", "Deteksi paling cepat saat live dimulai"),
                IosOptionItem(60, "60 detik", "Seimbang antara kecepatan & baterai", badge = "Disarankan"),
                IosOptionItem(120, "120 detik", "Hemat baterai di latar belakang"),
                IosOptionItem(300, "300 detik", "Pemantauan sangat hemat daya"),
            )
        }
        IosFloatingOptionPickerDialog(
            title = "Interval Cek Live",
            subtitle = "Seberapa sering aplikasi mengecek siaran aktif",
            options = intervalOptions,
            selectedValue = pollSeconds,
            onSelect = { sec ->
                scope.launch { container.settings.setPollSeconds(sec) }
                showIntervalMenu = false
            },
            onDismiss = { showIntervalMenu = false },
        )
    }

    // Popup Kualitas Rekaman ala iOS
    if (showQualityMenu) {
        val qualityOptions = remember {
            listOf(
                IosOptionItem("ASLI", "Sumber asli", "Kualitas penuh tanpa kompresi", badge = "Terbaik"),
                IosOptionItem("1080", "1080p", "Full HD jernih & tajam"),
                IosOptionItem("720", "720p", "Seimbang kualitas & ukuran berkas"),
                IosOptionItem("480", "480p", "Hemat penyimpanan & kuota"),
            )
        }
        IosFloatingOptionPickerDialog(
            title = "Kualitas Rekaman",
            subtitle = "Resolusi video prioritas saat merekam live",
            options = qualityOptions,
            selectedValue = quality,
            onSelect = { q ->
                scope.launch { container.settings.setQuality(q) }
                showQualityMenu = false
            },
            onDismiss = { showQualityMenu = false },
        )
    }

    // Popup Pembaruan Aplikasi ala iOS
    if (showUpdateDialog) {
        AppUpdateDialog(
            state = updateState,
            canInstallApks = canInstallApks,
            onCheckNow = { container.updater.checkNowAsync(manual = true) },
            onStartDownload = { info -> container.updater.startDownload(info) },
            onCancelDownload = { container.updater.cancelDownload() },
            onRequestInstallPermission = {
                waitingInstallPermission = true
                container.updater.openInstallPermissionSettings(context)
            },
            onInstallApk = { apkFile ->
                if (!container.updater.canRequestPackageInstalls(context)) {
                    canInstallApks = false
                    waitingInstallPermission = true
                    container.updater.openInstallPermissionSettings(context)
                } else {
                    val launched = container.updater.launchInstaller(context, apkFile)
                    if (!launched) {
                        Toast.makeText(context, "Gagal membuka pemasang paket Android.", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = { showUpdateDialog = false },
        )
    }

    // Popup Tentang & Statistik Personal ala iOS
    if (showAboutDialog) {
        IosFloatingPopupDialog(
            title = "RaKeepsake v${BuildConfig.VERSION_NAME}",
            subtitle = "Arsip Live & Postingan Kreator",
            onDismiss = { showAboutDialog = false },
            footer = {
                Button(
                    onClick = { showAboutDialog = false },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("Tutup", fontWeight = FontWeight.Bold)
                }
            },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Image(
                    painter = painterResource(R.drawable.app_logo),
                    contentDescription = null,
                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)),
                )
                Text(
                    "\"Ra\" melambangkan energi emas matahari, sedangkan \"Keepsake\" berarti kenangan berharga yang disimpan rapi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ra.colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                "Dibuat agar kamu tak pernah melewatkan momen siaran langsung, story, maupun postingan kreator favorit di ${if (showMemberPresets) "SHOWROOM, IDN Live, " else ""}TikTok, Twitter / X, dan Instagram.",
                style = MaterialTheme.typography.bodySmall,
                color = Ra.colors.textMuted,
            )
            totalMemStats?.let { (count, liveDur, free) ->
                Surface(
                    color = Ra.colors.surfaceAlt,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.08f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Statistik Kenanganmu", style = MaterialTheme.typography.labelLarge, color = Ra.colors.sun)
                        Text("• $count item tersimpan di Pustaka lokal", style = MaterialTheme.typography.bodySmall, color = Ra.colors.text)
                        Text("• Total durasi live terekam: ${Humanizer.formatLongHoursMinutes(liveDur)}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.text)
                        Text("• Ruang bebas tersisa: ${formatBytes(free)}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textMuted)
                    }
                }
            }
        }
    }

    // Popup penjelasan istilah teknis (`ⓘ`) ala iOS
    infoPopup?.let { (title, desc) ->
        IosFloatingPopupDialog(
            title = title,
            onDismiss = { infoPopup = null },
            footer = {
                Button(
                    onClick = { infoPopup = null },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("Mengerti", fontWeight = FontWeight.Bold)
                }
            },
        ) {
            Text(desc, style = MaterialTheme.typography.bodyMedium, color = Ra.colors.textSecondary)
        }
    }

    if (showScheduleDialog) {
        ScheduleDialog(
            currentStart = scheduleStart,
            currentEnd = scheduleEnd,
            onSave = { s, e ->
                scope.launch {
                    container.settings.setScheduleStart(s)
                    container.settings.setScheduleEnd(e)
                    container.settings.setScheduleEnabled(true)
                }
                showScheduleDialog = false
            },
            onDismiss = { showScheduleDialog = false },
        )
    }

    if (showRetentionDialog) {
        RetentionDialog(
            currentMaxGb = storageMaxGb,
            currentMaxDays = storageMaxDays,
            onSave = { gb, days ->
                scope.launch {
                    container.settings.setStorageMaxGb(gb)
                    container.settings.setStorageMaxDays(days)
                    container.settings.setStorageAutoDelete(true)
                }
                showRetentionDialog = false
            },
            onDismiss = { showRetentionDialog = false },
        )
    }
}

@Composable
private fun ScheduleDialog(
    currentStart: Int,
    currentEnd: Int,
    onSave: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val presets = remember {
        listOf(
            IosOptionItem(1080 to 1440, "Malam", "18:00 - 24:00 WIB"),
            IosOptionItem(1200 to 120, "Larut Malam", "20:00 - 02:00 WIB", badge = "Populer"),
            IosOptionItem(960 to 1380, "Sore - Malam", "16:00 - 23:00 WIB"),
            IosOptionItem(720 to 1440, "Siang - Malam", "12:00 - 24:00 WIB"),
        )
    }
    IosFloatingOptionPickerDialog(
        title = "Jadwal Rekam Otomatis",
        subtitle = "Di luar jam terpilih, live tetap terdeteksi tanpa rekam otomatis",
        options = presets,
        selectedValue = currentStart to currentEnd,
        onSelect = { (s, e) -> onSave(s, e) },
        onDismiss = onDismiss,
    )
}

@Composable
private fun RetentionDialog(
    currentMaxGb: Int,
    currentMaxDays: Int,
    onSave: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var maxGb by remember { mutableStateOf(currentMaxGb) }
    var maxDays by remember { mutableStateOf(currentMaxDays) }

    IosFloatingPopupDialog(
        title = "Batas Retensi Penyimpanan",
        subtitle = "Rekaman tertua dihapus otomatis saat melewati batas",
        onDismiss = onDismiss,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Batal", color = Ra.colors.textSecondary) }
                Button(
                    onClick = { onSave(maxGb, maxDays) },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) { Text("Simpan", fontWeight = FontWeight.Bold) }
            }
        },
    ) {
        Surface(
            color = Ra.colors.surfaceAlt,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.08f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Batas Kuota Penyimpanan", style = MaterialTheme.typography.labelLarge, color = Ra.colors.sun)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(5, 10, 20, 50, 100).forEach { gb ->
                        val active = maxGb == gb
                        Surface(
                            onClick = { maxGb = gb },
                            color = if (active) Ra.colors.sun else Ra.colors.surfaceHigh,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    "${gb}G",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (active) Ra.colors.onSun else Ra.colors.textSecondary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.32f))
                Text("Maksimal Umur Berkas", style = MaterialTheme.typography.labelLarge, color = Ra.colors.sun)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(3, 7, 14, 30).forEach { d ->
                        val active = maxDays == d
                        Surface(
                            onClick = { maxDays = d },
                            color = if (active) Ra.colors.sun else Ra.colors.surfaceHigh,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 42.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    "$d hr",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (active) Ra.colors.onSun else Ra.colors.textSecondary,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun qualityLabel(q: String) = when (q) {
    "ASLI" -> "Sumber asli"
    "1080" -> "1080p"
    "720" -> "720p"
    "480" -> "480p"
    else -> q
}

@Composable
internal fun SettingGroup(content: @Composable () -> Unit) {
    IosSettingGroup { content() }
}

@Composable
private fun AppUpdateDialog(
    state: AppUpdater.UpdateState,
    canInstallApks: Boolean,
    onCheckNow: () -> Unit,
    onStartDownload: (AppUpdater.ReleaseInfo) -> Unit,
    onCancelDownload: () -> Unit,
    onRequestInstallPermission: () -> Unit,
    onInstallApk: (java.io.File) -> Unit,
    onDismiss: () -> Unit,
) {
    val dialogTitle = when (state) {
        is AppUpdater.UpdateState.Available -> "Pembaruan Tersedia"
        is AppUpdater.UpdateState.Downloading -> "Mengunduh Pembaruan"
        is AppUpdater.UpdateState.ReadyToInstall -> "Siap Dipasang"
        is AppUpdater.UpdateState.UpToDate -> "Versi Aplikasi"
        is AppUpdater.UpdateState.Error -> "Gagal Memeriksa Update"
        else -> "Cek Pembaruan"
    }
    IosFloatingPopupDialog(
        title = dialogTitle,
        onDismiss = onDismiss,
        footer = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (state) {
                    is AppUpdater.UpdateState.Downloading -> {
                        OutlinedButton(
                            onClick = onCancelDownload,
                            border = BorderStroke(1.dp, Ra.colors.danger.copy(alpha = 0.55f)),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("Batalkan", color = Ra.colors.danger)
                        }
                    }
                    is AppUpdater.UpdateState.Checking -> {
                        OutlinedButton(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("Tutup", color = Ra.colors.textMuted)
                        }
                    }
                    is AppUpdater.UpdateState.Available -> {
                        OutlinedButton(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text("Nanti", color = Ra.colors.textMuted) }
                        Button(
                            onClick = { onStartDownload(state.info) },
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Download, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Unduh", fontWeight = FontWeight.Bold)
                        }
                    }
                    is AppUpdater.UpdateState.ReadyToInstall -> {
                        OutlinedButton(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text("Nanti", color = Ra.colors.textMuted) }
                        Button(
                            onClick = {
                                if (!canInstallApks) onRequestInstallPermission() else onInstallApk(state.apkFile)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text(if (!canInstallApks) "Izinkan APK" else "Pasang", fontWeight = FontWeight.Bold)
                        }
                    }
                    is AppUpdater.UpdateState.Error -> {
                        OutlinedButton(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text("Tutup", color = Ra.colors.textMuted) }
                        Button(
                            onClick = {
                                if (state.retryInfo != null) onStartDownload(state.retryInfo) else onCheckNow()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Coba Lagi", fontWeight = FontWeight.Bold)
                        }
                    }
                    is AppUpdater.UpdateState.UpToDate, AppUpdater.UpdateState.Idle -> {
                        OutlinedButton(
                            onClick = onDismiss,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) { Text("Tutup", color = Ra.colors.textMuted) }
                        Button(
                            onClick = onCheckNow,
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Cek Ulang", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
    ) {
        when (state) {
            is AppUpdater.UpdateState.Checking -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), color = Ra.colors.sun, strokeWidth = 2.5.dp)
                    Text("Memeriksa pembaruan terbaru…", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.textSecondary)
                }
            }
            is AppUpdater.UpdateState.UpToDate -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Filled.CheckCircle, null, tint = Ra.colors.postFg, modifier = Modifier.size(22.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "RaKeepsake v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
                            style = MaterialTheme.typography.titleMedium,
                            color = Ra.colors.text,
                        )
                        Text(
                            state.note ?: "Kamu sudah memakai versi terbaru.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textSecondary,
                        )
                    }
                }
            }
            is AppUpdater.UpdateState.Available -> {
                UpdateInfoDetails(state.info)
            }
            is AppUpdater.UpdateState.Downloading -> {
                Text(
                    "Mengunduh v${state.info.versionName} (${state.info.apkFileName})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Ra.colors.text,
                )
                val hasTotal = state.totalBytes > 0L
                if (hasTotal) {
                    val frac = (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { frac },
                        color = Ra.colors.sun,
                        trackColor = Ra.colors.surfaceHigh,
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
                    )
                    val pct = (frac * 100f).toInt().coerceIn(0, 100)
                    Text(
                        "${formatBytes(state.downloadedBytes)} / ${formatBytes(state.totalBytes)} ($pct%)",
                        style = MaterialTheme.typography.labelMedium,
                        color = Ra.colors.sun,
                    )
                } else {
                    LinearProgressIndicator(
                        color = Ra.colors.sun,
                        trackColor = Ra.colors.surfaceHigh,
                        modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
                    )
                    Text(
                        "${formatBytes(state.downloadedBytes)} diunduh…",
                        style = MaterialTheme.typography.labelMedium,
                        color = Ra.colors.sun,
                    )
                }
            }
            is AppUpdater.UpdateState.ReadyToInstall -> {
                UpdateInfoDetails(state.info)
                if (!canInstallApks) {
                    Surface(
                        color = Ra.colors.sunDim,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.5f)),
                    ) {
                        Text(
                            "Aktifkan izin \"Izinkan dari sumber ini\" agar RaKeepsake dapat memasang APK pembaruan secara langsung.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.text,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.CheckCircle, null, tint = Ra.colors.postFg, modifier = Modifier.size(18.dp))
                        Text("APK terverifikasi & siap dipasang.", style = MaterialTheme.typography.bodySmall, color = Ra.colors.postFg)
                    }
                }
            }
            is AppUpdater.UpdateState.Error -> {
                Text(state.message, style = MaterialTheme.typography.bodyMedium, color = Ra.colors.danger)
            }
            AppUpdater.UpdateState.Idle -> {
                Text(
                    "Versi terpasang: v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Ra.colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun UpdateInfoDetails(info: AppUpdater.ReleaseInfo) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(color = Ra.colors.surface, shape = RoundedCornerShape(8.dp)) {
                Text(
                    "v${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelMedium,
                    color = Ra.colors.textMuted,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            Text("→", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.sun)
            Surface(color = Ra.colors.sunSoft, shape = RoundedCornerShape(8.dp)) {
                Text(
                    "v${info.versionName}",
                    style = MaterialTheme.typography.labelLarge,
                    color = Ra.colors.sun,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            if (info.sizeBytes > 0L) {
                Text(
                    "· ${formatBytes(info.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ra.colors.textMuted,
                )
            }
        }
        id.rakeepsake.shared.ui.SharedUpdateChangelogBox(
            versionName = info.versionName,
            changelog = info.changelog,
            containerColor = Ra.colors.surface,
            maxHeight = 260.dp,
        )
    }
}
