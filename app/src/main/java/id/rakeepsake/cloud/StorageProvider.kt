package id.rakeepsake.cloud

import android.content.ContentResolver
import android.net.Uri

/** Hasil verifikasi file remote sebelum keputusan penghapusan lokal atau reset status. */
enum class VerifyOutcome {
    VERIFIED,
    NOT_FOUND_OR_MISMATCH,
    TRANSIENT_ERROR,
}

/**
 * Antarmuka generik penyedia penyimpanan cloud.
 * Menggunakan [Uri] MediaStore + [ContentResolver] karena seluruh file media
 * yang dikelola RaKeepsake disimpan melalui MediaStore (`content://...`).
 */
interface StorageProvider {
    suspend fun isConnected(): Boolean

    /** Upload satu file dari [localUri]. Sukses mengembalikan ID file di penyimpanan remote. */
    suspend fun upload(
        contentResolver: ContentResolver,
        localUri: Uri,
        remoteName: String,
        mimeType: String,
        onProgress: (sentBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<String>

    /** True hanya jika file remote ada, tidak di tempat sampah, dan ukurannya sama persis. */
    suspend fun verify(remoteId: String, expectedSizeBytes: Long): Boolean

    /** Verifikasi terperinci untuk membedakan error jaringan sementara dan file remote hilang/berbeda ukuran. */
    suspend fun verifyDetailed(remoteId: String, expectedSizeBytes: Long): VerifyOutcome =
        if (verify(remoteId, expectedSizeBytes)) VerifyOutcome.VERIFIED else VerifyOutcome.NOT_FOUND_OR_MISMATCH

    /** Hapus berkas remote secara best-effort (mis. mengganti berkas salah tipe); tidak melempar error UI. */
    suspend fun deleteRemoteFile(remoteId: String): Boolean = false

    suspend fun disconnect()
}
