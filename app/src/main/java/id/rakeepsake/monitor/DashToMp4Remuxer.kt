package id.rakeepsake.monitor

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Menggabungkan trek video [videoFile] dan audio [audioFile] (siaran DASH maupun unduhan adaptif)
 * ke dalam satu berkas `.mp4` standar secara lossless tanpa re-encoding.
 * Berkas total >= 512 MiB otomatis memakai native C++ MediaMuxer agar hemat heap di perangkat low-RAM.
 */
@OptIn(UnstableApi::class)
object DashToMp4Remuxer {
    private const val TAG = "DashToMp4Remuxer"
    private const val BUFFER_SIZE = 1 * 1024 * 1024
    private const val NATIVE_MUXER_THRESHOLD_BYTES = 512L * 1024L * 1024L

    fun remuxToMp4(videoFile: File, audioFile: File?, dstMp4: File): File? {
        val hasVideo = videoFile.exists() && videoFile.length() > 0L
        val hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L
        if (!hasVideo && !hasAudio) return null

        val totalInputBytes = (if (hasVideo) videoFile.length() else 0L) +
            (if (hasAudio) audioFile!!.length() else 0L)
        if (totalInputBytes >= NATIVE_MUXER_THRESHOLD_BYTES) {
            Log.i(TAG, "Input besar ($totalInputBytes B), memakai native MediaMuxer untuk ${dstMp4.name}")
            return remuxWithNativeMediaMuxer(videoFile, audioFile, dstMp4)
        }

        val media3Out = try {
            remuxWithMedia3(videoFile, audioFile, dstMp4)
        } catch (oom: OutOfMemoryError) {
            Log.w(TAG, "OOM Media3 DASH muxer untuk ${dstMp4.name}, fallback ke native MediaMuxer", oom)
            null
        }
        return media3Out ?: run {
            Log.w(TAG, "Fallback ke native MediaMuxer untuk ${dstMp4.name}")
            remuxWithNativeMediaMuxer(videoFile, audioFile, dstMp4)
        }
    }

    private fun remuxWithMedia3(videoFile: File, audioFile: File?, dstMp4: File): File? {
        val hasVideo = videoFile.exists() && videoFile.length() > 0L
        val hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L
        val vExtractor = if (hasVideo) MediaExtractor() else null
        val aExtractor = if (hasAudio) MediaExtractor() else null
        var muxer: Mp4Muxer? = null
        var fos: FileOutputStream? = null

        try {
            dstMp4.parentFile?.mkdirs()
            if (dstMp4.exists()) dstMp4.delete()
            fos = FileOutputStream(dstMp4)
            muxer = Mp4Muxer.Builder(fos)
                .setAttemptStreamableOutputEnabled(false)
                .build()

            var videoTrackSrc = -1
            var audioTrackSrc = -1
            var audioFromVideoFile = false
            var videoToken: Muxer.TrackToken? = null
            var audioToken: Muxer.TrackToken? = null

            if (vExtractor != null) {
                vExtractor.setDataSource(videoFile.absolutePath)
                for (i in 0 until vExtractor.trackCount) {
                    val fmt = vExtractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/") && videoTrackSrc < 0) {
                        val m3 = TsRemuxer.buildMedia3Format(fmt, mime) ?: continue
                        vExtractor.selectTrack(i)
                        videoTrackSrc = i
                        videoToken = muxer.addTrack(m3)
                    } else if (mime.startsWith("audio/") && audioToken == null && !hasAudio) {
                        val m3 = TsRemuxer.buildMedia3Format(fmt, mime) ?: continue
                        vExtractor.selectTrack(i)
                        audioTrackSrc = i
                        audioFromVideoFile = true
                        audioToken = muxer.addTrack(m3)
                    }
                }
            }

            if (aExtractor != null && audioToken == null) {
                runCatching {
                    aExtractor.setDataSource(audioFile!!.absolutePath)
                    for (i in 0 until aExtractor.trackCount) {
                        val fmt = aExtractor.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("audio/")) {
                            val m3 = TsRemuxer.buildMedia3Format(fmt, mime) ?: continue
                            aExtractor.selectTrack(i)
                            audioTrackSrc = i
                            audioToken = muxer.addTrack(m3)
                            break
                        }
                    }
                }
            }

