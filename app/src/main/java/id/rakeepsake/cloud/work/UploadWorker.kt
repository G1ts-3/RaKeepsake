package id.rakeepsake.cloud.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import id.rakeepsake.MainActivity
import id.rakeepsake.RaApp
import id.rakeepsake.cloud.VerifyOutcome
import id.rakeepsake.cloud.data.CloudUploadDao
import id.rakeepsake.cloud.data.UploadState
import id.rakeepsake.cloud.drive.GoogleAuthManager
import id.rakeepsake.cloud.drive.LocalFileMissingException
import id.rakeepsake.cloud.drive.NeedsReconnectException
import id.rakeepsake.cloud.drive.QuotaFullException
import id.rakeepsake.cloud.drive.TransientCloudException
import id.rakeepsake.data.Account
import id.rakeepsake.data.AppContainer
import id.rakeepsake.data.Post
import id.rakeepsake.data.Recording
import id.rakeepsake.util.Storage
import id.rakeepsake.work.Notifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Worker latar belakang untuk mengunggah file lokal ke Google Drive, memverifikasi hasil,
 * serta menghapus file lokal secara aman apabila semua aturan Bagian 7.3 terpenuhi.
 */
class UploadWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val localPath = inputData.getString(KEY_LOCAL_PATH) ?: return@withContext Result.failure()
        val container = (applicationContext as RaApp).container
        val dao = container.db.cloudUploads()

        val entry = dao.byLocalPath(localPath) ?: return@withContext Result.failure()
        val settingsSnap = container.cloudSettings.snapshot()
        if (!settingsSnap.cloudEnabled) {
            dao.markUnfinishedAs(UploadState.NEEDS_RECONNECT, MSG_RECONNECT)
            return@withContext Result.failure()
        }

        if (entry.attempts >= MAX_ATTEMPTS) {
            dao.setState(
                localPath,
                UploadState.FAILED,
                entry.lastError ?: "Unggahan gagal setelah $MAX_ATTEMPTS percobaan.",
            )
            return@withContext Result.failure()
        }

        val (batchIndex, batchTotal) = computeBatchPosition(dao.allOnce(), localPath)
        val notifId = Notifier.ID_CLOUD_UPLOAD_BASE + (localPath.hashCode() and 0x3FF)
        runCatching {
            setForeground(createForegroundInfo(notifId, batchIndex, batchTotal, 0, entry.displayName))
        }

        val uri = Uri.parse(localPath)
        val initialMeta = CloudUploadScheduler.queryLocalMediaMeta(applicationContext.contentResolver, uri)
        if (initialMeta == null || initialMeta.sizeBytes <= 0L) {
            dao.setState(localPath, UploadState.FAILED, MSG_FILE_MISSING)
            return@withContext Result.failure()
        }

        // Bagian 7.4: deteksi apakah berkas masih ditulis (flag aktif/IS_PENDING atau stabil >= 10 detik)
        if (initialMeta.isPending == 1 || CloudUploadPlaybackGuard.isPlaying(localPath)) {
            dao.setState(localPath, UploadState.QUEUED, null)
            return@withContext Result.retry()
        }

        var stableMeta = initialMeta
        val modifiedMs = initialMeta.dateModifiedSec * 1000L
        val ageMs = if (initialMeta.dateModifiedSec > 0L) System.currentTimeMillis() - modifiedMs else FILE_STABILITY_WINDOW_MS
        if (ageMs < FILE_STABILITY_WINDOW_MS) {
            val waitMs = (FILE_STABILITY_WINDOW_MS - ageMs).coerceIn(1000L, FILE_STABILITY_WINDOW_MS)
            delay(waitMs)
            val recheck = CloudUploadScheduler.queryLocalMediaMeta(applicationContext.contentResolver, uri)
            if (recheck == null || recheck.sizeBytes <= 0L) {
                dao.setState(localPath, UploadState.FAILED, MSG_FILE_MISSING)
                return@withContext Result.failure()
            }
            if (!isFileWriteStable(
                    sizeBefore = initialMeta.sizeBytes,
                    modifiedSecBefore = initialMeta.dateModifiedSec,
                    sizeAfter = recheck.sizeBytes,
                    modifiedSecAfter = recheck.dateModifiedSec,
                    isPendingAfter = recheck.isPending,
                )
            ) {
                dao.setState(localPath, UploadState.QUEUED, null)
                return@withContext Result.retry()
            }
            stableMeta = recheck
        }

        val registeredSize = stableMeta.sizeBytes
        val resolvedName = stableMeta.displayName.ifBlank { entry.displayName }
        val resolvedMime = stableMeta.mimeType.ifBlank { entry.mimeType }
        val nextAttempt = entry.attempts + 1
        dao.upsert(
            entry.copy(
                displayName = resolvedName,
                mimeType = resolvedMime,
                sizeBytes = registeredSize,
                state = UploadState.UPLOADING,
                attempts = nextAttempt,
                lastError = null,
                accountEmail = settingsSnap.connectedAccountEmail ?: entry.accountEmail,
                updatedAt = System.currentTimeMillis(),
            ),
        )

        var lastNotifAt = 0L
        CloudUploadProgressHolder.update(localPath, 0L, registeredSize)

        return@withContext try {
            val uploadResult = container.storageProvider.upload(
                contentResolver = applicationContext.contentResolver,
                localUri = uri,
                remoteName = resolvedName,
                mimeType = resolvedMime,
            ) { sentBytes, totalBytes ->
                CloudUploadProgressHolder.update(localPath, sentBytes, totalBytes)
                val now = System.currentTimeMillis()
                if (now - lastNotifAt >= 800L || sentBytes >= totalBytes) {
                    lastNotifAt = now
                    val pct = if (totalBytes > 0L) ((sentBytes * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                    setForegroundAsync(createForegroundInfo(notifId, batchIndex, batchTotal, pct, resolvedName))
                }
            }

            if (uploadResult.isFailure) {
                return@withContext handleUploadFailure(
                    dao = dao,
                    localPath = localPath,
                    attempt = nextAttempt,
                    err = uploadResult.exceptionOrNull(),
                )
            }

            val remoteId = uploadResult.getOrThrow()
            when (container.storageProvider.verifyDetailed(remoteId, registeredSize)) {
                VerifyOutcome.VERIFIED -> {
                    val latestBeforeDone = dao.byLocalPath(localPath) ?: entry
                    val currentEmail = container.cloudSettings.snapshot().connectedAccountEmail
                        ?: settingsSnap.connectedAccountEmail
                        ?: latestBeforeDone.accountEmail
                    dao.upsert(
                        latestBeforeDone.copy(
                            displayName = resolvedName,
                            mimeType = resolvedMime,
                            sizeBytes = registeredSize,
                            state = UploadState.DONE,
                            remoteId = remoteId,
                            sessionUri = null,
                            attempts = nextAttempt,
                            lastError = null,
                            accountEmail = currentEmail,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                    val deleteOutcome = deleteVerifiedEntryIfAllowed(
                        context = applicationContext,
                        container = container,
                        localPath = localPath,
                        uri = uri,
                        displayName = resolvedName,
                        registeredSize = registeredSize,
                        relativeDir = stableMeta.relativeDir,
                        verifiedInSameAttempt = true,
                    )
                    if (deleteOutcome == LocalDeleteOutcome.DELETED) {
                        container.refreshLibrary()
                    }
                    Result.success()
                }
                VerifyOutcome.TRANSIENT_ERROR -> {
                    handleUploadFailure(
                        dao = dao,
                        localPath = localPath,
                        attempt = nextAttempt,
                        err = TransientCloudException("Verifikasi Drive terganggu sementara."),
                    )
                }
                VerifyOutcome.NOT_FOUND_OR_MISMATCH -> {
                    dao.setState(localPath, UploadState.FAILED, MSG_VERIFY_FAILED)
                    if (nextAttempt >= MAX_ATTEMPTS) Result.failure() else Result.retry()
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            handleUploadFailure(dao, localPath, nextAttempt, t)
        } finally {
            CloudUploadProgressHolder.clear(localPath)
        }
    }

    private suspend fun handleUploadFailure(
        dao: CloudUploadDao,
        localPath: String,
        attempt: Int,
        err: Throwable?,
    ): Result {
        return when (err) {
            is LocalFileMissingException -> {
                dao.setState(localPath, UploadState.FAILED, MSG_FILE_MISSING)
                Result.failure()
            }
            is NeedsReconnectException -> {
                val reason = err.message?.takeIf { it.isNotBlank() } ?: MSG_RECONNECT
                dao.markUnfinishedAs(UploadState.NEEDS_RECONNECT, reason)
                Result.failure()
            }
            is QuotaFullException -> {
                dao.markUnfinishedAs(UploadState.QUOTA_FULL, MSG_QUOTA_FULL)
                WorkManager.getInstance(applicationContext).cancelAllWorkByTag(GoogleAuthManager.CLOUD_UPLOAD_WORK_TAG)
                Result.failure()
            }
            is TransientCloudException, is IOException -> {
                if (attempt >= MAX_ATTEMPTS) {
                    dao.setState(
                        localPath,
                        UploadState.FAILED,
                        err?.message ?: "Unggahan gagal setelah $MAX_ATTEMPTS percobaan.",
                    )
                    Result.failure()
                } else {
                    dao.setState(localPath, UploadState.QUEUED, err?.message)
                    Result.retry()
                }
            }
            else -> {
                val msg = err?.message ?: "Gagal mengunggah berkas."
                if (attempt >= MAX_ATTEMPTS) {
                    dao.setState(localPath, UploadState.FAILED, msg)
                    Result.failure()
                } else {
                    dao.setState(localPath, UploadState.QUEUED, msg)
                    Result.retry()
                }
            }
        }
    }

    private fun createForegroundInfo(
        notifId: Int,
        n: Int,
        total: Int,
        progressPct: Int,
        fileName: String,
    ): ForegroundInfo {
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("tab", 1)
        }
        val pi = PendingIntent.getActivity(
            applicationContext,
            notifId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = "Mengunggah ke Drive ($n dari $total)"
        val notif = Notifier.styledBuilder(applicationContext, Notifier.CH_CLOUD_UPLOAD)
            .setContentTitle(title)
            .setContentText(fileName)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct, progressPct == 0)
            .setContentIntent(pi)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notif)
        }
    }

    internal enum class LocalDeleteOutcome {
        DELETED,
        DEFERRED_IN_USE,
        SKIPPED,
        FAILED,
    }

    companion object {
        const val KEY_LOCAL_PATH = "local_path"
        const val MAX_ATTEMPTS = 5
        const val FILE_STABILITY_WINDOW_MS = 10_000L
        private const val TAG = "RaCloudUpload"

        private const val MSG_RECONNECT = "Izin Google Drive hilang. Hubungkan ulang."
        private const val MSG_QUOTA_FULL = "Penyimpanan Google Drive penuh. File lokal tidak dihapus."
        private const val MSG_FILE_MISSING = "File lokal tidak ditemukan."
        private const val MSG_VERIFY_FAILED = "Verifikasi gagal. File lokal tidak dihapus."
        internal const val MSG_LOCAL_DELETE_DENIED =
            "Tersimpan di Drive, tetapi file lokal tidak dapat dihapus otomatis."

        /** Menghapus file lokal terverifikasi bila seluruh syarat Bagian 7.3 + opsi akun terpenuhi. */
        internal suspend fun deleteVerifiedEntryIfAllowed(
            context: Context,
            container: AppContainer,
            localPath: String,
            uri: Uri,
            displayName: String,
            registeredSize: Long,
            relativeDir: String,
            verifiedInSameAttempt: Boolean,
            preloadedAccounts: List<Account>? = null,
            preloadedPosts: List<Post>? = null,
            preloadedRecordings: List<Recording>? = null,
        ): LocalDeleteOutcome {
            val dbRow = container.db.cloudUploads().byLocalPath(localPath)
            val currentMeta = CloudUploadScheduler.queryLocalMediaMeta(context.contentResolver, uri)
            val resolvedName = currentMeta?.displayName?.takeIf { it.isNotBlank() } ?: displayName
            val resolvedRelDir = currentMeta?.relativeDir?.takeIf { it.isNotBlank() } ?: relativeDir

            val accounts = preloadedAccounts ?: container.db.accounts().allOnce()
            val posts = preloadedPosts ?: container.db.posts().allOnce()
            val recordings = preloadedRecordings ?: container.db.recordings().allOnce()
            val accountAllowsDelete = CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = localPath,
                displayName = resolvedName,
                relativeDir = resolvedRelDir,
                accounts = accounts,
                posts = posts,
                recordings = recordings,
            )

            val isInUse = CloudUploadPlaybackGuard.isPlaying(localPath) || currentMeta?.isPending == 1

            val allowed = canDeleteLocalAfterUpload(
                deleteAfterUploadSetting = accountAllowsDelete,
                currentState = dbRow?.state ?: UploadState.FAILED,
                verifiedInSameAttempt = verifiedInSameAttempt,
                fileStillExists = currentMeta != null,
                currentSizeBytes = currentMeta?.sizeBytes ?: -1L,
                registeredSizeBytes = registeredSize,
                isCurrentlyInUse = isInUse,
            )
            if (!allowed) {
                if (accountAllowsDelete && dbRow?.state == UploadState.DONE && verifiedInSameAttempt && isInUse) {
                    CloudUploadPlaybackGuard.markPendingCleanup(localPath)
                    return LocalDeleteOutcome.DEFERRED_IN_USE
                }
                return LocalDeleteOutcome.SKIPPED
            }

            val deleteResult = runCatching {
                Storage.deleteEntry(context, uri, displayName, relativeDir)
            }
            val deleted = deleteResult.getOrDefault(false)
            if (deleted) {
                Log.i(TAG, "File lokal dihapus setelah terunggah & terverifikasi: $displayName")
                container.db.cloudUploads().setState(localPath, UploadState.DONE, null)
                runCatching {
                    val posts = container.db.posts().allOnce()
                    for (p in posts) {
                        if (p.status == "DELETED") continue
                        val matches = p.filePaths.isNotBlank() &&
                            (p.filePaths.contains(localPath) || p.filePaths.contains(displayName))
                        if (!matches) continue
                        val remainingContentUris = p.filePaths.lines()
                            .map { it.trim() }
                            .filter { it.startsWith("content://") && it != localPath }
                        val anyOtherMediaExists = remainingContentUris.any { other ->
                            CloudUploadScheduler.queryLocalMediaMeta(context.contentResolver, Uri.parse(other)) != null
                        }
                        if (!anyOtherMediaExists) {
                            container.db.posts().markDeleted(p.id)
                        }
                    }
                }
                return LocalDeleteOutcome.DELETED
            }

            val ex = deleteResult.exceptionOrNull()
            val detailMsg = if (ex is SecurityException) {
                "$MSG_LOCAL_DELETE_DENIED Aktifkan Akses Semua Berkas di Setelan."
            } else {
                MSG_LOCAL_DELETE_DENIED
            }
            Log.w(TAG, "File lokal tetap dipertahankan (DONE): $displayName (${ex?.message ?: "delete=false"})")
            container.db.cloudUploads().setState(localPath, UploadState.DONE, detailMsg)
            return LocalDeleteOutcome.FAILED
        }

        internal fun computeBatchPosition(
            allRows: List<id.rakeepsake.cloud.data.CloudUpload>,
            currentPath: String,
        ): Pair<Int, Int> {
            val active = allRows.filter {
                it.localPath == currentPath ||
                    it.state == UploadState.QUEUED ||
                    it.state == UploadState.UPLOADING
            }.sortedBy { it.updatedAt }
            val total = active.size.coerceAtLeast(1)
            val idx = (active.indexOfFirst { it.localPath == currentPath }.takeIf { it >= 0 } ?: 0) + 1
            return idx to total
        }

        /** Memeriksa apakah berkas tidak lagi berubah ukuran maupun waktu modifikasi (Bagian 7.4). */
        internal fun isFileWriteStable(
            sizeBefore: Long,
            modifiedSecBefore: Long,
            sizeAfter: Long,
            modifiedSecAfter: Long,
            isPendingAfter: Int,
        ): Boolean = isPendingAfter == 0 &&
            sizeAfter > 0L &&
            sizeAfter == sizeBefore &&
            modifiedSecAfter == modifiedSecBefore

        /** Aturan ketat penghapusan file lokal (Bagian 7.3 — seluruh 5 syarat wajib terpenuhi). */
        internal fun canDeleteLocalAfterUpload(
            deleteAfterUploadSetting: Boolean,
            currentState: UploadState,
            verifiedInSameAttempt: Boolean,
            fileStillExists: Boolean,
            currentSizeBytes: Long,
            registeredSizeBytes: Long,
            isCurrentlyInUse: Boolean,
        ): Boolean = deleteAfterUploadSetting &&
            currentState == UploadState.DONE &&
            verifiedInSameAttempt &&
            fileStillExists &&
            registeredSizeBytes > 0L &&
            currentSizeBytes == registeredSizeBytes &&
            !isCurrentlyInUse
    }
}

