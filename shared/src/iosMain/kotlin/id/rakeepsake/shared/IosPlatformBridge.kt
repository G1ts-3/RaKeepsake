package id.rakeepsake.shared

import id.rakeepsake.data.SharedAccount
import id.rakeepsake.data.SharedPost
import id.rakeepsake.data.SharedRecording
import id.rakeepsake.data.SharedSettings
import id.rakeepsake.shared.net.KtorHttp
import id.rakeepsake.util.StorageNaming
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFAudio.setCategory
import platform.AVFoundation.AVAsset
import platform.AVFoundation.AVAssetExportPresetPassthrough
import platform.AVFoundation.AVAssetExportSession
import platform.AVFoundation.AVAssetExportSessionStatusCompleted
import platform.AVFoundation.AVAssetImageGenerator
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVFileTypeMPEG4
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMutableComposition
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.addMutableTrackWithMediaType
import platform.AVFoundation.duration
import platform.AVFoundation.insertTimeRange
import platform.AVFoundation.play
import platform.AVFoundation.preferredTransform
import platform.AVFoundation.tracksWithMediaType
import platform.AVKit.AVPlayerViewController
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeRangeMake
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSBundle
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.Foundation.closeFile
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.fileHandleForWritingAtPath
import platform.Foundation.seekToEndOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeData
import platform.Foundation.writeToFile
import platform.Photos.PHAccessLevelAddOnly
import platform.Photos.PHAssetChangeRequest
import platform.Photos.PHAuthorizationStatusAuthorized
import platform.Photos.PHAuthorizationStatusLimited
import platform.Photos.PHPhotoLibrary
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIPasteboard
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.UIKit.popoverPresentationController
import platform.UserNotifications.UNAuthorizationOptionAlert
import platform.UserNotifications.UNAuthorizationOptionSound
import platform.UserNotifications.UNMutableNotificationContent
import platform.UserNotifications.UNNotificationRequest
import platform.UserNotifications.UNUserNotificationCenter
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.memcpy
import kotlin.coroutines.resume

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class IosPlatformBridge : PlatformBridge {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true; prettyPrint = false }
    private val fm = NSFileManager.defaultManager

    override val appVersionName: String
        get() = (NSBundle.mainBundle.infoDictionary?.get("CFBundleShortVersionString") as? String) ?: "0.3.0"

    override val appVersionCode: Int
        get() = (NSBundle.mainBundle.infoDictionary?.get("CFBundleVersion") as? String)?.toIntOrNull() ?: 10

    override val assetExtension: String = ".ipa"

    private val supportDir: String by lazy {
        val base = (fm.URLsForDirectory(NSApplicationSupportDirectory, NSUserDomainMask).firstOrNull() as? NSURL)?.path
            ?: NSTemporaryDirectorySafe()
        "$base/RaKeepsake".also { ensureDir(it) }
    }

    private val libraryRootDir: String by lazy {
        val docs = (fm.URLsForDirectory(NSDocumentDirectory, NSUserDomainMask).firstOrNull() as? NSURL)?.path
            ?: NSTemporaryDirectorySafe()
        "$docs/${StorageNaming.APP_DIR}".also { ensureDir(it) }
    }

    private val thumbCacheDir: String by lazy {
        val caches = (fm.URLsForDirectory(NSCachesDirectory, NSUserDomainMask).firstOrNull() as? NSURL)?.path
            ?: NSTemporaryDirectorySafe()
        "$caches/RaKeepsakeThumbs".also { ensureDir(it) }
    }

    init {
        ensureDir("$libraryRootDir/${StorageNaming.POST_DIR}")
        ensureDir("$libraryRootDir/${StorageNaming.STORY_DIR}")
        ensureDir("$libraryRootDir/${StorageNaming.REC_DIR}")
        runCatching {
            UNUserNotificationCenter.currentNotificationCenter().requestAuthorizationWithOptions(
                UNAuthorizationOptionAlert or UNAuthorizationOptionSound,
            ) { _, _ -> }
        }
    }

    private fun NSTemporaryDirectorySafe(): String =
        platform.Foundation.NSTemporaryDirectory().trimEnd('/')

    private fun ensureDir(path: String) {
        if (!fm.fileExistsAtPath(path)) {
            fm.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
        }
    }

    // ---------- JSON State Store ----------
    private inline fun <reified T> readJson(fileName: String, defaultValue: T): T {
        val raw = readTextFile("$supportDir/$fileName") ?: return defaultValue
        return runCatching { json.decodeFromString<T>(raw) }.getOrDefault(defaultValue)
    }

    private inline fun <reified T> writeJson(fileName: String, value: T) {
        runCatching {
            val encoded = json.encodeToString(value)
            writeTextAtomic("$supportDir/$fileName", encoded)
        }
    }

    override fun loadAccounts(): List<SharedAccount> = readJson("accounts.json", emptyList())
    override fun saveAccounts(accounts: List<SharedAccount>) = writeJson("accounts.json", accounts)
    override fun loadPosts(): List<SharedPost> = readJson("posts.json", emptyList())
    override fun savePosts(posts: List<SharedPost>) = writeJson("posts.json", posts)
    override fun loadRecordings(): List<SharedRecording> = readJson("recordings.json", emptyList())
    override fun saveRecordings(recordings: List<SharedRecording>) = writeJson("recordings.json", recordings)
    override fun loadSettings(): SharedSettings = readJson("settings.json", SharedSettings())
    override fun saveSettings(settings: SharedSettings) = writeJson("settings.json", settings)
    override fun loadFavorites(): Set<String> = readJson("favorites.json", emptySet())
    override fun saveFavorites(favorites: Set<String>) = writeJson("favorites.json", favorites)

    // ---------- Sandbox Pustaka ----------
    override fun listLibraryFiles(favorites: Set<String>): List<SharedMediaFile> {
        val out = mutableListOf<SharedMediaFile>()
        val subDirs = listOf(StorageNaming.REC_DIR, StorageNaming.STORY_DIR, StorageNaming.POST_DIR)
        for (sub in subDirs) {
            val dirPath = "$libraryRootDir/$sub"
            val names = fm.contentsOfDirectoryAtPath(dirPath, error = null) ?: continue
            for (rawName in names) {
                val name = rawName as? String ?: continue
                if (name.startsWith(".")) continue
                val fullPath = "$dirPath/$name"
                val attrs = fm.attributesOfItemAtPath(fullPath, error = null) ?: continue
                val size = (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
                val modSec = (attrs[NSFileModificationDate] as? NSDate)?.timeIntervalSince1970?.toLong() ?: 0L
                val ext = name.substringAfterLast('.', "").lowercase()
                val mime = StorageNaming.mimeFor(ext)
                val kind = StorageNaming.detectKind(sub, name)
                val isVideo = mime.startsWith("video/")
                val durMs = if (isVideo && (ext == "mp4" || ext == "mov" || ext == "m4a")) videoDurationMs(fullPath) else 0L
                val thumb = if (isVideo && (ext == "mp4" || ext == "mov")) ensureVideoThumb(fullPath, modSec) else null
                out.add(
                    SharedMediaFile(
                        id = fullPath,
                        name = name,
                        path = fullPath,
                        relativeDir = sub,
                        sizeBytes = size,
                        dateModifiedSec = modSec,
                        mime = mime,
                        kind = kind,
                        isFavorite = fullPath in favorites,
                        durationMs = durMs,
                        thumbnailPath = thumb,
                    ),
                )
            }
        }
        return out.sortedByDescending { it.dateModifiedSec }
    }

    override fun deleteLibraryFile(path: String): Boolean =
        runCatching { fm.removeItemAtPath(path, error = null) }.getOrDefault(false)

    override fun clearLibraryFiles(): Int {
        var count = 0
        for (item in listLibraryFiles(emptySet())) {
            if (deleteLibraryFile(item.path)) count++
        }
        return count
    }

    override fun freeStorageBytes(): Long {
        val attrs = fm.attributesOfFileSystemForPath(libraryRootDir, error = null) ?: return 0L
        return (attrs[NSFileSystemFreeSize] as? NSNumber)?.longLongValue ?: 0L
    }

    // ---------- Download & Live Record ----------
    override suspend fun downloadToFile(
        url: String,
        folder: String,
        fileName: String,
        headers: Map<String, String>,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Result<String> = runCatching {
        val targetDir = "$libraryRootDir/$folder".also { ensureDir(it) }
        val targetPath = resolveUniquePath(targetDir, fileName)
        val tmpPath = "$targetPath.part"
        deleteLibraryFile(tmpPath)

        KtorHttp.client.prepareGet(url) {
            headers.forEach { (k, v) -> header(k, v) }
        }.execute { resp ->
            val code = resp.status.value
            if (code !in 200..299) error("Gagal mengunduh media (HTTP $code)")
            val total = resp.contentLength() ?: -1L
            val channel = resp.bodyAsChannel()
            val buf = ByteArray(64 * 1024)
            var downloaded = 0L
            while (!channel.isClosedForRead) {
                val n = channel.readAvailable(buf, 0, buf.size)
                if (n <= 0) break
                val slice = if (n == buf.size) buf else buf.copyOf(n)
                if (!appendBytesToFile(tmpPath, slice)) error("Gagal menulis berkas di penyimpanan iPhone.")
                downloaded += n
                onProgress(downloaded, total)
            }
        }
        if (fileSize(tmpPath) <= 0L) {
            deleteLibraryFile(tmpPath)
            error("Berkas terunduh kosong (0 B).")
        }
        deleteLibraryFile(targetPath)
        if (!fm.moveItemAtPath(tmpPath, toPath = targetPath, error = null)) {
            error("Gagal memindahkan berkas ke Pustaka.")
        }
        targetPath
    }

    override suspend fun recordLiveStream(
        platform: String,
        handle: String,
        initialStreamUrl: String,
        quality: String,
        sessionCookie: String?,
        minFreeBytes: Long,
        targetBaseName: String,
        shouldStop: () -> Boolean,
        onProgress: (bytesWritten: Long) -> Unit,
        refreshUrl: suspend () -> String?,
    ): StreamDownloadResult {
        val recDir = "$libraryRootDir/${StorageNaming.REC_DIR}".also { ensureDir(it) }
        return IosLiveRecorder.record(
            platform = platform,
            initialStreamUrl = initialStreamUrl,
            quality = quality,
            sessionCookie = sessionCookie,
            minFreeBytes = minFreeBytes,
            outputDir = recDir,
            targetBaseName = targetBaseName,
            freeBytesProvider = ::freeStorageBytes,
            appendBytes = ::appendBytesToFile,
            deletePath = ::deleteLibraryFile,
            fileSize = ::fileSize,
            finalizeDashMp4 = ::muxDashVideoAudio,
            shouldStop = shouldStop,
            onProgress = onProgress,
            refreshUrl = refreshUrl,
        )
    }

    private suspend fun muxDashVideoAudio(
        videoPartPath: String,
        audioPartPath: String,
        finalMp4Path: String,
    ): Boolean = suspendCancellableCoroutine { cont ->
        runCatching {
            val comp = AVMutableComposition.composition()
            val zero = CMTimeMake(0L, 1)
            val vAsset = AVAsset.assetWithURL(NSURL.fileURLWithPath(videoPartPath))
            val vTrack = vAsset.tracksWithMediaType(AVMediaTypeVideo).firstOrNull() as? AVAssetTrack
            if (vTrack != null) {
                val cVideo = comp.addMutableTrackWithMediaType(AVMediaTypeVideo, preferredTrackID = 0)
                cVideo?.insertTimeRange(CMTimeRangeMake(zero, vAsset.duration), ofTrack = vTrack, atTime = zero, error = null)
                cVideo?.setPreferredTransform(vTrack.preferredTransform)
            }
            if (fileSize(audioPartPath) > 0L) {
                val aAsset = AVAsset.assetWithURL(NSURL.fileURLWithPath(audioPartPath))
                val aTrack = aAsset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as? AVAssetTrack
                if (aTrack != null) {
                    val cAudio = comp.addMutableTrackWithMediaType(AVMediaTypeAudio, preferredTrackID = 0)
                    cAudio?.insertTimeRange(CMTimeRangeMake(zero, aAsset.duration), ofTrack = aTrack, atTime = zero, error = null)
                }
            }
            deleteLibraryFile(finalMp4Path)
            val exporter = AVAssetExportSession.exportSessionWithAsset(comp, presetName = AVAssetExportPresetPassthrough)
            if (exporter == null) {
                cont.resume(false)
                return@runCatching
            }
            exporter.outputURL = NSURL.fileURLWithPath(finalMp4Path)
            exporter.outputFileType = AVFileTypeMPEG4
            exporter.exportAsynchronouslyWithCompletionHandler {
                cont.resume(exporter.status == AVAssetExportSessionStatusCompleted)
            }
        }.onFailure {
            if (cont.isActive) cont.resume(false)
        }
    }

    // ---------- Apple Photos, AVPlayer, Share, Clipboard ----------
    override suspend fun saveToSystemGallery(file: SharedMediaFile): Result<String> {
        val isImage = file.mime.startsWith("image/")
        val authGranted = suspendCancellableCoroutine<Boolean> { cont ->
            PHPhotoLibrary.requestAuthorizationForAccessLevel(PHAccessLevelAddOnly) { status ->
                val ok = status == PHAuthorizationStatusAuthorized || status == PHAuthorizationStatusLimited
                cont.resume(ok)
            }
        }
        if (!authGranted) {
            return Result.failure(Exception("Izin Apple Photos ditolak. Aktifkan di Pengaturan iPhone -> RaKeepsake -> Photos."))
        }
        return suspendCancellableCoroutine { cont ->
            val fileUrl = NSURL.fileURLWithPath(file.path)
            PHPhotoLibrary.sharedPhotoLibrary().performChanges(
                changeBlock = {
                    if (isImage) {
                        PHAssetChangeRequest.creationRequestForAssetFromImageAtFileURL(fileUrl)
                    } else {
                        PHAssetChangeRequest.creationRequestForAssetFromVideoAtFileURL(fileUrl)
                    }
                },
                completionHandler = { ok, err ->
                    if (ok) cont.resume(Result.success("Tersimpan ke Apple Photos."))
                    else cont.resume(Result.failure(Exception(err?.localizedDescription ?: "Gagal menyimpan ke Apple Photos.")))
                },
            )
        }
    }

    override fun openMediaPlayer(file: SharedMediaFile): Boolean {
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("mp4", "mov", "m4v", "m4a", "mp3", "aac")) return false
        dispatch_async(dispatch_get_main_queue()) {
            val vc = topViewController() ?: return@dispatch_async
            try {
                AVAudioSession.sharedInstance().setCategory(AVAudioSessionCategoryPlayback, error = null)
                AVAudioSession.sharedInstance().setActive(true, error = null)
            } catch (_: Throwable) {
            }
            val player = AVPlayer.playerWithURL(NSURL.fileURLWithPath(file.path))
            val playerVc = AVPlayerViewController().apply {
                this.player = player
                this.allowsPictureInPicturePlayback = true
            }
            vc.presentViewController(playerVc, animated = true) {
                player.play()
            }
        }
        return true
    }

    override fun shareFile(file: SharedMediaFile) {
        val url = NSURL.fileURLWithPath(file.path)
        presentActivityController(listOf(url))
    }

    override fun shareText(text: String) {
        presentActivityController(listOf(text))
    }

    private fun presentActivityController(items: List<Any>) {
        dispatch_async(dispatch_get_main_queue()) {
            val vc = topViewController() ?: return@dispatch_async
            val act = UIActivityViewController(activityItems = items, applicationActivities = null)
            act.popoverPresentationController?.sourceView = vc.view
            vc.presentViewController(act, animated = true, completion = null)
        }
    }

    override fun copyToClipboard(label: String, text: String) {
        dispatch_async(dispatch_get_main_queue()) {
            UIPasteboard.generalPasteboard.string = text
        }
    }

    override fun readClipboard(): String? = UIPasteboard.generalPasteboard.string

    override fun openExternalUrl(url: String) {
        val nsUrl = NSURL.URLWithString(url) ?: return
        dispatch_async(dispatch_get_main_queue()) {
            UIApplication.sharedApplication.openURL(nsUrl, options = emptyMap<Any?, Any?>(), completionHandler = null)
        }
    }

    override fun setKeepScreenAwake(enabled: Boolean) {
        dispatch_async(dispatch_get_main_queue()) {
            UIApplication.sharedApplication.idleTimerDisabled = enabled
        }
    }

    override fun notify(title: String, body: String) {
        runCatching {
            val content = UNMutableNotificationContent().apply {
                setTitle(title)
                setBody(body)
            }
            val req = UNNotificationRequest.requestWithIdentifier(
                identifier = "rakeepsake_${platform.Foundation.NSUUID().UUIDString}",
                content = content,
                trigger = null,
            )
            UNUserNotificationCenter.currentNotificationCenter().addNotificationRequest(req, withCompletionHandler = null)
        }
    }

    // ---------- Internal File & Media Helpers ----------
    private fun resolveUniquePath(dir: String, fileName: String): String {
        val candidate = "$dir/$fileName"
        if (!fm.fileExistsAtPath(candidate)) return candidate
        val stem = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "")
        for (i in 2..99) {
            val idx = i.toString().padStart(2, '0')
            val alt = if (ext.isNotBlank()) "$dir/${stem}_$idx.$ext" else "$dir/${stem}_$idx"
            if (!fm.fileExistsAtPath(alt)) return alt
        }
        return "$dir/${stem}_${id.rakeepsake.shared.util.TimeUtil.currentTimeMillis() % 10000}.$ext"
    }

    private fun fileSize(path: String): Long {
        val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return 0L
        return (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
    }

    private fun videoDurationMs(path: String): Long = runCatching {
        val asset = AVAsset.assetWithURL(NSURL.fileURLWithPath(path))
        val sec = CMTimeGetSeconds(asset.duration)
        if (!sec.isNaN() && !sec.isInfinite() && sec > 0.0) (sec * 1000.0).toLong() else 0L
    }.getOrDefault(0L)

    private fun ensureVideoThumb(videoPath: String, modSec: Long): String? {
        val thumbName = "t_${videoPath.hashCode()}_$modSec.jpg"
        val thumbPath = "$thumbCacheDir/$thumbName"
        if (fm.fileExistsAtPath(thumbPath)) return thumbPath
        return runCatching {
            val asset = AVAsset.assetWithURL(NSURL.fileURLWithPath(videoPath))
            val gen = AVAssetImageGenerator.assetImageGeneratorWithAsset(asset).apply {
                appliesPreferredTrackTransform = true
            }
            val cg = gen.copyCGImageAtTime(CMTimeMake(1L, 1), actualTime = null, error = null)
                ?: return null
            val img = UIImage.imageWithCGImage(cg)
            platform.CoreGraphics.CGImageRelease(cg)
            val data = UIImageJPEGRepresentation(img, 0.78) ?: return null
            if (data.writeToFile(thumbPath, atomically = true)) thumbPath else null
        }.getOrNull()
    }

    private fun topViewController(): UIViewController? {
        val app = UIApplication.sharedApplication
        val keyWindow = app.connectedScenes
            .mapNotNull { it as? UIWindowScene }
            .flatMap { it.windows.mapNotNull { w -> w as? UIWindow } }
            .firstOrNull { it.isKeyWindow() }
            ?: app.keyWindow
        var vc = keyWindow?.rootViewController
        while (vc?.presentedViewController != null) vc = vc.presentedViewController
        return vc
    }

    private fun writeTextAtomic(path: String, content: String): Boolean =
        content.encodeToByteArray().toNSData().writeToFile(path, atomically = true)

    private fun readTextFile(path: String): String? =
        NSData.dataWithContentsOfFile(path)?.toByteArray()?.decodeToString()

    private fun appendBytesToFile(path: String, bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        if (!fm.fileExistsAtPath(path)) return bytes.toNSData().writeToFile(path, atomically = false)
        val fh = NSFileHandle.fileHandleForWritingAtPath(path) ?: return false
        return try {
            fh.seekToEndOfFile()
            fh.writeData(bytes.toNSData())
            true
        } finally {
            fh.closeFile()
        }
    }

    private fun ByteArray.toNSData(): NSData {
        if (isEmpty()) return NSData()
        return usePinned { pinned ->
            NSData.dataWithBytes(pinned.addressOf(0), size.toULong())
        }
    }

    private fun NSData.toByteArray(): ByteArray {
        val len = length.toInt()
        if (len <= 0) return ByteArray(0)
        val src = bytes ?: return ByteArray(0)
        val out = ByteArray(len)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), src, length)
        }
        return out
    }
}
