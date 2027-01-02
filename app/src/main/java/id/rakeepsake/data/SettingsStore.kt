package id.rakeepsake.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import id.rakeepsake.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

private val Context.dataStore by preferencesDataStore(name = "settings")

internal enum class LegacySecretsMigrationAction {
    ALREADY_INITIALIZED,
    MIGRATE_IN_PLACE_UPDATE,
    SCRUB_AUTO_BACKUP_RESTORE,
}

internal object InstallOriginHelper {
    fun decideLegacyMigration(
        hasNoBackupMarker: Boolean,
        firstInstallTimeMs: Long,
        lastUpdateTimeMs: Long,
    ): LegacySecretsMigrationAction = when {
        hasNoBackupMarker -> LegacySecretsMigrationAction.ALREADY_INITIALIZED
        firstInstallTimeMs > 0L && lastUpdateTimeMs > firstInstallTimeMs + 5_000L ->
            LegacySecretsMigrationAction.MIGRATE_IN_PLACE_UPDATE
        else -> LegacySecretsMigrationAction.SCRUB_AUTO_BACKUP_RESTORE
    }

    @Suppress("DEPRECATION")
    fun readPackageTimes(context: Context): Pair<Long, Long> = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getPackageInfo(context.packageName, 0)
        }
        info.firstInstallTime to info.lastUpdateTime
    }.getOrElse { 0L to 0L }
}

@Serializable
internal data class SessionSecretsPayload(
    val tiktokSession: String = "",
    val twitterSession: String = "",
    val instagramSession: String = "",
)

internal class SessionSecretsFileStore(private val file: File) {
    private val codec = Json { ignoreUnknownKeys = true; isLenient = true }

    fun exists(): Boolean = file.exists()

    fun read(): SessionSecretsPayload {
        if (!file.exists()) return SessionSecretsPayload()
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) return SessionSecretsPayload()
            val decoded = codec.decodeFromString<SessionSecretsPayload>(raw)
            SessionSecretsPayload(
                tiktokSession = decoded.tiktokSession.trim(),
                twitterSession = decoded.twitterSession.trim(),
                instagramSession = decoded.instagramSession.trim(),
            )
        }.getOrElse { SessionSecretsPayload() }
    }

    fun write(payload: SessionSecretsPayload) {
        val dir = file.parentFile
        if (dir != null && !dir.exists()) dir.mkdirs()
        val normalized = SessionSecretsPayload(
            tiktokSession = payload.tiktokSession.trim(),
            twitterSession = payload.twitterSession.trim(),
            instagramSession = payload.instagramSession.trim(),
        )
        val jsonText = codec.encodeToString(normalized)
        val tmp = File(dir, "${file.name}.tmp")
        tmp.writeText(jsonText, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(jsonText, Charsets.UTF_8)
            tmp.delete()
        }
    }
}

class SettingsStore(private val context: Context) {
    private val secretsStore = SessionSecretsFileStore(File(context.noBackupFilesDir, "session_secrets.json"))
    private val secretsInitMutex = Mutex()
    private val secretsWriteMutex = Mutex()
    @Volatile private var secretsInitialized = false
    private val _secrets = MutableStateFlow(SessionSecretsPayload())
    private object Keys {
        val POLL_SECONDS = intPreferencesKey("poll_seconds")
        val WIFI_ONLY = booleanPreferencesKey("wifi_only")
        val MIN_FREE_MB = intPreferencesKey("min_free_mb")
        val MONITOR_WANTED = booleanPreferencesKey("monitor_wanted")
        val RELAY_URL = stringPreferencesKey("relay_url")
        val SAVE_WM_IF_ONLY_OPTION = booleanPreferencesKey("save_wm_if_only_option")
        val QUALITY = stringPreferencesKey("quality")            // ASLI | 1080 | 720 | 480
        val AUTO_RECORD = booleanPreferencesKey("auto_record")   // rekam otomatis saat live
        val MAX_PARALLEL = intPreferencesKey("max_parallel")     // mode hemat = 1
        val RETENTION_ON = booleanPreferencesKey("retention_on") // hapus otomatis
        val AUDIO_ONLY = booleanPreferencesKey("audio_only")     // unduh audio saja