/**
 * Menentukan akun pemilik suatu berkas media agar opsi `deleteAfterUpload` berlaku secara per-akun.
 * Unduhan tanpa akun pantauan atau akun dengan `deleteAfterUpload = false` dipertahankan aman di HP.
 */
internal object CloudLocalDeletePolicy {
    private val STD_NAME_REGEX = Regex(
        "^(tt|tw|ig|idn|sr|yt|ext)_(live|story|post)_(.+?)_(minggu|senin|selasa|rabu|kamis|jumat|sabtu)_(\\d{2}-\\d{2}-\\d{4})(?:_(.+))?$",
        RegexOption.IGNORE_CASE,
    )
    private val DUP_PAREN_REGEX = Regex("\\(\\d+\\)$")
    private val SANITIZE_REGEX = Regex("[^a-z0-9._-]")
    private val IGNORED_DIRS = setOf("rakeepsake", "rekaman", "postingan", "story", "movies", "pictures", "music")

    internal fun sanitizeHandle(raw: String): String =
        raw.removePrefix("@").trim().lowercase().replace(SANITIZE_REGEX, "_")

    private fun platformFromCode(code: String): String? = when (code.lowercase()) {
        "tt" -> "TIKTOK"
        "tw" -> "TWITTER"
        "ig" -> "INSTAGRAM"
        "idn" -> "IDN"
        "sr" -> "SHOWROOM"
        "yt" -> "YOUTUBE"
        else -> null
    }