            if (videoToken == null && audioToken == null) {
                runCatching { muxer.close() }
                runCatching { fos.close() }
                dstMp4.delete()
                return null
            }

            val vTarget = videoToken
            val aTarget = audioToken
            pumpInterleavedSamples(
                vExtractor = vExtractor,
                aExtractor = aExtractor,
                audioFromVideoFile = audioFromVideoFile,
                videoTrackSrc = videoTrackSrc,
                audioTrackSrc = audioTrackSrc,
                hasVideoOut = vTarget != null,
                hasAudioOut = aTarget != null,
            ) { isVideo, sampleBuf, info ->
                val token = if (isVideo) vTarget else aTarget
                if (token != null) muxer.writeSampleData(token, sampleBuf, info)
            }

            muxer.close()
            muxer = null
            fos.close()
            fos = null
            vExtractor?.release()
            aExtractor?.release()

            return if (dstMp4.exists() && dstMp4.length() > 0L) {
                Log.i(TAG, "DASH remux berhasil -> ${dstMp4.name} (${dstMp4.length()} bytes)")
                dstMp4
            } else {
                dstMp4.delete()
                null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Gagal remux DASH ke MP4 (Media3): ${t.message}", t)
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            runCatching { vExtractor?.release() }
            runCatching { aExtractor?.release() }
            if (dstMp4.exists()) dstMp4.delete()
            if (t is OutOfMemoryError) throw t
            return null
        }
    }

    private fun remuxWithNativeMediaMuxer(videoFile: File, audioFile: File?, dstMp4: File): File? {
        val hasVideo = videoFile.exists() && videoFile.length() > 0L
        val hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L
        val vExtractor = if (hasVideo) MediaExtractor() else null
        val aExtractor = if (hasAudio) MediaExtractor() else null
        var muxer: MediaMuxer? = null
        var started = false

        try {
            dstMp4.parentFile?.mkdirs()
            if (dstMp4.exists()) dstMp4.delete()
            muxer = MediaMuxer(dstMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            var videoTrackSrc = -1
            var audioTrackSrc = -1
            var audioFromVideoFile = false
            var outVideoTrack = -1
            var outAudioTrack = -1

            if (vExtractor != null) {
                vExtractor.setDataSource(videoFile.absolutePath)
                for (i in 0 until vExtractor.trackCount) {
                    val fmt = vExtractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (mime.startsWith("video/") && videoTrackSrc < 0) {
                        if (TsRemuxer.buildMedia3Format(fmt, mime) == null) continue
                        val outIdx = runCatching { muxer.addTrack(fmt) }.getOrNull() ?: continue
                        vExtractor.selectTrack(i)
                        videoTrackSrc = i
                        outVideoTrack = outIdx
                    } else if (mime.startsWith("audio/") && outAudioTrack < 0 && !hasAudio) {
                        if (TsRemuxer.buildMedia3Format(fmt, mime) == null) continue
                        val outIdx = runCatching { muxer.addTrack(fmt) }.getOrNull() ?: continue
                        vExtractor.selectTrack(i)
                        audioTrackSrc = i
                        audioFromVideoFile = true
                        outAudioTrack = outIdx
                    }
                }
            }

            if (aExtractor != null && outAudioTrack < 0) {
                runCatching {
                    aExtractor.setDataSource(audioFile!!.absolutePath)
                    for (i in 0 until aExtractor.trackCount) {
                        val fmt = aExtractor.getTrackFormat(i)
                        val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("audio/")) {
                            if (TsRemuxer.buildMedia3Format(fmt, mime) == null) continue
                            val outIdx = runCatching { muxer.addTrack(fmt) }.getOrNull() ?: continue
                            aExtractor.selectTrack(i)
                            audioTrackSrc = i
                            outAudioTrack = outIdx
                            break
                        }
                    }
                }
            }

            if (outVideoTrack < 0 && outAudioTrack < 0) {
                dstMp4.delete()
                return null
            }

            muxer.start()
            started = true
            pumpInterleavedSamples(
                vExtractor = vExtractor,
                aExtractor = aExtractor,
                audioFromVideoFile = audioFromVideoFile,
                videoTrackSrc = videoTrackSrc,
                audioTrackSrc = audioTrackSrc,
                hasVideoOut = outVideoTrack >= 0,
                hasAudioOut = outAudioTrack >= 0,
            ) { isVideo, sampleBuf, info ->
                val trackIdx = if (isVideo) outVideoTrack else outAudioTrack
                if (trackIdx >= 0) muxer.writeSampleData(trackIdx, sampleBuf, info)
            }

            muxer.stop()
            started = false
            muxer.release()
            muxer = null
            vExtractor?.release()
            aExtractor?.release()

            return if (dstMp4.exists() && dstMp4.length() > 0L) {
                Log.i(TAG, "Native DASH remux berhasil -> ${dstMp4.name} (${dstMp4.length()} bytes)")
                dstMp4
            } else {
                dstMp4.delete()
                null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Native DASH remux gagal ${dstMp4.name}: ${t.message}", t)
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { vExtractor?.release() }
            runCatching { aExtractor?.release() }
            if (dstMp4.exists()) dstMp4.delete()
            return null
        }
    }

    private inline fun pumpInterleavedSamples(
        vExtractor: MediaExtractor?,
        aExtractor: MediaExtractor?,
        audioFromVideoFile: Boolean,
        videoTrackSrc: Int,
        audioTrackSrc: Int,
        hasVideoOut: Boolean,
        hasAudioOut: Boolean,
        writeSample: (isVideo: Boolean, ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    ) {
        val buf = ByteBuffer.allocateDirect(BUFFER_SIZE)
        val info = MediaCodec.BufferInfo()
        val normalizer = RemuxTimelineNormalizer()
        var seenKeyframe = !hasVideoOut

        if (audioFromVideoFile && vExtractor != null) {
            while (true) {
                val idx = vExtractor.sampleTrackIndex
                if (idx < 0) break
                val isVideo = (idx == videoTrackSrc)
                val isWanted = (isVideo && hasVideoOut) || (!isVideo && hasAudioOut && idx == audioTrackSrc)
                if (!isWanted) {
                    vExtractor.advance()
                    continue
                }
                buf.clear()
                val size = vExtractor.readSampleData(buf, 0)
                if (size < 0) break
                if (size == 0) {
                    vExtractor.advance()
                    continue
                }
                val isKf = (vExtractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                if (isVideo && !seenKeyframe) {
                    if (!isKf) {
                        vExtractor.advance()
                        continue
                    }
                    seenKeyframe = true
                }
                val pts = normalizer.nextPtsUs(idx, vExtractor.sampleTime, isVideo, if (isVideo) 33_333L else 21_333L)
                if (pts != null) {
                    buf.position(0)
                    buf.limit(size)
                    info.set(0, size, pts, if (isKf) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    writeSample(isVideo, buf, info)
                }
                vExtractor.advance()
            }
            return
        }

        // Interleave dua extractor independen (video vs audio) berdasarkan sampleTime
        var vDone = vExtractor == null || !hasVideoOut || videoTrackSrc < 0
        var aDone = aExtractor == null || !hasAudioOut || audioTrackSrc < 0
        while (!vDone || !aDone) {
            val vTime = if (!vDone) vExtractor!!.sampleTime.takeIf { it >= 0L } else null
            val aTime = if (!aDone) aExtractor!!.sampleTime.takeIf { it >= 0L } else null
            if (vTime == null && !vDone) vDone = true
            if (aTime == null && !aDone) aDone = true
            if (vDone && aDone) break

            val takeVideo = when {
                vDone -> false
                aDone -> true
                else -> (vTime ?: Long.MAX_VALUE) <= (aTime ?: Long.MAX_VALUE)
            }
            val activeEx = if (takeVideo) vExtractor!! else aExtractor!!
            buf.clear()
            val size = activeEx.readSampleData(buf, 0)
            if (size < 0) {
                if (takeVideo) vDone = true else aDone = true
                continue
            }
            if (size == 0) {
                activeEx.advance()
                continue
            }
            val isKf = (activeEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
            if (takeVideo && !seenKeyframe) {
                if (!isKf) {
                    activeEx.advance()
                    continue
                }
                seenKeyframe = true
            }
            val trackId = if (takeVideo) 0 else 1
            val pts = normalizer.nextPtsUs(trackId, activeEx.sampleTime, takeVideo, if (takeVideo) 33_333L else 21_333L)
            if (pts != null) {
                buf.position(0)
                buf.limit(size)
                info.set(0, size, pts, if (isKf) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                writeSample(takeVideo, buf, info)
            }
            activeEx.advance()
        }
    }
}