        // dyrecord-compatible schedule window
        val SCHEDULE_ENABLED = booleanPreferencesKey("schedule_enabled")
        val SCHEDULE_START = intPreferencesKey("schedule_start") // menit dari tengah malam (default 1080 = 18:00)
        val SCHEDULE_END = intPreferencesKey("schedule_end")     // menit dari tengah malam (default 1440 = 24:00)

        // dyrecord-compatible storage quota & retention
        val STORAGE_AUTO_DELETE = booleanPreferencesKey("storage_auto_delete")
        val STORAGE_MAX_GB = intPreferencesKey("storage_max_gb")     // default 20 GB
        val STORAGE_MAX_DAYS = intPreferencesKey("storage_max_days") // default 7 hari
        val DELETE_AFTER_MOVE = booleanPreferencesKey("delete_after_move") // default true

        // TikTok, X (Twitter), & Instagram session cookies
        val TIKTOK_SESSION = stringPreferencesKey("tiktok_session")
        val TWITTER_SESSION = stringPreferencesKey("twitter_session")
        val INSTAGRAM_SESSION = stringPreferencesKey("instagram_session")
        val DISMISSED_IG_WARNING_DIGEST = stringPreferencesKey("dismissed_ig_warning_digest")

        // Preferensi UI & Kenangan (Favorit Pustaka, Mode Tampilan, Keamanan Layar)
        val FAVORITE_MEDIA = stringSetPreferencesKey("favorite_media")
        val LIBRARY_VIEW_MODE = stringPreferencesKey("library_view_mode")   // LIST | GRID
        val LIBRARY_GROUP_MODE = stringPreferencesKey("library_group_mode") // DATE | CREATOR
        val HIDE_SETTINGS_SCREENSHOTS = booleanPreferencesKey("hide_settings_screenshots")

        // Pembaruan aplikasi in-app
        val UPDATE_SOURCE = stringPreferencesKey("update_source")
        val AUTO_UPDATE_CHECK = booleanPreferencesKey("auto_update_check")
        val LAST_UPDATE_CHECK_AT = longPreferencesKey("last_update_check_at")
        val SHOW_MEMBER_PRESETS = booleanPreferencesKey("show_member_presets")

        // Pembaruan mesin unduhan yt-dlp NIGHTLY
        val YTDLP_LAST_UPDATE_AT = longPreferencesKey("ytdlp_last_update_at")
        val YTDLP_VERSION = stringPreferencesKey("ytdlp_version")
    }

    val pollSeconds: Flow<Int> = context.dataStore.data.map { it[Keys.POLL_SECONDS] ?: 60 }
    val wifiOnly: Flow<Boolean> = context.dataStore.data.map { it[Keys.WIFI_ONLY] ?: true }
    val minFreeMb: Flow<Int> = context.dataStore.data.map { it[Keys.MIN_FREE_MB] ?: 500 }
    val monitorWanted: Flow<Boolean> = context.dataStore.data.map { it[Keys.MONITOR_WANTED] ?: false }
    val relayUrl: Flow<String> = context.dataStore.data.map { it[Keys.RELAY_URL] ?: "" }
    val saveWmIfOnlyOption: Flow<Boolean> = context.dataStore.data.map { it[Keys.SAVE_WM_IF_ONLY_OPTION] ?: false }
    val quality: Flow<String> = context.dataStore.data.map { it[Keys.QUALITY] ?: "ASLI" }
    val autoRecord: Flow<Boolean> = context.dataStore.data.map { it[Keys.AUTO_RECORD] ?: true }
    val maxParallel: Flow<Int> = context.dataStore.data.map { it[Keys.MAX_PARALLEL] ?: 3 }
    val retentionOn: Flow<Boolean> = context.dataStore.data.map { it[Keys.RETENTION_ON] ?: false }
    val audioOnly: Flow<Boolean> = context.dataStore.data.map { it[Keys.AUDIO_ONLY] ?: false }

