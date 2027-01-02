package id.rakeepsake.work

import android.content.Context
import android.net.Uri
import androidx.work.WorkInfo
import androidx.work.WorkManager
import id.rakeepsake.data.AppDatabase
import id.rakeepsake.data.Post
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.util.Storage
import java.io.File

/**
 * Mencegah satu postingan yang sama diunduh berkali-kali (duplikat antrean manual/bagikan/auto-watch)
 * sehingga tidak memunculkan berkas "Bagian #2", "Versi 2", atau "Versi 3" untuk konten yang identik.
 */
object DownloadDeduplicator {
    sealed class EnqueuePlan {
        data class EnqueueNew(val postId: String, val cleanUrl: String) : EnqueuePlan()
        data class ReuseExisting(val postId: String, val cleanUrl: String) : EnqueuePlan()
        data class AlreadyDone(val existing: Post) : EnqueuePlan()
        data class AlreadyInProgress(val existing: Post) : EnqueuePlan()
    }

    fun canonicalKeyForUrl(rawUrl: String, platformHint: String = ""): String? {
        if (platformHint.equals(YoutubeUrlHelper.PLATFORM_NAME, true) || YoutubeUrlHelper.isYoutubeUrl(rawUrl)) {
            YoutubeUrlHelper.extractVideoId(rawUrl)?.let { return "yt:$it" }
        }
        return MediaUrlUtil.extractCanonicalPostKey(rawUrl, platformHint)
    }

    fun extractDbRowCanonicalKey(post: Post): String? {
        canonicalKeyForUrl(post.sourceUrl)?.let { return it }
        val pid = post.postId.trim()
        if (pid.startsWith("manual_")) return null
        return when {
            pid.startsWith("tt_") -> {
                val idPart = pid.substringAfterLast('_')
                if (idPart.length >= 10 && idPart.all { it.isDigit() }) "tt:$idPart" else null
            }
            pid.startsWith("tw_") -> {
                val idPart = pid.substringAfterLast('_')
                if (idPart.length >= 10 && idPart.all { it.isDigit() }) "tw:$idPart" else null
            }
            pid.startsWith("ig_") -> {
                val prefixAuthor = "ig_${post.author}_"
                val raw = if (post.author.isNotBlank() && pid.startsWith(prefixAuthor)) {
                    pid.removePrefix(prefixAuthor)
                } else {
                    pid.removePrefix("ig_")
                }
                when {
                    raw.startsWith("story_") -> "ig_story:${raw.removePrefix("story_")}"
                    raw.isNotBlank() -> "ig:$raw"
                    else -> null
                }
            }
            pid.startsWith("yt_") -> {
                val raw = pid.removePrefix("yt_${post.author}_").removePrefix("yt_")
                if (raw.isNotBlank()) "yt:$raw" else null
            }
            pid.startsWith("ext_") -> {
                val raw = pid.removePrefix("ext_${post.author}_").removePrefix("ext_")
                if (raw.isNotBlank()) "ext:$raw" else null
            }
            else -> null
        }
    }

    fun canonicalKeyForResolved(platform: String, resolvedPostId: String, isStory: Boolean): String? {
        val cleanId = resolvedPostId.trim()
        if (cleanId.isBlank()) return null
        return when (platform.uppercase()) {
            "TWITTER" -> "tw:$cleanId"
            "INSTAGRAM" -> if (isStory) "ig_story:${cleanId.removePrefix("story_")}" else "ig:$cleanId"
            "YOUTUBE" -> "yt:$cleanId"
            "EXTERNAL" -> "ext:$cleanId"
            else -> "tt:$cleanId"
        }
    }

    fun buildCanonicalPageUrl(platform: String, author: String, resolvedPostId: String, isStory: Boolean): String {
        val h = author.trim().ifBlank { platform.lowercase() }
        val pid = resolvedPostId.trim()
        return when (platform.uppercase()) {
            "TWITTER" -> "https://x.com/$h/status/$pid"
            "INSTAGRAM" -> if (isStory) {
                "https://www.instagram.com/stories/$h/${pid.removePrefix("story_")}/"
            } else {
                "https://www.instagram.com/p/$pid/"
            }
            "YOUTUBE" -> "https://www.youtube.com/watch?v=$pid"
            "EXTERNAL" -> ""
            else -> if (isStory) {
                "https://www.tiktok.com/@$h/story/$pid"
            } else {
                "https://www.tiktok.com/@$h/video/$pid"
            }
        }
    }

