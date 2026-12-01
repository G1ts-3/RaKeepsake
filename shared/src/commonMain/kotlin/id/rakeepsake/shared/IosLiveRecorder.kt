package id.rakeepsake.shared

import id.rakeepsake.shared.net.HlsPlaylistParser
import id.rakeepsake.shared.net.KtorHttp
import id.rakeepsake.shared.net.SharedInstagramResolver
import id.rakeepsake.shared.util.TimeUtil
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay

/** Perekam live multi-protokol iOS: MPEG-DASH (.mpd -> AVAsset mux MP4), HLS (.m3u8), dan direct FLV. */
internal object IosLiveRecorder {
    private const val OFFLINE_GRACE_MS = 5 * 60_000L
    private const val END_CONFIRM_CHECKS = 4

    suspend fun record(
        platform: String,
        initialStreamUrl: String,
        quality: String,
        sessionCookie: String?,
        minFreeBytes: Long,
        outputDir: String,
        targetBaseName: String,
        freeBytesProvider: () -> Long,
        appendBytes: (path: String, bytes: ByteArray) -> Boolean,
        deletePath: (path: String) -> Boolean,
        fileSize: (path: String) -> Long,
        finalizeDashMp4: suspend (videoPartPath: String, audioPartPath: String, finalMp4Path: String) -> Boolean,
        shouldStop: () -> Boolean,
        onProgress: (bytesWritten: Long) -> Unit,
        refreshUrl: suspend () -> String?,
    ): StreamDownloadResult {
        val urlLow = initialStreamUrl.lowercase()
        val isDash = platform.equals("INSTAGRAM", true) &&
            (urlLow.contains(".mpd") || urlLow.contains("dash"))

        if (isDash) {
            return recordDash(
                initialStreamUrl = initialStreamUrl,
                quality = quality,
                sessionCookie = sessionCookie,
                minFreeBytes = minFreeBytes,
                outputDir = outputDir,
                targetBaseName = targetBaseName,
                freeBytesProvider = freeBytesProvider,
                appendBytes = appendBytes,
                deletePath = deletePath,
                fileSize = fileSize,
                finalizeDashMp4 = finalizeDashMp4,
                shouldStop = shouldStop,
                onProgress = onProgress,
                refreshUrl = refreshUrl,
            )
        }

        if (urlLow.contains(".m3u8")) {
            return recordHls(
                platform = platform,
                initialStreamUrl = initialStreamUrl,
                quality = quality,
                minFreeBytes = minFreeBytes,
                outputDir = outputDir,
                targetBaseName = targetBaseName,
                freeBytesProvider = freeBytesProvider,
                appendBytes = appendBytes,
                fileSize = fileSize,
                shouldStop = shouldStop,
                onProgress = onProgress,
                refreshUrl = refreshUrl,
            )
        }

        return recordDirect(
            initialStreamUrl = initialStreamUrl,
            minFreeBytes = minFreeBytes,
            outputPath = "$outputDir/$targetBaseName.flv",
            freeBytesProvider = freeBytesProvider,
            appendBytes = appendBytes,
            fileSize = fileSize,
            shouldStop = shouldStop,
            onProgress = onProgress,
        )
    }