    private fun platformFromSource(sourceUrl: String, postId: String): String? {
        val s = sourceUrl.lowercase()
        val pid = postId.lowercase()
        return when {
            pid.startsWith("tt_") || s.contains("tiktok.com") -> "TIKTOK"
            pid.startsWith("tw_") || s.contains("twitter.com") || s.contains("x.com") -> "TWITTER"
            pid.startsWith("ig_") || s.contains("instagram.com") -> "INSTAGRAM"
            pid.startsWith("idn_") || s.contains("idn.app") -> "IDN"
            pid.startsWith("sr_") || s.contains("showroom-live.com") -> "SHOWROOM"
            pid.startsWith("yt_") || pid.startsWith("manual_yt_") || s.contains("youtube.com") || s.contains("youtu.be") -> "YOUTUBE"
            else -> null
        }
    }

    fun resolveOwningAccount(
        localPath: String,
        displayName: String,
        relativeDir: String,
        accounts: List<Account>,
        posts: List<Post>,
        recordings: List<Recording>,
    ): Account? {
        if (accounts.isEmpty()) return null
        val byId = accounts.associateBy { it.id }

        // 1. Cocokkan baris rekaman live langsung
        val matchedRec = recordings.firstOrNull { rec ->
            rec.filePath.isNotBlank() &&
                (rec.filePath == localPath || (displayName.isNotBlank() && rec.filePath == displayName))
        }
        if (matchedRec != null) {
            byId[matchedRec.accountId]?.let { return it }
            val recHandle = sanitizeHandle(matchedRec.handle)
            if (recHandle.isNotBlank()) {
                accounts.firstOrNull { acc ->
                    acc.platform.equals(matchedRec.platform, ignoreCase = true) &&
                        sanitizeHandle(acc.handle) == recHandle
                }?.let { return it }
            }
        }

        // 2. Cocokkan baris postingan (termasuk unduhan manual yang author+platform-nya cocok akun pantauan)
        val matchedPost = posts.firstOrNull { post ->
            if (post.status == "DELETED" || post.filePaths.isBlank()) return@firstOrNull false
            post.filePaths.lineSequence().map { it.trim() }.any { line ->
                line.isNotEmpty() && (line == localPath || (displayName.isNotBlank() && line == displayName))
            }
        }
        if (matchedPost != null) {
            if (matchedPost.accountId > 0L) {
                byId[matchedPost.accountId]?.let { return it }
            }
            val authorHandle = sanitizeHandle(matchedPost.author)
            if (authorHandle.isNotBlank()) {
                val postPlatform = platformFromSource(matchedPost.sourceUrl, matchedPost.postId)
                if (postPlatform != null) {
                    accounts.firstOrNull { acc ->
                        acc.platform.equals(postPlatform, ignoreCase = true) &&
                            sanitizeHandle(acc.handle) == authorHandle
                    }?.let { return it }
                }
            }
        }

        // 3. Parse nama berkas standar `<plat>_<type>_<handle>_<hari>_<tgl>...`
        val cleanStem = displayName.substringBeforeLast('.').trim()
            .replace(DUP_PAREN_REGEX, "")
            .trim()
        val std = STD_NAME_REGEX.find(cleanStem)
        if (std != null) {
            val plat = platformFromCode(std.groupValues[1]) ?: return null
            val fileHandle = sanitizeHandle(std.groupValues[3])
            if (fileHandle.isNotBlank()) {
                return accounts.firstOrNull { acc ->
                    acc.platform.equals(plat, ignoreCase = true) &&
                        sanitizeHandle(acc.handle) == fileHandle
                }
            }
            return null
        }

        // 4. Fallback folder kreator lama hanya jika tidak ambigu di daftar akun
        val folderHandle = relativeDir.trimEnd('/').substringAfterLast('/').let(::sanitizeHandle)
        if (folderHandle.isNotBlank() && folderHandle !in IGNORED_DIRS) {
            val candidates = accounts.filter { sanitizeHandle(it.handle) == folderHandle }
            if (candidates.size == 1) return candidates[0]
        }
        return null
    }

    fun shouldDeleteLocalForEntry(
        localPath: String,
        displayName: String,
        relativeDir: String,
        accounts: List<Account>,
        posts: List<Post>,
        recordings: List<Recording>,
    ): Boolean = resolveOwningAccount(
        localPath = localPath,
        displayName = displayName,
        relativeDir = relativeDir,
        accounts = accounts,
        posts = posts,
        recordings = recordings,
    )?.deleteAfterUpload == true
}
