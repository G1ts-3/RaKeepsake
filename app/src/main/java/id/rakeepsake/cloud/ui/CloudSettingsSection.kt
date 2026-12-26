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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.android.gms.common.api.ApiException
import kotlin.math.abs
import id.rakeepsake.cloud.data.UploadState
import id.rakeepsake.cloud.drive.GoogleAuthManager
import id.rakeepsake.data.AppContainer
import id.rakeepsake.ui.Ra
import id.rakeepsake.ui.SectionLabel
import id.rakeepsake.ui.SettingGroup
import id.rakeepsake.ui.SettingRow
import kotlinx.coroutines.launch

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
    androidx.compose.runtime.LaunchedEffect(Unit) {
        signingSha1 = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            container.googleAuthManager.getSigningSha1()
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

    SectionLabel("Cloud")
    SettingGroup {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val isConnected = cloud.cloudEnabled
                Icon(
                    imageVector = when {
                        !isConnected -> Icons.Filled.CloudOff
                        hasNeedsReconnect || hasQuotaFull -> Icons.Filled.WarningAmber
                        else -> Icons.Filled.CloudDone
                    },
                    contentDescription = null,
                    tint = when {
                        !isConnected -> Ra.colors.textMuted
                        hasNeedsReconnect || hasQuotaFull -> Ra.colors.danger
                        else -> Ra.colors.postFg
                    },
                    modifier = Modifier.size(22.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val statusText = if (cloud.cloudEnabled) {
                        val accountLabel = cloud.connectedAccountEmail?.takeIf { it.isNotBlank() } ?: "akun Google"
                        "Terhubung sebagai $accountLabel"
                    } else {
                        "Belum terhubung"
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.titleMedium,
                        color = if (cloud.cloudEnabled) Ra.colors.text else Ra.colors.textSecondary,
                    )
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
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        if (connecting) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ra.colors.onSun)
                            Spacer(Modifier.width(8.dp))
                        } else {
                            Icon(Icons.Filled.Cloud, null, modifier = Modifier.size(18.dp))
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
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        ) {
                            Text("Hubungkan Ulang", style = MaterialTheme.typography.labelLarge)
                        }
                    } else {
                        OutlinedButton(
                            enabled = !connecting && !disconnecting,
                            onClick = { startConnectFlow() },
                            border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.6f)),
                            shape = RoundedCornerShape(12.dp),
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
                        shape = RoundedCornerShape(12.dp),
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

        HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.4f))

        val switchesEnabled = cloud.cloudEnabled
        SettingRow(
            title = "Upload otomatis",
            subtitle = "Masukkan rekaman dan postingan baru ke antrean Drive secara otomatis",
            toggle = true,
            toggleValue = cloud.autoUpload,
            enabled = switchesEnabled,
            onToggle = { on -> scope.launch { container.cloudSettings.setAutoUpload(on) } },
        )
        HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.25f))
        SettingRow(
            title = "Hanya lewat Wi-Fi",
            subtitle = "Tunda unggahan saat memakai data seluler",
            toggle = true,
            toggleValue = cloud.wifiOnly,
            enabled = switchesEnabled,
            onToggle = { on -> scope.launch { container.cloudSettings.setWifiOnly(on) } },
        )
        HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.25f))
        SettingRow(
            title = "Hanya saat mengisi daya",
            subtitle = "Unggah ke Drive hanya ketika ponsel terhubung ke pengisi daya",
            toggle = true,
            toggleValue = cloud.chargingOnly,
            enabled = switchesEnabled,
            onToggle = { on -> scope.launch { container.cloudSettings.setChargingOnly(on) } },
        )
        HorizontalDivider(color = Ra.colors.outline.copy(alpha = 0.25f))
        SettingRow(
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
        GoogleAccountChooserDialog(
            accounts = selectableAccounts,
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
        AlertDialog(
            onDismissRequest = { unregisteredSha1Dialog = null },
            containerColor = Ra.colors.surfaceAlt,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "SHA-1 APK Belum Terdaftar",
                    style = MaterialTheme.typography.titleMedium,
                    color = Ra.colors.text,
                )
            },
            text = {
                Text(
                    "Google Play Services menolak koneksi Drive karena sertifikat penandatanganan APK ini " +
                        "belum terdaftar di Google Cloud Console (OAuth 2.0 Android untuk id.rakeepsake).\n\n" +
                        "SHA-1 APK terpasang:\n$sha1\n\n" +
                        "Daftarkan SHA-1 di Google Cloud Console, atau pasang APK rilis bertanda tangan resmi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ra.colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        clipboard.setText(AnnotatedString(sha1))
                        Toast.makeText(context, "SHA-1 disalin ke clipboard.", Toast.LENGTH_SHORT).show()
                        unregisteredSha1Dialog = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text("Salin SHA-1")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { unregisteredSha1Dialog = null },
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text("Tutup", color = Ra.colors.textMuted)
                }
            },
        )
    }
}

