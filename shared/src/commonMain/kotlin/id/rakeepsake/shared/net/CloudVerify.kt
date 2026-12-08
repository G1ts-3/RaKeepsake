package id.rakeepsake.shared.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class VerifyOutcome {
    VERIFIED,
    NOT_FOUND_OR_MISMATCH,
    TRANSIENT_ERROR,
}

data class UploadChunkRange(
    val start: Long,
    val endInclusive: Long,
    val length: Long,
    val totalBytes: Long,
) {
    fun toContentRangeHeader(): String = "bytes $start-$endInclusive/$totalBytes"
}

enum class DriveErrorKind {
    UNAUTHORIZED,
    QUOTA_FULL,
    RATE_LIMIT,
    SESSION_NOT_FOUND,
    SERVER_ERROR,
    CLIENT_ERROR,
}

data class MappedDriveError(
    val kind: DriveErrorKind,
    val reason: String?,
    val userMessage: String,
)

/** Logika protokol Google Drive v3 resumable chunk & verifikasi upload yang murni Kotlin. */
object CloudVerify {
    const val DEFAULT_CHUNK_SIZE = 8L * 1024L * 1024L
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rangeHeaderRegex = Regex("""bytes=(\d+)-(\d+)""", RegexOption.IGNORE_CASE)

    fun parseRangeNextByte(rangeHeader: String?, totalBytes: Long): Long {
        if (rangeHeader.isNullOrBlank()) return 0L
        val m = rangeHeaderRegex.find(rangeHeader) ?: return 0L
        val endByte = m.groupValues[2].toLongOrNull() ?: return 0L
        return (endByte + 1L).coerceIn(0L, totalBytes.coerceAtLeast(0L))
    }

    fun computeChunkRange(
        offset: Long,
        totalBytes: Long,
        chunkSize: Long = DEFAULT_CHUNK_SIZE,
    ): UploadChunkRange {
        require(offset in 0 until totalBytes) { "Offset $offset di luar rentang [0, $totalBytes)" }
        require(chunkSize > 0L) { "chunkSize harus > 0" }
        val len = minOf(chunkSize, totalBytes - offset)
        return UploadChunkRange(
            start = offset,
            endInclusive = offset + len - 1L,
            length = len,
            totalBytes = totalBytes,
        )
    }

