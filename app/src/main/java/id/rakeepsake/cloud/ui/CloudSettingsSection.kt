package id.rakeepsake.cloud.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.google.android.gms.common.api.ApiException
import id.rakeepsake.cloud.CloudSettings
import id.rakeepsake.cloud.data.UploadState
import id.rakeepsake.cloud.drive.GoogleAuthManager
import id.rakeepsake.data.AppContainer
import id.rakeepsake.shared.ui.IosFloatingPopupDialog
import id.rakeepsake.shared.ui.IosSectionLabel
import id.rakeepsake.shared.ui.IosSettingGroup
import id.rakeepsake.shared.ui.IosSettingInsetDivider
import id.rakeepsake.shared.ui.IosSettingRow
import id.rakeepsake.ui.Ra
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Bagian pengaturan "Cloud" (Google Drive) yang disisipkan pada layar Setelan.
 * Seluruh teks mengikuti Bagian 9 spec secara persis.
 */
@Composable
fun CloudSettingsSection(container: AppContainer) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val cloud by container.cloudSettingsFlow.collectAsState()
    val cloudUploads by container.cloudUploadsFlow.collectAsState()
    val accounts by container.accountsFlow.collectAsState()
    val autoDeleteAccountCount = remember(accounts) { accounts.count { it.deleteAfterUpload } }

    var connecting by remember { mutableStateOf(false) }
    var disconnecting by remember { mutableStateOf(false) }
    var showAccountChooser by remember { mutableStateOf(false) }
    var pendingPickedEmail by rememberSaveable { mutableStateOf<String?>(null) }
    var unregisteredSha1Dialog by remember { mutableStateOf<String?>(null) }

    var signingSha1 by remember { mutableStateOf<String?>(null) }
    val attemptedSilentPhotoEmails = remember { java.util.Collections.synchronizedSet(HashSet<String>()) }
    LaunchedEffect(Unit) {
        signingSha1 = withContext(Dispatchers.IO) {
            container.googleAuthManager.getSigningSha1()
        }
    }
    LaunchedEffect(cloud.cloudEnabled, cloud.connectedAccountEmail) {
        if (cloud.cloudEnabled && !cloud.connectedAccountEmail.isNullOrBlank() &&
            cloud.photoFor(cloud.connectedAccountEmail) == null
        ) {
            withContext(Dispatchers.IO) {
                container.googleAuthManager.refreshConnectedProfileIfMissing()
            }
        }
    }
    val (needsReconnectReason, hasNeedsReconnect, hasQuotaFull) = remember(cloudUploads) {
        var reason: String? = null
        var reconnect = false
        var quota = false
        for (item in cloudUploads) {
            when (item.state) {
                UploadState.NEEDS_RECONNECT -> {
                    if (!reconnect) reason = item.lastError
                    reconnect = true
                }
                UploadState.QUOTA_FULL -> quota = true
                else -> {}
            }
            if (reconnect && quota) break
        }
        Triple(reason, reconnect, quota)
    }

    fun formatAuthApiError(e: ApiException): GoogleAuthManager.AuthFailureInfo =
        GoogleAuthManager.classifyAuthorizationError(e, signingSha1)

    fun showGrantToast(outcome: GoogleAuthManager.GrantOutcome, emailHint: String?) {
        val msg = when {
            !outcome.granted -> "Gagal mendapatkan izin Google Drive."
            outcome.switchedAccount && outcome.queuedLocalCount > 0 ->
                "Terhubung ke Drive baru (${emailHint ?: "akun Google"}). ${outcome.queuedLocalCount} berkas lokal mulai diunggah."
            outcome.switchedAccount ->
                "Terhubung ke akun Google baru (${emailHint ?: "akun Google"})."
            else -> "Google Drive berhasil terhubung."
        }
        Toast.makeText(context, msg, if (outcome.switchedAccount) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    val authLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { activityResult ->
        val data = activityResult.data
        val pickedFallback = pendingPickedEmail
        if (data == null) {
            connecting = false
            pendingPickedEmail = null
            val msg = if (activityResult.resultCode == Activity.RESULT_CANCELED) {
                "Otorisasi Google Drive dibatalkan."
            } else {
                "Otorisasi Google Drive gagal (resultCode=${activityResult.resultCode})."
            }
            Log.w("CloudSettings", "authLauncher selesai tanpa Intent (resultCode=${activityResult.resultCode})")
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                val res = container.googleAuthManager.getAuthorizationResultFromIntent(context, data)
                val outcome = container.googleAuthManager.onAuthorizationGranted(res, fallbackAccountEmail = pickedFallback)
                showGrantToast(outcome, pickedFallback)
            } catch (e: ApiException) {
                val info = formatAuthApiError(e)
                Log.w("CloudSettings", "authLauncher ApiException statusCode=${e.statusCode} kind=${info.kind} sha1=${info.signingSha1}")
                if (info.kind == GoogleAuthManager.AuthFailureKind.UNREGISTERED_APP) {
                    unregisteredSha1Dialog = info.signingSha1 ?: signingSha1 ?: "Tidak terbaca"
                }
                Toast.makeText(context, info.userMessage, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                Log.w("CloudSettings", "authLauncher error: ${t.javaClass.simpleName}")
                Toast.makeText(context, "Gagal menghubungkan: ${t.message}", Toast.LENGTH_SHORT).show()
            } finally {
                connecting = false
                pendingPickedEmail = null
            }
        }
    }

    fun authorizeAccount(accountEmail: String?) {
        connecting = true
        pendingPickedEmail = accountEmail
        scope.launch {
            try {
                val authResult = container.googleAuthManager.requestAuthorization(
                    context = context,
                    accountEmail = accountEmail,
                )
                if (authResult.hasResolution()) {
                    val sender = container.googleAuthManager.buildResolutionIntentSender(authResult)
                    authLauncher.launch(IntentSenderRequest.Builder(sender).build())
                } else {
                    val outcome = container.googleAuthManager.onAuthorizationGranted(
                        authResult,
                        fallbackAccountEmail = accountEmail,
                    )
                    connecting = false
                    pendingPickedEmail = null
                    showGrantToast(outcome, accountEmail)
                }
            } catch (e: ApiException) {
                connecting = false
                pendingPickedEmail = null
                val info = formatAuthApiError(e)
                Log.w("CloudSettings", "authorizeAccount ApiException statusCode=${e.statusCode} kind=${info.kind} sha1=${info.signingSha1}")
                if (info.kind == GoogleAuthManager.AuthFailureKind.UNREGISTERED_APP) {
                    unregisteredSha1Dialog = info.signingSha1 ?: signingSha1 ?: "Tidak terbaca"
                }
                Toast.makeText(context, info.userMessage, Toast.LENGTH_LONG).show()
            } catch (t: Throwable) {
                connecting = false
                pendingPickedEmail = null
                Log.w("CloudSettings", "authorizeAccount error: ${t.javaClass.simpleName}")
                Toast.makeText(context, "Gagal menghubungkan: ${t.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val accountPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { pickerResult ->
        if (pickerResult.resultCode != Activity.RESULT_OK) {
            connecting = false
            pendingPickedEmail = null
            Toast.makeText(context, "Pemilihan akun Google dibatalkan.", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        val selectedEmail = GoogleAuthManager.extractSelectedAccountName(pickerResult.data)
        if (selectedEmail == null) {
            connecting = false
            pendingPickedEmail = null
            Toast.makeText(context, "Akun Google tidak terbaca dari pemilih akun.", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        scope.launch { container.cloudSettings.addKnownGoogleAccount(selectedEmail) }
        authorizeAccount(selectedEmail)
    }

    fun launchSystemAccountPicker() {
        if (connecting || disconnecting) return
        connecting = true
        pendingPickedEmail = null
        val pickerIntent = container.googleAuthManager.buildChooseGoogleAccountIntent(
            selectedEmailHint = if (cloud.cloudEnabled) cloud.connectedAccountEmail else null,
        )
        try {
            accountPickerLauncher.launch(pickerIntent)
        } catch (_: ActivityNotFoundException) {
            authorizeAccount(accountEmail = if (cloud.cloudEnabled) cloud.connectedAccountEmail else null)
        }
    }

    fun startConnectFlow() {
        if (connecting || disconnecting) return
        showAccountChooser = true
    }

    IosSectionLabel("Cloud")
    IosSettingGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val activeEmail = cloud.connectedAccountEmail?.takeIf { it.isNotBlank() }
                if (cloud.cloudEnabled && activeEmail != null) {
                    GoogleAccountAvatar(
                        email = activeEmail,
                        photoUrl = cloud.photoFor(activeEmail),
                        size = 46.dp,
                        highlighted = !hasNeedsReconnect && !hasQuotaFull,
                    )
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val activeEmail = cloud.connectedAccountEmail?.takeIf { it.isNotBlank() }
                    val headlineText = if (cloud.cloudEnabled) {
                        cloud.displayNameFor(activeEmail)
                            ?: activeEmail?.let(::formatGoogleDisplayName)
                            ?: "Google Drive Terhubung"
                    } else {
                        "Google Drive"
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = headlineText,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (cloud.cloudEnabled) Ra.colors.text else Ra.colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (cloud.cloudEnabled) {
                            val badgeBg = if (hasNeedsReconnect || hasQuotaFull) Ra.colors.liveSoft else Ra.colors.postBg
                            val badgeFg = if (hasNeedsReconnect || hasQuotaFull) Ra.colors.danger else Ra.colors.postFg
                            Surface(color = badgeBg, shape = RoundedCornerShape(8.dp)) {
                                Text(
                                    text = if (hasNeedsReconnect) "Perlu Izin" else if (hasQuotaFull) "Penuh" else "Terhubung",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    color = badgeFg,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    if (cloud.cloudEnabled && hasNeedsReconnect) {
                        Text(
                            text = needsReconnectReason?.takeIf { it.isNotBlank() }
                                ?: "Izin Google Drive hilang. Hubungkan ulang.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.danger,
                        )
                    } else if (cloud.cloudEnabled && hasQuotaFull) {
                        Text(
                            text = "Penyimpanan Google Drive penuh. File lokal tidak dihapus.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.danger,
                        )
                    } else if (cloud.cloudEnabled && activeEmail != null) {
                        Text(
                            text = activeEmail,
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = "Belum terhubung · Simpan otomatis ke Drive pribadi",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textMuted,
                        )
                    }
                }
            }

            Text(
                text = "File disimpan di Google Drive milikmu, di folder \"RaKeepsake\". Aplikasi hanya bisa mengakses file yang diunggahnya sendiri.",
                style = MaterialTheme.typography.bodySmall,
                color = Ra.colors.textMuted,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (!cloud.cloudEnabled) {
                    Button(
                        enabled = !connecting,
                        onClick = { startConnectFlow() },
                        colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        if (connecting) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ra.colors.onSun)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Hubungkan Google Drive", style = MaterialTheme.typography.labelLarge)
                    }
                } else {
                    if (hasNeedsReconnect) {
                        Button(
                            enabled = !connecting,
                            onClick = { startConnectFlow() },
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text("Hubungkan Ulang", style = MaterialTheme.typography.labelLarge)
                        }
                    } else {
                        OutlinedButton(
                            enabled = !connecting && !disconnecting,
                            onClick = { startConnectFlow() },
                            border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text("Ganti Akun", style = MaterialTheme.typography.labelLarge, color = Ra.colors.sun)
                        }
                    }
                    OutlinedButton(
                        enabled = !disconnecting,
                        onClick = {
                            disconnecting = true
                            scope.launch {
                                try {
                                    container.googleAuthManager.disconnect()
                                    Toast.makeText(context, "Koneksi Google Drive diputus.", Toast.LENGTH_SHORT).show()
                                } finally {
                                    disconnecting = false
                                }
                            }
                        },
                        border = BorderStroke(1.dp, Ra.colors.danger.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text(
                            "Putuskan",
                            style = MaterialTheme.typography.labelLarge,
                            color = Ra.colors.danger,
                        )
                    }
                }
            }
        }

        IosSettingInsetDivider()

        val switchesEnabled = cloud.cloudEnabled
        IosSettingRow(
            title = "Upload otomatis",
            subtitle = "Masukkan rekaman dan postingan baru ke antrean Drive secara otomatis",
            toggle = true,
            toggleValue = cloud.autoUpload,
            enabled = switchesEnabled,
            onToggle = { on -> scope.launch { container.cloudSettings.setAutoUpload(on) } },
        )
        IosSettingInsetDivider()
        IosSettingRow(
            title = "Hanya lewat Wi-Fi",
            subtitle = "Tunda unggahan saat memakai data seluler",
            toggle = true,
            toggleValue = cloud.wifiOnly,
            enabled = switchesEnabled,
            onToggle = { on -> scope.launch { container.cloudSettings.setWifiOnly(on) } },
        )
        IosSettingInsetDivider()
        IosSettingRow(
            title = "Hanya saat mengisi daya",
            subtitle = "Unggah ke Drive hanya ketika ponsel terhubung ke pengisi daya",
            toggle = true,
            toggleValue = cloud.chargingOnly,
            enabled = switchesEnabled,
            onToggle = { on -> scope.launch { container.cloudSettings.setChargingOnly(on) } },
        )
        IosSettingInsetDivider()
        IosSettingRow(
            title = "Hapus file lokal setelah terunggah",
            subtitle = if (autoDeleteAccountCount > 0) {
                "Sekarang diatur per akun ($autoDeleteAccountCount akun aktif) di tab Akun → Detail Akun"
            } else {
                "Sekarang diatur per akun di tab Akun → Detail Akun"
            },
            value = if (autoDeleteAccountCount > 0) "$autoDeleteAccountCount akun" else "Per akun",
            valueColor = if (autoDeleteAccountCount > 0) Ra.colors.sun else Ra.colors.textMuted,
        )
    }

    if (showAccountChooser) {
        val selectableAccounts = remember(cloud, showAccountChooser) {
            container.googleAuthManager.listSelectableGoogleAccounts(cloud)
        }
        LaunchedEffect(showAccountChooser, selectableAccounts) {
            if (showAccountChooser) {
                withContext(Dispatchers.IO) {
                    selectableAccounts
                        .asSequence()
                        .filter { cloud.photoFor(it) == null && attemptedSilentPhotoEmails.add(it.lowercase()) }
                        .take(3)
                        .forEach { email ->
                            container.googleAuthManager.prefetchProfileSilentlyIfConsented(email)
                        }
                }
            }
        }
        GoogleAccountChooserDialog(
            accounts = selectableAccounts,
            cloud = cloud,
            activeEmail = if (cloud.cloudEnabled) cloud.connectedAccountEmail else null,
            lastUsedEmail = if (!cloud.cloudEnabled) cloud.lastConnectedEmail else null,
            onSelectAccount = { pickedEmail ->
                showAccountChooser = false
                authorizeAccount(pickedEmail)
            },
            onPickFromDevice = {
                showAccountChooser = false
                launchSystemAccountPicker()
            },
            onDisconnect = if (cloud.cloudEnabled) {
                {
                    showAccountChooser = false
                    disconnecting = true
                    scope.launch {
                        try {
                            container.googleAuthManager.disconnect()
                            Toast.makeText(context, "Koneksi Google Drive diputus.", Toast.LENGTH_SHORT).show()
                        } finally {
                            disconnecting = false
                        }
                    }
                }
            } else null,
            onDismiss = { showAccountChooser = false },
        )
    }

    unregisteredSha1Dialog?.let { sha1 ->
        IosFloatingPopupDialog(
            title = "SHA-1 APK Belum Terdaftar",
            subtitle = "Google Cloud Console OAuth 2.0 Android",
            onDismiss = { unregisteredSha1Dialog = null },
            footer = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = { unregisteredSha1Dialog = null },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("Tutup", color = Ra.colors.textMuted)
                    }
                    Button(
                        onClick = {
                            clipboard.setText(AnnotatedString(sha1))
                            Toast.makeText(context, "SHA-1 disalin ke clipboard.", Toast.LENGTH_SHORT).show()
                            unregisteredSha1Dialog = null
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("Salin SHA-1", fontWeight = FontWeight.Bold)
                    }
                }
            },
        ) {
            Text(
                "Google Play Services menolak koneksi Drive karena sertifikat penandatanganan APK ini " +
                    "belum terdaftar di Google Cloud Console (OAuth 2.0 Android untuk id.rakeepsake).\n\n" +
                    "SHA-1 APK terpasang:\n$sha1\n\n" +
                    "Daftarkan SHA-1 di Google Cloud Console, atau pasang APK rilis bertanda tangan resmi.",
                style = MaterialTheme.typography.bodySmall,
                color = Ra.colors.textSecondary,
            )
        }
    }
}

@Composable
private fun GoogleAccountChooserDialog(
    accounts: List<String>,
    cloud: CloudSettings.Snapshot,
    activeEmail: String?,
    lastUsedEmail: String?,
    onSelectAccount: (String) -> Unit,
    onPickFromDevice: () -> Unit,
    onDisconnect: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val heroEmail = activeEmail?.takeIf { it.isNotBlank() }
        ?: lastUsedEmail?.takeIf { it.isNotBlank() }
        ?: accounts.firstOrNull()
    val otherAccounts = remember(accounts, heroEmail) {
        accounts.filterNot { heroEmail != null && it.equals(heroEmail, ignoreCase = true) }
    }

    IosFloatingPopupDialog(
        title = "Akun Google Drive",
        subtitle = "Simpan cadangan ke folder \"RaKeepsake\"",
        onDismiss = onDismiss,
        scrollable = true,
    ) {
        if (heroEmail != null) {
            val isHeroConnected = activeEmail != null && heroEmail.equals(activeEmail, ignoreCase = true)
            val heroPhoto = cloud.photoFor(heroEmail)
            val heroDisplayName = cloud.displayNameFor(heroEmail) ?: formatGoogleDisplayName(heroEmail)
            Surface(
                color = Ra.colors.surfaceAlt,
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(
                    1.dp,
                    if (isHeroConnected) Ra.colors.sun.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.10f),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .clickable { onSelectAccount(heroEmail) },
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GoogleAccountAvatar(
                        email = heroEmail,
                        photoUrl = heroPhoto,
                        size = 48.dp,
                        highlighted = isHeroConnected,
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = heroDisplayName,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Ra.colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Surface(
                                color = if (isHeroConnected) Ra.colors.sunSoft else Ra.colors.surfaceHigh,
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(
                                    text = if (isHeroConnected) "Aktif" else "Terakhir dipakai",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (isHeroConnected) Ra.colors.sun else Ra.colors.textMuted,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Text(
                            text = heroEmail,
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isHeroConnected) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Ra.colors.sun),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "Terhubung",
                                tint = Ra.colors.onSun,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = Ra.colors.textMuted,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        Surface(
            color = Ra.colors.surfaceAlt,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(0.8.dp, Color.White.copy(alpha = 0.08f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                otherAccounts.forEachIndexed { idx, email ->
                    if (idx > 0) {
                        HorizontalDivider(
                            color = Ra.colors.outline.copy(alpha = 0.34f),
                            thickness = 0.6.dp,
                            modifier = Modifier.padding(start = 66.dp, end = 16.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectAccount(email) }
                            .heightIn(min = 58.dp)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        GoogleAccountAvatar(
                            email = email,
                            photoUrl = cloud.photoFor(email),
                            size = 38.dp,
                            highlighted = false,
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                text = cloud.displayNameFor(email) ?: formatGoogleDisplayName(email),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Ra.colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = email,
                                style = MaterialTheme.typography.bodySmall,
                                color = Ra.colors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = Ra.colors.textMuted.copy(alpha = 0.72f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (otherAccounts.isNotEmpty()) {
                    HorizontalDivider(
                        color = Ra.colors.outline.copy(alpha = 0.34f),
                        thickness = 0.6.dp,
                        modifier = Modifier.padding(start = 66.dp, end = 16.dp),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onPickFromDevice)
                        .heightIn(min = 58.dp)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Ra.colors.sunSoft),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PersonAdd,
                            contentDescription = null,
                            tint = Ra.colors.sun,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = "Pilih / tambahkan akun Google lain",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = Ra.colors.text,
                        )
                        Text(
                            text = "Lihat semua akun di perangkat atau masuk akun baru",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textMuted,
                        )
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = Ra.colors.textMuted.copy(alpha = 0.72f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        if (onDisconnect != null) {
            Surface(
                color = Ra.colors.liveSoft.copy(alpha = 0.65f),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(0.9.dp, Ra.colors.danger.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(onClick = onDisconnect),
            ) {
                Row(
                    modifier = Modifier
                        .heightIn(min = 50.dp)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "Putuskan koneksi Google Drive",
                        style = MaterialTheme.typography.labelLarge,
                        color = Ra.colors.danger,
                    )
                }
            }
        }
    }
}

@Composable
private fun GoogleAccountAvatar(
    email: String,
    photoUrl: String?,
    size: Dp,
    highlighted: Boolean,
) {
    val context = LocalContext.current
    val palette = listOf(
        Color(0xFF4285F4),
        Color(0xFF0F9D58),
        Color(0xFFE06C75),
        Color(0xFFAB47BC),
        Color(0xFF26A69A),
        Color(0xFFE67C2B),
    )
    val bgColor = remember(email) { palette[abs(email.lowercase().hashCode()) % palette.size] }
    val initial = remember(email) { email.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "G" }
    var photoLoaded by remember(photoUrl) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(size)
            .then(
                if (highlighted) {
                    Modifier
                        .clip(CircleShape)
                        .background(Ra.colors.sun)
                        .padding(2.dp)
                } else {
                    Modifier
                },
            )
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        if (!photoLoaded) {
            Text(
                text = initial,
                style = if (size >= 44.dp) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
        if (!photoUrl.isNullOrBlank()) {
            val req = remember(photoUrl) {
                ImageRequest.Builder(context)
                    .data(photoUrl)
                    .size(160)
                    .allowRgb565(true)
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = req,
                contentDescription = "Foto profil $email",
                contentScale = ContentScale.Crop,
                onSuccess = { photoLoaded = true },
                onError = { photoLoaded = false },
                modifier = Modifier.fillMaxSize().clip(CircleShape),
            )
        }
    }
}

private fun formatGoogleDisplayName(email: String): String =
    email.substringBefore('@').ifBlank { email }
