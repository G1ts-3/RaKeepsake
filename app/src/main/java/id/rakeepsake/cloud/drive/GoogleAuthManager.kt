package id.rakeepsake.cloud.drive

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.work.WorkManager
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import id.rakeepsake.cloud.CloudSettings
import id.rakeepsake.cloud.data.CloudUploadDao
import id.rakeepsake.cloud.data.UploadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Pengelola otorisasi Google Identity (`drive.file` saja) untuk RaKeepsake Cloud.
 * Access token hanya disimpan di memori sesaat saat dipakai dan tidak pernah ditulis ke disk/log.
 */
class GoogleAuthManager(
    private val appContext: Context,
    private val cloudSettings: CloudSettings,
    private val cloudUploadDao: CloudUploadDao,
) {
    enum class AuthFailureKind {
        CANCELED,
        UNREGISTERED_APP,
        NETWORK_OR_TIMEOUT,
        OTHER,
    }

    data class AuthFailureInfo(
        val kind: AuthFailureKind,
        val userMessage: String,
        val signingSha1: String? = null,
    )

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val CLOUD_UPLOAD_WORK_TAG = "cloud_upload"
        private const val TAG = "RaDriveAuth"
        private const val MSG_AUTH_LOST = "Izin Google Drive hilang. Hubungkan ulang."

        fun classifyAuthorizationError(
            statusCode: Int?,
            rawMessage: String?,
            signingSha1: String? = null,
        ): AuthFailureInfo {
            val msg = rawMessage.orEmpty()
            return when {
                statusCode == CommonStatusCodes.CANCELED -> AuthFailureInfo(
                    kind = AuthFailureKind.CANCELED,
                    userMessage = "Otorisasi Google Drive dibatalkan.",
                    signingSha1 = signingSha1,
                )
                statusCode == CommonStatusCodes.DEVELOPER_ERROR ||
                    msg.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) -> {
                    val shaNote = signingSha1?.takeIf { it.isNotBlank() }
                        ?.let { " (SHA-1 APK: $it)" }
                        .orEmpty()
                    AuthFailureInfo(
                        kind = AuthFailureKind.UNREGISTERED_APP,
                        userMessage = "Aplikasi belum terdaftar di Google Cloud Console (OAuth Android & SHA-1)$shaNote.",
                        signingSha1 = signingSha1,
                    )
                }
                statusCode == CommonStatusCodes.NETWORK_ERROR ||
                    statusCode == CommonStatusCodes.TIMEOUT -> AuthFailureInfo(
                    kind = AuthFailureKind.NETWORK_OR_TIMEOUT,
                    userMessage = "Koneksi ke layanan Google gagal (kode $statusCode). Periksa internet dan coba lagi.",
                    signingSha1 = signingSha1,
                )
                else -> {
                    val codeLabel = statusCode?.let { "kode $it" } ?: "error"
                    val cleanDetail = msg.substringAfter(':', "").trim()
                        .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                        ?.let { ": $it" }
                        .orEmpty()
                    AuthFailureInfo(
                        kind = AuthFailureKind.OTHER,
                        userMessage = "Gagal menghubungkan Google Drive ($codeLabel$cleanDetail).",
                        signingSha1 = signingSha1,
                    )
                }
            }
        }

        fun classifyAuthorizationError(e: ApiException, signingSha1: String? = null): AuthFailureInfo =
            classifyAuthorizationError(
                statusCode = e.statusCode,
                rawMessage = e.message ?: e.status.statusMessage,
                signingSha1 = signingSha1,
            )

        @Suppress("DEPRECATION")
        fun readSigningCertSha1(context: Context): String? = runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val rawBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val signingInfo = info.signingInfo
                val sigs = if (signingInfo == null) null
                else if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners
                else signingInfo.signingCertificateHistory
                sigs?.firstOrNull()?.toByteArray()
            } else {
                val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
                info.signatures?.firstOrNull()?.toByteArray()
            }
            rawBytes ?: return@runCatching null
            MessageDigest.getInstance("SHA-1")
                .digest(rawBytes)
                .joinToString(":") { "%02X".format(it) }
        }.getOrNull()
    }

    fun getSigningSha1(): String? = readSigningCertSha1(appContext)

    /**
     * Meminta token akses Google Drive (`drive.file`) secara non-interaktif.
     * - Jika token tersedia tanpa perlu resolusi UI, mengembalikan access token di memori.
     * - Jika gagal/memerlukan izin ulang, mengembalikan null (gunakan [acquireAccessTokenOrThrow]
     *   saat membutuhkan pesan diagnostik spesifik).
     */
    suspend fun getAccessTokenOrNull(context: Context = appContext): String? =
        runCatching { acquireAccessTokenOrThrow(context) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()

    /**
     * Meminta token akses Google Drive secara non-interaktif dan melempar [NeedsReconnectException]
     * dengan rincian penyebab apabila Play Services menolak atau izin perlu diperbarui.
     */
    suspend fun acquireAccessTokenOrThrow(context: Context = appContext): String {
        val snap = cloudSettings.snapshot()
        val result = try {
            authorizeInternal(context, snap.connectedAccountEmail)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: ApiException) {
            val sha1 = readSigningCertSha1(context)
            val info = classifyAuthorizationError(e, sha1)
            Log.w(TAG, "acquireAccessToken ApiException code=${e.statusCode} kind=${info.kind} sha1=$sha1")
            if (info.kind == AuthFailureKind.NETWORK_OR_TIMEOUT) {
                throw TransientCloudException(info.userMessage, cause = e)
            }
            if (info.kind == AuthFailureKind.UNREGISTERED_APP) {
                cloudUploadDao.markUnfinishedAs(UploadState.NEEDS_RECONNECT, info.userMessage)
            }
            throw NeedsReconnectException(info.userMessage)
        } catch (t: Throwable) {
            Log.w(TAG, "acquireAccessToken gagal: ${t.javaClass.simpleName}: ${t.message}")
            throw NeedsReconnectException(MSG_AUTH_LOST)
        }

        if (result.hasResolution()) {
            cloudUploadDao.markUnfinishedAs(UploadState.NEEDS_RECONNECT, MSG_AUTH_LOST)
            throw NeedsReconnectException(MSG_AUTH_LOST)
        }

        val token = result.accessToken?.takeIf { it.isNotBlank() }
            ?: throw NeedsReconnectException(MSG_AUTH_LOST)
        persistAccountEmailIfPresent(result)
        return token
    }

    /** Memulai permintaan otorisasi penuh (dipakai dari UI saat pengguna menekan Hubungkan). */
    suspend fun requestAuthorization(context: Context = appContext): AuthorizationResult =
        authorizeInternal(context, emailHint = null)

    /** Mengubah [AuthorizationResult] berstatus `hasResolution()` menjadi [IntentSender] untuk Activity launcher. */
    fun buildResolutionIntentSender(result: AuthorizationResult): IntentSender {
        val pending = result.pendingIntent
            ?: throw IllegalStateException("PendingIntent otorisasi Google tidak tersedia.")
        return pending.intentSender
    }

    /** Mem-parse hasil Intent balik dari `ActivityResultContracts.StartIntentSenderForResult`. */
    fun getAuthorizationResultFromIntent(context: Context, data: Intent?): AuthorizationResult =
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)

    /** Menyimpan email akun Google ke [CloudSettings] hanya untuk tampilan status UI. */
    suspend fun saveConnectedAccountEmail(email: String?) {
        cloudSettings.setConnectedAccountEmail(email)
    }

    /** Menandai sesi terhubung & menyimpan email akun (jika tersedia) setelah otorisasi UI berhasil. */
    suspend fun onAuthorizationGranted(result: AuthorizationResult): Boolean {
        val tokenPresent = !result.accessToken.isNullOrBlank()
        if (!tokenPresent) return false
        persistAccountEmailIfPresent(result)
        cloudSettings.setCloudEnabled(true)
        cloudUploadDao.resetState(UploadState.NEEDS_RECONNECT, UploadState.PENDING)
        return true
    }

    /** Menghapus cache token akses di Google Play Services (dipakai saat HTTP 401 untuk 1x refresh). */
    suspend fun invalidateAccessToken(context: Context = appContext, accessToken: String) {
        if (accessToken.isBlank()) return
        runCatching {
            val req = ClearTokenRequest.builder().setToken(accessToken).build()
            Identity.getAuthorizationClient(context).clearToken(req).awaitTask()
        }
    }

    /**
     * Memutus koneksi Google Drive:
     * hapus status terhubung di [CloudSettings], batalkan seluruh worker upload,
     * dan ubah antrean yang belum `DONE` menjadi [UploadState.NEEDS_RECONNECT].
     */
    suspend fun disconnect() {
        val email = cloudSettings.snapshot().connectedAccountEmail
        if (!email.isNullOrBlank()) {
            runCatching {
                val req = RevokeAccessRequest.builder()
                    .setScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
                    .setAccount(Account(email, "com.google"))
                    .build()
                Identity.getAuthorizationClient(appContext).revokeAccess(req).awaitTask()
            }
        }
        WorkManager.getInstance(appContext).cancelAllWorkByTag(CLOUD_UPLOAD_WORK_TAG)
        cloudSettings.clearConnection()
        cloudUploadDao.markUnfinishedAs(UploadState.NEEDS_RECONNECT, MSG_AUTH_LOST)
    }

    private suspend fun authorizeInternal(context: Context, emailHint: String?): AuthorizationResult {
        val reqBuilder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
        if (!emailHint.isNullOrBlank()) {
            reqBuilder.setAccount(Account(emailHint, "com.google"))
        }
        val req = reqBuilder.build()
        return Identity.getAuthorizationClient(context).authorize(req).awaitTask()
    }

    private suspend fun persistAccountEmailIfPresent(result: AuthorizationResult) {
        val email = runCatching { result.toGoogleSignInAccount()?.email }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (email != null) {
            saveConnectedAccountEmail(email)
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { err ->
            if (cont.isActive) cont.resumeWithException(err)
        }
        addOnCanceledListener {
            cont.cancel()
        }
    }
}