    fun extractUploadedFileId(body: String): String? = runCatching {
        (json.parseToJsonElement(body) as? JsonObject)
            ?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun parseVerifyResponse(
        httpCode: Int,
        responseBody: String,
        expectedSizeBytes: Long,
    ): Boolean {
        if (httpCode != 200 || responseBody.isBlank()) return false
        return runCatching {
            val obj = json.parseToJsonElement(responseBody) as? JsonObject ?: return false
            val id = obj["id"]?.jsonPrimitive?.contentOrNull
            val trashed = obj["trashed"]?.jsonPrimitive?.booleanOrNull ?: false
            val remoteSize = obj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?: obj["size"]?.jsonPrimitive?.longOrNull
            !id.isNullOrBlank() && !trashed && remoteSize == expectedSizeBytes
        }.getOrDefault(false)
    }

    fun classifyVerifyResponse(
        httpCode: Int,
        responseBody: String,
        expectedSizeBytes: Long,
    ): VerifyOutcome = when {
        httpCode == 200 && parseVerifyResponse(httpCode, responseBody, expectedSizeBytes) -> VerifyOutcome.VERIFIED
        httpCode == 200 || httpCode == 404 || httpCode == 410 -> VerifyOutcome.NOT_FOUND_OR_MISMATCH
        else -> VerifyOutcome.TRANSIENT_ERROR
    }

    fun mapDriveHttpError(httpCode: Int, errorBody: String): MappedDriveError {
        val reason = extractDriveErrorReason(errorBody)
        val reasonLow = reason?.lowercase().orEmpty()
        return when {
            httpCode == 401 -> MappedDriveError(
                kind = DriveErrorKind.UNAUTHORIZED,
                reason = reason,
                userMessage = "Izin Google Drive hilang. Hubungkan ulang.",
            )
            httpCode == 403 && (
                reasonLow.contains("storagequotaexceeded") ||
                    reasonLow.contains("quotaexceeded") ||
                    errorBody.contains("storageQuotaExceeded", ignoreCase = true)
                ) -> MappedDriveError(
                kind = DriveErrorKind.QUOTA_FULL,
                reason = reason,
                userMessage = "Penyimpanan Google Drive penuh. File lokal tidak dihapus.",
            )
            httpCode == 429 || (
                httpCode == 403 && (
                    reasonLow.contains("ratelimitexceeded") ||
                        reasonLow.contains("userratelimitexceeded")
                    )
                ) -> MappedDriveError(
                kind = DriveErrorKind.RATE_LIMIT,
                reason = reason,
                userMessage = "Batas permintaan Google Drive tercapai sementara, mencoba lagi otomatis.",
            )
            httpCode == 403 -> MappedDriveError(
                kind = DriveErrorKind.UNAUTHORIZED,
                reason = reason,
                userMessage = "Izin Google Drive hilang. Hubungkan ulang.",
            )
            httpCode == 404 || httpCode == 410 -> MappedDriveError(
                kind = DriveErrorKind.SESSION_NOT_FOUND,
                reason = reason,
                userMessage = "Sesi unggahan tidak ditemukan.",
            )
            httpCode in 500..599 -> MappedDriveError(
                kind = DriveErrorKind.SERVER_ERROR,
                reason = reason,
                userMessage = "Server Google Drive bermasalah (HTTP $httpCode).",
            )
            else -> MappedDriveError(
                kind = DriveErrorKind.CLIENT_ERROR,
                reason = reason,
                userMessage = "Gagal mengunggah ke Google Drive (HTTP $httpCode).",
            )
        }
    }

    fun extractDriveErrorReason(errorBody: String): String? = runCatching {
        val root = json.parseToJsonElement(errorBody) as? JsonObject ?: return null
        val errObj = root["error"] as? JsonObject ?: return null
        val errors = errObj["errors"] as? JsonArray
        (errors?.firstOrNull() as? JsonObject)
            ?.get("reason")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: errObj["status"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private val STANDARD_NAME_REGEX = Regex(
        """^(tt|tw|ig|idn|sr)_(live|post|story)_(.+?)_(minggu|senin|selasa|rabu|kamis|jumat|sabtu)_\d{2}-\d{2}-\d{4}(?:_[^.]*)?(?:\s*\(\d+\))?\.([^.]+)$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEGACY_MURANIORI_REGEX = Regex("""^muraniori_TIKTOK_.*\.([^.]+)$""", RegexOption.IGNORE_CASE)
    private val CALLME_LEGACY_HANDLE_REGEX = Regex("""^callme_\d+\.wann99$""", RegexOption.IGNORE_CASE)
    private val LEGACY_HANDLE_ALIASES = mapOf(
        "mura" to "mura_aozura",
        "muraniori" to "mura_aozura",
        "yoonieeroll" to "yoonieeroll_",
        "ihateokra" to "ihateokra_00",
    )

    /**
     * Memetakan nama berkas & MIME type ke struktur folder Google Drive:
     * `<akun>/<tt|x|ig|live idn|live sr>/<foto|video|live|audio>`.
     */
    fun resolveDriveFolderSegments(remoteName: String, mimeType: String = ""): List<String> {
        val m = STANDARD_NAME_REGEX.find(remoteName.trim())
        if (m == null) {
            if (LEGACY_MURANIORI_REGEX.matches(remoteName.trim())) {
                return listOf("mura_aozura", "tt", "live")
            }
            return listOf("lainnya")
        }
        val plat = m.groupValues[1].lowercase()
        val type = m.groupValues[2].lowercase()
        var handle = m.groupValues[3].lowercase()
        val ext = m.groupValues[5].lowercase()

        if (CALLME_LEGACY_HANDLE_REGEX.matches(handle)) handle = "callme.wann99"
        handle = LEGACY_HANDLE_ALIASES[handle] ?: handle
        if (handle.isBlank()) handle = "tanpa-nama"

        val mimeLow = mimeType.lowercase()
        val isAudio = ext in setOf("m4a", "mp3", "aac", "ogg", "wav") || mimeLow.startsWith("audio/")
        val isImage = ext in setOf("jpg", "jpeg", "png", "webp") || mimeLow.startsWith("image/")

        return when (plat) {
            "tt" -> when {
                isAudio -> listOf(handle, "tt", "audio")
                type == "live" -> listOf(handle, "tt", "live")
                isImage -> listOf(handle, "tt", "foto")
                else -> listOf(handle, "tt", "video")
            }
            "tw" -> when {
                isImage -> listOf(handle, "x", "foto")
                isAudio -> listOf(handle, "x", "audio")
                else -> listOf(handle, "x", "video")
            }
            "ig" -> when {
                isImage -> listOf(handle, "ig", "foto")
                isAudio -> listOf(handle, "ig", "audio")
                else -> listOf(handle, "ig", "video")
            }
            "idn" -> listOf(handle, "live idn")
            "sr" -> listOf(handle, "live sr")
            else -> listOf(handle, plat)
        }
    }
}