    class ExistingPostIndex(
        private val doneKeys: MutableSet<String>,
        private val doneUrls: MutableSet<String>,
        private val activeKeys: MutableSet<String>,
        private val activeUrls: MutableSet<String>,
        private val rowsByPostId: Map<String, Post>,
    ) {
        fun existingRow(postId: String): Post? = rowsByPostId[postId]

        fun isDoneOrActive(canonicalKey: String?, candidateUrl: String): Boolean {
            if (canonicalKey != null && (canonicalKey in doneKeys || canonicalKey in activeKeys)) return true
            val norm = MediaUrlUtil.canonicalizePostUrl(candidateUrl)
            if (norm.isNotBlank() && (norm in doneUrls || norm in activeUrls)) return true
            return false
        }

        fun markDone(canonicalKey: String?, candidateUrl: String) {
            if (canonicalKey != null) doneKeys.add(canonicalKey)
            val norm = MediaUrlUtil.canonicalizePostUrl(candidateUrl)
            if (norm.isNotBlank()) doneUrls.add(norm)
        }
    }

    suspend fun buildExistingPostIndex(context: Context, db: AppDatabase): ExistingPostIndex {
        val libEntries = runCatching { Storage.queryLibrary(context) }.getOrDefault(emptyList())
        val libUris = libEntries.mapTo(HashSet(libEntries.size)) { it.uri.toString() }
        val libNamesLower = libEntries.mapTo(HashSet(libEntries.size)) { it.name.lowercase() }

        val allRows = db.posts().allOnce()
        val rowsByPostId = HashMap<String, Post>(allRows.size)
        val doneKeys = HashSet<String>()
        val doneUrls = HashSet<String>()
        val activeKeys = HashSet<String>()
        val activeUrls = HashSet<String>()

        for (row in allRows) {
            rowsByPostId[row.postId] = row
            if (row.status == "DELETED") continue
            val key = extractDbRowCanonicalKey(row)
            val url = MediaUrlUtil.canonicalizePostUrl(row.sourceUrl)
            when (row.status) {
                "DONE" -> {
                    if (hasAnyExistingMediaFileFast(row.filePaths, libUris, libNamesLower)) {
                        if (key != null) doneKeys.add(key)
                        if (url.isNotBlank()) doneUrls.add(url)
                    } else {
                        db.posts().markDeleted(row.id)
                    }
                }
                "QUEUED", "DOWNLOADING" -> {
                    if (isWorkActivelyScheduled(context, row.postId)) {
                        if (key != null) activeKeys.add(key)
                        if (url.isNotBlank()) activeUrls.add(url)
                    }
                }
            }
        }
        return ExistingPostIndex(doneKeys, doneUrls, activeKeys, activeUrls, rowsByPostId)
    }

    internal fun hasAnyExistingMediaFileFast(
        filePathsRaw: String,
        existingUris: Set<String>,
        existingNamesLower: Set<String>,
    ): Boolean {
        if (filePathsRaw.isBlank()) return false
        val lines = filePathsRaw.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return false
        val uris = lines.filter { it.startsWith("content://", ignoreCase = true) || it.startsWith("file://", ignoreCase = true) }
        for (u in uris) {
            if (u in existingUris) return true
        }
        if (uris.isEmpty()) {
            for (path in lines) {
                if (path.startsWith("/") && File(path).exists()) return true
            }
        }
        return lines.any { it.lowercase() in existingNamesLower }
    }