    val scheduleEnabled: Flow<Boolean> = context.dataStore.data.map { it[Keys.SCHEDULE_ENABLED] ?: false }
    val scheduleStart: Flow<Int> = context.dataStore.data.map { it[Keys.SCHEDULE_START] ?: 1080 } // 18:00
    val scheduleEnd: Flow<Int> = context.dataStore.data.map { it[Keys.SCHEDULE_END] ?: 1440 }     // 24:00

    val storageAutoDelete: Flow<Boolean> = context.dataStore.data.map { it[Keys.STORAGE_AUTO_DELETE] ?: false }
    val storageMaxGb: Flow<Int> = context.dataStore.data.map { it[Keys.STORAGE_MAX_GB] ?: 20 }
    val storageMaxDays: Flow<Int> = context.dataStore.data.map { it[Keys.STORAGE_MAX_DAYS] ?: 7 }
    val deleteAfterMove: Flow<Boolean> = context.dataStore.data.map { it[Keys.DELETE_AFTER_MOVE] ?: true }
    private suspend fun scrubLegacySessionKeysFromPrefs() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.TIKTOK_SESSION)
            prefs.remove(Keys.TWITTER_SESSION)
            prefs.remove(Keys.INSTAGRAM_SESSION)
        }
    }

    private suspend fun ensureSessionSecretsInitialized() {
        if (secretsInitialized) return
        secretsInitMutex.withLock {
            if (secretsInitialized) return
            val (firstInstallMs, lastUpdateMs) = InstallOriginHelper.readPackageTimes(context)
            val action = InstallOriginHelper.decideLegacyMigration(
                hasNoBackupMarker = secretsStore.exists(),
                firstInstallTimeMs = firstInstallMs,
                lastUpdateTimeMs = lastUpdateMs,
            )
            val resolved = when (action) {
                LegacySecretsMigrationAction.ALREADY_INITIALIZED -> secretsStore.read()
                LegacySecretsMigrationAction.MIGRATE_IN_PLACE_UPDATE -> {
                    val prefs = context.dataStore.data.first()
                    val migrated = SessionSecretsPayload(
                        tiktokSession = prefs[Keys.TIKTOK_SESSION]?.trim().orEmpty(),
                        twitterSession = prefs[Keys.TWITTER_SESSION]?.trim().orEmpty(),
                        instagramSession = id.rakeepsake.shared.net.SharedInstagramResolver
                            .normalizeSessionInput(prefs[Keys.INSTAGRAM_SESSION].orEmpty()),
                    )
                    secretsWriteMutex.withLock { secretsStore.write(migrated) }
                    scrubLegacySessionKeysFromPrefs()
                    migrated
                }
                LegacySecretsMigrationAction.SCRUB_AUTO_BACKUP_RESTORE -> {
                    val empty = SessionSecretsPayload()
                    secretsWriteMutex.withLock { secretsStore.write(empty) }
                    scrubLegacySessionKeysFromPrefs()
                    empty
                }
            }
            _secrets.value = resolved
            secretsInitialized = true
        }
    }

    private val secretsFlow: Flow<SessionSecretsPayload> = flow {
        ensureSessionSecretsInitialized()
        emitAll(_secrets)
    }

    val tiktokSession: Flow<String> = secretsFlow.map { it.tiktokSession }
    val twitterSession: Flow<String> = secretsFlow.map { it.twitterSession }
    val instagramSession: Flow<String> = secretsFlow.map { it.instagramSession }
    val dismissedIgWarningDigest: Flow<String> = context.dataStore.data.map { it[Keys.DISMISSED_IG_WARNING_DIGEST] ?: "" }
    val favoriteMedia: Flow<Set<String>> = context.dataStore.data.map { it[Keys.FAVORITE_MEDIA] ?: emptySet() }
    val libraryViewMode: Flow<String> = context.dataStore.data.map { it[Keys.LIBRARY_VIEW_MODE] ?: "LIST" }
    val libraryGroupMode: Flow<String> = context.dataStore.data.map { it[Keys.LIBRARY_GROUP_MODE] ?: "DATE" }
    val hideSettingsScreenshots: Flow<Boolean> = context.dataStore.data.map { it[Keys.HIDE_SETTINGS_SCREENSHOTS] ?: true }
    val updateSource: Flow<String> = context.dataStore.data.map {
        it[Keys.UPDATE_SOURCE]?.takeIf { s -> s.isNotBlank() } ?: BuildConfig.UPDATE_REPO
    }
    val autoUpdateCheck: Flow<Boolean> = context.dataStore.data.map { it[Keys.AUTO_UPDATE_CHECK] ?: true }
    val lastUpdateCheckAt: Flow<Long> = context.dataStore.data.map { it[Keys.LAST_UPDATE_CHECK_AT] ?: 0L }
    val showMemberPresets: Flow<Boolean> = context.dataStore.data.map { it[Keys.SHOW_MEMBER_PRESETS] ?: false }
    val ytdlpLastUpdateAt: Flow<Long> = context.dataStore.data.map { it[Keys.YTDLP_LAST_UPDATE_AT] ?: 0L }
    val ytdlpVersion: Flow<String> = context.dataStore.data.map { it[Keys.YTDLP_VERSION] ?: "" }

    private fun fromPrefs(p: Preferences, secrets: SessionSecretsPayload): Snapshot = Snapshot(
        pollSeconds = p[Keys.POLL_SECONDS] ?: 60,
        wifiOnly = p[Keys.WIFI_ONLY] ?: true,
        minFreeMb = p[Keys.MIN_FREE_MB] ?: 500,
        monitorWanted = p[Keys.MONITOR_WANTED] ?: false,
        relayUrl = p[Keys.RELAY_URL] ?: "",
        quality = p[Keys.QUALITY] ?: "ASLI",
        autoRecord = p[Keys.AUTO_RECORD] ?: true,
        maxParallel = p[Keys.MAX_PARALLEL] ?: 3,
        audioOnly = p[Keys.AUDIO_ONLY] ?: false,
        scheduleEnabled = p[Keys.SCHEDULE_ENABLED] ?: false,
        scheduleStart = p[Keys.SCHEDULE_START] ?: 1080,
        scheduleEnd = p[Keys.SCHEDULE_END] ?: 1440,
        storageAutoDelete = p[Keys.STORAGE_AUTO_DELETE] ?: false,
        storageMaxGb = p[Keys.STORAGE_MAX_GB] ?: 20,
        storageMaxDays = p[Keys.STORAGE_MAX_DAYS] ?: 7,
        deleteAfterMove = p[Keys.DELETE_AFTER_MOVE] ?: true,
        tiktokSession = secrets.tiktokSession,
        twitterSession = secrets.twitterSession,
        instagramSession = secrets.instagramSession,
        dismissedIgWarningDigest = p[Keys.DISMISSED_IG_WARNING_DIGEST] ?: "",
        favoriteMedia = p[Keys.FAVORITE_MEDIA] ?: emptySet(),
        libraryViewMode = p[Keys.LIBRARY_VIEW_MODE] ?: "LIST",
        libraryGroupMode = p[Keys.LIBRARY_GROUP_MODE] ?: "DATE",
        hideSettingsScreenshots = p[Keys.HIDE_SETTINGS_SCREENSHOTS] ?: true,
        updateSource = p[Keys.UPDATE_SOURCE]?.takeIf { s -> s.isNotBlank() } ?: BuildConfig.UPDATE_REPO,
        autoUpdateCheck = p[Keys.AUTO_UPDATE_CHECK] ?: true,
        lastUpdateCheckAt = p[Keys.LAST_UPDATE_CHECK_AT] ?: 0L,
        showMemberPresets = p[Keys.SHOW_MEMBER_PRESETS] ?: false,
        ytdlpLastUpdateAt = p[Keys.YTDLP_LAST_UPDATE_AT] ?: 0L,
        ytdlpVersion = p[Keys.YTDLP_VERSION] ?: "",
    )

    val snapshotFlow: Flow<Snapshot> = combine(context.dataStore.data, secretsFlow) { prefs, secrets ->
        fromPrefs(prefs, secrets)
    }

    suspend fun snapshot(): Snapshot {
        ensureSessionSecretsInitialized()
        return fromPrefs(context.dataStore.data.first(), _secrets.value)
    }

    @Immutable
    data class Snapshot(
        val pollSeconds: Int = 60,
        val wifiOnly: Boolean = true,
        val minFreeMb: Int = 500,
        val monitorWanted: Boolean = false,
        val relayUrl: String = "",
        val quality: String = "ASLI",
        val autoRecord: Boolean = true,
        val maxParallel: Int = 3,
        val audioOnly: Boolean = false,
        val scheduleEnabled: Boolean = false,
        val scheduleStart: Int = 1080,
        val scheduleEnd: Int = 1440,
        val storageAutoDelete: Boolean = false,
        val storageMaxGb: Int = 20,
        val storageMaxDays: Int = 7,
        val deleteAfterMove: Boolean = true,
        val tiktokSession: String = "",
        val twitterSession: String = "",
        val instagramSession: String = "",
        val dismissedIgWarningDigest: String = "",
        val favoriteMedia: Set<String> = emptySet(),
        val libraryViewMode: String = "LIST",
        val libraryGroupMode: String = "DATE",
        val hideSettingsScreenshots: Boolean = true,
        val updateSource: String = BuildConfig.UPDATE_REPO,
        val autoUpdateCheck: Boolean = true,
        val lastUpdateCheckAt: Long = 0L,
        val showMemberPresets: Boolean = false,
        val ytdlpLastUpdateAt: Long = 0L,
        val ytdlpVersion: String = "",
    )

    suspend fun setPollSeconds(v: Int) = context.dataStore.edit { it[Keys.POLL_SECONDS] = v.coerceIn(30, 600) }
    suspend fun setWifiOnly(v: Boolean) = context.dataStore.edit { it[Keys.WIFI_ONLY] = v }
    suspend fun setMinFreeMb(v: Int) = context.dataStore.edit { it[Keys.MIN_FREE_MB] = v.coerceIn(100, 10000) }
    suspend fun setMonitorWanted(v: Boolean) = context.dataStore.edit { it[Keys.MONITOR_WANTED] = v }
    suspend fun setRelayUrl(v: String) = context.dataStore.edit { it[Keys.RELAY_URL] = v.trim().removeSuffix("/") }
    suspend fun setSaveWmIfOnlyOption(v: Boolean) = context.dataStore.edit { it[Keys.SAVE_WM_IF_ONLY_OPTION] = v }
    suspend fun setQuality(v: String) = context.dataStore.edit { it[Keys.QUALITY] = v }
    suspend fun setAutoRecord(v: Boolean) = context.dataStore.edit { it[Keys.AUTO_RECORD] = v }
    suspend fun setMaxParallel(v: Int) = context.dataStore.edit { it[Keys.MAX_PARALLEL] = v.coerceIn(1, 5) }
    suspend fun setRetentionOn(v: Boolean) = context.dataStore.edit { it[Keys.RETENTION_ON] = v }
    suspend fun setAudioOnly(v: Boolean) = context.dataStore.edit { it[Keys.AUDIO_ONLY] = v }

    suspend fun setScheduleEnabled(v: Boolean) = context.dataStore.edit { it[Keys.SCHEDULE_ENABLED] = v }
    suspend fun setScheduleStart(v: Int) = context.dataStore.edit { it[Keys.SCHEDULE_START] = v }
    suspend fun setScheduleEnd(v: Int) = context.dataStore.edit { it[Keys.SCHEDULE_END] = v }

    suspend fun setStorageAutoDelete(v: Boolean) = context.dataStore.edit { it[Keys.STORAGE_AUTO_DELETE] = v }
    suspend fun setStorageMaxGb(v: Int) = context.dataStore.edit { it[Keys.STORAGE_MAX_GB] = v.coerceIn(1, 500) }
    suspend fun setStorageMaxDays(v: Int) = context.dataStore.edit { it[Keys.STORAGE_MAX_DAYS] = v.coerceIn(1, 365) }
    suspend fun setDeleteAfterMove(v: Boolean) = context.dataStore.edit { it[Keys.DELETE_AFTER_MOVE] = v }
    private suspend fun updateSecrets(transform: (SessionSecretsPayload) -> SessionSecretsPayload) {
        ensureSessionSecretsInitialized()
        secretsWriteMutex.withLock {
            val next = transform(_secrets.value)
            secretsStore.write(next)
            _secrets.value = next
        }
    }

    suspend fun setTiktokSession(v: String) = updateSecrets { it.copy(tiktokSession = v.trim()) }
    suspend fun setTwitterSession(v: String) = updateSecrets { it.copy(twitterSession = v.trim()) }
    suspend fun setDismissedIgWarningDigest(digest: String) =
        context.dataStore.edit { it[Keys.DISMISSED_IG_WARNING_DIGEST] = digest.trim() }

    suspend fun setInstagramSession(v: String) {
        val cleaned = id.rakeepsake.shared.net.SharedInstagramResolver.normalizeSessionInput(v)
        updateSecrets { it.copy(instagramSession = cleaned) }
        context.dataStore.edit { it[Keys.DISMISSED_IG_WARNING_DIGEST] = "" }
        id.rakeepsake.shared.net.SharedInstagramResolver.clearExpiredSessionCache(null)
        id.rakeepsake.monitor.LiveStateHolder.clearDismissedIgWarning()
    }

    suspend fun toggleFavoriteMedia(key: String) = context.dataStore.edit { prefs ->
        val cur = prefs[Keys.FAVORITE_MEDIA]?.toMutableSet() ?: mutableSetOf()
        if (!cur.add(key)) cur.remove(key)
        prefs[Keys.FAVORITE_MEDIA] = cur
    }
    suspend fun setLibraryViewMode(v: String) = context.dataStore.edit { it[Keys.LIBRARY_VIEW_MODE] = v }
    suspend fun setLibraryGroupMode(v: String) = context.dataStore.edit { it[Keys.LIBRARY_GROUP_MODE] = v }
    suspend fun setHideSettingsScreenshots(v: Boolean) = context.dataStore.edit { it[Keys.HIDE_SETTINGS_SCREENSHOTS] = v }
    suspend fun setUpdateSource(v: String) = context.dataStore.edit { it[Keys.UPDATE_SOURCE] = v.trim() }
    suspend fun setAutoUpdateCheck(v: Boolean) = context.dataStore.edit { it[Keys.AUTO_UPDATE_CHECK] = v }
    suspend fun setLastUpdateCheckAt(v: Long) = context.dataStore.edit { it[Keys.LAST_UPDATE_CHECK_AT] = v }
    suspend fun setShowMemberPresets(v: Boolean) = context.dataStore.edit { it[Keys.SHOW_MEMBER_PRESETS] = v }
    suspend fun setYtdlpUpdateInfo(version: String, updatedAtMs: Long) = context.dataStore.edit {
        if (version.isNotBlank()) it[Keys.YTDLP_VERSION] = version.trim()
        it[Keys.YTDLP_LAST_UPDATE_AT] = updatedAtMs
    }
}
