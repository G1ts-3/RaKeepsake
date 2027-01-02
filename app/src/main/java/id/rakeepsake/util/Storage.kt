package id.rakeepsake.util

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object Storage {
    const val APP_DIR = StorageNaming.APP_DIR
    const val POST_DIR = StorageNaming.POST_DIR
    const val STORY_DIR = StorageNaming.STORY_DIR
    const val REC_DIR = StorageNaming.REC_DIR

    /** Mengunci penentuan nama berkas + insert MediaStore agar worker paralel tidak memicu sufiks `(1) (1)`. */
    val filePublishLock = Any()

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "avif", "gif")

    sealed interface SniffedMedia {
        data class Image(val ext: String, val mime: String) : SniffedMedia
        data class Video(val ext: String, val mime: String) : SniffedMedia
        data class Audio(val ext: String, val mime: String) : SniffedMedia
        data class Invalid(val reason: String) : SniffedMedia
    }

    fun isImageExtension(ext: String): Boolean = ext.lowercase() in IMAGE_EXTENSIONS

    /** Identifikasi tipe media sebenarnya dari magic bytes header (mencegah foto JPEG/HTML tersimpan sebagai `.mp4`). */
    fun sniffMediaHeader(header: ByteArray, length: Int): SniffedMedia? {
        if (length <= 0) return SniffedMedia.Invalid("Berkas media kosong (0 byte)")

        val probeLen = minOf(length, 64)
        var textStart = 0
        if (probeLen >= 3 && header[0] == 0xEF.toByte() && header[1] == 0xBB.toByte() && header[2] == 0xBF.toByte()) {
            textStart = 3
        }
        while (textStart < probeLen && header[textStart].toInt().toChar().isWhitespace()) {
            textStart++
        }
        if (textStart < probeLen) {
            val ascii = String(header, textStart, probeLen - textStart, Charsets.ISO_8859_1).lowercase()
            if (ascii.startsWith("<html") ||
                ascii.startsWith("<!doctype") ||
                ascii.startsWith("<head") ||
                ascii.startsWith("<?xml") ||
                ascii.startsWith("{") ||
                ascii.startsWith("[") ||
                ascii.startsWith("#extm3u")
            ) {
                return SniffedMedia.Invalid("Respons unduhan berupa teks/HTML, bukan berkas media")
            }
        }

        if (length >= 3 && header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
            return SniffedMedia.Image("jpg", "image/jpeg")
        }
        if (length >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
        ) {
            return SniffedMedia.Image("png", "image/png")
        }
        if (length >= 12 &&
            String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(header, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) {
            return SniffedMedia.Image("webp", "image/webp")
        }
        if (length >= 6) {
            val gifHdr = String(header, 0, 6, Charsets.US_ASCII)
            if (gifHdr == "GIF87a" || gifHdr == "GIF89a") {
                return SniffedMedia.Image("gif", "image/gif")
            }
        }
        if (length >= 12 && String(header, 4, 4, Charsets.US_ASCII) == "ftyp") {
            val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase()
            return when (brand) {
                "heic", "heix", "hevc", "hevx", "mif1", "msf1" -> SniffedMedia.Image("heic", "image/heic")
                "avif", "avis" -> SniffedMedia.Image("avif", "image/avif")
                "m4a " -> SniffedMedia.Audio("m4a", "audio/mp4")
                "isom", "iso2", "mp41", "mp42", "avc1", "hvc1", "qt  ", "m4v ", "dash" ->
                    SniffedMedia.Video("mp4", "video/mp4")
                else -> null
            }
        }
        // Matroska / EBML header (1A 45 DF A3) untuk keluaran .mkv
        if (length >= 4 &&
            header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()
        ) {
            return SniffedMedia.Video("mkv", "video/x-matroska")
        }
        return null
    }

    fun inspectMediaFile(file: File): SniffedMedia? {
        if (!file.exists()) return SniffedMedia.Invalid("Berkas sementara tidak ditemukan")
        val len = file.length()
        if (len <= 0L) return SniffedMedia.Invalid("Berkas media kosong (0 byte)")
        val buf = ByteArray(64)
        val n = runCatching {
            file.inputStream().use { it.read(buf) }
        }.getOrDefault(0)
        return sniffMediaHeader(buf, n)
    }

    fun detectKind(relativeDir: String, name: String): String =
        StorageNaming.detectKind(relativeDir, name)

    fun buildFileName(
        platform: String,
        type: String,
        handle: String,
        timestampMs: Long = System.currentTimeMillis(),
        ext: String = "mp4",
        index: Int? = null,
        suffix: String? = null,
        caption: String? = null,
    ): String = StorageNaming.buildFileName(platform, type, handle, timestampMs, ext, index, suffix, caption)

    /**
     * Menghasilkan nama berkas unik yang belum dipakai di Pustaka.
     * Jika berkas dengan nama dasar sudah ada, ditambahkan penomoran `_02`, `_03`, dst.
     */
    fun resolveUniqueFileName(
        context: Context,
        platform: String,
        type: String,
        handle: String,
        timestampMs: Long = System.currentTimeMillis(),
        ext: String = "mp4",
        index: Int? = null,
        suffix: String? = null,
        caption: String? = null,
    ): String {
        val baseName = buildFileName(platform, type, handle, timestampMs, ext, index, suffix, caption)

        val existingNames = runCatching {
            queryLibrary(context).map { it.name.lowercase() }.toSet()
        }.getOrDefault(emptySet())

        return resolveUniqueNameAgainstSet(baseName, existingNames)
    }

    internal fun resolveUniqueNameAgainstSet(baseName: String, existingNamesLower: Set<String>): String {
        if (!existingNamesLower.contains(baseName.lowercase())) {
            return baseName
        }

        val nameWithoutExt = baseName.substringBeforeLast(".")
        val ext = baseName.substringAfterLast(".", "")
        val suffixExt = if (ext.isNotBlank()) ".$ext" else ""
        for (i in 2..99) {
            val candidate = "${nameWithoutExt}_%02d$suffixExt".format(i)
            if (!existingNamesLower.contains(candidate.lowercase())) {
                return candidate
            }
        }
        return "${nameWithoutExt}_${System.currentTimeMillis() % 10000}$suffixExt"
    }

    fun sanitize(name: String, maxLen: Int = 80): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
            .replace(Regex("\\s+"), " ").trim().trim('.')
        return if (cleaned.isBlank()) "tanpa-nama" else cleaned.take(maxLen)
    }

    fun freeBytes(dir: File = Environment.getExternalStorageDirectory()): Long =
        runCatching { android.os.StatFs(dir.absolutePath).availableBytes }.getOrDefault(dir.usableSpace)

    fun totalBytes(dir: File = Environment.getExternalStorageDirectory()): Long =
        runCatching { android.os.StatFs(dir.absolutePath).totalBytes }.getOrDefault(dir.totalSpace)

    /** Salin berkas sementara ke MediaStore (Movies/RaKeepsake/...). Kembalikan Uri. */
    fun publish(
        context: Context,
        file: File,
        relativeDir: String,
        displayName: String,
        mime: String,
    ): Uri? {
        val nowSec = System.currentTimeMillis() / 1000L
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mime)
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/$relativeDir")
            put(MediaStore.Video.Media.DATE_ADDED, nowSec)
            put(MediaStore.Video.Media.DATE_MODIFIED, nowSec)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("Tidak bisa membuka output untuk $displayName")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            // Trigger MediaScanner agar langsung terindeks di Galeri & Pustaka
            try {
                val realPath = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
                if (!realPath.isNullOrBlank()) {
                    MediaScannerConnection.scanFile(context, arrayOf(realPath), arrayOf(mime), null)
                }
            } catch (_: Throwable) {}
            resolver.notifyChange(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null)
            resolver.notifyChange(uri, null)
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    fun publishImage(context: Context, file: File, relativeDir: String, displayName: String): Uri? {
        val nowSec = System.currentTimeMillis() / 1000L
        val mime = mimeFor(displayName.substringAfterLast('.')).let {
            if (it.startsWith("image/")) it else "image/jpeg"
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/$relativeDir")
            put(MediaStore.Images.Media.DATE_ADDED, nowSec)
            put(MediaStore.Images.Media.DATE_MODIFIED, nowSec)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("Tidak bisa membuka output untuk $displayName")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            runCatching {
                val realPath = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
                if (!realPath.isNullOrBlank()) {
                    MediaScannerConnection.scanFile(context, arrayOf(realPath), arrayOf(mime), null)
                }
                resolver.notifyChange(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null)
                resolver.notifyChange(uri, null)
            }
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    fun mimeFor(ext: String): String = when (ext.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "heic" -> "image/heic"
        "avif" -> "image/avif"
        "gif" -> "image/gif"
        "m4a" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "ts" -> "video/mp2t"
        "flv" -> "video/x-flv"
        else -> "application/octet-stream"
    }

    /** Salin berkas audio sementara ke MediaStore.Audio (Music/RaKeepsake/...). */
    fun publishAudio(context: Context, file: File, relativeDir: String, displayName: String): Uri? {
        val nowSec = System.currentTimeMillis() / 1000L
        val mime = mimeFor(displayName.substringAfterLast('.'))
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/$relativeDir")
            put(MediaStore.Audio.Media.DATE_ADDED, nowSec)
            put(MediaStore.Audio.Media.DATE_MODIFIED, nowSec)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("Tidak bisa membuka output untuk $displayName")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            runCatching {
                val realPath = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
                if (!realPath.isNullOrBlank()) {
                    MediaScannerConnection.scanFile(context, arrayOf(realPath), arrayOf(mime), null)
                }
                resolver.notifyChange(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null)
                resolver.notifyChange(uri, null)
            }
            return uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** Salin isi satu Uri ke Uri lain (SAF / MediaStore / berkas luar). */
    fun copyUri(context: Context, src: Uri, dst: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(src)?.use { input ->
                context.contentResolver.openOutputStream(dst)?.use { output ->
                    input.copyTo(output)
                    true
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /** Daftar entri MediaStore di bawah Movies/RaKeepsake, Pictures/RaKeepsake, dan Music/RaKeepsake untuk pustaka. */
    @Immutable
    data class LibEntry(
        val uri: Uri,
        val name: String,
        val relativeDir: String,
        val size: Long,
        val dateModified: Long,
        val durationMs: Long,
        val mime: String,
        val kind: String = "POSTINGAN",
    )

    private val fallbackDurationCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun queryLibrary(context: Context): List<LibEntry> {
        val out = mutableListOf<LibEntry>()
        val resolver = context.contentResolver

        // 1. Kueri Video (Movies/RaKeepsake/...)
        val videoProjection = mutableListOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.MIME_TYPE,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.IS_PENDING,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.IS_TRASHED)
        }.toTypedArray()
        resolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            videoProjection,
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.DATA} LIKE ?",
            arrayOf("Movies/$APP_DIR%", "$APP_DIR%", "%/$APP_DIR/%"),
            "${MediaStore.Video.Media.DATE_MODIFIED} DESC",
        )?.use { c ->
            val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val trashedIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) c.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED) else -1
            while (c.moveToNext()) {
                if ((pendingIdx >= 0 && c.getInt(pendingIdx) == 1) || (trashedIdx >= 0 && c.getInt(trashedIdx) == 1)) continue
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
                val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                val path = runCatching { c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)) }.getOrNull()

                // Cek apakah berkas masih ada di storage
                val stillExists = if (!path.isNullOrBlank()) {
                    File(path).exists()
                } else {
                    runCatching {
                        context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                    }.getOrDefault(false)
                }

                if (!stillExists) {
                    runCatching { resolver.delete(uri, null, null) }
                    continue
                }

                val name = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)) ?: ""
                val relDir = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)) ?: ""
                val mime = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)) ?: "video/mp4"
                val size = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE))
                val dateMod = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_MODIFIED))
                var duration = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION))
                if (duration <= 0L && mime.startsWith("video/")) {
                    val durKey = "$uri|$size|$dateMod"
                    duration = fallbackDurationCache.getOrPut(durKey) {
                        runCatching {
                            val mmr = android.media.MediaMetadataRetriever()
                            try {
                                mmr.setDataSource(context, uri)
                                mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    ?.toLongOrNull() ?: 0L
                            } finally {
                                runCatching { mmr.release() }
                            }
                        }.getOrDefault(0L)
                    }
                }
                out.add(
                    LibEntry(
                        uri = uri,
                        name = name,
                        relativeDir = relDir,
                        size = size,
                        dateModified = dateMod,
                        durationMs = duration,
                        mime = mime,
                        kind = detectKind(relDir, name),
                    ),
                )
            }
        }

        // 2. Kueri Foto/Gambar (Pictures/RaKeepsake/...)
        val imageProjection = mutableListOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.IS_PENDING,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.IS_TRASHED)
        }.toTypedArray()
        resolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            imageProjection,
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.DATA} LIKE ?",
            arrayOf("Pictures/$APP_DIR%", "$APP_DIR%", "%/$APP_DIR/%"),
            "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
        )?.use { c ->
            val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val trashedIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) c.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED) else -1
            while (c.moveToNext()) {
                if ((pendingIdx >= 0 && c.getInt(pendingIdx) == 1) || (trashedIdx >= 0 && c.getInt(trashedIdx) == 1)) continue
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val path = runCatching { c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)) }.getOrNull()

                val stillExists = if (!path.isNullOrBlank()) {
                    File(path).exists()
                } else {
                    runCatching {
                        context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                    }.getOrDefault(false)
                }

                if (!stillExists) {
                    runCatching { resolver.delete(uri, null, null) }
                    continue
                }

                val name = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)) ?: ""
                val relDir = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)) ?: ""
                out.add(
                    LibEntry(
                        uri = uri,
                        name = name,
                        relativeDir = relDir,
                        size = c.getLong(c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)),
                        dateModified = c.getLong(c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)),
                        durationMs = 0L,
                        mime = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)) ?: "image/jpeg",
                        kind = detectKind(relDir, name),
                    ),
                )
            }
        }

        // 3. Kueri Audio (Music/RaKeepsake/...)
        val audioProjection = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.RELATIVE_PATH,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.IS_PENDING,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) add(MediaStore.MediaColumns.IS_TRASHED)
        }.toTypedArray()
        runCatching {
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                audioProjection,
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.DATA} LIKE ?",
                arrayOf("Music/$APP_DIR%", "$APP_DIR%", "%/$APP_DIR/%"),
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC",
            )?.use { c ->
                val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                val trashedIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) c.getColumnIndex(MediaStore.MediaColumns.IS_TRASHED) else -1
                while (c.moveToNext()) {
                    if ((pendingIdx >= 0 && c.getInt(pendingIdx) == 1) || (trashedIdx >= 0 && c.getInt(trashedIdx) == 1)) continue
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID))
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val path = runCatching { c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)) }.getOrNull()

                    val stillExists = if (!path.isNullOrBlank()) {
                        File(path).exists()
                    } else {
                        runCatching {
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                        }.getOrDefault(false)
                    }

                    if (!stillExists) {
                        runCatching { resolver.delete(uri, null, null) }
                        continue
                    }

                    val name = c.getString(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)) ?: ""
                    val relDir = c.getString(c.getColumnIndexOrThrow(MediaStore.Audio.Media.RELATIVE_PATH)) ?: ""
                    val mime = c.getString(c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)) ?: "audio/mp4"
                    var duration = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION))
                    if (duration <= 0L) {
                        duration = runCatching {
                            val mmr = android.media.MediaMetadataRetriever()
                            mmr.setDataSource(context, uri)
                            val dStr = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                            mmr.release()
                            dStr?.toLongOrNull() ?: 0L
                        }.getOrDefault(0L)
                    }
                    out.add(
                        LibEntry(
                            uri = uri,
                            name = name,
                            relativeDir = relDir,
                            size = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)),
                            dateModified = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)),
                            durationMs = duration,
                            mime = mime,
                            kind = detectKind(relDir, name),
                        ),
                    )
                }
            }
        }

        return out.sortedByDescending { it.dateModified }
    }

    data class PostMediaDeleteResult(
        val deletedCount: Int,
        val remainingPaths: List<String>,
        val unownedUris: List<Uri>,
    )

    data class InternalStorageBreakdown(
        val tmpPartBytes: Long,
        val recRawBytes: Long,
    ) {
        val totalBytes: Long get() = tmpPartBytes + recRawBytes
    }

    /** Hapus satu berkas lewat MediaStore (agar Galeri ikut terhapus) dan bersihkan sisa disk, duplikat, & folder kosong. */
    fun deleteEntry(context: Context, uri: Uri, name: String? = null, relativeDir: String? = null): Boolean {
        var deleted = false
        var physicalPath: String? = null
        var queriedName: String? = null
        var queriedRelDir: String? = null

        // 1. Dapatkan path fisik, nama, & relative_path berkas sebelum baris MediaStore dihapus
        runCatching {
            val projection = arrayOf(
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH,
            )
            context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val dataIdx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    if (dataIdx >= 0 && !c.isNull(dataIdx)) physicalPath = c.getString(dataIdx)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) queriedName = c.getString(nameIdx)
                    if (relIdx >= 0 && !c.isNull(relIdx)) queriedRelDir = c.getString(relIdx)
                }
            }
        }

        val resolvedName = name?.takeIf { it.isNotBlank() } ?: queriedName
        val resolvedRel = relativeDir?.takeIf { it.isNotBlank() } ?: queriedRelDir
        val pathToDelete = physicalPath?.takeIf { it.isNotBlank() } ?: run {
            if (resolvedName != null && resolvedRel != null) {
                val cleanDir = if (resolvedRel.endsWith("/")) resolvedRel else "$resolvedRel/"
                File(Environment.getExternalStorageDirectory(), "$cleanDir$resolvedName").absolutePath
            } else null
        }

        // 2. Hapus lewat MediaStore ContentResolver lebih dulu supaya sistem Android/Galeri langsung membuang entri & thumbnail-nya
        var mediaStoreException: Exception? = null
        try {
            if (context.contentResolver.delete(uri, null, null) > 0) {
                deleted = true
            }
        } catch (e: Exception) {
            mediaStoreException = e
        }

        // 3. Pastikan berkas fisik, sisa .trashed-*, dan entri MediaStore duplikat untuk path yang sama ikut terhapus
        if (pathToDelete != null) {
            runCatching {
                val f = File(pathToDelete)
                if (f.exists() && f.delete()) {
                    deleted = true
                }
                val parent = f.parentFile
                val base = f.name
                if (parent != null && parent.isDirectory && base.isNotBlank()) {
                    parent.listFiles()?.forEach { child ->
                        if (child.isFile && child.name.startsWith(".trashed-") && child.name.endsWith("-$base")) {
                            child.delete()
                        }
                    }
                }
            }
            deleteDuplicateMediaStoreRows(context, pathToDelete)
        }

        // Jika MediaStore menolak dan berkas fisik masih ada di disk, lemparkan agar Activity memunculkan dialog sistem createDeleteRequest
        val stillOnDisk = pathToDelete != null && File(pathToDelete).exists()
        if (stillOnDisk) {
            deleted = false
        }
        if (!deleted && mediaStoreException != null && stillOnDisk) {
            throw mediaStoreException
        }
        if (mediaStoreException != null && !deleted && pathToDelete == null) {
            throw mediaStoreException
        }
        if (!deleted && mediaStoreException == null && pathToDelete != null && !stillOnDisk) {
            val uriUnreadable = runCatching {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { false } ?: true
            }.getOrDefault(true)
            if (uriUnreadable) deleted = true
        }

        if (pathToDelete != null) {
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(pathToDelete), null, null)
            }
            if (deleted && !stillOnDisk) {
                pruneEmptyCreatorDirs(File(pathToDelete).parentFile)
            }
        }

        if (deleted) {
            runCatching {
                context.contentResolver.notifyChange(uri, null)
                context.contentResolver.notifyChange(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null)
                context.contentResolver.notifyChange(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null)
                context.contentResolver.notifyChange(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null)
            }
        }

        return deleted
    }

    private fun deleteDuplicateMediaStoreRows(context: Context, filePath: String) {
        val resolver = context.contentResolver
        val where = "${MediaStore.MediaColumns.DATA} = ?"
        val args = arrayOf(filePath)
        for (collection in listOf(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
        )) {
            runCatching { resolver.delete(collection, where, args) }
        }
    }

    /** Menghapus semua berkas media terkait sebuah Post (baik URI `content://`, path absolut, maupun nama berkas). */
    fun deletePostMediaFiles(context: Context, filePathsRaw: String): PostMediaDeleteResult {
        val tokens = filePathsRaw.split("\n").map { it.trim() }.filter { it.isNotBlank() }
        if (tokens.isEmpty()) return PostMediaDeleteResult(0, emptyList(), emptyList())

        var deletedCount = 0
        val remaining = mutableListOf<String>()
        val unowned = mutableListOf<Uri>()
        val cachedLibrary by lazy { runCatching { queryLibrary(context) }.getOrDefault(emptyList()) }

        for (token in tokens) {
            val uri = runCatching { Uri.parse(token) }.getOrNull()
            if (uri != null && uri.scheme == "content") {
                try {
                    if (deleteEntry(context, uri)) deletedCount++
                } catch (_: SecurityException) {
                    unowned.add(uri)
                    remaining.add(token)
                } catch (_: Exception) {
                    remaining.add(token)
                }
                continue
            }

            val asFile = File(token)
            if (asFile.isAbsolute) {
                if (asFile.exists()) {
                    val removed = runCatching { asFile.delete() }.getOrDefault(false)
                    deleteDuplicateMediaStoreRows(context, asFile.absolutePath)
                    if (removed || !asFile.exists()) {
                        deletedCount++
                        pruneEmptyCreatorDirs(asFile.parentFile)
                    } else {
                        remaining.add(token)
                    }
                }
                continue
            }

            // Token berupa nama berkas (mis. disimpan bersama URI oleh DownloadWorker) -> cari bila masih tertinggal
            val matchingEntries = cachedLibrary.filter { it.name.equals(token, ignoreCase = true) }
            for (entry in matchingEntries) {
                try {
                    if (deleteEntry(context, entry.uri, entry.name, entry.relativeDir)) {
                        deletedCount++
                    }
                } catch (_: SecurityException) {
                    unowned.add(entry.uri)
                    remaining.add(entry.uri.toString())
                } catch (_: Exception) {
                    remaining.add(entry.uri.toString())
                }
            }
        }
        pruneRaKeepsakeEmptyDirs(context)
        return PostMediaDeleteResult(deletedCount, remaining.distinct(), unowned.distinct())
    }

    /** Menghapus folder kreator kosong di bawah RaKeepsake setelah berkas terakhirnya terhapus. */
    internal fun pruneEmptyCreatorDirs(startDir: File?) {
        var dir = startDir
        val protectedNames = setOf(APP_DIR, POST_DIR, STORY_DIR, REC_DIR, "Movies", "Pictures", "Music")
        while (dir != null && dir.exists() && dir.isDirectory) {
            val name = dir.name
            if (protectedNames.any { it.equals(name, ignoreCase = true) }) break
            val children = dir.listFiles() ?: break
            if (children.isNotEmpty()) break
            val parent = dir.parentFile
            if (!dir.delete()) break
            dir = parent
        }
    }

    /** Membersihkan seluruh sub-folder kosong di bawah Movies/Pictures/Music RaKeepsake. */
    fun pruneRaKeepsakeEmptyDirs(context: Context) {
        val protectedRootNames = setOf(APP_DIR, POST_DIR, STORY_DIR, REC_DIR)
        for (publicType in listOf(
            Environment.DIRECTORY_MOVIES,
            Environment.DIRECTORY_PICTURES,
            Environment.DIRECTORY_MUSIC,
        )) {
            val root = File(Environment.getExternalStoragePublicDirectory(publicType), APP_DIR)
            if (!root.exists() || !root.isDirectory) continue
            runCatching {
                root.walkBottomUp().forEach { f ->
                    if (f != root && f.isDirectory && f.name !in protectedRootNames) {
                        val kids = f.listFiles()
                        if (kids != null && kids.isEmpty()) {
                            f.delete()
                        }
                    }
                }
            }
        }
        runCatching {
            context.contentResolver.notifyChange(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null)
            context.contentResolver.notifyChange(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null)
            context.contentResolver.notifyChange(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null)
        }
    }

    /** Hapus seluruh berkas rekaman, postingan, dan foto dari Pustaka MediaStore dan disk. */
    fun clearLibrary(context: Context): Int {
        val resolver = context.contentResolver
        var count = 0
        // Hapus per entry yang terdeteksi di library
        val entries = queryLibrary(context)
        for (e in entries) {
            if (deleteEntry(context, e.uri, e.name, e.relativeDir)) {
                count++
            }
        }
        runCatching {
            resolver.delete(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Movies/$APP_DIR%"),
            )
        }
        runCatching {
            resolver.delete(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Pictures/$APP_DIR%"),
            )
        }
        runCatching {
            resolver.delete(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("Music/$APP_DIR%"),
            )
        }
        runCatching {
            val moviesDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), APP_DIR)
            val picsDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), APP_DIR)
            val musicDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), APP_DIR)
            moviesDir.deleteRecursively()
            picsDir.deleteRecursively()
            musicDir.deleteRecursively()
            MediaScannerConnection.scanFile(context, arrayOf(moviesDir.absolutePath, picsDir.absolutePath, musicDir.absolutePath), null, null)
        }
        return count
    }

    /**
     * Penegakan kuota & retensi otomatis (mengikuti pola dyrecord GalleryStore.enforceQuota).
     * Menghapus rekaman tertua jika ukuran total melebihi `maxGb` atau umur file > `maxDays`.
     * Mengembalikan Pair(jumlahBerkasDihapus, jumlahByteDibebaskan).
     */
    fun enforceQuota(context: Context, maxGb: Int, maxDays: Int): Pair<Int, Long> {
        val list = queryLibrary(context)
        if (list.isEmpty()) return Pair(0, 0L)

        val maxBytes = if (maxGb > 0) maxGb.toLong() * 1024L * 1024L * 1024L else Long.MAX_VALUE
        val nowSec = System.currentTimeMillis() / 1000L
        val minTimestampSec = if (maxDays > 0) nowSec - (maxDays * 86400L) else 0L

        var totalSize = list.sumOf { it.size }
        var deletedCount = 0
        var freedBytes = 0L

        // Urutkan dari yang tertua ke yang terbaru
        val oldestFirst = list.sortedBy { it.dateModified }
        for (entry in oldestFirst) {
            val isTooOld = maxDays > 0 && entry.dateModified in 1 until minTimestampSec
            val isOverQuota = maxGb > 0 && totalSize > maxBytes
            if (isTooOld || isOverQuota) {
                if (deleteEntry(context, entry.uri, entry.name, entry.relativeDir)) {
                    deletedCount++
                    freedBytes += entry.size
                    totalSize -= entry.size
                }
            }
        }
        if (deletedCount > 0) pruneRaKeepsakeEmptyDirs(context)
        return Pair(deletedCount, freedBytes)
    }

    internal fun pruneDirectoryFiles(
        dir: File?,
        excludeFileNames: Set<String> = emptySet(),
        maxAgeMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Int, Long> {
        if (dir == null || !dir.exists() || !dir.isDirectory) return 0 to 0L
        var removed = 0
        var freed = 0L
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || file.name in excludeFileNames) return@forEach
            val ageMs = nowMs - file.lastModified()
            if (file.length() == 0L || maxAgeMs <= 0L || ageMs >= maxAgeMs) {
                val len = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
                    freed += len
                }
            }
        }
        return removed to freed
    }

    /** Mengukur ukuran berkas sementara internal di direktori `files/tmp` dan `files/rec`. */
    fun measureInternalTempBytes(context: Context): InternalStorageBreakdown {
        val base = context.getExternalFilesDir(null) ?: return InternalStorageBreakdown(0L, 0L)
        val tmpBytes = File(base, "tmp").listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        val recBytes = File(base, "rec").listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
        return InternalStorageBreakdown(tmpPartBytes = tmpBytes, recRawBytes = recBytes)
    }

    /** Bersihkan sisa berkas `.part` di `files/tmp/` (default kedaluwarsa > 6 jam) yang tidak sedang diunduh. */
    fun cleanupStaleTempDownloads(
        context: Context,
        excludeFileNames: Set<String> = emptySet(),
        maxAgeMs: Long = 6L * 3600L * 1000L,
    ): Pair<Int, Long> {
        val tmpDir = File(context.getExternalFilesDir(null), "tmp")
        return pruneDirectoryFiles(tmpDir, excludeFileNames = excludeFileNames, maxAgeMs = maxAgeMs)
    }

    /**
     * Membersihkan berkas mentah sementara di app-private storage (`files/rec` > 3 hari dan `files/tmp` > 6 jam),
     * sambil selalu melindungi berkas yang masih aktif direkam/diunduh.
     */
    fun cleanupTempRaw(
        context: Context,
        excludeFileNames: Set<String> = emptySet(),
        excludeDownloadNames: Set<String> = emptySet(),
    ) {
        val recDir = File(context.getExternalFilesDir(null), "rec")
        pruneDirectoryFiles(recDir, excludeFileNames = excludeFileNames, maxAgeMs = 3L * 86400L * 1000L)
        cleanupStaleTempDownloads(context, excludeFileNames = excludeDownloadNames)
    }

    /**
     * Memperbaiki berkas di folder Video (`Movies/RaKeepsake/...`) yang isinya ternyata gambar (JPEG/PNG/WEBP/HEIC)
     * namun sempat tersimpan berekstensi `.mp4`, sehingga gagal diputar lokal maupun di Google Drive.
     */
    suspend fun repairMislabeledVideoFiles(
        context: Context,
        container: id.rakeepsake.data.AppContainer,
    ): Int {
        val resolver = context.contentResolver
        data class BadVideoEntry(
            val uri: Uri,
            val displayName: String,
            val relDir: String,
            val size: Long,
            val image: SniffedMedia.Image,
        )

        val candidates = mutableListOf<BadVideoEntry>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.RELATIVE_PATH,
            MediaStore.Video.Media.SIZE,
            MediaStore.MediaColumns.IS_PENDING,
        )
        runCatching {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.SIZE} > 0 AND ${MediaStore.Video.Media.SIZE} <= ?",
                arrayOf("Movies/$APP_DIR%", "25000000"),
                "${MediaStore.Video.Media.DATE_MODIFIED} ASC",
            )?.use { c ->
                val pendingIdx = c.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                val header = ByteArray(64)
                while (c.moveToNext()) {
                    if (pendingIdx >= 0 && c.getInt(pendingIdx) == 1) continue
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
                    val name = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)) ?: continue
                    val relDir = c.getString(c.getColumnIndexOrThrow(MediaStore.Video.Media.RELATIVE_PATH)) ?: continue
                    val size = c.getLong(c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE))
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val readLen = runCatching {
                        resolver.openInputStream(uri)?.use { it.read(header) } ?: 0
                    }.getOrDefault(0)
                    val sniffed = sniffMediaHeader(header, readLen)
                    if (sniffed is SniffedMedia.Image) {
                        candidates.add(BadVideoEntry(uri, name, relDir, size, sniffed))
                    }
                }
            }
        }
        if (candidates.isEmpty()) return 0

        val tmpDir = File(context.getExternalFilesDir(null), "tmp").apply { mkdirs() }
        var repaired = 0
        for (item in candidates) {
            runCatching {
                val tmpFile = File(tmpDir, "repair_${System.currentTimeMillis()}_${item.uri.lastPathSegment}.tmp")
                try {
                    val copied = resolver.openInputStream(item.uri)?.use { input ->
                        tmpFile.outputStream().use { out -> input.copyTo(out) }
                        true
                    } ?: false
                    if (!copied || tmpFile.length() <= 0L) return@runCatching

                    val targetDir = item.relDir.removePrefix("Movies/").trim('/').ifBlank { "$APP_DIR/$POST_DIR" }
                    val cleanStem = item.displayName
                        .substringBeforeLast('.')
                        .replace(Regex("(?: \\(\\d+\\))+$"), "")
                        .trim()
                        .ifBlank { "media_${System.currentTimeMillis()}" }
                    val desiredBase = "$cleanStem.${item.image.ext}"

                    var publishedName = desiredBase
                    val newUri = synchronized(filePublishLock) {
                        val existing = runCatching {
                            queryLibrary(context).map { it.name.lowercase() }.toSet()
                        }.getOrDefault(emptySet())
                        publishedName = resolveUniqueNameAgainstSet(desiredBase, existing)
                        publishImage(context, tmpFile, targetDir, publishedName)
                    } ?: return@runCatching

                    val oldUriStr = item.uri.toString()
                    val newUriStr = newUri.toString()
                    deleteEntry(context, item.uri, item.displayName, item.relDir)

                    val allPosts = container.db.posts().allOnce()
                    for (post in allPosts) {
                        if (post.filePaths.isBlank()) continue
                        if (!post.filePaths.contains(oldUriStr) && !post.filePaths.contains(item.displayName)) continue
                        val updatedLines = post.filePaths.split("\n").map { token ->
                            when {
                                token.trim() == oldUriStr -> newUriStr
                                token.trim() == item.displayName -> publishedName
                                else -> token
                            }
                        }
                        val nextPaths = updatedLines.joinToString("\n")
                        val nextType = if (post.type == "VIDEO") "PHOTO" else post.type
                        container.db.posts().updateFilePathsAndType(post.postId, nextPaths, nextType)
                    }

                    val cloudDao = container.db.cloudUploads()
                    val oldCloud = cloudDao.byLocalPath(oldUriStr)
                    if (oldCloud != null) {
                        val oldRemoteId = oldCloud.remoteId
                        if (!oldRemoteId.isNullOrBlank()) {
                            runCatching { container.storageProvider.deleteRemoteFile(oldRemoteId) }
                        }
                        cloudDao.deleteByLocalPath(oldUriStr)
                        if (container.cloudSettings.snapshot().cloudEnabled) {
                            id.rakeepsake.cloud.work.CloudUploadScheduler.enqueue(
                                context = context,
                                localPath = newUriStr,
                                displayName = publishedName,
                                mimeType = item.image.mime,
                                sizeBytes = item.size,
                            )
                        }
                    } else {
                        id.rakeepsake.cloud.work.CloudUploadScheduler.enqueueIfAuto(
                            context = context,
                            uri = newUri,
                            displayName = publishedName,
                            mimeType = item.image.mime,
                        )
                    }
                    repaired++
                    android.util.Log.i("Storage", "Perbaiki media salah ekstensi: ${item.displayName} -> $publishedName")
                } finally {
                    tmpFile.delete()
                }
            }.onFailure { err ->
                android.util.Log.w("Storage", "Gagal memperbaiki ${item.displayName}: ${err.message}")
            }
        }
        if (repaired > 0) pruneRaKeepsakeEmptyDirs(context)
        return repaired
    }

    /** Share intent kompatibel untuk file provider-free (video via MediaStore uri langsung). */
    fun shareIntent(context: Context, uri: Uri, mime: String): android.content.Intent =
        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = mime
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
}
