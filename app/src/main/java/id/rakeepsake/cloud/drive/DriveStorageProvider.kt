package id.rakeepsake.cloud.drive

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import id.rakeepsake.cloud.CloudSettings
import id.rakeepsake.cloud.StorageProvider
import id.rakeepsake.cloud.VerifyOutcome
import id.rakeepsake.cloud.data.CloudUploadDao
import id.rakeepsake.net.Http
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class CloudException(message: String, cause: Throwable? = null) : Exception(message, cause)

class NeedsReconnectException(
    message: String = "Izin Google Drive hilang. Hubungkan ulang.",
) : CloudException(message)

class QuotaFullException(
    message: String = "Penyimpanan Google Drive penuh. File lokal tidak dihapus.",
) : CloudException(message)

class TransientCloudException(
    message: String,
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : CloudException(message, cause)

class LocalFileMissingException(
    message: String = "File lokal tidak ditemukan.",
    cause: Throwable? = null,
) : CloudException(message, cause)

class DriveClientException(
    message: String,
    cause: Throwable? = null,
) : CloudException(message, cause)

internal typealias UploadChunkRange = id.rakeepsake.shared.net.UploadChunkRange
internal typealias DriveErrorKind = id.rakeepsake.shared.net.DriveErrorKind
internal typealias MappedDriveError = id.rakeepsake.shared.net.MappedDriveError

/**
 * Implementasi [StorageProvider] untuk Google Drive REST API v3 menggunakan OkHttp
 * dengan protokol resumable upload, kelanjutan sesi (`sessionUri`), dan verifikasi ukuran.
 */
class DriveStorageProvider(
    private val appContext: Context,
    private val cloudSettings: CloudSettings,
    private val cloudUploadDao: CloudUploadDao,
    private val authManager: GoogleAuthManager,
    baseHttpClient: OkHttpClient = Http.client,
) : StorageProvider {

    private val driveClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    override suspend fun isConnected(): Boolean {
        val snap = cloudSettings.snapshot()
        if (!snap.cloudEnabled) return false
        return authManager.getAccessTokenOrNull(appContext) != null
    }

    override suspend fun upload(
        contentResolver: ContentResolver,
        localUri: Uri,
        remoteName: String,
        mimeType: String,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit,
    ): Result<String> = runCatching {
        val localKey = localUri.toString()
        val totalBytes = resolveLocalSize(contentResolver, localUri)
        if (totalBytes <= 0L) {
            throw LocalFileMissingException("File lokal tidak ditemukan.")
        }

        // 1. Dapatkan access token (di memori saja); null/gagal berarti hasResolution / izin hilang / OAuth ditolak.
        var token = authManager.acquireAccessTokenOrThrow(appContext)

        suspend fun <T> withAuthRetry(call: suspend (String) -> Pair<Int, T>): T {
            val (code1, res1) = call(token)
            if (code1 != 401) return res1
            authManager.invalidateAccessToken(appContext, token)
            token = authManager.acquireAccessTokenOrThrow(appContext)
            val (code2, res2) = call(token)
            if (code2 == 401) throw NeedsReconnectException()
            return res2
        }

        // 2. Pastikan folder "RaKeepsake" tersedia di Drive; unggah langsung ke root RaKeepsake tanpa subfolder.
        val folderId = ensureRaKeepsakeFolder(::withAuthRetry)

        var sessionUri = cloudUploadDao.byLocalPath(localKey)?.sessionUri?.takeIf { it.isNotBlank() }
        var offset = 0L

        // 3. Jika sessionUri sudah ada, cek status sesi (6.4) untuk melanjutkan dari offset terakhir.
        if (sessionUri != null) {
            when (val statusRes = withAuthRetry { t -> querySessionStatus(t, sessionUri!!, totalBytes) }) {
                is SessionStatusOutcome.Completed -> {
                    onProgress(totalBytes, totalBytes)
                    return@runCatching statusRes.fileId
                }
                is SessionStatusOutcome.ResumeFrom -> {
                    offset = statusRes.nextByte
                }
                SessionStatusOutcome.InvalidSession -> {
                    cloudUploadDao.setSessionUri(localKey, null)
                    sessionUri = null
                    offset = 0L
                }
            }
        }

        // 4. Mulai sesi resumable baru bila belum ada / sesi lama kedaluwarsa (6.2).
        if (sessionUri == null) {
            sessionUri = withAuthRetry { t ->
                startResumableSession(t, folderId, remoteName, mimeType, totalBytes)
            }
            cloudUploadDao.setSessionUri(localKey, sessionUri)
            offset = 0L
        }

        // 5. Kirim data per potongan kelipatan 256 KiB (default 8 MiB) (6.3).
        var sessionResetCount = 0
        var zeroAdvanceCount = 0
        onProgress(offset, totalBytes)

        while (offset < totalBytes) {
            currentCoroutineContext().ensureActive()
            val activeSession = sessionUri ?: run {
                val created = withAuthRetry { t ->
                    startResumableSession(t, folderId, remoteName, mimeType, totalBytes)
                }
                cloudUploadDao.setSessionUri(localKey, created)
                offset = 0L
                sessionUri = created
                created
            }

            val chunk = computeChunkRange(offset, totalBytes, DEFAULT_CHUNK_SIZE)
            val chunkOutcome = withAuthRetry { t ->
                uploadChunk(
                    token = t,
                    sessionUri = activeSession,
                    contentResolver = contentResolver,
                    localUri = localUri,
                    chunk = chunk,
                    onProgress = onProgress,
                )
            }

            when (chunkOutcome) {
                is ChunkOutcome.Completed -> {
                    onProgress(totalBytes, totalBytes)
                    return@runCatching chunkOutcome.fileId
                }
                is ChunkOutcome.ResumeFrom -> {
                    val next = chunkOutcome.nextByte
                    if (next <= offset) {
                        zeroAdvanceCount++
                        if (zeroAdvanceCount >= 2) {
                            throw TransientCloudException("Server Drive tidak memajukan posisi unggahan.")
                        }
                    } else {
                        zeroAdvanceCount = 0
                    }
                    offset = next
                    onProgress(offset, totalBytes)
                }
                ChunkOutcome.SessionExpired -> {
                    sessionResetCount++
                    cloudUploadDao.setSessionUri(localKey, null)
                    sessionUri = null
                    offset = 0L
                    if (sessionResetCount > 2) {
                        throw TransientCloudException("Sesi upload Drive kedaluwarsa berulang kali.", httpCode = 404)
                    }
                }
                is ChunkOutcome.ServerError5xx -> {
                    // Sesuai 6.3 & 8: tanya status sesi (6.4) terlebih dahulu sebelum retry/backoff.
                    val statusCheck = runCatching {
                        withAuthRetry { t -> querySessionStatus(t, activeSession, totalBytes) }
                    }.getOrNull()
                    when (statusCheck) {
                        is SessionStatusOutcome.Completed -> {
                            onProgress(totalBytes, totalBytes)
                            return@runCatching statusCheck.fileId
                        }
                        is SessionStatusOutcome.ResumeFrom -> {
                            offset = statusCheck.nextByte
                            onProgress(offset, totalBytes)
                        }
                        else -> Unit
                    }
                    throw TransientCloudException(
                        "Server Google Drive bermasalah (HTTP ${chunkOutcome.httpCode}).",
                        httpCode = chunkOutcome.httpCode,
                    )
                }
            }
        }

        throw TransientCloudException("Unggahan selesai mengirim byte tetapi ID file Drive belum diterima.")
    }

    override suspend fun verify(remoteId: String, expectedSizeBytes: Long): Boolean =
        verifyDetailed(remoteId, expectedSizeBytes) == VerifyOutcome.VERIFIED

    override suspend fun verifyDetailed(remoteId: String, expectedSizeBytes: Long): VerifyOutcome {
        if (remoteId.isBlank() || expectedSizeBytes < 0L) return VerifyOutcome.NOT_FOUND_OR_MISMATCH
        var token = authManager.getAccessTokenOrNull(appContext) ?: return VerifyOutcome.TRANSIENT_ERROR
        val url = "$DRIVE_FILES_ENDPOINT/${Uri.encode(remoteId)}?fields=id,size,trashed"

        for (attempt in 0..1) {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            val result = runCatching {
                driveClient.newCall(req).execute().use { resp ->
                    resp.code to resp.body?.string().orEmpty()
                }
            }.getOrNull() ?: return VerifyOutcome.TRANSIENT_ERROR

            val (code, body) = result
            if (code == 401 && attempt == 0) {
                authManager.invalidateAccessToken(appContext, token)
                token = authManager.getAccessTokenOrNull(appContext) ?: return VerifyOutcome.TRANSIENT_ERROR
                continue
            }
            return classifyVerifyResponse(code, body, expectedSizeBytes)
        }
        return VerifyOutcome.TRANSIENT_ERROR
    }

    override suspend fun deleteRemoteFile(remoteId: String): Boolean {
        if (remoteId.isBlank()) return false
        var token = authManager.getAccessTokenOrNull(appContext) ?: return false
        for (attempt in 0..1) {
            val req = Request.Builder()
                .url("$DRIVE_FILES_ENDPOINT/${Uri.encode(remoteId)}")
                .header("Authorization", "Bearer $token")
                .delete()
                .build()
            val code = runCatching {
                driveClient.newCall(req).execute().use { it.code }
            }.getOrNull() ?: return false
            if (code == 401 && attempt == 0) {
                authManager.invalidateAccessToken(appContext, token)
                token = authManager.getAccessTokenOrNull(appContext) ?: return false
                continue
            }
            return code in 200..299 || code == 404
        }
        return false
    }

    override suspend fun disconnect() {
        authManager.disconnect()
    }

    // ==================== FOLDER & RESUMABLE HTTP ====================

    private suspend fun ensureRaKeepsakeFolder(
        withAuthRetry: suspend (suspend (String) -> Pair<Int, String?>) -> String?,
    ): String = folderMutex.withLock {
        val snap = cloudSettings.snapshot()
        val activeAccount = snap.connectedAccountEmail?.trim()?.lowercase().orEmpty()
        val savedId = snap.driveFolderId
        val now = System.currentTimeMillis()
        if (!savedId.isNullOrBlank() &&
            savedId == verifiedFolderId &&
            activeAccount == verifiedFolderAccount &&
            (now - verifiedFolderAtMs) < FOLDER_CACHE_TTL_MS
        ) {
            return@withLock savedId
        }
        if (!savedId.isNullOrBlank()) {
            val validId = withAuthRetry { t -> verifyFolderNotTrashed(t, savedId) }
            if (!validId.isNullOrBlank()) {
                verifiedFolderId = validId
                verifiedFolderAccount = activeAccount
                verifiedFolderAtMs = System.currentTimeMillis()
                return@withLock validId
            }
            cloudSettings.setDriveFolderId(null)
            invalidateFolderCache()
        }
        val folderId = withAuthRetry { t -> findOrCreateFolderWithToken(t, parentId = null, folderName = FOLDER_NAME) }
        if (!folderId.isNullOrBlank()) {
            cloudSettings.setDriveFolderId(folderId)
            verifiedFolderId = folderId
            verifiedFolderAccount = activeAccount
            verifiedFolderAtMs = System.currentTimeMillis()
            return@withLock folderId
        }
        throw TransientCloudException("Gagal menyiapkan folder RaKeepsake di Drive.")
    }

    private fun verifyFolderNotTrashed(token: String, savedId: String): Pair<Int, String?> {
        val req = Request.Builder()
            .url("$DRIVE_FILES_ENDPOINT/${Uri.encode(savedId)}?fields=id,trashed")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val (code, body) = executeText(req)
        if (code == 401) return 401 to null
        if (code == 200) {
            val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val trashed = obj?.get("trashed")?.jsonPrimitive?.booleanOrNull == true
            return 200 to (if (!trashed) savedId else null)
        }
        if (code == 404) return 404 to null
        throw toCloudException(mapDriveHttpError(code, body))
    }

    private fun findOrCreateFolderWithToken(
        token: String,
        parentId: String?,
        folderName: String,
    ): Pair<Int, String?> {
        val qParts = buildFolderSearchQuery(parentId = parentId, folderName = folderName)
        val searchReq = Request.Builder()
            .url(
                "$DRIVE_FILES_ENDPOINT?q=${Uri.encode(qParts)}&orderBy=createdTime&fields=files(id,name)&spaces=drive&pageSize=20",
            )
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val (searchCode, searchBody) = executeText(searchReq)
        if (searchCode == 401) return 401 to null
        if (searchCode != 200) throw toCloudException(mapDriveHttpError(searchCode, searchBody))

        val files = runCatching {
            (json.parseToJsonElement(searchBody) as? JsonObject)?.get("files") as? JsonArray
        }.getOrNull()
        val existingIds = files?.mapNotNull { el ->
            (el as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }.orEmpty()
        if (existingIds.isNotEmpty()) {
            val canonicalId = if (existingIds.size == 1) {
                existingIds.first()
            } else {
                pickAndPruneDuplicateFolders(token, existingIds)
            }
            return 200 to canonicalId
        }

        val createJson = buildJsonObject {
            put("name", folderName)
            put("mimeType", FOLDER_MIME)
            if (!parentId.isNullOrBlank()) {
                put("parents", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(parentId)) })
            }
        }.toString()
        val createReq = Request.Builder()
            .url(DRIVE_FILES_ENDPOINT)
            .header("Authorization", "Bearer $token")
            .post(createJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (createCode, createBody) = executeText(createReq)
        if (createCode == 401) return 401 to null
        if (createCode !in 200..201) throw toCloudException(mapDriveHttpError(createCode, createBody))

        val newId = runCatching {
            (json.parseToJsonElement(createBody) as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: throw TransientCloudException("Respons pembuatan folder Drive tidak memuat ID.")
        return 200 to newId
    }

    private fun pickAndPruneDuplicateFolders(token: String, existingIds: List<String>): String {
        val nonEmptyIds = existingIds.filter { folderId ->
            runCatching { folderHasChildren(token, folderId) }.getOrDefault(true)
        }
        val canonicalId = nonEmptyIds.firstOrNull() ?: existingIds.first()
        for (dupId in existingIds) {
            if (dupId == canonicalId || dupId in nonEmptyIds) continue
            runCatching {
                val emptyConfirmed = !folderHasChildren(token, dupId)
                if (emptyConfirmed) {
                    val delReq = Request.Builder()
                        .url("$DRIVE_FILES_ENDPOINT/${Uri.encode(dupId)}")
                        .header("Authorization", "Bearer $token")
                        .delete()
                        .build()
                    executeText(delReq)
                }
            }
        }
        return canonicalId
    }

    private fun folderHasChildren(token: String, folderId: String): Boolean {
        val escapedId = folderId.replace("\\", "\\\\").replace("'", "\\'")
        val q = "'$escapedId' in parents and trashed=false"
        val req = Request.Builder()
            .url("$DRIVE_FILES_ENDPOINT?q=${Uri.encode(q)}&fields=files(id)&spaces=drive&pageSize=1")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        val (code, body) = executeText(req)
        if (code != 200) return true
        val files = runCatching {
            (json.parseToJsonElement(body) as? JsonObject)?.get("files") as? JsonArray
        }.getOrNull()
        return !files.isNullOrEmpty()
    }

    private fun startResumableSession(
        token: String,
        folderId: String,
        remoteName: String,
        mimeType: String,
        totalBytes: Long,
    ): Pair<Int, String> {
        val metaJson = buildJsonObject {
            put("name", remoteName)
            put("parents", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(folderId)) })
        }.toString()
        val req = Request.Builder()
            .url("$DRIVE_UPLOAD_ENDPOINT?uploadType=resumable")
            .header("Authorization", "Bearer $token")
            .header("X-Upload-Content-Type", mimeType)
            .header("X-Upload-Content-Length", totalBytes.toString())
            .post(metaJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            driveClient.newCall(req).execute().use { resp ->
                val code = resp.code
                if (code == 401) return 401 to ""
                if (code !in 200..201) {
                    val body = resp.body?.string().orEmpty()
                    throw toCloudException(mapDriveHttpError(code, body))
                }
                val location = resp.header("Location")?.trim().orEmpty()
                if (location.isBlank()) {
                    throw TransientCloudException("Header Location tidak ditemukan pada sesi upload Drive.")
                }
                code to location
            }
        } catch (ce: CloudException) {
            throw ce
        } catch (io: IOException) {
            throw TransientCloudException("Gagal menghubungi Google Drive: ${io.message}", cause = io)
        }
    }

    private sealed interface SessionStatusOutcome {
        data class Completed(val fileId: String) : SessionStatusOutcome
        data class ResumeFrom(val nextByte: Long) : SessionStatusOutcome
        data object InvalidSession : SessionStatusOutcome
    }

    private fun querySessionStatus(
        token: String,
        sessionUri: String,
        totalBytes: Long,
    ): Pair<Int, SessionStatusOutcome> {
        val req = Request.Builder()
            .url(sessionUri)
            .header("Authorization", "Bearer $token")
            .header("Content-Range", "bytes */$totalBytes")
            .put(EMPTY_BODY)
            .build()

        return try {
            driveClient.newCall(req).execute().use { resp ->
                val code = resp.code
                when {
                    code == 401 -> 401 to SessionStatusOutcome.InvalidSession
                    code == 308 -> {
                        val next = parseRangeNextByte(resp.header("Range"), totalBytes)
                        code to SessionStatusOutcome.ResumeFrom(next)
                    }
                    code == 200 || code == 201 -> {
                        val body = resp.body?.string().orEmpty()
                        val id = extractUploadedFileId(body)
                            ?: throw TransientCloudException("Respons selesai Drive tidak memuat ID file.")
                        code to SessionStatusOutcome.Completed(id)
                    }
                    code == 404 || code == 410 -> code to SessionStatusOutcome.InvalidSession
                    else -> {
                        val body = resp.body?.string().orEmpty()
                        throw toCloudException(mapDriveHttpError(code, body))
                    }
                }
            }
        } catch (ce: CloudException) {
            throw ce
        } catch (io: IOException) {
            throw TransientCloudException("Koneksi terputus saat memeriksa status unggahan.", cause = io)
        }
    }

    private sealed interface ChunkOutcome {
        data class Completed(val fileId: String) : ChunkOutcome
        data class ResumeFrom(val nextByte: Long) : ChunkOutcome
        data object SessionExpired : ChunkOutcome
        data class ServerError5xx(val httpCode: Int) : ChunkOutcome
    }

    private fun uploadChunk(
        token: String,
        sessionUri: String,
        contentResolver: ContentResolver,
        localUri: Uri,
        chunk: UploadChunkRange,
        onProgress: (Long, Long) -> Unit,
    ): Pair<Int, ChunkOutcome> {
        val reqBody = object : RequestBody() {
            override fun contentType() = OCTET_STREAM
            override fun contentLength(): Long = chunk.length
            override fun isOneShot(): Boolean = true

            override fun writeTo(sink: BufferedSink) {
                streamUriSlice(
                    contentResolver = contentResolver,
                    uri = localUri,
                    startOffset = chunk.start,
                    length = chunk.length,
                    sink = sink,
                ) { sentInChunk ->
                    onProgress(chunk.start + sentInChunk, chunk.totalBytes)
                }
            }
        }

        val req = Request.Builder()
            .url(sessionUri)
            .header("Authorization", "Bearer $token")
            .header("Content-Range", chunk.toContentRangeHeader())
            .put(reqBody)
            .build()

        return try {
            driveClient.newCall(req).execute().use { resp ->
                val code = resp.code
                when {
                    code == 401 -> 401 to ChunkOutcome.SessionExpired
                    code == 308 -> {
                        val next = parseRangeNextByte(resp.header("Range"), chunk.totalBytes)
                        code to ChunkOutcome.ResumeFrom(next)
                    }
                    code == 200 || code == 201 -> {
                        val body = resp.body?.string().orEmpty()
                        val id = extractUploadedFileId(body)
                            ?: throw TransientCloudException("Respons selesai Drive tidak memuat ID file.")
                        code to ChunkOutcome.Completed(id)
                    }
                    code == 404 || code == 410 -> code to ChunkOutcome.SessionExpired
                    code in 500..599 -> code to ChunkOutcome.ServerError5xx(code)
                    else -> {
                        val body = resp.body?.string().orEmpty()
                        throw toCloudException(mapDriveHttpError(code, body))
                    }
                }
            }
        } catch (ce: CloudException) {
            throw ce
        } catch (io: IOException) {
            throw TransientCloudException("Koneksi terputus saat mengunggah ke Drive.", cause = io)
        }
    }

    private fun resolveLocalSize(contentResolver: ContentResolver, uri: Uri): Long {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst() && idx >= 0 && !c.isNull(idx)) {
                    val s = c.getLong(idx)
                    if (s > 0L) return s
                }
            }
        }
        return runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        }.getOrElse { err ->
            if (err is FileNotFoundException || err is SecurityException) {
                throw LocalFileMissingException("File lokal tidak ditemukan.", err)
            }
            -1L
        }
    }

    private fun streamUriSlice(
        contentResolver: ContentResolver,
        uri: Uri,
        startOffset: Long,
        length: Long,
        sink: BufferedSink,
        onChunkProgress: (Long) -> Unit,
    ) {
        val pfd = try {
            contentResolver.openFileDescriptor(uri, "r")
        } catch (e: FileNotFoundException) {
            throw LocalFileMissingException("File lokal tidak ditemukan.", e)
        } catch (e: SecurityException) {
            throw LocalFileMissingException("Akses ke file lokal ditolak.", e)
        }

        if (pfd != null) {
            pfd.use { descriptor ->
                java.io.FileInputStream(descriptor.fileDescriptor).use { fis ->
                    val seeked = runCatching {
                        fis.channel.position(startOffset)
                        true
                    }.getOrDefault(false)
                    if (!seeked) skipFully(fis, startOffset)
                    copyExactBytes(fis, length, sink, onChunkProgress)
                }
            }
            return
        }

        val input = contentResolver.openInputStream(uri)
            ?: throw LocalFileMissingException("File lokal tidak ditemukan.")
        input.use { stream ->
            skipFully(stream, startOffset)
            copyExactBytes(stream, length, sink, onChunkProgress)
        }
    }

    private fun skipFully(stream: java.io.InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = stream.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (read < 0) throw LocalFileMissingException("File lokal berubah ukuran atau terpotong.")
                remaining -= read
            }
        }
    }

    private fun copyExactBytes(
        stream: java.io.InputStream,
        length: Long,
        sink: BufferedSink,
        onChunkProgress: (Long) -> Unit,
    ) {
        val buf = ByteArray(64 * 1024)
        var sent = 0L
        var lastEmitAt = 0L
        while (sent < length) {
            val toRead = minOf(buf.size.toLong(), length - sent).toInt()
            val n = stream.read(buf, 0, toRead)
            if (n < 0) {
                throw LocalFileMissingException("Ukuran file lokal lebih kecil dari yang diharapkan.")
            }
            sink.write(buf, 0, n)
            sent += n
            val now = System.currentTimeMillis()
            if (now - lastEmitAt >= 150L || sent == length) {
                lastEmitAt = now
                onChunkProgress(sent)
            }
        }
    }

    private fun executeText(req: Request): Pair<Int, String> {
        return try {
            driveClient.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string().orEmpty())
            }
        } catch (io: IOException) {
            throw TransientCloudException("Gagal terhubung ke Google Drive: ${io.message}", cause = io)
        }
    }

    private fun toCloudException(mapped: MappedDriveError): CloudException = when (mapped.kind) {
        DriveErrorKind.UNAUTHORIZED -> NeedsReconnectException(mapped.userMessage)
        DriveErrorKind.QUOTA_FULL -> QuotaFullException(mapped.userMessage)
        DriveErrorKind.RATE_LIMIT, DriveErrorKind.SERVER_ERROR, DriveErrorKind.SESSION_NOT_FOUND ->
            TransientCloudException(mapped.userMessage)
        DriveErrorKind.CLIENT_ERROR -> DriveClientException(mapped.userMessage)
    }

    companion object {
        const val CHUNK_ALIGNMENT_BYTES: Long = 262_144L // 256 KiB wajib kelipatan oleh Drive resumable upload
        const val DEFAULT_CHUNK_SIZE: Long = 8L * 1024L * 1024L // 8 MiB (= 32 x 256 KiB)
        private const val FOLDER_NAME = "RaKeepsake"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val DRIVE_FILES_ENDPOINT = "https://www.googleapis.com/drive/v3/files"
        private const val DRIVE_UPLOAD_ENDPOINT = "https://www.googleapis.com/upload/drive/v3/files"
        private const val FOLDER_CACHE_TTL_MS = 30_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val OCTET_STREAM = "application/octet-stream".toMediaType()
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val rangeHeaderRegex = Regex("""bytes=(\d+)-(\d+)""", RegexOption.IGNORE_CASE)
        private val folderMutex = Mutex()
        @Volatile private var verifiedFolderId: String? = null
        @Volatile private var verifiedFolderAccount: String? = null
        @Volatile private var verifiedFolderAtMs: Long = 0L

        fun invalidateFolderCache() {
            verifiedFolderId = null
            verifiedFolderAccount = null
            verifiedFolderAtMs = 0L
        }

        internal fun buildFolderSearchQuery(parentId: String?, folderName: String = FOLDER_NAME): String {
            val escapedName = folderName.replace("\\", "\\\\").replace("'", "\\'")
            val parentClause = parentId?.takeIf { it.isNotBlank() }
                ?.let { "'${it.replace("\\", "\\\\").replace("'", "\\'")}' in parents" }
                ?: "'root' in parents"
            return "name='$escapedName' and $parentClause and mimeType='$FOLDER_MIME' and trashed=false"
        }

        internal fun parseRangeNextByte(rangeHeader: String?, totalBytes: Long): Long =
            id.rakeepsake.shared.net.CloudVerify.parseRangeNextByte(rangeHeader, totalBytes)

        internal fun computeChunkRange(
            offset: Long,
            totalBytes: Long,
            chunkSize: Long = DEFAULT_CHUNK_SIZE,
        ): UploadChunkRange =
            id.rakeepsake.shared.net.CloudVerify.computeChunkRange(offset, totalBytes, chunkSize)

        internal fun extractUploadedFileId(body: String): String? =
            id.rakeepsake.shared.net.CloudVerify.extractUploadedFileId(body)

        internal fun parseVerifyResponse(
            httpCode: Int,
            responseBody: String,
            expectedSizeBytes: Long,
        ): Boolean = id.rakeepsake.shared.net.CloudVerify.parseVerifyResponse(httpCode, responseBody, expectedSizeBytes)

        internal fun classifyVerifyResponse(
            httpCode: Int,
            responseBody: String,
            expectedSizeBytes: Long,
        ): VerifyOutcome = when (
            id.rakeepsake.shared.net.CloudVerify.classifyVerifyResponse(httpCode, responseBody, expectedSizeBytes)
        ) {
            id.rakeepsake.shared.net.VerifyOutcome.VERIFIED -> VerifyOutcome.VERIFIED
            id.rakeepsake.shared.net.VerifyOutcome.NOT_FOUND_OR_MISMATCH -> VerifyOutcome.NOT_FOUND_OR_MISMATCH
            id.rakeepsake.shared.net.VerifyOutcome.TRANSIENT_ERROR -> VerifyOutcome.TRANSIENT_ERROR
        }

        internal fun mapDriveHttpError(httpCode: Int, errorBody: String): MappedDriveError =
            id.rakeepsake.shared.net.CloudVerify.mapDriveHttpError(httpCode, errorBody)

        internal fun extractDriveErrorReason(errorBody: String): String? =
            id.rakeepsake.shared.net.CloudVerify.extractDriveErrorReason(errorBody)

        internal fun resolveDriveFolderSegments(remoteName: String, mimeType: String = ""): List<String> =
            id.rakeepsake.shared.net.CloudVerify.resolveDriveFolderSegments(remoteName, mimeType)
    }
}
