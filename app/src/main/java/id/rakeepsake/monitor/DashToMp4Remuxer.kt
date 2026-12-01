package id.rakeepsake.monitor

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Menggabungkan trek video fMP4 [videoFile] dan audio fMP4 [audioFile] (hasil siaran langsung MPEG-DASH)
 * ke dalam satu berkas `.mp4` standar secara lossless tanpa re-encoding via Media3 Mp4Muxer.
 */
@OptIn(UnstableApi::class)
object DashToMp4Remuxer {
    private const val TAG = "DashToMp4Remuxer"
    private const val BUFFER_SIZE = 1 * 1024 * 1024

    fun remuxToMp4(videoFile: File, audioFile: File?, dstMp4: File): File? {
        val hasVideo = videoFile.exists() && videoFile.length() > 0L
        val hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L
        if (!hasVideo && !hasAudio) return null

        val vExtractor = if (hasVideo) MediaExtractor() else null
        val aExtractor = if (hasAudio) MediaExtractor() else null
        var muxer: Mp4Muxer? = null
        var fos: FileOutputStream? = null

        try {
            var videoTrackSrc = -1
            var audioTrackSrc = -1
            var audioFromVideoFile = false
            var videoToken: Muxer.TrackToken? = null
            var audioToken: Muxer.TrackToken? = null

            dstMp4.parentFile?.mkdirs()
            if (dstMp4.exists()) dstMp4.delete()
            fos = FileOutputStream(dstMp4)
            muxer = Mp4Muxer.Builder(fos)
                .setAttemptStreamableOutputEnabled(false)
                .build()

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

            val buf = ByteBuffer.allocateDirect(BUFFER_SIZE)
            val info = MediaCodec.BufferInfo()
            val normalizer = RemuxTimelineNormalizer()
            var seenKeyframe = (videoToken == null)

            if (audioFromVideoFile && vExtractor != null) {
                while (true) {
                    val idx = vExtractor.sampleTrackIndex
                    if (idx < 0) break
                    val isVideo = (idx == videoTrackSrc)
                    val token = if (isVideo) videoToken else audioToken
                    if (token == null) {
                        vExtractor.advance()
                        continue
                    }
                    buf.clear()
                    val size = vExtractor.readSampleData(buf, 0)
                    if (size <= 0) {
                        if (size < 0) break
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
                        muxer.writeSampleData(token, buf, info)
                    }
                    vExtractor.advance()
                }
            } else {
                // Interleave dua extractor independen (video vs audio) berdasarkan sampleTime
                var vDone = vExtractor == null || videoToken == null
                var aDone = aExtractor == null || audioToken == null || audioTrackSrc < 0
                while (!vDone || !aDone) {
                    val vTime = if (!vDone) vExtractor!!.sampleTime.takeIf { it >= 0L } else null
                    val aTime = if (!aDone) aExtractor!!.sampleTime.takeIf { it >= 0L } else null
                    if (vTime == null && videoToken != null) vDone = true
                    if (aTime == null && audioToken != null) aDone = true
                    if (vDone && aDone) break

                    val takeVideo = when {
                        vDone -> false
                        aDone -> true
                        else -> (vTime ?: Long.MAX_VALUE) <= (aTime ?: Long.MAX_VALUE)
                    }
                    val activeEx = if (takeVideo) vExtractor!! else aExtractor!!
                    val token = if (takeVideo) videoToken!! else audioToken!!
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
                        muxer.writeSampleData(token, buf, info)
                    }
                    activeEx.advance()
                }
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
        } catch (e: Exception) {
            Log.e(TAG, "Gagal remux DASH ke MP4: ${e.message}", e)
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            runCatching { vExtractor?.release() }
            runCatching { aExtractor?.release() }
            if (dstMp4.exists()) dstMp4.delete()
            return null
        }
    }
}
