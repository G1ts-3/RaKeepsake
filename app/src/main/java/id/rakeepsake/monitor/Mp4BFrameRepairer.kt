package id.rakeepsake.monitor

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Memperbaiki berkas MP4 lama (misalnya rekaman v0.2.4) yang B-frame PTS-nya rusak/tertimpa
 * (`prev + 100us`, sehingga frame I/P berjarak 160ms–280ms dan B-frame di antara keduanya terbuang,
 * membuat video terpatah-patah saat diputar) dengan merekonstruksi display PTS dari urutan
 * H.264 Picture Order Count (`pic_order_cnt_lsb`) serta jangkar timestamp asli I/P, lalu memux ulang
 * via Media3 Mp4Muxer tanpa re-encode.
 */
@OptIn(UnstableApi::class)
object Mp4BFrameRepairer {
    private const val TAG = "Mp4BFrameRepairer"
    internal const val MAX_REPAIR_FILE_BYTES: Long = 512L * 1024L * 1024L // 512 MiB

    internal fun shouldSkipRepairForMeta(displayName: String?, sizeBytes: Long?): Boolean {
        val cleanName = displayName.orEmpty().trim()
        if (cleanName.startsWith("yt_", ignoreCase = true)) return true
        if (sizeBytes != null && sizeBytes > MAX_REPAIR_FILE_BYTES) return true
        return false
    }

