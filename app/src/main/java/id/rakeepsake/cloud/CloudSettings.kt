package id.rakeepsake.cloud

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import id.rakeepsake.data.InstallOriginHelper
import id.rakeepsake.data.LegacySecretsMigrationAction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

private val Context.cloudDataStore by preferencesDataStore(name = "cloud_settings")

/**
 * Pengaturan fitur penyimpanan cloud (Google Drive) di DataStore Preferences terpisah
 * agar tidak berbenturan dengan DataStore `"settings"` milik `SettingsStore`.
 */
class CloudSettings(private val context: Context) {
    private val initMutex = Mutex()
    private val markerFile by lazy { File(context.noBackupFilesDir, ".cloud_init_v1") }
    @Volatile private var cloudInitialized = false

    private suspend fun ensureCloudStateInitialized() {
        if (cloudInitialized) return
        initMutex.withLock {
            if (cloudInitialized) return
            if (!markerFile.exists()) {
                val (firstInstallMs, lastUpdateMs) = InstallOriginHelper.readPackageTimes(context)
                val action = InstallOriginHelper.decideLegacyMigration(
                    hasNoBackupMarker = false,
                    firstInstallTimeMs = firstInstallMs,
                    lastUpdateTimeMs = lastUpdateMs,
                )
                if (action == LegacySecretsMigrationAction.SCRUB_AUTO_BACKUP_RESTORE) {
                    clearConnection()
                }
                markerFile.parentFile?.mkdirs()
                runCatching { markerFile.writeText("1") }
            }
            context.cloudDataStore.edit { p ->
                val curEmail = p[Keys.CONNECTED_ACCOUNT_EMAIL]?.trim()?.takeIf { it.isNotEmpty() }
                if (curEmail != null) {
                    if (p[Keys.LAST_CONNECTED_EMAIL].isNullOrBlank()) {
                        p[Keys.LAST_CONNECTED_EMAIL] = curEmail
                    }
                    val existingKnown = p[Keys.KNOWN_GOOGLE_ACCOUNTS].orEmpty()
                    if (existingKnown.none { it.equals(curEmail, ignoreCase = true) }) {
                        p[Keys.KNOWN_GOOGLE_ACCOUNTS] = existingKnown + curEmail
                    }
                }
            }
            cloudInitialized = true
        }
    }

    private object Keys {
        val CLOUD_ENABLED = booleanPreferencesKey("cloud_enabled")
        val AUTO_UPLOAD = booleanPreferencesKey("auto_upload")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val CHARGING_ONLY = booleanPreferencesKey("charging_only")
        val DRIVE_FOLDER_ID = stringPreferencesKey("drive_folder_id")
        val CONNECTED_ACCOUNT_EMAIL = stringPreferencesKey("connected_account_email")
        val LAST_CONNECTED_EMAIL = stringPreferencesKey("last_connected_email")
        val KNOWN_GOOGLE_ACCOUNTS = stringSetPreferencesKey("known_google_accounts")
    }

    @Immutable
    data class Snapshot(
        val cloudEnabled: Boolean = false,
        val autoUpload: Boolean = false,
        val wifiOnly: Boolean = true,
        val chargingOnly: Boolean = false,
        val driveFolderId: String? = null,
        val connectedAccountEmail: String? = null,
        val lastConnectedEmail: String? = null,
        val knownGoogleAccounts: Set<String> = emptySet(),
    )

    private fun fromPrefs(p: Preferences): Snapshot = Snapshot(
        cloudEnabled = p[Keys.CLOUD_ENABLED] ?: false,
        autoUpload = p[Keys.AUTO_UPLOAD] ?: false,
        wifiOnly = p[Keys.WIFI_ONLY] ?: true,
        chargingOnly = p[Keys.CHARGING_ONLY] ?: false,
        driveFolderId = p[Keys.DRIVE_FOLDER_ID]?.takeIf { it.isNotBlank() },
        connectedAccountEmail = p[Keys.CONNECTED_ACCOUNT_EMAIL]?.takeIf { it.isNotBlank() },
        lastConnectedEmail = p[Keys.LAST_CONNECTED_EMAIL]?.takeIf { it.isNotBlank() },
        knownGoogleAccounts = p[Keys.KNOWN_GOOGLE_ACCOUNTS].orEmpty()
            .mapNotNull { it.trim().takeIf { e -> e.isNotEmpty() } }
            .toSet(),
    )

    val snapshotFlow: Flow<Snapshot> = flow {
        ensureCloudStateInitialized()
        emitAll(context.cloudDataStore.data.map { fromPrefs(it) })
    }

    suspend fun snapshot(): Snapshot {
        ensureCloudStateInitialized()
        return fromPrefs(context.cloudDataStore.data.first())
    }

    suspend fun setCloudEnabled(enabled: Boolean) {
        ensureCloudStateInitialized()
        context.cloudDataStore.edit { it[Keys.CLOUD_ENABLED] = enabled }
    }

    suspend fun setAutoUpload(enabled: Boolean) = context.cloudDataStore.edit {
        it[Keys.AUTO_UPLOAD] = enabled
    }

    suspend fun setWifiOnly(wifiOnly: Boolean) = context.cloudDataStore.edit {
        it[Keys.WIFI_ONLY] = wifiOnly
    }

    suspend fun setChargingOnly(chargingOnly: Boolean) = context.cloudDataStore.edit {
        it[Keys.CHARGING_ONLY] = chargingOnly
    }

    suspend fun setDriveFolderId(folderId: String?) = context.cloudDataStore.edit {
        val clean = folderId?.trim().orEmpty()
        if (clean.isBlank()) it.remove(Keys.DRIVE_FOLDER_ID)
        else it[Keys.DRIVE_FOLDER_ID] = clean
    }

    suspend fun setConnectedAccountEmail(email: String?) = context.cloudDataStore.edit {
        val clean = email?.trim().orEmpty()
        if (clean.isBlank()) {
            it.remove(Keys.CONNECTED_ACCOUNT_EMAIL)
        } else {
            it[Keys.CONNECTED_ACCOUNT_EMAIL] = clean
            it[Keys.LAST_CONNECTED_EMAIL] = clean
            val curSet = it[Keys.KNOWN_GOOGLE_ACCOUNTS].orEmpty()
            if (curSet.none { e -> e.equals(clean, ignoreCase = true) }) {
                it[Keys.KNOWN_GOOGLE_ACCOUNTS] = curSet + clean
            }
        }
    }

    suspend fun addKnownGoogleAccount(email: String) = context.cloudDataStore.edit {
        val clean = email.trim()
        if (clean.isNotEmpty()) {
            val curSet = it[Keys.KNOWN_GOOGLE_ACCOUNTS].orEmpty()
            if (curSet.none { e -> e.equals(clean, ignoreCase = true) }) {
                it[Keys.KNOWN_GOOGLE_ACCOUNTS] = curSet + clean
            }
        }
    }

    /** Menghapus status akun terhubung & folder Drive tersimpan saat pengguna memutus koneksi. */
    suspend fun clearConnection() = context.cloudDataStore.edit {
        it[Keys.CLOUD_ENABLED] = false
        it.remove(Keys.CONNECTED_ACCOUNT_EMAIL)
        it.remove(Keys.DRIVE_FOLDER_ID)
    }
}
