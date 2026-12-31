package id.rakeepsake.cloud.drive

import android.accounts.Account
import android.accounts.AccountManager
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
import com.google.android.gms.common.AccountPicker
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import id.rakeepsake.cloud.CloudSettings
import id.rakeepsake.cloud.data.CloudUploadDao
import id.rakeepsake.cloud.data.UploadState
import id.rakeepsake.cloud.work.CloudUploadScheduler
import id.rakeepsake.net.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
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

    data class GrantOutcome(
        val granted: Boolean,
        val switchedAccount: Boolean = false,
        val queuedLocalCount: Int = 0,
    )

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val CLOUD_UPLOAD_WORK_TAG = "cloud_upload"
        private const val DRIVE_ABOUT_USER_URL =
            "https://www.googleapis.com/drive/v3/about?fields=user(displayName,emailAddress,photoLink)"
        private const val TAG = "RaDriveAuth"
        private const val MSG_AUTH_LOST = "Izin Google Drive hilang. Hubungkan ulang."
        private val profileJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private val googlePhotoSizeSuffixRegex = Regex("=s\\d{2,3}(-c)?$", RegexOption.IGNORE_CASE)

        data class DriveUserProfile(
            val email: String? = null,
            val displayName: String? = null,
            val photoUrl: String? = null,
        )

        internal fun normalizeGooglePhotoUrl(raw: String?): String? {
            val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val https = when {
                clean.startsWith("//") -> "https:$clean"
                clean.startsWith("http://", ignoreCase = true) -> "https://" + clean.substring(7)
                clean.startsWith("https://", ignoreCase = true) -> clean
                else -> return null
            }
            return if (https.contains("googleusercontent.com", ignoreCase = true) &&
                googlePhotoSizeSuffixRegex.containsMatchIn(https)
            ) {
                https.replace(googlePhotoSizeSuffixRegex, "=s160-c")
            } else {
                https
            }
        }

        internal fun parseDriveAboutUserJson(body: String): DriveUserProfile? = runCatching {
            val root = profileJson.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
            val user = root["user"] as? JsonObject ?: return@runCatching null
            val email = user["emailAddress"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val name = user["displayName"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val photo = normalizeGooglePhotoUrl(user["photoLink"]?.jsonPrimitive?.contentOrNull)
            if (email == null && name == null && photo == null) null
            else DriveUserProfile(email = email, displayName = name, photoUrl = photo)
        }.getOrNull()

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

        internal fun extractSelectedAccountName(data: Intent?): String? =
            data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)?.trim()?.takeIf { it.isNotEmpty() }

        internal fun resolveGrantedAccountEmail(
            googleSignInEmail: String?,
            pickedEmail: String?,
        ): String? = googleSignInEmail?.trim()?.takeIf { it.isNotEmpty() }
            ?: pickedEmail?.trim()?.takeIf { it.isNotEmpty() }

        internal fun didAccountSwitch(previousEmail: String?, nextEmail: String?): Boolean =
            !previousEmail.isNullOrBlank() &&
                !nextEmail.isNullOrBlank() &&
                !previousEmail.trim().equals(nextEmail.trim(), ignoreCase = true)

        internal fun shouldResetUploadsForAccount(
            previousRefEmail: String?,
            nextEmail: String?,
            foreignDoneCount: Int,
        ): Boolean = didAccountSwitch(previousRefEmail, nextEmail) ||
            (!nextEmail.isNullOrBlank() && foreignDoneCount > 0)

        internal fun mergeAccountEmails(vararg sources: Collection<String?>): List<String> {
            val seen = HashSet<String>()
            val out = ArrayList<String>()
            for (src in sources) {
                for (raw in src) {
                    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    if (seen.add(clean.lowercase())) {
                        out.add(clean)
                    }
                }
            }
            return out
        }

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

    /** Membentuk Intent pemilih akun Google Android agar pengguna selalu dapat memilih / mengganti akun. */
    fun buildChooseGoogleAccountIntent(selectedEmailHint: String? = null): Intent {
        val builder = AccountPicker.AccountChooserOptions.Builder()
            .setAllowableAccountsTypes(listOf("com.google"))
            .setAlwaysShowAccountPicker(true)
            .setTitleOverrideText("Pilih akun Google Drive")
        selectedEmailHint?.trim()?.takeIf { it.isNotEmpty() }?.let { email ->
            builder.setSelectedAccount(Account(email, "com.google"))
        }
        return AccountPicker.newChooseAccountIntent(builder.build())
    }

    /** Memulai permintaan otorisasi penuh (dipakai dari UI saat pengguna menekan Hubungkan). */
    suspend fun requestAuthorization(
        context: Context = appContext,
        accountEmail: String? = null,
        forceSelectPrompt: Boolean = accountEmail.isNullOrBlank(),
    ): AuthorizationResult = authorizeInternal(
        context = context,
        emailHint = accountEmail,
        forceSelectPrompt = forceSelectPrompt,
    )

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

    fun listSelectableGoogleAccounts(snapshot: CloudSettings.Snapshot): List<String> {
        val visibleDeviceEmails = runCatching {
            AccountManager.get(appContext)
                .getAccountsByType("com.google")
                .map { it.name }
        }.getOrDefault(emptyList())
        return mergeAccountEmails(
            listOf(snapshot.connectedAccountEmail, snapshot.lastConnectedEmail),
            snapshot.knownGoogleAccounts.sorted(),
            visibleDeviceEmails.sorted(),
        )
    }

    /** Menandai sesi terhubung, mereset status upload akun lama bila berganti akun, & mengantrekan ulang file lokal. */
    suspend fun onAuthorizationGranted(
        result: AuthorizationResult,
        fallbackAccountEmail: String? = null,
    ): GrantOutcome {
        val accessToken = result.accessToken?.takeIf { it.isNotBlank() } ?: return GrantOutcome(granted = false)
        val snapBefore = cloudSettings.snapshot()
        var resolvedEmail = resolveGrantedAccountEmail(
            googleSignInEmail = extractAuthorizedEmail(result),
            pickedEmail = fallbackAccountEmail,
        )
        var resolvedPhoto = extractAuthorizedPhotoUrl(result)
        var resolvedDisplayName = extractAuthorizedDisplayName(result)

        if (resolvedPhoto == null || resolvedDisplayName == null || resolvedEmail == null) {
            val aboutProfile = withTimeoutOrNull(3500L) {
                fetchDriveUserProfile(accessToken)
            }
            if (aboutProfile != null) {
                if (resolvedEmail == null) resolvedEmail = aboutProfile.email
                if (resolvedDisplayName == null) resolvedDisplayName = aboutProfile.displayName
                if (resolvedPhoto == null) resolvedPhoto = aboutProfile.photoUrl
            }
        }

        val previousRefEmail = snapBefore.connectedAccountEmail ?: snapBefore.lastConnectedEmail
        val switched = didAccountSwitch(previousRefEmail, resolvedEmail)

        if (!previousRefEmail.isNullOrBlank() && !switched &&
            (resolvedEmail == null || resolvedEmail.equals(previousRefEmail, ignoreCase = true))
        ) {
            cloudUploadDao.assignLegacyDoneAccount(previousRefEmail)
        }

        val foreignDoneCount = if (resolvedEmail != null) {
            cloudUploadDao.countDoneNotOwnedBy(resolvedEmail)
        } else 0
        val needRequeueForAccount = shouldResetUploadsForAccount(
            previousRefEmail = previousRefEmail,
            nextEmail = resolvedEmail,
            foreignDoneCount = foreignDoneCount,
        )
        if (needRequeueForAccount) {
            WorkManager.getInstance(appContext).cancelAllWorkByTag(CLOUD_UPLOAD_WORK_TAG)
            DriveStorageProvider.invalidateFolderCache()
            cloudSettings.setDriveFolderId(null)
            if (resolvedEmail != null) {
                cloudUploadDao.deleteNotOwnedBy(resolvedEmail)
            }
        }
        if (resolvedEmail != null) {
            saveConnectedAccountEmail(resolvedEmail)
            cloudSettings.saveAccountProfile(
                email = resolvedEmail,
                displayName = resolvedDisplayName,
                photoUrl = resolvedPhoto,
            )
        }
        cloudSettings.setCloudEnabled(true)
        cloudUploadDao.resetState(UploadState.NEEDS_RECONNECT, UploadState.PENDING)

        val queued = if (needRequeueForAccount) {
            runCatching { CloudUploadScheduler.enqueueAllPending(appContext) }.getOrDefault(0)
        } else 0
        return GrantOutcome(
            granted = true,
            switchedAccount = needRequeueForAccount,
            queuedLocalCount = queued,
        )
    }

    /**
     * Memperbarui foto profil & nama akun Google yang sedang terhubung secara senyap (tanpa dialog)
     * apabila belum tersimpan di cache lokal.
     */
    suspend fun refreshConnectedProfileIfMissing() {
        val snap = cloudSettings.snapshot()
        if (!snap.cloudEnabled) return
        val email = snap.connectedAccountEmail?.takeIf { it.isNotBlank() } ?: return
        if (snap.photoFor(email) != null && snap.displayNameFor(email) != null) return
        val token = getAccessTokenOrNull(appContext) ?: return
        val profile = fetchDriveUserProfile(token) ?: return
        cloudSettings.saveAccountProfile(
            email = profile.email ?: email,
            displayName = profile.displayName,
            photoUrl = profile.photoUrl,
        )
    }

    /**
     * Mengambil foto profil & nama untuk akun perangkat tertentu secara senyap ONLY jika akun
     * sudah memiliki izin `drive.file` di Play Services (tanpa pernah membuka dialog OAuth).
     */
    suspend fun prefetchProfileSilentlyIfConsented(email: String) {
        val clean = email.trim().takeIf { it.isNotEmpty() } ?: return
        val snap = cloudSettings.snapshot()
        if (snap.photoFor(clean) != null && snap.displayNameFor(clean) != null) return
        val authRes = runCatching {
            authorizeInternal(appContext, emailHint = clean, forceSelectPrompt = false)
        }.getOrNull() ?: return
        if (authRes.hasResolution()) return
        val token = authRes.accessToken?.takeIf { it.isNotBlank() } ?: return
        var name = extractAuthorizedDisplayName(authRes)
        var photo = extractAuthorizedPhotoUrl(authRes)
        if (photo == null || name == null) {
            val about = withTimeoutOrNull(2500L) { fetchDriveUserProfile(token) }
            if (about != null) {
                if (name == null) name = about.displayName
                if (photo == null) photo = about.photoUrl
            }
        }
        if (name != null || photo != null) {
            cloudSettings.saveAccountProfile(email = clean, displayName = name, photoUrl = photo)
        }
    }

    private suspend fun fetchDriveUserProfile(accessToken: String): DriveUserProfile? = withContext(Dispatchers.IO) {
        runCatching {
            val client = Http.client.newBuilder()
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(DRIVE_ABOUT_USER_URL)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                parseDriveAboutUserJson(resp.body?.string().orEmpty())
            }
        }.getOrNull()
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
     * bersihkan cache access token lokal (`clearToken`), cabut akses di Google Play Services (`revokeAccess`),
     * hapus status terhubung di [CloudSettings], batalkan seluruh worker upload,
     * dan ubah antrean yang belum `DONE` menjadi [UploadState.NEEDS_RECONNECT].
     */
    suspend fun disconnect() {
        val storedEmail = cloudSettings.snapshot().connectedAccountEmail
        val silentResult = runCatching {
            authorizeInternal(appContext, emailHint = storedEmail, forceSelectPrompt = false)
        }.getOrNull()
        val cachedToken = silentResult?.accessToken?.takeIf { it.isNotBlank() }
        val detectedEmail = extractAuthorizedEmail(silentResult)

        if (!cachedToken.isNullOrBlank()) {
            invalidateAccessToken(appContext, cachedToken)
        }
        val emailsToRevoke = linkedSetOf<String>().apply {
            storedEmail?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
            detectedEmail?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }
        for (email in emailsToRevoke) {
            runCatching {
                val req = RevokeAccessRequest.builder()
                    .setScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
                    .setAccount(Account(email, "com.google"))
                    .build()
                Identity.getAuthorizationClient(appContext).revokeAccess(req).awaitTask()
            }.onFailure { err ->
                Log.w(TAG, "revokeAccess gagal ($email): ${err.message}")
            }
        }
        WorkManager.getInstance(appContext).cancelAllWorkByTag(CLOUD_UPLOAD_WORK_TAG)
        DriveStorageProvider.invalidateFolderCache()
        cloudSettings.clearConnection()
        cloudUploadDao.markUnfinishedAs(UploadState.NEEDS_RECONNECT, MSG_AUTH_LOST)
    }

    private suspend fun authorizeInternal(
        context: Context,
        emailHint: String?,
        forceSelectPrompt: Boolean = false,
    ): AuthorizationResult {
        val reqBuilder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
        if (!emailHint.isNullOrBlank()) {
            reqBuilder.setAccount(Account(emailHint, "com.google"))
        } else if (forceSelectPrompt) {
            reqBuilder.setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
        }
        val req = reqBuilder.build()
        return Identity.getAuthorizationClient(context).authorize(req).awaitTask()
    }

    @Suppress("DEPRECATION")
    private fun extractAuthorizedEmail(result: AuthorizationResult?): String? =
        runCatching { result?.toGoogleSignInAccount()?.email }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    @Suppress("DEPRECATION")
    private fun extractAuthorizedDisplayName(result: AuthorizationResult?): String? =
        runCatching { result?.toGoogleSignInAccount()?.displayName }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    @Suppress("DEPRECATION")
    private fun extractAuthorizedPhotoUrl(result: AuthorizationResult?): String? =
        normalizeGooglePhotoUrl(
            runCatching { result?.toGoogleSignInAccount()?.photoUrl?.toString() }.getOrNull(),
        )

    private suspend fun persistAccountEmailIfPresent(result: AuthorizationResult) {
        val email = extractAuthorizedEmail(result)
        if (email != null) {
            saveConnectedAccountEmail(email)
            cloudSettings.saveAccountProfile(
                email = email,
                displayName = extractAuthorizedDisplayName(result),
                photoUrl = extractAuthorizedPhotoUrl(result),
            )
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