    private suspend fun recordHls(
        platform: String,
        initialStreamUrl: String,
        quality: String,
        minFreeBytes: Long,
        outputDir: String,
        targetBaseName: String,
        freeBytesProvider: () -> Long,
        appendBytes: (path: String, bytes: ByteArray) -> Boolean,
        fileSize: (path: String) -> Long,
        shouldStop: () -> Boolean,
        onProgress: (bytesWritten: Long) -> Unit,
        refreshUrl: suspend () -> String?,
    ): StreamDownloadResult {
        var currentUrl = initialStreamUrl
        var outputPath = ""
        var mapWritten = false
        val seenKeys = LinkedHashSet<String>()
        var lastSeq = -1L
        var lastGoodAt = TimeUtil.currentTimeMillis()
        var noNewSince = 0L
        var endConfirm = 0
        var lastErr: String? = null
        val referer = when (platform.uppercase()) {
            "SHOWROOM" -> "https://www.showroom-live.com/"
            "IDN" -> "https://www.idn.app/"
            "INSTAGRAM" -> "https://www.instagram.com/"
            else -> "https://www.tiktok.com/"
        }

        while (!shouldStop()) {
            val free = freeBytesProvider()
            if (free in 1 until minFreeBytes) {
                lastErr = "Ruang iPhone tersisa ${free / (1024 * 1024)} MB."
                break
            }

            val body = runCatching { KtorHttp.getText(currentUrl, referer = referer) }.getOrNull()
            if (body.isNullOrBlank()) {
                if (TimeUtil.currentTimeMillis() - lastGoodAt > OFFLINE_GRACE_MS) break
                runCatching { refreshUrl() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { currentUrl = it }
                delay(3_000L)
                continue
            }

            val playlistUrl: String
            val mediaBody: String
            if (body.contains("#EXT-X-STREAM-INF")) {
                val best = HlsPlaylistParser.pickVariant(body, quality)
                playlistUrl = HlsPlaylistParser.resolveSegmentUri(currentUrl, best)
                mediaBody = runCatching { KtorHttp.getText(playlistUrl, referer = referer) }.getOrNull().orEmpty()
                if (mediaBody.isBlank()) {
                    delay(3_000L)
                    continue
                }
            } else {
                playlistUrl = currentUrl
                mediaBody = body
            }

            val parsed = HlsPlaylistParser.ingestMediaPlaylist(playlistUrl, mediaBody)
            if (outputPath.isBlank()) {
                val ext = if (!parsed.mapUri.isNullOrBlank()) "mp4" else "ts"
                outputPath = "$outputDir/$targetBaseName.$ext"
            }

            if (!mapWritten && !parsed.mapUri.isNullOrBlank()) {
                val mapFull = HlsPlaylistParser.resolveSegmentUri(playlistUrl, parsed.mapUri!!)
                val mapBytes = KtorHttp.getBytes(mapFull, referer = referer)
                if (mapBytes != null && mapBytes.isNotEmpty()) {
                    appendBytes(outputPath, mapBytes)
                    mapWritten = true
                }
            }

            var appended = 0L
            for (seg in parsed.segments) {
                if (shouldStop()) break
                if (parsed.hasMediaSequence && seg.sequenceNumber <= lastSeq) continue
                if (!parsed.hasMediaSequence && seenKeys.contains(seg.key)) continue
                val segUrl = HlsPlaylistParser.resolveSegmentUri(playlistUrl, seg.uri)
                val segBytes = KtorHttp.getBytes(segUrl, referer = referer) ?: continue
                if (segBytes.isEmpty()) continue
                if (appendBytes(outputPath, segBytes)) {
                    appended += segBytes.size
                    if (parsed.hasMediaSequence) lastSeq = seg.sequenceNumber
                    seenKeys.add(seg.key)
                    if (seenKeys.size > 4000) seenKeys.remove(seenKeys.first())
                }
            }

            val totalSize = if (outputPath.isNotBlank()) fileSize(outputPath) else 0L
            if (appended > 0L) {
                lastGoodAt = TimeUtil.currentTimeMillis()
                noNewSince = 0L
                onProgress(totalSize)
            } else {
                if (noNewSince == 0L) noNewSince = TimeUtil.currentTimeMillis()
                else if (TimeUtil.currentTimeMillis() - noNewSince > OFFLINE_GRACE_MS) break
            }

            if (parsed.endList) {
                endConfirm++
                if (endConfirm >= END_CONFIRM_CHECKS) break
                delay(3_000L)
            } else {
                endConfirm = 0
                delay(3_000L)
            }
        }

        val finalSize = if (outputPath.isNotBlank()) fileSize(outputPath) else 0L
        return StreamDownloadResult(
            success = finalSize > 0L,
            finalPath = outputPath,
            sizeBytes = finalSize,
            outcome = if (finalSize > 0L) "DONE" else "FAILED",
            error = if (finalSize > 0L) null else (lastErr ?: "Rekaman HLS kosong"),
        )
    }

    private suspend fun recordDash(
        initialStreamUrl: String,
        quality: String,
        sessionCookie: String?,
        minFreeBytes: Long,
        outputDir: String,
        targetBaseName: String,
        freeBytesProvider: () -> Long,
        appendBytes: (path: String, bytes: ByteArray) -> Boolean,
        deletePath: (path: String) -> Boolean,
        fileSize: (path: String) -> Long,
        finalizeDashMp4: suspend (videoPartPath: String, audioPartPath: String, finalMp4Path: String) -> Boolean,
        shouldStop: () -> Boolean,
        onProgress: (bytesWritten: Long) -> Unit,
        refreshUrl: suspend () -> String?,
    ): StreamDownloadResult {
        val session = SharedInstagramResolver.parseSession(sessionCookie)
        val headers = SharedInstagramResolver.buildApiHeaders(session, referer = "https://www.instagram.com/")
        val videoPart = "$outputDir/.${targetBaseName}_v.mp4"
        val audioPart = "$outputDir/.${targetBaseName}_a.mp4"
        val finalMp4 = "$outputDir/$targetBaseName.mp4"

        val seenV = LinkedHashSet<String>()
        val seenA = LinkedHashSet<String>()
        var initV = false
        var initA = false
        var currentUrl = initialStreamUrl
        var lastGoodAt = TimeUtil.currentTimeMillis()
        var noNewSince = 0L

        while (!shouldStop()) {
            val free = freeBytesProvider()
            if (free in 1 until minFreeBytes) break

            val xml = runCatching { KtorHttp.getText(currentUrl, referer = "https://www.instagram.com/", headers = headers) }.getOrNull()
            if (xml.isNullOrBlank()) {
                if (TimeUtil.currentTimeMillis() - lastGoodAt > OFFLINE_GRACE_MS) break
                runCatching { refreshUrl() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { currentUrl = it }
                delay(2_000L)
                continue
            }

            val plan = runCatching { SharedInstagramResolver.parseDashManifest(xml, currentUrl, quality) }.getOrNull()
            if (plan == null || (plan.video == null && plan.audio == null)) {
                if (TimeUtil.currentTimeMillis() - lastGoodAt > OFFLINE_GRACE_MS) break
                delay(2_000L)
                continue
            }

            var appended = 0L
            plan.video?.let { vTrack ->
                val vInit = vTrack.initializationUrl
                if (!initV && !vInit.isNullOrBlank()) {
                    KtorHttp.getBytes(vInit, referer = "https://www.instagram.com/", headers = headers)?.let { b ->
                        if (b.isNotEmpty() && appendBytes(videoPart, b)) {
                            initV = true
                            appended += b.size
                        }
                    }
                }
                for (seg in vTrack.segments) {
                    if (shouldStop()) break
                    if (!seenV.add(seg.key)) continue
                    val b = KtorHttp.getBytes(seg.url, referer = "https://www.instagram.com/", headers = headers) ?: continue
                    if (b.isNotEmpty() && appendBytes(videoPart, b)) appended += b.size
                }
            }
            plan.audio?.let { aTrack ->
                val aInit = aTrack.initializationUrl
                if (!initA && !aInit.isNullOrBlank()) {
                    KtorHttp.getBytes(aInit, referer = "https://www.instagram.com/", headers = headers)?.let { b ->
                        if (b.isNotEmpty() && appendBytes(audioPart, b)) {
                            initA = true
                            appended += b.size
                        }
                    }
                }
                for (seg in aTrack.segments) {
                    if (shouldStop()) break
                    if (!seenA.add(seg.key)) continue
                    val b = KtorHttp.getBytes(seg.url, referer = "https://www.instagram.com/", headers = headers) ?: continue
                    if (b.isNotEmpty() && appendBytes(audioPart, b)) appended += b.size
                }
            }

            val totalSoFar = fileSize(videoPart) + fileSize(audioPart)
            if (appended > 0L) {
                lastGoodAt = TimeUtil.currentTimeMillis()
                noNewSince = 0L
                onProgress(totalSoFar)
            } else {
                if (noNewSince == 0L) noNewSince = TimeUtil.currentTimeMillis()
                else if (TimeUtil.currentTimeMillis() - noNewSince > OFFLINE_GRACE_MS) break
            }
            if (!plan.isDynamic) break
            delay(2_000L)
        }

        val vLen = fileSize(videoPart)
        val aLen = fileSize(audioPart)
        if (vLen <= 0L && aLen <= 0L) {
            deletePath(videoPart)
            deletePath(audioPart)
            return StreamDownloadResult(false, finalMp4, 0L, "FAILED", "Tidak ada data video/audio IG Live.")
        }

        val muxed = finalizeDashMp4(videoPart, audioPart, finalMp4)
        deletePath(audioPart)
        if (muxed && fileSize(finalMp4) > 0L) {
            deletePath(videoPart)
            return StreamDownloadResult(true, finalMp4, fileSize(finalMp4), "DONE", null)
        }
        // Fallback aman: fMP4 yang tersedia tetap tersimpan meski belum termux
        val fallbackPath = if (vLen > 0L) videoPart else finalMp4
        return StreamDownloadResult(vLen > 0L, fallbackPath, vLen, if (vLen > 0L) "DONE" else "FAILED", null)
    }

    private suspend fun recordDirect(
        initialStreamUrl: String,
        minFreeBytes: Long,
        outputPath: String,
        freeBytesProvider: () -> Long,
        appendBytes: (path: String, bytes: ByteArray) -> Boolean,
        fileSize: (path: String) -> Long,
        shouldStop: () -> Boolean,
        onProgress: (bytesWritten: Long) -> Unit,
    ): StreamDownloadResult {
        var lastGoodAt = TimeUtil.currentTimeMillis()
        while (!shouldStop()) {
            val free = freeBytesProvider()
            if (free in 1 until minFreeBytes) break
            runCatching {
                KtorHttp.client.prepareGet(initialStreamUrl) {
                    header("User-Agent", KtorHttp.UA_WEB)
                    header("Referer", "https://www.tiktok.com/")
                }.execute { resp ->
                    val channel = resp.bodyAsChannel()
                    val buf = ByteArray(64 * 1024)
                    while (!shouldStop() && !channel.isClosedForRead) {
                        val n = channel.readAvailable(buf, 0, buf.size)
                        if (n <= 0) break
                        val chunk = if (n == buf.size) buf else buf.copyOf(n)
                        if (appendBytes(outputPath, chunk)) {
                            lastGoodAt = TimeUtil.currentTimeMillis()
                            onProgress(fileSize(outputPath))
                        }
                        val freeNow = freeBytesProvider()
                        if (freeNow in 1 until minFreeBytes) break
                    }
                }
            }
            if (TimeUtil.currentTimeMillis() - lastGoodAt > OFFLINE_GRACE_MS) break
            if (!shouldStop()) delay(5_000L)
        }
        val finalSize = fileSize(outputPath)
        return StreamDownloadResult(
            success = finalSize > 0L,
            finalPath = outputPath,
            sizeBytes = finalSize,
            outcome = if (finalSize > 0L) "DONE" else "FAILED",
            error = if (finalSize > 0L) null else "Stream langsung kosong",
        )
    }
}
