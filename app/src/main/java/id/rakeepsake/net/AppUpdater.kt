package id.rakeepsake.net

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import id.rakeepsake.BuildConfig
import id.rakeepsake.data.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Pengelola pembaruan aplikasi mandiri (in-app self-update) melalui GitHub Releases atau URL manifest JSON.
 */
class AppUpdater(
    private val appContext: Context,
    private val settings: SettingsStore,
) {
    companion object {
        private const val TAG = "RaUpdater"
        private const val AUTO_CHECK_INTERVAL_MS = 6 * 3600_000L
        private const val UPDATES_SUBDIR = "updates"
        val DEFAULT_SOURCE: String = BuildConfig.UPDATE_REPO

        fun parseSource(raw: String): SourceSpec? = when (
            val parsed = id.rakeepsake.shared.net.AppReleaseParser.parseSource(raw)
        ) {
            is id.rakeepsake.shared.net.ReleaseSourceSpec.GitHub -> SourceSpec.GitHub(parsed.ownerRepo)
            is id.rakeepsake.shared.net.ReleaseSourceSpec.JsonManifest -> SourceSpec.JsonManifest(parsed.url)
            null -> null
        }

        internal fun parseTagVersionAndCode(rawTag: String): Pair<String, Int?> =
            id.rakeepsake.shared.net.AppReleaseParser.parseTagVersionAndCode(rawTag)

        internal fun isRemoteNewer(
            info: ReleaseInfo,
            currentVersionCode: Int,
            currentVersionName: String,
        ): Boolean = id.rakeepsake.shared.net.AppReleaseParser.isRemoteNewer(
            id.rakeepsake.shared.net.ReleaseInfo(
                versionName = info.versionName,
                versionCode = info.versionCode,
                tagName = info.tagName,
                changelog = info.changelog,
                apkUrl = info.apkUrl,
                apkFileName = info.apkFileName,
                sizeBytes = info.sizeBytes,
                htmlUrl = info.htmlUrl,
            ),
            currentVersionCode,
            currentVersionName,
        )
    }

    @Immutable
    data class ReleaseInfo(
        val versionName: String,
        val versionCode: Int?,
        val tagName: String,
        val changelog: String,
        val apkUrl: String,
        val apkFileName: String,
        val sizeBytes: Long,
        val htmlUrl: String,
    )

    sealed interface UpdateState {
        data object Idle : UpdateState
        data object Checking : UpdateState
        data class UpToDate(val checkedAt: Long, val note: String? = null) : UpdateState
        data class Available(val info: ReleaseInfo) : UpdateState
        data class Downloading(
            val info: ReleaseInfo,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : UpdateState
        data class ReadyToInstall(val info: ReleaseInfo, val apkFile: File) : UpdateState
        data class Error(val message: String, val retryInfo: ReleaseInfo? = null) : UpdateState
    }

    sealed interface SourceSpec {
        data class GitHub(val ownerRepo: String) : SourceSpec
        data class JsonManifest(val url: String) : SourceSpec
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _openDialogRequested = MutableStateFlow(false)
    val openDialogRequested: StateFlow<Boolean> = _openDialogRequested.asStateFlow()

    private var downloadJob: Job? = null

    fun requestOpenDialog() {
        _openDialogRequested.value = true
    }

    fun consumeOpenDialogRequest() {
        _openDialogRequested.value = false
    }

    fun isUpdatePending(): Boolean = when (_state.value) {
        is UpdateState.Available,
        is UpdateState.Downloading,
        is UpdateState.ReadyToInstall,
        -> true
        else -> false
    }

    /** Cek pembaruan ringan saat startup jika diaktifkan dan jeda 6 jam sudah lewat. */
    suspend fun checkIfDue() {
        val snap = settings.snapshot()
        cleanupStaleApks()
        if (!snap.autoUpdateCheck) return
        val now = System.currentTimeMillis()
        if (now - snap.lastUpdateCheckAt < AUTO_CHECK_INTERVAL_MS) return
        checkNow(manual = false)
    }

    /** Jalankan pemeriksaan pembaruan sekarang. [manual]=false menekan error jaringan/404 saat startup. */
    fun checkNowAsync(manual: Boolean = true) {
        scope.launch { checkNow(manual) }
    }

    suspend fun checkNow(manual: Boolean): UpdateState = checkMutex.withLock {
        val curState = _state.value
        if (curState is UpdateState.Downloading) return curState
        if (manual) _state.value = UpdateState.Checking

        val snap = settings.snapshot()
        val rawSource = snap.updateSource.ifBlank { DEFAULT_SOURCE }
        val source = parseSource(rawSource)
        if (source == null) {
            val res = if (manual) {
                UpdateState.Error("Sumber pembaruan tidak valid: \"$rawSource\". Gunakan format username/repo atau URL https://.")
            } else {
                UpdateState.Idle
            }
            _state.value = res
            return res
        }

        val now = System.currentTimeMillis()
        return try {
            val outcome = when (source) {
                is SourceSpec.GitHub -> fetchGitHubRelease(source.ownerRepo)
                is SourceSpec.JsonManifest -> fetchJsonManifest(source.url)
            }
            settings.setLastUpdateCheckAt(now)
            when (outcome) {
                is FetchOutcome.NoReleaseYet -> {
                    cleanupStaleApks()
                    val next = if (manual) {
                        UpdateState.UpToDate(now, "Belum ada rilis pembaruan di $rawSource")
                    } else {
                        UpdateState.Idle
                    }
                    _state.value = next
                    next
                }
                is FetchOutcome.MissingApk -> {
                    val next = if (manual) {
                        UpdateState.UpToDate(now, "Rilis ${outcome.tagName} ditemukan, tetapi berkas APK belum dilampirkan.")
                    } else {
                        UpdateState.Idle
                    }
                    _state.value = next
                    next
                }
                is FetchOutcome.Found -> {
                    val remote = outcome.info
                    if (isRemoteNewer(remote, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)) {
                        val cachedApk = findCachedValidApk(remote)
                        val next = if (cachedApk != null) {
                            UpdateState.ReadyToInstall(remote, cachedApk)
                        } else {
                            UpdateState.Available(remote)
                        }
                        _state.value = next
                        next
                    } else {
                        cleanupStaleApks()
                        val next = if (manual) UpdateState.UpToDate(now) else UpdateState.Idle
                        _state.value = next
                        next
                    }
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(TAG, "Gagal memeriksa pembaruan ($rawSource): ${t.message}")
            val next = if (manual) {
                UpdateState.Error(humanizeNetworkError(t))
            } else {
                // Jangan ganggu pengguna dengan error saat pengecekan latar belakang
                if (curState is UpdateState.Available || curState is UpdateState.ReadyToInstall) curState else UpdateState.Idle
            }
            _state.value = next
            next
        }
    }

    fun startDownload(info: ReleaseInfo) {
        val current = _state.value
        if (current is UpdateState.Downloading) return

        downloadJob?.cancel()
        downloadJob = scope.launch {
            val dir = updatesDir()
            val safeName = sanitizeFileName(info.apkFileName.ifBlank { "RaKeepsake-v${info.versionName}.apk" })
                .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
            val finalFile = File(dir, safeName)
            val partFile = File(dir, "$safeName.part")

            try {
                // Bersihkan unduhan lama lain agar cache tidak menumpuk
                dir.listFiles()?.forEach { f ->
                    if (f.absolutePath != finalFile.absolutePath && f.absolutePath != partFile.absolutePath) {
                        f.delete()
                    }
                }
                if (finalFile.exists() && isValidDownloadedApk(finalFile, info)) {
                    _state.value = UpdateState.ReadyToInstall(info, finalFile)
                    return@launch
                }
                if (partFile.exists()) partFile.delete()

                _state.value = UpdateState.Downloading(info, 0L, info.sizeBytes.coerceAtLeast(0L))

                val req = Request.Builder()
                    .url(info.apkUrl)
                    .header("User-Agent", "RaKeepsake/${BuildConfig.VERSION_NAME}")
                    .header("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
                    .build()

                Http.downloadClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Server mengembalikan HTTP ${resp.code} saat mengunduh APK")
                    }
                    val body = resp.body ?: error("Berkas APK kosong dari server")
                    val contentLen = body.contentLength().takeIf { it > 0L } ?: info.sizeBytes.coerceAtLeast(0L)
                    var downloaded = 0L
                    var lastEmitAt = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEmitAt >= 120L) {
                                    lastEmitAt = now
                                    _state.value = UpdateState.Downloading(info, downloaded, contentLen)
                                }
                            }
                            output.flush()
                        }
                    }
                    _state.value = UpdateState.Downloading(info, downloaded, maxOf(downloaded, contentLen))
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                val verifyError = verifyApkArchive(finalFile)
                if (verifyError != null) {
                    finalFile.delete()
                    _state.value = UpdateState.Error(verifyError, retryInfo = info)
                    return@launch
                }

                _state.value = UpdateState.ReadyToInstall(info, finalFile)
            } catch (_: CancellationException) {
                partFile.delete()
                _state.value = UpdateState.Available(info)
            } catch (t: Throwable) {
                Log.w(TAG, "Unduh APK pembaruan gagal: ${t.message}")
                partFile.delete()
                _state.value = UpdateState.Error(humanizeNetworkError(t), retryInfo = info)
            }
        }
    }

    fun cancelDownload() {
        val current = _state.value
        downloadJob?.cancel()
        downloadJob = null
        if (current is UpdateState.Downloading) {
            _state.value = UpdateState.Available(current.info)
        }
    }

    fun canRequestPackageInstalls(context: Context = appContext): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            val fallback = Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(fallback) }
        }
    }

    fun launchInstaller(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) {
            _state.value = UpdateState.Error("Berkas APK pembaruan tidak ditemukan. Silakan unduh ulang.")
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrElse { err ->
            Log.w(TAG, "Gagal membuka installer Android: ${err.message}")
            false
        }
    }

    // ==================== PARSING & NETWORK ====================

    private sealed interface FetchOutcome {
        data object NoReleaseYet : FetchOutcome
        data class MissingApk(val tagName: String) : FetchOutcome
        data class Found(val info: ReleaseInfo) : FetchOutcome
    }

    private suspend fun fetchGitHubRelease(ownerRepo: String): FetchOutcome =
        mapOutcome(id.rakeepsake.shared.net.AppReleaseParser.fetchGitHubRelease(ownerRepo, ".apk"))

    private suspend fun fetchJsonManifest(url: String): FetchOutcome =
        mapOutcome(id.rakeepsake.shared.net.AppReleaseParser.fetchJsonManifest(url, ".apk"))

    private fun mapOutcome(out: id.rakeepsake.shared.net.ReleaseFetchOutcome): FetchOutcome = when (out) {
        is id.rakeepsake.shared.net.ReleaseFetchOutcome.NoReleaseYet -> FetchOutcome.NoReleaseYet
        is id.rakeepsake.shared.net.ReleaseFetchOutcome.MissingAsset -> FetchOutcome.MissingApk(out.tagName)
        is id.rakeepsake.shared.net.ReleaseFetchOutcome.Found -> FetchOutcome.Found(
            ReleaseInfo(
                versionName = out.info.versionName,
                versionCode = out.info.versionCode,
                tagName = out.info.tagName,
                changelog = out.info.changelog,
                apkUrl = out.info.apkUrl,
                apkFileName = out.info.apkFileName,
                sizeBytes = out.info.sizeBytes,
                htmlUrl = out.info.htmlUrl,
            ),
        )
    }

    // ==================== APK CACHE & SIGNATURE CHECK ====================

    private fun updatesDir(): File = File(appContext.cacheDir, UPDATES_SUBDIR).apply { mkdirs() }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun cleanupStaleApks() {
        runCatching {
            val dir = File(appContext.cacheDir, UPDATES_SUBDIR)
            if (!dir.exists()) return
            dir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".part", true)) {
                    file.delete()
                } else if (file.name.endsWith(".apk", true)) {
                    val pkg = readArchivePackageInfo(file)
                    val code = pkg?.let { PackageInfoCompat.getLongVersionCode(it) } ?: -1L
                    if (pkg == null || code <= BuildConfig.VERSION_CODE.toLong()) {
                        file.delete()
                    }
                }
            }
        }
    }

    private fun findCachedValidApk(info: ReleaseInfo): File? {
        val dir = File(appContext.cacheDir, UPDATES_SUBDIR)
        if (!dir.exists()) return null
        val targetName = sanitizeFileName(info.apkFileName)
        val candidates = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", true) }?.toList().orEmpty()
        val match = candidates.firstOrNull { it.name.equals(targetName, ignoreCase = true) }
            ?: candidates.firstOrNull()
            ?: return null
        return if (isValidDownloadedApk(match, info)) match else null
    }

    private fun isValidDownloadedApk(file: File, info: ReleaseInfo): Boolean {
        if (!file.exists() || file.length() < 100_000L) return false
        if (info.sizeBytes > 0L && file.length() != info.sizeBytes) return false
        return verifyApkArchive(file) == null
    }

    @Suppress("DEPRECATION")
    private fun readArchivePackageInfo(file: File, flags: Int = 0): PackageInfo? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            appContext.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun verifyApkArchive(file: File): String? {
        if (!file.exists() || file.length() < 100_000L) {
            return "Berkas APK pembaruan tidak lengkap atau rusak."
        }
        val signFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archivePkg = readArchivePackageInfo(file, signFlag)
            ?: return "Berkas yang diunduh bukan paket APK Android yang valid."

        if (archivePkg.packageName != appContext.packageName) {
            return "ID paket APK (${archivePkg.packageName}) tidak cocok dengan RaKeepsake (${appContext.packageName})."
        }

        val apkCode = PackageInfoCompat.getLongVersionCode(archivePkg)
        if (apkCode < BuildConfig.VERSION_CODE.toLong()) {
            return "Versi build APK ($apkCode) lebih rendah dari yang terpasang (${BuildConfig.VERSION_CODE})."
        }

        val archiveDigests = extractSigningDigests(archivePkg)
        val installedPkg = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageInfo(
                    appContext.packageName,
                    PackageManager.PackageInfoFlags.of(signFlag.toLong()),
                )
            } else {
                appContext.packageManager.getPackageInfo(appContext.packageName, signFlag)
            }
        }.getOrNull()
        val installedDigests = installedPkg?.let { extractSigningDigests(it) }.orEmpty()

        if (archiveDigests.isNotEmpty() && installedDigests.isNotEmpty() && archiveDigests.intersect(installedDigests).isEmpty()) {
            return "Tanda tangan (keystore) APK pembaruan tidak sama dengan aplikasi terpasang."
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun extractSigningDigests(pkg: PackageInfo): Set<String> {
        val out = mutableSetOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val si = pkg.signingInfo
            val signers = si?.apkContentsSigners ?: si?.signingCertificateHistory
            signers?.forEach { sig ->
                out.add(sha256Hex(sig.toByteArray()))
            }
        }
        if (out.isEmpty()) {
            pkg.signatures?.forEach { sig ->
                out.add(sha256Hex(sig.toByteArray()))
            }
        }
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun humanizeNetworkError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            t is java.net.UnknownHostException -> "Tidak ada koneksi internet atau domain tidak dapat dijangkau."
            t is java.net.SocketTimeoutException -> "Koneksi ke server pembaruan kehabisan waktu (timeout)."
            msg.contains("HTTP 403") || msg.contains("HTTP 429") -> "Server membatasi permintaan sementara. Coba lagi sebentar lagi."
            msg.isNotBlank() -> msg
            else -> "Gagal memeriksa atau mengunduh pembaruan."
        }
    }
}