@Composable
private fun GoogleAccountChooserDialog(
    accounts: List<String>,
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = Ra.colors.surface,
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(1.dp, Ra.colors.outline.copy(alpha = 0.65f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .widthIn(max = 420.dp),
        ) {
            Column(
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Akun Google Drive",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = Ra.colors.text,
                        modifier = Modifier.align(Alignment.Center),
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.align(Alignment.CenterEnd).size(36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Tutup",
                            tint = Ra.colors.textSecondary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                if (heroEmail != null) {
                    val isHeroConnected = activeEmail != null && heroEmail.equals(activeEmail, ignoreCase = true)
                    Surface(
                        color = Ra.colors.surfaceAlt,
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(
                            1.dp,
                            if (isHeroConnected) Ra.colors.sun.copy(alpha = 0.55f) else Ra.colors.outline.copy(alpha = 0.45f),
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .clickable { onSelectAccount(heroEmail) },
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            GoogleAccountAvatar(email = heroEmail, size = 46.dp, highlighted = isHeroConnected)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = formatGoogleDisplayName(heroEmail),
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
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val totalRows = otherAccounts.size + 1
                    otherAccounts.forEachIndexed { idx, email ->
                        val itemShape = stackedSegmentShape(index = idx, total = totalRows)
                        Surface(
                            color = Ra.colors.surfaceAlt,
                            shape = itemShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(itemShape)
                                .clickable { onSelectAccount(email) },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                GoogleAccountAvatar(email = email, size = 36.dp, highlighted = false)
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    Text(
                                        text = formatGoogleDisplayName(email),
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
                            }
                        }
                    }

                    val addShape = stackedSegmentShape(index = otherAccounts.size, total = totalRows)
                    Surface(
                        color = Ra.colors.surfaceAlt,
                        shape = addShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(addShape)
                            .clickable(onClick = onPickFromDevice),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(Ra.colors.sunSoft),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PersonAdd,
                                    contentDescription = null,
                                    tint = Ra.colors.sun,
                                    modifier = Modifier.size(18.dp),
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
                        }
                    }
                }

                if (onDisconnect != null) {
                    Surface(
                        color = Ra.colors.surfaceAlt,
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, Ra.colors.danger.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .clickable(onClick = onDisconnect),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CloudOff,
                                contentDescription = null,
                                tint = Ra.colors.danger,
                                modifier = Modifier.size(20.dp),
                            )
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
    }
}

@Composable
private fun GoogleAccountAvatar(
    email: String,
    size: Dp,
    highlighted: Boolean,
) {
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
        Text(
            text = initial,
            style = if (size >= 44.dp) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
    }
}

private fun formatGoogleDisplayName(email: String): String =
    email.substringBefore('@').ifBlank { email }

private fun stackedSegmentShape(index: Int, total: Int): RoundedCornerShape {
    val large = 20.dp
    val small = 6.dp
    return when {
        total <= 1 -> RoundedCornerShape(large)
        index == 0 -> RoundedCornerShape(topStart = large, topEnd = large, bottomStart = small, bottomEnd = small)
        index == total - 1 -> RoundedCornerShape(topStart = small, topEnd = small, bottomStart = large, bottomEnd = large)
        else -> RoundedCornerShape(small)
    }
}
