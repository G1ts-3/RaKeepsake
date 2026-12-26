package id.rakeepsake.cloud.work

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import id.rakeepsake.RaApp
import id.rakeepsake.cloud.VerifyOutcome
import id.rakeepsake.cloud.data.UploadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Worker untuk memverifikasi ulang dan menghapus berkas lokal yang sudah berstatus [UploadState.DONE]
 * ketika fitur "Hapus file lokal setelah terunggah" diaktifkan atau saat pembersihan tertunda
 * (misalnya karena berkas sedang diputar sebelumnya).
 */
class CleanupUploadedLocalWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val container = (applicationContext as RaApp).container
        val snap = container.cloudSettings.snapshot()
        if (!snap.cloudEnabled) {
            return@withContext Result.success()
        }

        val initialAccounts = container.db.accounts().allOnce()
        if (initialAccounts.none { it.deleteAfterUpload }) {
            return@withContext Result.success()
        }

        val dao = container.db.cloudUploads()
        val doneRows = dao.allOnce().filter {
            CloudUploadScheduler.isUploadedForAccount(it, snap.connectedAccountEmail, snap.lastConnectedEmail)
        }
        if (doneRows.isEmpty()) {
            return@withContext Result.success()
        }

        val posts = container.db.posts().allOnce()
        val recordings = container.db.recordings().allOnce()

        var deletedCount = 0
        var needsRetry = false

        for ((idx, row) in doneRows.withIndex()) {
            val latestSnap = container.cloudSettings.snapshot()
            if (!latestSnap.cloudEnabled) {
                break
            }

            val latestAccounts = container.db.accounts().allOnce()
            if (latestAccounts.none { it.deleteAfterUpload }) {
                break
            }

            val uri = Uri.parse(row.localPath)
            val currentMeta = CloudUploadScheduler.queryLocalMediaMeta(applicationContext.contentResolver, uri)
                ?: continue

            val resolvedName = currentMeta.displayName.ifBlank { row.displayName }
            val allowedForAccount = CloudLocalDeletePolicy.shouldDeleteLocalForEntry(
                localPath = row.localPath,
                displayName = resolvedName,
                relativeDir = currentMeta.relativeDir,
                accounts = latestAccounts,
                posts = posts,
                recordings = recordings,
            )
            if (!allowedForAccount) {
                continue
            }

            if (CloudUploadPlaybackGuard.isPlaying(row.localPath) || currentMeta.isPending == 1) {
                CloudUploadPlaybackGuard.markPendingCleanup(row.localPath)
                needsRetry = true
                continue
            }

            val remoteId = row.remoteId?.takeIf { it.isNotBlank() }
            if (remoteId == null) {
                dao.upsert(
                    row.copy(
                        state = UploadState.PENDING,
                        lastError = null,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                continue
            }

            if (idx > 0) delay(40L)

            when (container.storageProvider.verifyDetailed(remoteId, currentMeta.sizeBytes)) {
                VerifyOutcome.VERIFIED -> {
                    val outcome = UploadWorker.deleteVerifiedEntryIfAllowed(
                        context = applicationContext,
                        container = container,
                        localPath = row.localPath,
                        uri = uri,
                        displayName = resolvedName,
                        registeredSize = currentMeta.sizeBytes,
                        relativeDir = currentMeta.relativeDir,
                        verifiedInSameAttempt = true,
                        preloadedAccounts = latestAccounts,
                        preloadedPosts = posts,
                        preloadedRecordings = recordings,
                    )
                    when (outcome) {
                        UploadWorker.LocalDeleteOutcome.DELETED -> {
                            deletedCount++
                            if (deletedCount % 15 == 0) {
                                container.refreshLibrary()
                            }
                        }
                        UploadWorker.LocalDeleteOutcome.DEFERRED_IN_USE -> needsRetry = true
                        UploadWorker.LocalDeleteOutcome.FAILED,
                        UploadWorker.LocalDeleteOutcome.SKIPPED, -> Unit
                    }
                }
                VerifyOutcome.NOT_FOUND_OR_MISMATCH -> {
                    Log.w(
                        TAG,
                        "Verifikasi ulang Drive gagal/berbeda ukuran untuk ${row.displayName}; file lokal dipertahankan & direset ke PENDING.",
                    )
                    dao.upsert(
                        row.copy(
                            state = UploadState.PENDING,
                            remoteId = null,
                            sessionUri = null,
                            lastError = null,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
                VerifyOutcome.TRANSIENT_ERROR -> {
                    needsRetry = true
                }
            }
        }

        if (deletedCount > 0) {
            container.refreshLibrary()
            Log.i(TAG, "Pembersihan selesai: $deletedCount berkas lokal terverifikasi dihapus.")
        }

        return@withContext if (needsRetry && runAttemptCount < 3) Result.retry() else Result.success()
    }

    companion object {
        private const val TAG = "RaCloudCleanup"
    }
}