    fun hasAnyExistingMediaFile(context: Context, filePathsRaw: String): Boolean {
        if (filePathsRaw.isBlank()) return false
        val lines = filePathsRaw.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isEmpty()) return false
        val libEntries by lazy { runCatching { Storage.queryLibrary(context) }.getOrDefault(emptyList()) }
        val existingNames by lazy { libEntries.mapTo(HashSet()) { it.name.lowercase() } }
        val uris = lines.filter { it.startsWith("content://", ignoreCase = true) || it.startsWith("file://", ignoreCase = true) }
        for (u in uris) {
            val ok = runCatching {
                val uri = Uri.parse(u)
                context.contentResolver.openFileDescriptor(uri, "r")?.use { true } == true ||
                    libEntries.any { it.uri.toString() == u }
            }.getOrDefault(false)
            if (ok) return true
        }
        if (uris.isEmpty()) {
            for (path in lines) {
                if (path.startsWith("/") && File(path).exists()) return true
            }
            if (lines.any { it.lowercase() in existingNames }) return true
        }
        return false
    }

    private fun isWorkActivelyScheduled(context: Context, postId: String): Boolean {
        if (DownloadProgressHolder.progress.value.containsKey(postId)) return true
        if (YoutubeDownloadScheduler.isActiveOrScheduled(context, postId)) return true
        return runCatching {
            val infos = WorkManager.getInstance(context).getWorkInfosForUniqueWork("dl-$postId").get()
            infos.any { it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.ENQUEUED }
        }.getOrDefault(false)
    }

    private fun matchesPost(
        candidate: Post,
        targetKey: String?,
        normalizedUrls: Set<String>,
    ): Boolean {
        val candKey = extractDbRowCanonicalKey(candidate)
        if (targetKey != null && candKey != null && candKey == targetKey) return true
        val candSource = MediaUrlUtil.canonicalizePostUrl(candidate.sourceUrl)
        if (candSource.isNotBlank() && candSource in normalizedUrls) return true
        return false
    }

    suspend fun findConflictingDoneOrActive(
        context: Context,
        db: AppDatabase,
        excludePostId: String?,
        canonicalKey: String?,
        candidateUrls: Collection<String>,
    ): Post? {
        val normUrls = candidateUrls
            .map { MediaUrlUtil.canonicalizePostUrl(it) }
            .filter { it.isNotBlank() }
            .toSet()
        if (canonicalKey == null && normUrls.isEmpty()) return null

        val rows = db.posts().activeAndDoneOnce()
        for (row in rows) {
            if (excludePostId != null && row.postId == excludePostId) continue
            if (!matchesPost(row, canonicalKey, normUrls)) continue

            when (row.status) {
                "DONE" -> {
                    if (hasAnyExistingMediaFile(context, row.filePaths)) {
                        return row
                    } else {
                        // Berkas lama sudah dihapus dari penyimpanan -> bersihkan baris basi
                        db.posts().markDeleted(row.id)
                    }
                }
                "QUEUED", "DOWNLOADING" -> {
                    val activeInWm = isWorkActivelyScheduled(context, row.postId)
                    if (activeInWm) return row
                }
            }
        }
        return null
    }

    suspend fun prepareManualEnqueue(
        context: Context,
        db: AppDatabase,
        rawCleanUrl: String,
        platform: String,
        newPostId: String,
    ): EnqueuePlan {
        val cleanUrl = MediaUrlUtil.canonicalizePostUrl(rawCleanUrl).ifBlank { rawCleanUrl.trim() }
        val canonKey = canonicalKeyForUrl(cleanUrl, platform)
        val normUrls = setOf(cleanUrl)

        val rows = db.posts().activeAndDoneOnce()
        var reusableFailed: Post? = null
        for (row in rows) {
            if (!matchesPost(row, canonKey, normUrls)) continue
            when (row.status) {
                "DONE" -> {
                    if (hasAnyExistingMediaFile(context, row.filePaths)) {
                        return EnqueuePlan.AlreadyDone(row)
                    } else {
                        db.posts().markDeleted(row.id)
                    }
                }
                "QUEUED", "DOWNLOADING" -> {
                    if (isWorkActivelyScheduled(context, row.postId)) {
                        return EnqueuePlan.AlreadyInProgress(row)
                    } else if (reusableFailed == null) {
                        reusableFailed = row
                    }
                }
                "FAILED" -> {
                    if (reusableFailed == null) reusableFailed = row
                }
            }
        }
        if (reusableFailed != null) {
            db.posts().setStatus(reusableFailed.postId, "QUEUED")
            return EnqueuePlan.ReuseExisting(reusableFailed.postId, cleanUrl)
        }
        return EnqueuePlan.EnqueueNew(newPostId, cleanUrl)
    }
}