    private fun queryUriNameAndSize(context: Context, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            val cols = arrayOf(
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                android.provider.OpenableColumns.DISPLAY_NAME,
                android.provider.OpenableColumns.SIZE,
            )
            context.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                        .takeIf { it >= 0 } ?: c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                        .takeIf { it >= 0 } ?: c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) name = c.getString(nameIdx)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx) && c.getLong(sizeIdx) > 0L) size = c.getLong(sizeIdx)
                }
            }
        }
        if (size == null) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) size = afd.length
                }
            }
        }
        if (name == null) {
            name = uri.lastPathSegment?.substringAfterLast('/')
        }
        return name to size
    }

    internal data class SpsTimingInfo(
        val log2MaxFrameNum: Int,
        val pocType: Int,
        val log2MaxPocLsb: Int,
        val frameMbsOnly: Int,
    )

    internal data class ParsedSliceInfo(
        val nalType: Int,
        val nalRefIdc: Int,
        val sliceType: Int, // 0=P, 1=B, 2=I
        val unwrappedPoc: Int,
    )

    /**
     * Cek cepat (< 5ms) dari 48 sampel video pertama apakah MP4 memiliki pola timestamp B-frame rusak
     * (banyak langkah ~0..2ms diikuti lompatan >80ms, tanpa loncatan mundur B-frame sehat).
     */
    fun needsRepair(context: Context, uri: Uri): Boolean {
        val declaredMime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        if (declaredMime.equals("video/x-matroska", ignoreCase = true) ||
            declaredMime.equals("video/webm", ignoreCase = true)
        ) {
            return false
        }
        val (displayName, sizeBytes) = queryUriNameAndSize(context, uri)
        if (shouldSkipRepairForMeta(displayName, sizeBytes)) {
            return false
        }
        val magic = ByteArray(4)
        val n = runCatching { context.contentResolver.openInputStream(uri)?.use { it.read(magic) } ?: 0 }.getOrDefault(0)
        if (isEbmlHeader(magic, n)) return false

        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            needsRepairExtractor(extractor)
        } catch (t: Throwable) {
            Log.d(TAG, "Skip needsRepair cek: ${t.message}")
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun needsRepair(file: File): Boolean {
        if (!file.exists() || file.length() < 4096L) return false
        if (file.extension.equals("mkv", ignoreCase = true) ||
            file.extension.equals("webm", ignoreCase = true)
        ) {
            return false
        }
        if (shouldSkipRepairForMeta(file.name, file.length())) {
            return false
        }
        val magic = ByteArray(4)
        val n = runCatching { file.inputStream().use { it.read(magic) } }.getOrDefault(0)
        if (isEbmlHeader(magic, n)) return false

        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            needsRepairExtractor(extractor)
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun isEbmlHeader(header: ByteArray, length: Int): Boolean =
        length >= 4 &&
            header[0] == 0x1A.toByte() &&
            header[1] == 0x45.toByte() &&
            header[2] == 0xDF.toByte() &&
            header[3] == 0xA3.toByte()

    private fun needsRepairExtractor(extractor: MediaExtractor): Boolean {
        val videoIdx = findVideoTrackIndex(extractor)
        if (videoIdx < 0) return false
        val fmt = extractor.getTrackFormat(videoIdx)
        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
        if (mime != "video/avc") return false

        extractor.selectTrack(videoIdx)
        val times = ArrayList<Long>(56)
        while (times.size < 56) {
            val ti = extractor.sampleTrackIndex
            if (ti < 0) break
            if (ti == videoIdx) {
                times.add(extractor.sampleTime)
            }
            extractor.advance()
        }
        return needsRepairFromSampleTimes(times)
    }

    internal fun needsRepairFromSampleTimes(sampleTimesUs: List<Long>): Boolean {
        if (sampleTimesUs.size < 12) return false
        var tinyPositiveSteps = 0
        var largeSteps = 0
        var backwardSteps = 0
        for (i in 1 until sampleTimesUs.size) {
            val dt = sampleTimesUs[i] - sampleTimesUs[i - 1]
            when {
                dt < -2_000L -> backwardSteps++
                dt in 0L..2_000L -> tinyPositiveSteps++
                dt >= 75_000L -> largeSteps++
            }
        }
        // Pada MP4 sehat dengan Mp4Muxer ctts, B-frame PTS bergerak mundur (< -2ms).
        // Pada MP4 rusak v0.2.4, B-frame berjejer +0..1ms sebelum loncat >80ms pada frame P/I berikutnya.
        return backwardSteps == 0 && tinyPositiveSteps >= 6 && largeSteps >= 2
    }

    /** Hasil perbaikan in-place atau file sementara bila izin tulis MediaStore dibatasi sistem. */
    data class RepairResult(
        val playableUri: Uri,
        val tempFallbackFile: File? = null,
        val replacedInPlace: Boolean = false,
        val newSizeBytes: Long = 0L,
    )

    /**
     * Memperbaiki berkas MP4 yang diidentifikasi [uri]. Mencoba menimpa file asli melalui MediaStore/disk
     * agar Galeri & Pustaka ikut permanen mulus; jika sistem menolak penulisan in-place, kembalikan
     * berkas hasil perbaikan sementara di cache untuk pemutaran lancar saat ini.
     */
    fun repairUriForPlayback(context: Context, uri: Uri): RepairResult? {
        val (displayName, sizeBytes) = queryUriNameAndSize(context, uri)
        if (shouldSkipRepairForMeta(displayName, sizeBytes)) {
            return null
        }
        val cacheOut = File(context.cacheDir, "repaired_${System.currentTimeMillis()}.mp4")
        val ok = try {
            repairContentUriToFile(context, uri, cacheOut)
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal repair MP4 $uri: ${t.message}", t)
            false
        }
        if (!ok || !cacheOut.exists() || cacheOut.length() <= 0L) {
            cacheOut.delete()
            return null
        }

        val finalSize = cacheOut.length()
        val replaced = tryReplaceInPlace(context, uri, cacheOut)
        if (replaced) {
            cacheOut.delete()
            return RepairResult(
                playableUri = uri,
                tempFallbackFile = null,
                replacedInPlace = true,
                newSizeBytes = finalSize,
            )
        }
        return RepairResult(
            playableUri = Uri.fromFile(cacheOut),
            tempFallbackFile = cacheOut,
            replacedInPlace = false,
            newSizeBytes = finalSize,
        )
    }

    private fun tryReplaceInPlace(context: Context, uri: Uri, srcMp4: File): Boolean {
        val resolver = context.contentResolver
        val physicalPath = runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.MIME_TYPE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0) to (c.getString(1) ?: "video/mp4")
                } else null
            }
        }.getOrNull()

        var wroteOk = false
        // 1. Coba timpa langsung via MediaStore ("wt") jika aplikasi pemilik sah
        try {
            resolver.openOutputStream(uri, "wt")?.use { out ->
                srcMp4.inputStream().buffered(256 * 1024).use { it.copyTo(out) }
                out.flush()
                wroteOk = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "openOutputStream('wt') ditolak/gagal: ${t.message}")
        }

        // 2. Fallback: jika MANAGE_EXTERNAL_STORAGE tersedia, timpa lewat jalur berkas fisik
        if (!wroteOk && physicalPath?.first != null) {
            try {
                val target = File(physicalPath.first)
                if (target.exists() && target.canWrite()) {
                    srcMp4.inputStream().buffered(256 * 1024).use { inp ->
                        FileOutputStream(target, false).use { out ->
                            inp.copyTo(out)
                            out.flush()
                        }
                    }
                    wroteOk = true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Penulisan fisik ditolak: ${t.message}")
            }
        }

        if (!wroteOk) return false

        // Segarkan metadata ukuran/durasi di MediaStore
        val newDurMs = runCatching {
            val mmr = MediaMetadataRetriever()
            mmr.setDataSource(context, uri)
            val d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            mmr.release()
            d
        }.getOrDefault(0L)

        runCatching {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.SIZE, srcMp4.length())
                put(MediaStore.Video.Media.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                if (newDurMs > 0L) put(MediaStore.Video.Media.DURATION, newDurMs)
            }
            resolver.update(uri, cv, null, null)
        }
        physicalPath?.first?.let { path ->
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(physicalPath.second), null)
            }
        }
        runCatching {
            resolver.notifyChange(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null)
            resolver.notifyChange(uri, null)
        }
        Log.i(TAG, "Berhasil memperbaiki video in-place (${srcMp4.length()} bytes)")
        return true
    }

    fun repairContentUriToFile(context: Context, uri: Uri, dstMp4: File): Boolean =
        repairInternal(dstMp4) { ext -> ext.setDataSource(context, uri, null) }

    fun repairFileToFile(srcMp4: File, dstMp4: File): Boolean =
        repairInternal(dstMp4) { ext -> ext.setDataSource(srcMp4.absolutePath) }

    private fun repairInternal(dstMp4: File, bindSource: (MediaExtractor) -> Unit): Boolean {
        val scanExt = MediaExtractor()
        val rawPts = ArrayList<Long>(20_000)
        val slices = ArrayList<ParsedSliceInfo>(20_000)
        val spsInfo: SpsTimingInfo

        try {
            bindSource(scanExt)
            val vidIdx = findVideoTrackIndex(scanExt)
            if (vidIdx < 0) return false
            val rawFormat = scanExt.getTrackFormat(vidIdx)
            val initData = extractSpsBytes(rawFormat) ?: return false
            spsInfo = parseSpsTimingInfo(initData) ?: return false

            scanExt.selectTrack(vidIdx)
            val peekBuf = ByteBuffer.allocate(512 * 1024)
            var currentBuf = peekBuf
            val tracker = PocTracker(spsInfo)

            while (true) {
                val ti = scanExt.sampleTrackIndex
                if (ti < 0) break
                if (ti == vidIdx) {
                    val ts = scanExt.sampleTime
                    val isKey = (scanExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    val sampleSize = scanExt.sampleSize.toInt().coerceAtLeast(0)
                    if (sampleSize > currentBuf.capacity()) {
                        currentBuf = ByteBuffer.allocate((sampleSize + 4096).coerceAtMost(8 * 1024 * 1024))
                    }
                    currentBuf.clear()
                    val read = scanExt.readSampleData(currentBuf, 0)
                    if (read <= 0) break
                    val info = tracker.parseSample(currentBuf, read, isKey)
                    rawPts.add(ts)
                    slices.add(info)
                }
                scanExt.advance()
            }
        } finally {
            runCatching { scanExt.release() }
        }

        if (rawPts.size < 12) return false
        val fixedPts = reconstructTimestamps(rawPts, slices)

        // Pass 2: Remux bersih dengan PTS yang sudah diperbaiki memakai Media3 Mp4Muxer
        dstMp4.parentFile?.mkdirs()
        if (dstMp4.exists()) dstMp4.delete()

        val muxExt = MediaExtractor()
        var muxer: Mp4Muxer? = null
        var fos: FileOutputStream? = null
        try {
            bindSource(muxExt)
            val trackCount = muxExt.trackCount
            if (trackCount == 0) return false

            fos = FileOutputStream(dstMp4)
            muxer = Mp4Muxer.Builder(fos)
                .setAttemptStreamableOutputEnabled(false)
                .build()

            val trackTokens = HashMap<Int, Muxer.TrackToken>()
            var videoTrackIndex = -1
            for (i in 0 until trackCount) {
                val rawFormat = muxExt.getTrackFormat(i)
                val mime = rawFormat.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    val m3Format = TsRemuxer.buildMedia3Format(rawFormat, mime) ?: continue
                    muxExt.selectTrack(i)
                    trackTokens[i] = muxer.addTrack(m3Format)
                    if (mime.startsWith("video/") && videoTrackIndex < 0) {
                        videoTrackIndex = i
                    }
                }
            }
            if (videoTrackIndex < 0 || trackTokens.isEmpty()) return false

            var sampleBuf = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var vidIdxCounter = 0
            val lastAudioPtsByTrack = HashMap<Int, Long>()

            while (true) {
                val ti = muxExt.sampleTrackIndex
                if (ti < 0) break
                val token = trackTokens[ti]
                if (token == null) {
                    muxExt.advance()
                    continue
                }
                val sSize = muxExt.sampleSize.toInt()
                if (sSize > sampleBuf.capacity()) {
                    sampleBuf = ByteBuffer.allocateDirect(sSize * 2)
                }
                sampleBuf.clear()
                val read = muxExt.readSampleData(sampleBuf, 0)
                if (read < 0) break
                if (read == 0) {
                    muxExt.advance()
                    continue
                }

                val ptsUs = if (ti == videoTrackIndex) {
                    if (vidIdxCounter < fixedPts.size) fixedPts[vidIdxCounter++] else muxExt.sampleTime
                } else {
                    val raw = muxExt.sampleTime.coerceAtLeast(0L)
                    val prev = lastAudioPtsByTrack[ti] ?: -1L
                    val mono = if (raw <= prev) prev + 1L else raw
                    lastAudioPtsByTrack[ti] = mono
                    mono
                }

                val isKey = (muxExt.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                val flags = if (ti == videoTrackIndex && isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                sampleBuf.position(0)
                sampleBuf.limit(read)
                info.set(0, read, ptsUs, flags)
                muxer.writeSampleData(token, sampleBuf, info)
                muxExt.advance()
            }

            muxer.close()
            muxer = null
            fos.close()
            fos = null
            muxExt.release()
            return dstMp4.exists() && dstMp4.length() > 0L
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal menulis hasil repair MP4: ${t.message}", t)
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            runCatching { muxExt.release() }
            if (dstMp4.exists()) dstMp4.delete()
            return false
        }
    }

    /**
     * Merekonstruksi PTS display setiap frame video berdasarkan frame referensi (`I`/`P`)
     * dan Picture Order Count (`POC`) H.264 sehingga B-frame mendapatkan jeda halus (misal 40ms)
     * di antara jangkar referensinya tanpa menggeser sinkronisasi audio.
     */
    internal fun reconstructTimestamps(
        rawPtsUs: List<Long>,
        slices: List<ParsedSliceInfo>,
    ): LongArray {
        val n = minOf(rawPtsUs.size, slices.size)
        val out = LongArray(n) { rawPtsUs[it].coerceAtLeast(0L) }
        if (n < 2) return out

        val refIndices = ArrayList<Int>(n / 3 + 4)
        for (i in 0 until n) {
            // Frame I/P (atau IDR) menjadi jangkar; jika frame pertama bukan reference, tetap jadikan anchor
            if (i == 0 || slices[i].sliceType != 1) {
                refIndices.add(i)
            }
        }
        if (refIndices.size < 2) return out

        // Pastikan timestamp jangkar naik secara monoton
        val anchorTs = LongArray(refIndices.size)
        anchorTs[0] = rawPtsUs[refIndices[0]].coerceAtLeast(0L)
        for (r in 1 until refIndices.size) {
            val raw = rawPtsUs[refIndices[r]].coerceAtLeast(0L)
            anchorTs[r] = if (raw > anchorTs[r - 1]) raw else anchorTs[r - 1] + 1_000L
        }
        out[refIndices[0]] = anchorTs[0]

        for (r in 1 until refIndices.size) {
            val prevRefIdx = refIndices[r - 1]
            val currRefIdx = refIndices[r]
            val tPrev = anchorTs[r - 1]
            val tCurr = anchorTs[r]
            out[currRefIdx] = tCurr

            val nextRefIdx = if (r + 1 < refIndices.size) refIndices[r + 1] else n
            val bCount = nextRefIdx - (currRefIdx + 1)
            if (bCount <= 0) continue

            val pocPrev = slices[prevRefIdx].unwrappedPoc
            val pocCurr = slices[currRefIdx].unwrappedPoc
            val pocSpan = pocCurr - pocPrev
            val timeSpan = (tCurr - tPrev).coerceAtLeast(1L)

            val allPocValid = pocSpan > bCount && (currRefIdx + 1 until nextRefIdx).all { bIdx ->
                val p = slices[bIdx].unwrappedPoc
                p > pocPrev && p < pocCurr
            }

            var lastAssignedInSpan = tPrev
            for (k in 0 until bCount) {
                val bIdx = currRefIdx + 1 + k
                val rawTarget = if (allPocValid) {
                    val bpoc = slices[bIdx].unwrappedPoc
                    tPrev + (timeSpan * (bpoc - pocPrev).toLong()) / pocSpan.toLong()
                } else {
                    tPrev + (timeSpan * (k + 1).toLong()) / (bCount + 1).toLong()
                }
                val minAllowed = (lastAssignedInSpan + 1L).coerceAtMost(tCurr - 1L)
                val maxAllowed = (tCurr - (bCount - k).toLong()).coerceAtLeast(tPrev)
                val clamped = if (minAllowed <= maxAllowed) {
                    rawTarget.coerceIn(minAllowed, maxAllowed)
                } else {
                    rawTarget.coerceIn(tPrev, tCurr)
                }
                out[bIdx] = clamped
                lastAssignedInSpan = clamped
            }
        }
        return out
    }

    private fun findVideoTrackIndex(ext: MediaExtractor): Int {
        for (i in 0 until ext.trackCount) {
            val mime = ext.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) return i
        }
        return -1
    }

    private fun extractSpsBytes(fmt: MediaFormat): ByteArray? {
        val csd0 = readBuf(fmt, "csd-0") ?: return null
        val csd1 = readBuf(fmt, "csd-1")
        if (csd1 != null) {
            return stripAnnexBPrefix(csd0)
        }
        val (sps, _) = TsRemuxer.splitAvcAnnexBCsd(csd0)
        return sps?.let { stripAnnexBPrefix(it) } ?: stripAnnexBPrefix(csd0)
    }

    private fun readBuf(fmt: MediaFormat, key: String): ByteArray? {
        if (!fmt.containsKey(key)) return null
        val buf = fmt.getByteBuffer(key)?.duplicate() ?: return null
        val out = ByteArray(buf.remaining())
        buf.get(out)
        return out.takeIf { it.isNotEmpty() }
    }

    private fun stripAnnexBPrefix(bytes: ByteArray): ByteArray {
        var i = 0
        while (i + 3 < bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte()) {
            return bytes.copyOfRange(i + 4, bytes.size)
        }
        if (bytes.size >= 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte()) {
            return bytes.copyOfRange(3, bytes.size)
        }
        return bytes
    }

    internal fun parseSpsTimingInfo(spsNal: ByteArray): SpsTimingInfo? {
        val clean = stripAnnexBPrefix(spsNal)
        if (clean.size < 4) return null
        val rbsp = removeEmulationPrevention(clean, 1, clean.size)
        val br = BitReader(rbsp)
        return try {
            val profile = br.bits(8)
            br.bits(16) // compat + level
            br.ue()    // seq_parameter_set_id
            if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
                val chroma = br.ue()
                if (chroma == 3) br.bits(1)
                br.ue()
                br.ue()
                br.bits(1)
                if (br.bits(1) == 1) {
                    val count = if (chroma != 3) 8 else 12
                    for (i in 0 until count) {
                        if (br.bits(1) == 1) skipScalingList(br, if (i < 6) 16 else 64)
                    }
                }
            }
            val log2MaxFrameNum = br.ue() + 4
            val pocType = br.ue()
            var log2MaxPocLsb = 4
            if (pocType == 0) {
                log2MaxPocLsb = br.ue() + 4
            } else if (pocType == 1) {
                br.bits(1)
                br.se()
                br.se()
                val numRef = br.ue()
                for (i in 0 until numRef) br.se()
            }
            br.ue() // max_num_ref_frames
            br.bits(1) // gaps
            br.ue() // width
            br.ue() // height
            val frameMbsOnly = br.bits(1)
            SpsTimingInfo(log2MaxFrameNum, pocType, log2MaxPocLsb, frameMbsOnly)
        } catch (_: Throwable) {
            null
        }
    }

    internal class PocTracker(private val sps: SpsTimingInfo) {
        private val maxPocLsb = 1 shl sps.log2MaxPocLsb.coerceIn(4, 16)
        private var prevMsb = 0
        private var prevLsb = 0
        private var pocEpochBase = 0
        private var lastMaxPoc = 0
        private var seenAny = false
        private val scratchRbsp = ByteArray(48)

        fun parseSample(sampleBuf: ByteBuffer, len: Int, isKeyframeHint: Boolean): ParsedSliceInfo {
            val vcl = findVclNalRange(sampleBuf, len)
            if (vcl == null) {
                val st = if (isKeyframeHint) 2 else 0
                val p = lastMaxPoc + 2
                lastMaxPoc = p
                return ParsedSliceInfo(if (isKeyframeHint) 5 else 1, 2, st, p)
            }
            val (nalStart, nalEnd) = vcl
            val hdr = sampleBuf.get(nalStart).toInt() and 0xFF
            val nri = (hdr ushr 5) and 3
            val ntype = hdr and 0x1F

            val copyLen = minOf(nalEnd - (nalStart + 1), scratchRbsp.size)
            val rbspLen = removeEmulationPreventionFromBuf(sampleBuf, nalStart + 1, nalStart + 1 + copyLen, scratchRbsp)
            val br = BitReader(scratchRbsp, rbspLen)

            return try {
                br.ue() // first_mb_in_slice
                val sliceType = br.ue() % 5 // 0=P, 1=B, 2=I
                br.ue() // pps_id
                br.bits(sps.log2MaxFrameNum) // frame_num
                if (sps.frameMbsOnly == 0) {
                    if (br.bits(1) == 1) br.bits(1)
                }
                if (ntype == 5) {
                    br.ue() // idr_pic_id
                    prevMsb = 0
                    prevLsb = 0
                    if (seenAny) {
                        pocEpochBase = lastMaxPoc + 2
                    }
                }
                val pocLsb = if (sps.pocType == 0) br.bits(sps.log2MaxPocLsb) else 0
                val msb = when {
                    pocLsb < prevLsb && (prevLsb - pocLsb) >= (maxPocLsb / 2) -> prevMsb + maxPocLsb
                    pocLsb > prevLsb && (pocLsb - prevLsb) > (maxPocLsb / 2) -> prevMsb - maxPocLsb
                    else -> prevMsb
                }
                val poc = msb + pocLsb
                if (nri > 0) {
                    prevMsb = msb
                    prevLsb = pocLsb
                }
                val unwrapped = pocEpochBase + poc
                if (unwrapped > lastMaxPoc) lastMaxPoc = unwrapped
                seenAny = true
                ParsedSliceInfo(ntype, nri, sliceType, unwrapped)
            } catch (_: Throwable) {
                val st = if (isKeyframeHint) 2 else 0
                val p = lastMaxPoc + 2
                lastMaxPoc = p
                ParsedSliceInfo(ntype, nri, st, p)
            }
        }
    }

    private fun findVclNalRange(buf: ByteBuffer, len: Int): Pair<Int, Int>? {
        // Coba cari Annex-B start code (00 00 01 atau 00 00 00 01)
        var i = 0
        val scanLimit = minOf(len, 4096)
        var foundAnnexB = false
        while (i <= scanLimit - 3) {
            if (buf.get(i) == 0.toByte() && buf.get(i + 1) == 0.toByte()) {
                val scLen = when {
                    buf.get(i + 2) == 1.toByte() -> 3
                    i + 3 < len && buf.get(i + 2) == 0.toByte() && buf.get(i + 3) == 1.toByte() -> 4
                    else -> 0
                }
                if (scLen > 0) {
                    foundAnnexB = true
                    val nalStart = i + scLen
                    if (nalStart < len) {
                        val ntype = buf.get(nalStart).toInt() and 0x1F
                        if (ntype == 1 || ntype == 5) {
                            return nalStart to minOf(len, nalStart + 64)
                        }
                    }
                    i = nalStart + 1
                    continue
                }
            }
            i++
        }
        if (foundAnnexB) return null

        // Fallback AVCC 4-byte length-prefixed NALUs
        var pos = 0
        while (pos + 4 < len) {
            val nalLen = ((buf.get(pos).toInt() and 0xFF) shl 24) or
                ((buf.get(pos + 1).toInt() and 0xFF) shl 16) or
                ((buf.get(pos + 2).toInt() and 0xFF) shl 8) or
                (buf.get(pos + 3).toInt() and 0xFF)
            pos += 4
            if (nalLen <= 0 || pos + nalLen > len) break
            val ntype = buf.get(pos).toInt() and 0x1F
            if (ntype == 1 || ntype == 5) {
                return pos to minOf(pos + nalLen, pos + 64)
            }
            pos += nalLen
        }
        return null
    }

    private fun removeEmulationPrevention(src: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(to - from)
        var outLen = 0
        var i = from
        while (i < to) {
            if (i + 2 < to && src[i] == 0.toByte() && src[i + 1] == 0.toByte() && src[i + 2] == 3.toByte()) {
                out[outLen++] = 0
                out[outLen++] = 0
                i += 3
            } else {
                out[outLen++] = src[i++]
            }
        }
        return out.copyOf(outLen)
    }

    private fun removeEmulationPreventionFromBuf(src: ByteBuffer, from: Int, to: Int, dst: ByteArray): Int {
        var outLen = 0
        var i = from
        while (i < to && outLen < dst.size) {
            if (i + 2 < to && src.get(i) == 0.toByte() && src.get(i + 1) == 0.toByte() && src.get(i + 2) == 3.toByte()) {
                dst[outLen++] = 0
                if (outLen < dst.size) dst[outLen++] = 0
                i += 3
            } else {
                dst[outLen++] = src.get(i++)
            }
        }
        return outLen
    }

    private fun skipScalingList(br: BitReader, size: Int) {
        var lastScale = 8
        var nextScale = 8
        for (j in 0 until size) {
            if (nextScale != 0) {
                val deltaScale = br.se()
                nextScale = (lastScale + deltaScale + 256) % 256
            }
            lastScale = if (nextScale == 0) lastScale else nextScale
        }
    }

    private class BitReader(private val data: ByteArray, private val len: Int = data.size) {
        private var byteIdx = 0
        private var bitIdx = 0

        fun bits(n: Int): Int {
            var v = 0
            for (i in 0 until n) {
                if (byteIdx >= len) return v shl (n - i)
                val b = (data[byteIdx].toInt() ushr (7 - bitIdx)) and 1
                v = (v shl 1) or b
                bitIdx++
                if (bitIdx == 8) {
                    bitIdx = 0
                    byteIdx++
                }
            }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (byteIdx < len && bits(1) == 0 && zeros < 30) zeros++
            return (1 shl zeros) - 1 + (if (zeros > 0) bits(zeros) else 0)
        }

        fun se(): Int {
            val u = ue()
            return if ((u and 1) != 0) (u + 1) ushr 1 else -(u ushr 1)
        }
    }
}
