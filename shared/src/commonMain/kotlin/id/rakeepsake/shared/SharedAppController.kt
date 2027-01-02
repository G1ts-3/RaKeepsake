package id.rakeepsake.shared

import id.rakeepsake.data.Platform
import id.rakeepsake.data.ScheduleWindow
import id.rakeepsake.data.SharedAccount
import id.rakeepsake.data.SharedPost
import id.rakeepsake.data.SharedRecording
import id.rakeepsake.data.SharedRosterTransfer
import id.rakeepsake.data.SharedSettings
import id.rakeepsake.net.PostRef
import id.rakeepsake.net.ResolvedMedia
import id.rakeepsake.shared.net.AppReleaseParser
import id.rakeepsake.shared.net.KtorHttp
import id.rakeepsake.shared.net.ReleaseFetchOutcome
import id.rakeepsake.shared.net.ReleaseInfo
import id.rakeepsake.shared.net.SharedDirectVideoResolver
import id.rakeepsake.shared.net.SharedInstagramResolver
import id.rakeepsake.shared.net.SharedPlatformApi
import id.rakeepsake.shared.net.SharedTiktokResolver
import id.rakeepsake.shared.net.SharedTwitterResolver
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.shared.util.TextCodec
import id.rakeepsake.shared.util.TimeUtil
import id.rakeepsake.util.StorageNaming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi

sealed interface SharedUpdateState {
    data object Idle : SharedUpdateState
    data object Checking : SharedUpdateState
    data class UpToDate(val note: String? = null) : SharedUpdateState
    data class Available(val info: ReleaseInfo) : SharedUpdateState
    data class Error(val message: String) : SharedUpdateState
}

data class SharedBulkArchiveState(
    val platform: String,
    val handle: String,
    val running: Boolean = false,
    val pagesScanned: Int = 0,
    val discovered: Int = 0,
    val downloaded: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val message: String = "",
    val error: String? = null,
)

/**
 * Pengontrol aplikasi inti lintas platform (dipakai penuh pada iPhone/iOS melalui UI Compose Multiplatform).
 */
class SharedAppController(
    val bridge: PlatformBridge,
    private val loadMembersJson: suspend () -> String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateMutex = Mutex()
    private val activeRecorderStopFlags = mutableMapOf<Long, Boolean>()
    private val activeRecordJobs = mutableMapOf<Long, Job>()

    private val _accounts = MutableStateFlow(bridge.loadAccounts())
    val accounts: StateFlow<List<SharedAccount>> = _accounts.asStateFlow()

    private val _posts = MutableStateFlow(bridge.loadPosts())
    val posts: StateFlow<List<SharedPost>> = _posts.asStateFlow()

    private val _recordings = MutableStateFlow(bridge.loadRecordings())
    val recordings: StateFlow<List<SharedRecording>> = _recordings.asStateFlow()

    private val _settings = MutableStateFlow(bridge.loadSettings())
    val settings: StateFlow<SharedSettings> = _settings.asStateFlow()

    private val _favorites = MutableStateFlow(bridge.loadFavorites())
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    private val _libraryFiles = MutableStateFlow<List<SharedMediaFile>>(emptyList())
    val libraryFiles: StateFlow<List<SharedMediaFile>> = _libraryFiles.asStateFlow()

    private val _monitorRunning = MutableStateFlow(true)
    val monitorRunning: StateFlow<Boolean> = _monitorRunning.asStateFlow()

    private val _liveNow = MutableStateFlow<Map<Long, ActiveLiveInfo>>(emptyMap())
    val liveNow: StateFlow<Map<Long, ActiveLiveInfo>> = _liveNow.asStateFlow()

    private val _activeRecordBytes = MutableStateFlow<Map<Long, Long>>(emptyMap())
    val activeRecordBytes: StateFlow<Map<Long, Long>> = _activeRecordBytes.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    private val _jktMembers = MutableStateFlow<List<SharedRosterTransfer.MemberEntry>>(emptyList())
    val jktMembers: StateFlow<List<SharedRosterTransfer.MemberEntry>> = _jktMembers.asStateFlow()

    private val _bannerMessage = MutableStateFlow<String?>(null)
    val bannerMessage: StateFlow<String?> = _bannerMessage.asStateFlow()

    private val _updateState = MutableStateFlow<SharedUpdateState>(SharedUpdateState.Idle)
    val updateState: StateFlow<SharedUpdateState> = _updateState.asStateFlow()

    private val _pendingIncomingUrl = MutableStateFlow<String?>(null)
    val pendingIncomingUrl: StateFlow<String?> = _pendingIncomingUrl.asStateFlow()

    private val _pendingBulkTarget = MutableStateFlow<Pair<Platform, String>?>(null)
    val pendingBulkTarget: StateFlow<Pair<Platform, String>?> = _pendingBulkTarget.asStateFlow()

    private val _bulkArchiveState = MutableStateFlow<SharedBulkArchiveState?>(null)
    val bulkArchiveState: StateFlow<SharedBulkArchiveState?> = _bulkArchiveState.asStateFlow()

    private var monitorLoopJob: Job? = null
    private var postWatchLoopJob: Job? = null
    private var retryFailedObserverJob: Job? = null
    private var autoRetryPassJob: Job? = null
    private var bulkArchiveJob: Job? = null
    private var bulkArchiveCancelRequested = false
    private val autoRetryMutex = Mutex()
    private val autoRetryAttempts = mutableMapOf<Long, Int>()
    private val autoRetryIntervalMs = 30_000L
    private val maxAutoRetryAttemptsPerPost = 15

    init {
        refreshLibrary()
        scope.launch {
            runCatching { loadMembersJson() }.getOrNull()?.let { raw ->
                if (raw.isNotBlank()) _jktMembers.value = SharedRosterTransfer.parseJson(raw)
            }
        }
        startLoopsIfNeeded()
        if (_settings.value.autoUpdateCheck) {
            scope.launch {
                val now = TimeUtil.currentTimeMillis()
                if (now - _settings.value.lastUpdateCheckAt >= 6 * 3600_000L) {
                    checkForUpdates(manual = false)
                }
            }
        }
    }

    fun consumeBanner() {
        _bannerMessage.value = null
    }

    fun showBanner(msg: String) {
        _bannerMessage.value = msg
    }

    fun handleIncomingUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isBlank()) return
        val extracted = when {
            trimmed.startsWith("rakeepsake://download", ignoreCase = true) -> {
                trimmed.substringAfter("url=", "").ifBlank { trimmed }
            }
            else -> trimmed
        }
        _pendingIncomingUrl.value = extracted
    }

    fun requestBulkArchiveConfirm(platform: Platform, handle: String) {
        _pendingBulkTarget.value = platform to handle
    }

    fun consumePendingBulkTarget() {
        _pendingBulkTarget.value = null
    }

    fun consumePendingIncomingUrl() {
        _pendingIncomingUrl.value = null
    }

    fun refreshLibrary() {
        scope.launch {
            val favs = _favorites.value
            val files = withContext(Dispatchers.Default) { bridge.listLibraryFiles(favs) }
            _libraryFiles.value = files
        }
    }

    fun toggleFavoriteFile(file: SharedMediaFile) {
        val cur = _favorites.value.toMutableSet()
        if (!cur.add(file.path)) cur.remove(file.path)
        _favorites.value = cur
        bridge.saveFavorites(cur)
        refreshLibrary()
    }

    fun deleteFile(file: SharedMediaFile) {
        if (bridge.deleteLibraryFile(file.path)) {
            val curFav = _favorites.value - file.path
            if (curFav.size != _favorites.value.size) {
                _favorites.value = curFav
                bridge.saveFavorites(curFav)
            }
            refreshLibrary()
            showBanner("Berkas ${file.name} dihapus.")
        } else {
            showBanner("Gagal menghapus berkas.")
        }
    }

    fun clearAllFiles() {
        val n = bridge.clearLibraryFiles()
        _favorites.value = emptySet()
        bridge.saveFavorites(emptySet())
        refreshLibrary()
        showBanner("$n berkas dihapus dari Pustaka.")
    }

    fun saveFileToPhotos(file: SharedMediaFile) {
        scope.launch {
            bridge.saveToSystemGallery(file)
                .onSuccess { msg -> showBanner(msg) }
                .onFailure { err -> showBanner(err.message ?: "Gagal menyimpan ke Galeri iPhone.") }
        }
    }

    // ---------- Settings ----------
    fun updateSettings(transform: (SharedSettings) -> SharedSettings) {
        val prev = _settings.value
        val rawNext = transform(prev)
        val next = rawNext.copy(
            instagramSession = SharedInstagramResolver.normalizeSessionInput(rawNext.instagramSession),
        )
        _settings.value = next
        bridge.saveSettings(next)
        if (next.instagramSession != prev.instagramSession) {
            scope.launch { SharedInstagramResolver.clearExpiredSessionCache(null) }
        }
    }

    fun verifyInstagramSession(sessionCookie: String = _settings.value.instagramSession) {
        scope.launch {
            val res = SharedInstagramResolver.verifySession(sessionCookie)
            showBanner(res.message)
        }
    }

    // ---------- Monitor Toggle ----------
    fun setMonitorRunning(enabled: Boolean) {
        _monitorRunning.value = enabled
        if (enabled) {
            startLoopsIfNeeded()
        } else {
            monitorLoopJob?.cancel()
            postWatchLoopJob?.cancel()
            monitorLoopJob = null
            postWatchLoopJob = null
            stopAllActiveRecordings()
        }
    }

    private fun startLoopsIfNeeded() {
        ensureAutoRetryObserverStarted()
        if (monitorLoopJob?.isActive != true) {
            monitorLoopJob = scope.launch {
                while (_monitorRunning.value) {
                    runCatching { pollLiveOnce() }
                    val sec = _settings.value.pollSeconds.coerceIn(15, 300)
                    delay(sec * 1000L)
                }
            }
        }
        if (postWatchLoopJob?.isActive != true) {
            postWatchLoopJob = scope.launch {
                while (_monitorRunning.value) {
                    runCatching { watchPostsOnce() }
                    val min = ((_settings.value.pollSeconds * 3).coerceIn(120, 900))
                    delay(min * 1000L)
                }
            }
        }
    }

    private fun ensureAutoRetryObserverStarted() {
        if (retryFailedObserverJob?.isActive == true) return
        retryFailedObserverJob = scope.launch {
            _posts
                .map { list ->
                    list.any {
                        it.status == "FAILED" &&
                            it.sourceUrl.isNotBlank() &&
                            !isPermanentSharedFailure(it.error)
                    }
                }
                .distinctUntilChanged()
                .collectLatest { hasRetryableFailures ->
                    if (!hasRetryableFailures) {
                        pruneResolvedAutoRetryAttempts(_posts.value)
                        return@collectLatest
                    }
                    while (currentCoroutineContext().isActive) {
                        delay(autoRetryIntervalMs)
                        val scheduled = runAutoRetryFailedPassIfNeeded()
                        if (!scheduled) break
                    }
                }
        }
    }

    private suspend fun pruneResolvedAutoRetryAttempts(posts: List<SharedPost>) {
        val byId = posts.associateBy { it.id }
        autoRetryMutex.withLock {
            val iter = autoRetryAttempts.keys.iterator()
            while (iter.hasNext()) {
                val id = iter.next()
                val status = byId[id]?.status
                if (status == null || status == "DONE") {
                    iter.remove()
                }
            }
        }
    }

    private suspend fun runAutoRetryFailedPassIfNeeded(): Boolean {
        if (autoRetryPassJob?.isActive == true) return true
        val snapshot = _posts.value
        pruneResolvedAutoRetryAttempts(snapshot)
        val candidates = snapshot.filter {
            it.status == "FAILED" &&
                it.sourceUrl.isNotBlank() &&
                !isPermanentSharedFailure(it.error)
        }
        if (candidates.isEmpty()) return false

        val eligible = autoRetryMutex.withLock {
            candidates.filter { post ->
                (autoRetryAttempts[post.id] ?: 0) < maxAutoRetryAttemptsPerPost
            }.also { list ->
                list.forEach { post ->
                    autoRetryAttempts[post.id] = (autoRetryAttempts[post.id] ?: 0) + 1
                }
            }
        }
        if (eligible.isEmpty()) return false

        val targetIds = eligible.map { it.id }.toSet()
        autoRetryPassJob = scope.launch {
            stateMutex.withLock {
                val updated = _posts.value.map { post ->
                    if (post.id in targetIds && post.status == "FAILED") {
                        post.copy(status = "QUEUED", error = null)
                    } else {
                        post
                    }
                }
                _posts.value = updated
                bridge.savePosts(updated)
            }
            eligible.chunked(2).forEach { batch ->
                coroutineScope {
                    batch.map { post ->
                        async {
                            runCatching {
                                downloadSingleUrl(post.sourceUrl, existingPostId = post.id, isManual = true)
                            }
                        }
                    }.awaitAll()
                }
            }
            pruneResolvedAutoRetryAttempts(_posts.value)
        }
        return true
    }

    private fun isPermanentSharedFailure(error: String?): Boolean {
        val lower = error?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        return lower.contains("404") ||
            lower.contains("not found") ||
            lower.contains("tidak ditemukan") ||
            lower.contains("dihapus") ||
            lower.contains("deleted") ||
            lower.contains("tidak tersedia") ||
            lower.contains("unavailable") ||
            lower.contains("privat") ||
            lower.contains("protected") ||
            lower.contains("suspended") ||
            lower.contains("ditangguhkan") ||
            lower.contains("invalid url") ||
            lower.contains("tautan tidak valid") ||
            lower.contains("tidak didukung") ||
            lower.contains("unsupported")
    }

    // ---------- Accounts CRUD ----------
    suspend fun addAccountSmart(
        rawInput: String,
        preferredPlatform: Platform = Platform.TIKTOK,
        customDisplayName: String = "",
        recordLive: Boolean = true,
        watchPosts: Boolean = true,
        notifyOnly: Boolean = false,
        deleteAfterUpload: Boolean = false,
    ): Result<SharedAccount> = runCatching {
        val s = _settings.value
        val resolved = SharedPlatformApi.resolveAccountInput(
            rawInput = rawInput,
            fallbackPlatform = preferredPlatform,
            twitterCookie = s.twitterSession,
            instagramCookie = s.instagramSession,
        )
        addResolvedAccount(
            platform = resolved.platform,
            handle = resolved.handle,
            displayName = customDisplayName.ifBlank { resolved.displayName },
            avatarUrl = resolved.avatarUrl,
            recordLive = recordLive,
            watchPosts = watchPosts,
            notifyOnly = notifyOnly,
            deleteAfterUpload = deleteAfterUpload,
        )
    }

    suspend fun addResolvedAccount(
        platform: Platform,
        handle: String,
        displayName: String,
        avatarUrl: String?,
        recordLive: Boolean,
        watchPosts: Boolean,
        notifyOnly: Boolean,
        deleteAfterUpload: Boolean = false,
    ): SharedAccount = stateMutex.withLock {
        val cleanHandle = handle.removePrefix("@").trim()
        val list = _accounts.value.toMutableList()
        val existingIdx = list.indexOfFirst {
            it.platform.equals(platform.name, true) && it.handle.equals(cleanHandle, true)
        }
        if (existingIdx >= 0) {
            val prev = list[existingIdx]
            val updated = prev.copy(
                displayName = displayName.ifBlank { prev.displayName },
                avatarUrl = avatarUrl ?: prev.avatarUrl,
                recordLive = recordLive,
                watchPosts = watchPosts,
                notifyOnly = notifyOnly,
                deleteAfterUpload = deleteAfterUpload,
            )
            list[existingIdx] = updated
            _accounts.value = list
            bridge.saveAccounts(list)
            return updated
        }
        val nextId = (list.maxOfOrNull { it.id } ?: 0L) + 1L
        val acc = SharedAccount(
            id = nextId,
            platform = platform.name,
            handle = cleanHandle,
            displayName = displayName.ifBlank { cleanHandle },
            avatarUrl = avatarUrl,
            recordLive = recordLive,
            watchPosts = watchPosts,
            notifyOnly = notifyOnly,
            deleteAfterUpload = deleteAfterUpload,
        )
        list.add(acc)
        _accounts.value = list
        bridge.saveAccounts(list)
        return acc
    }

    fun updateAccount(account: SharedAccount) {
        scope.launch {
            stateMutex.withLock {
                val list = _accounts.value.map { if (it.id == account.id) account else it }
                _accounts.value = list
                bridge.saveAccounts(list)
            }
        }
    }

    fun deleteAccount(id: Long) {
        scope.launch {
            stopRecording(id)
            stateMutex.withLock {
                val list = _accounts.value.filterNot { it.id == id }
                _accounts.value = list
                bridge.saveAccounts(list)
            }
        }
    }

    fun toggleWatchPostsAll(enable: Boolean) {
        scope.launch {
            stateMutex.withLock {
                val list = _accounts.value.map {
                    if (it.platform in listOf("TIKTOK", "TWITTER", "INSTAGRAM")) it.copy(watchPosts = enable) else it
                }
                _accounts.value = list
                bridge.saveAccounts(list)
            }
        }
    }

    fun syncMissingAvatars() {
        scope.launch {
            val s = _settings.value
            val current = _accounts.value
            var updatedCount = 0
            for (acc in current) {
                if (!SharedPlatformApi.isAvatarUrlExpiredOrBlank(acc.avatarUrl)) continue
                val newAvatar = runCatching {
                    SharedPlatformApi.fetchAccountAvatar(
                        platform = acc.platform,
                        handle = acc.handle,
                        twitterCookie = s.twitterSession,
                        instagramCookie = s.instagramSession,
                    )
                }.getOrNull()
                if (!newAvatar.isNullOrBlank()) {
                    updateAccount(acc.copy(avatarUrl = newAvatar))
                    updatedCount++
                }
            }
            showBanner(if (updatedCount > 0) "Foto profil diperbarui untuk $updatedCount akun." else "Semua foto profil sudah terbaru.")
        }
    }

    fun importRosterJson(rawJson: String): Int {
        val entries = SharedRosterTransfer.parseJson(rawJson)
        if (entries.isEmpty()) return 0
        val converted = SharedRosterTransfer.toSharedAccounts(entries)
        var added = 0
        val current = _accounts.value.toMutableList()
        val keys = current.map { "${it.platform.uppercase()}:${it.handle.lowercase()}" }.toMutableSet()
        var nextId = (current.maxOfOrNull { it.id } ?: 0L) + 1L
        for (item in converted) {
            val k = "${item.platform.uppercase()}:${item.handle.lowercase()}"
            if (keys.add(k)) {
                current.add(item.copy(id = nextId++))
                added++
            }
        }
        if (added > 0) {
            _accounts.value = current
            bridge.saveAccounts(current)
        }
        return added
    }

    fun exportRosterJson(): String = SharedRosterTransfer.exportToJson(_accounts.value)

    // ---------- Manual & Auto Post/Story Downloading ----------
    fun enqueueManualUrl(rawInput: String) {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return
        scope.launch {
            downloadSingleUrl(trimmed, isManual = true)
        }
    }

    fun retryPost(post: SharedPost) {
        if (post.sourceUrl.isBlank()) return
        ensureAutoRetryObserverStarted()
        scope.launch {
            autoRetryMutex.withLock { autoRetryAttempts.remove(post.id) }
            updatePost(post.copy(status = "QUEUED", error = null))
            downloadSingleUrl(post.sourceUrl, existingPostId = post.id, isManual = true)
        }
    }

    fun retryAllFailedPosts() {
        val targets = _posts.value.filter { it.status == "FAILED" && it.sourceUrl.isNotBlank() }
        if (targets.isEmpty()) {
            showBanner("Tidak ada unduhan gagal bertautan valid untuk dicoba lagi.")
            return
        }
        ensureAutoRetryObserverStarted()
        val targetIds = targets.map { it.id }.toSet()
        scope.launch {
            autoRetryMutex.withLock { targetIds.forEach { autoRetryAttempts.remove(it) } }
            stateMutex.withLock {
                val updated = _posts.value.map { post ->
                    if (post.id in targetIds) post.copy(status = "QUEUED", error = null) else post
                }
                _posts.value = updated
                bridge.savePosts(updated)
            }
            showBanner("Mengantrekan ulang ${targets.size} unduhan yang gagal…")
            targets.chunked(2).forEach { batch ->
                coroutineScope {
                    batch.map { post ->
                        async { downloadSingleUrl(post.sourceUrl, existingPostId = post.id, isManual = true) }
                    }.awaitAll()
                }
            }
        }
    }

    fun deletePostHistory(post: SharedPost) {
        scope.launch {
            stateMutex.withLock {
                val list = _posts.value.filterNot { it.id == post.id }
                _posts.value = list
                bridge.savePosts(list)
            }
        }
    }

    private suspend fun downloadSingleUrl(
        rawUrl: String,
        existingPostId: Long? = null,
        isManual: Boolean,
    ) {
        val s = _settings.value
        val canonInputUrl = MediaUrlUtil.canonicalizePostUrl(rawUrl).ifBlank { rawUrl.trim() }
        val isTw = SharedTwitterResolver.isTwitterUrl(canonInputUrl)
        val isIg = SharedInstagramResolver.isInstagramUrl(canonInputUrl)
        val isExt = !isTw && !isIg && SharedDirectVideoResolver.isSupportedUrl(canonInputUrl)
        val platform = when {
            isIg -> Platform.INSTAGRAM.name
            isTw -> Platform.TWITTER.name
            isExt -> SharedDirectVideoResolver.PLATFORM_NAME
            else -> Platform.TIKTOK.name
        }

        if (existingPostId == null) {
            val inputKey = MediaUrlUtil.extractCanonicalPostKey(canonInputUrl, platform)
            val dup = _posts.value.firstOrNull { p ->
                val pKey = MediaUrlUtil.extractCanonicalPostKey(p.sourceUrl, p.platform)
                val sameUrl = MediaUrlUtil.canonicalizePostUrl(p.sourceUrl) == canonInputUrl
                val sameKey = inputKey != null && pKey != null && inputKey == pKey
                (sameUrl || sameKey) && (p.status == "DOWNLOADING" || p.status == "QUEUED" || p.status == "DONE")
            }
            if (dup != null) {
                showBanner(
                    if (dup.status == "DONE") "Postingan ini sudah tersimpan di Pustaka."
                    else "Unduhan ini sudah berjalan di antrean.",
                )
                return
            }
        }

        val initialPost = if (existingPostId != null) {
            _posts.value.firstOrNull { it.id == existingPostId }?.copy(status = "DOWNLOADING", error = null)
        } else null

        val workingId = initialPost?.id ?: upsertPost(
            SharedPost(
                postId = "pending_${TimeUtil.currentTimeMillis()}_${canonInputUrl.hashCode()}",
                platform = platform,
                sourceUrl = canonInputUrl,
                status = "DOWNLOADING",
                caption = "Mengambil info media...",
                isManual = isManual,
            ),
        )

        try {
            val resolvedRaw: ResolvedMedia = when {
                isIg -> SharedInstagramResolver.resolve(canonInputUrl, s.instagramSession)
                isTw -> SharedTwitterResolver.resolve(canonInputUrl, s.twitterSession)
                isExt -> SharedDirectVideoResolver.resolve(canonInputUrl, s.quality)
                else -> SharedTiktokResolver.resolve(canonInputUrl, s.relayUrl, s.tiktokCookie)
            }
            val resolved = resolvedRaw.copy(mediaUrls = MediaUrlUtil.dedupeMediaUrls(resolvedRaw.mediaUrls))

            val isStory = canonInputUrl.contains("/story/", ignoreCase = true) ||
                canonInputUrl.contains("/stories/", ignoreCase = true) ||
                resolved.via.startsWith("story", ignoreCase = true)
            val prefixKey = when (platform) {
                Platform.INSTAGRAM.name -> if (isStory) "ig_story_${resolved.postId}" else "ig_${resolved.postId}"
                Platform.TWITTER.name -> "tw_${resolved.postId}"
                SharedDirectVideoResolver.PLATFORM_NAME -> "ext_${resolved.postId}"
                else -> resolved.postId
            }

            val existingDone = _posts.value.firstOrNull {
                it.id != workingId && it.postId == prefixKey && it.status == "DONE"
            }
            if (existingDone != null && existingPostId == null) {
                stateMutex.withLock {
                    val list = _posts.value.filterNot { it.id == workingId }
                    _posts.value = list
                    bridge.savePosts(list)
                }
                showBanner("Postingan ini sudah tersimpan di Pustaka.")
                return
            }

            updatePostById(workingId) {
                it.copy(
                    postId = prefixKey,
                    author = resolved.author,
                    caption = resolved.caption,
                    isStory = isStory,
                    type = if (isStory) "STORY" else if (resolved.extension == "jpg") "PHOTO" else "VIDEO",
                )
            }

            val savedPaths = saveResolvedMediaFiles(
                postKey = prefixKey,
                platform = platform,
                author = resolved.author,
                isStory = isStory,
                resolved = resolved,
                sourceUrl = canonInputUrl,
            )

            updatePostById(workingId) {
                it.copy(
                    status = "DONE",
                    downloadedAt = TimeUtil.currentTimeMillis(),
                    filePaths = savedPaths.joinToString("\n"),
                    error = null,
                )
            }
            refreshLibrary()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            updatePostById(workingId) {
                it.copy(status = "FAILED", error = t.message ?: "Gagal mengunduh media.")
            }
        } finally {
            _downloadProgress.value = _downloadProgress.value - "post_$workingId"
        }
    }

    private suspend fun saveResolvedMediaFiles(
        postKey: String,
        platform: String,
        author: String,
        isStory: Boolean,
        resolved: ResolvedMedia,
        sourceUrl: String = "",
    ): List<String> {
        val s = _settings.value
        val type = if (isStory) "STORY" else "POST"
        val folder = if (isStory) StorageNaming.STORY_DIR else StorageNaming.POST_DIR
        val headers = buildMap {
            put("User-Agent", resolved.userAgent?.takeIf { it.isNotBlank() } ?: KtorHttp.UA_WEB)
            when (platform) {
                Platform.INSTAGRAM.name -> {
                    put("Referer", "https://www.instagram.com/")
                }
                Platform.TWITTER.name -> put("Referer", "https://x.com/")
                SharedDirectVideoResolver.PLATFORM_NAME -> {
                    val host = TextCodec.urlHostLower(sourceUrl)
                    if (host.isNotBlank()) put("Referer", "https://$host/")
                    if (!resolved.mediaCookies.isNullOrBlank()) put("Cookie", resolved.mediaCookies)
                }
                else -> {
                    put("Referer", "https://www.tiktok.com/")
                    if (!resolved.mediaCookies.isNullOrBlank()) put("Cookie", resolved.mediaCookies)
                }
            }
        }

        val paths = mutableListOf<String>()
        val total = resolved.mediaUrls.size
        resolved.mediaUrls.forEachIndexed { idx, mediaUrl ->
            val guessedExt = inferExtensionFromUrl(mediaUrl, resolved.extension)
            val fname = StorageNaming.buildFileName(
                platform = platform,
                type = type,
                handle = author,
                ext = guessedExt,
                index = if (total > 1) idx + 1 else null,
                caption = resolved.caption,
            )
            val savedPath = bridge.downloadToFile(mediaUrl, folder, fname, headers).getOrThrow()
            paths.add(savedPath)
            if (s.autoSaveToPhotos && (guessedExt == "mp4" || guessedExt == "jpg" || guessedExt == "jpeg" || guessedExt == "png")) {
                bridge.saveToSystemGallery(
                    SharedMediaFile(
                        id = savedPath,
                        name = fname,
                        path = savedPath,
                        relativeDir = folder,
                        sizeBytes = 0L,
                        dateModifiedSec = TimeUtil.currentTimeMillis() / 1000L,
                        mime = StorageNaming.mimeFor(guessedExt),
                        kind = if (isStory) "STORY" else "POSTINGAN",
                    ),
                )
            }
        }

        val wantAudio = if (resolved.extension == "jpg") s.includeAudioOnPhoto else s.includeAudioOnVideo
        val audioUrl = resolved.audioUrl
        if (wantAudio && !audioUrl.isNullOrBlank()) {
            val aExt = inferExtensionFromUrl(audioUrl, "mp3")
            val aName = StorageNaming.buildFileName(
                platform,
                type,
                author,
                ext = aExt,
                suffix = "audio",
                caption = resolved.caption,
            )
            bridge.downloadToFile(audioUrl, folder, aName, headers).onSuccess { paths.add(it) }
        }
        return paths
    }

    private fun inferExtensionFromUrl(url: String, fallback: String): String {
        val clean = url.substringBefore('?').lowercase()
        val query = url.substringAfter('?', "").lowercase()
        return when {
            clean.endsWith(".mp4") -> "mp4"
            query.contains("dst-jpg") || clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "jpg"
            query.contains("dst-png") || clean.endsWith(".png") -> "png"
            query.contains("dst-webp") || clean.endsWith(".webp") -> "webp"
            clean.endsWith(".heic") -> if (fallback.lowercase() in setOf("jpg", "png", "webp")) fallback.lowercase() else "heic"
            clean.endsWith(".mp3") -> "mp3"
            clean.endsWith(".m4a") -> "m4a"
            else -> fallback
        }
    }

    private suspend fun resolveForPlatform(platform: String, sourceUrl: String): ResolvedMedia {
        val s = _settings.value
        return when (platform.uppercase()) {
            Platform.INSTAGRAM.name -> SharedInstagramResolver.resolve(sourceUrl, s.instagramSession)
            Platform.TWITTER.name -> SharedTwitterResolver.resolve(sourceUrl, s.twitterSession)
            else -> SharedTiktokResolver.resolve(sourceUrl, s.relayUrl, s.tiktokCookie)
        }
    }

    private suspend fun savePostRefIfNeeded(
        accountId: Long,
        platform: String,
        handle: String,
        ref: PostRef,
        key: String,
        sourceUrl: String,
    ): Boolean {
        val id = upsertPost(
            SharedPost(
                postId = key,
                accountId = accountId,
                author = handle,
                caption = ref.caption,
                remoteCreatedAt = ref.createdAt,
                sourceUrl = sourceUrl,
                platform = platform,
                isStory = ref.isStory,
                type = if (ref.isStory) "STORY" else if (ref.isPhoto) "PHOTO" else "VIDEO",
                status = "DOWNLOADING",
            ),
        )
        return runCatching {
            val directResolved = if (ref.mediaUrls.isNotEmpty()) {
                ResolvedMedia(
                    postId = ref.id,
                    author = handle,
                    caption = ref.caption,
                    mediaUrls = MediaUrlUtil.dedupeMediaUrls(ref.mediaUrls),
                    audioUrl = ref.audioUrl,
                    extension = if (ref.isPhoto) "jpg" else "mp4",
                    mediaCookies = ref.mediaCookies,
                )
            } else null

            val resolvedAndPaths: Pair<ResolvedMedia, List<String>> = if (directResolved != null) {
                runCatching {
                    directResolved to saveResolvedMediaFiles(key, platform, handle, ref.isStory, directResolved)
                }.getOrElse {
                    val fb = resolveForPlatform(platform, sourceUrl).let {
                        it.copy(mediaUrls = MediaUrlUtil.dedupeMediaUrls(it.mediaUrls))
                    }
                    fb to saveResolvedMediaFiles(key, platform, handle, ref.isStory, fb)
                }
            } else {
                val fb = resolveForPlatform(platform, sourceUrl).let {
                    it.copy(mediaUrls = MediaUrlUtil.dedupeMediaUrls(it.mediaUrls))
                }
                fb to saveResolvedMediaFiles(key, platform, handle, ref.isStory, fb)
            }

            val (usedResolved, paths) = resolvedAndPaths
            updatePostById(id) {
                it.copy(
                    author = usedResolved.author.ifBlank { handle },
                    caption = usedResolved.caption.ifBlank { ref.caption },
                    status = "DONE",
                    downloadedAt = TimeUtil.currentTimeMillis(),
                    filePaths = paths.joinToString("\n"),
                    error = null,
                )
            }
            true
        }.onFailure { err ->
            updatePostById(id) { it.copy(status = "FAILED", error = err.message) }
        }.getOrDefault(false)
    }

    private fun postStorageKey(platform: Platform, ref: PostRef): String = when (platform) {
        Platform.INSTAGRAM -> if (ref.isStory) "ig_story_${ref.id.removePrefix("story_")}" else "ig_${ref.id}"
        Platform.TWITTER -> "tw_${ref.id}"
        else -> if (ref.isStory) "tt_story_${ref.id}" else ref.id
    }

    private fun postCanonicalSourceUrl(platform: Platform, handle: String, ref: PostRef): String = when (platform) {
        Platform.INSTAGRAM -> if (ref.isStory) {
            "https://www.instagram.com/stories/$handle/${ref.id.removePrefix("story_")}/"
        } else {
            "https://www.instagram.com/p/${ref.id}/"
        }
        Platform.TWITTER -> "https://x.com/$handle/status/${ref.id}"
        else -> if (ref.isStory) {
            "https://www.tiktok.com/@$handle/story/${ref.id}"
        } else {
            "https://www.tiktok.com/@$handle/video/${ref.id}"
        }
    }

    fun startBulkArchive(platform: Platform, rawHandle: String, accountId: Long = 0L) {
        if (!SharedPlatformApi.supportsBulkArchive(platform)) {
            showBanner("Unduh semua postingan hanya mendukung TikTok, X, dan Instagram.")
            return
        }
        val cleanHandle = rawHandle.removePrefix("@").trim()
        if (cleanHandle.isBlank()) return
        val platName = platform.name
        val platShort = SharedPlatformApi.bulkPlatformShortName(platform)
        if (bulkArchiveJob?.isActive == true) {
            val active = _bulkArchiveState.value
            val activeLabel = active?.let { SharedPlatformApi.bulkPlatformShortName(it.platform) } ?: platShort
            showBanner("Arsip semua postingan $activeLabel untuk @${active?.handle ?: cleanHandle} masih berjalan.")
            return
        }
        val matchedAccountId = if (accountId > 0L) accountId else {
            _accounts.value.firstOrNull {
                it.platform.equals(platName, ignoreCase = true) &&
                    it.handle.equals(cleanHandle, ignoreCase = true)
            }?.id ?: 0L
        }
        bulkArchiveCancelRequested = false
        bulkArchiveJob = scope.launch {
            val doneRows = _posts.value.filter { it.status == "DONE" && it.filePaths.isNotBlank() }
            val existingPostIds = doneRows.mapTo(HashSet()) { it.postId }
            val existingCanonKeys = doneRows.mapNotNullTo(HashSet()) {
                MediaUrlUtil.extractCanonicalPostKey(it.sourceUrl, it.platform)
            }
            var pages = 0
            var discovered = 0
            var downloaded = 0
            var skipped = 0
            var failed = 0
            _bulkArchiveState.value = SharedBulkArchiveState(
                platform = platName,
                handle = cleanHandle,
                running = true,
                message = "Memindai postingan $platShort @$cleanHandle…",
            )
            runCatching {
                val s = _settings.value
                val summary = SharedPlatformApi.allMediaPostsPaged(
                    platform = platform,
                    handle = cleanHandle,
                    tiktokCookie = s.tiktokCookie,
                    twitterCookie = s.twitterSession,
                    instagramCookie = s.instagramSession,
                    relayUrl = s.relayUrl,
                    shouldStop = { bulkArchiveCancelRequested },
                ) { pageIndex, page ->
                    pages = pageIndex
                    discovered += page.posts.size
                    _bulkArchiveState.value = SharedBulkArchiveState(
                        platform = platName,
                        handle = cleanHandle,
                        running = true,
                        pagesScanned = pages,
                        discovered = discovered,
                        downloaded = downloaded,
                        skipped = skipped,
                        failed = failed,
                        message = "Halaman $pages · Mengunduh media…",
                    )
                    for (ref in page.posts) {
                        if (bulkArchiveCancelRequested) break
                        val key = postStorageKey(platform, ref)
                        val sourceUrl = postCanonicalSourceUrl(platform, cleanHandle, ref)
                        val canonKey = MediaUrlUtil.extractCanonicalPostKey(sourceUrl, platName)
                        if (key in existingPostIds || (canonKey != null && canonKey in existingCanonKeys)) {
                            skipped++
                            continue
                        }
                        val ok = savePostRefIfNeeded(
                            accountId = matchedAccountId,
                            platform = platName,
                            handle = cleanHandle,
                            ref = ref,
                            key = key,
                            sourceUrl = sourceUrl,
                        )
                        if (ok) {
                            downloaded++
                            existingPostIds.add(key)
                            if (canonKey != null) existingCanonKeys.add(canonKey)
                            if (downloaded % 4 == 0) refreshLibrary()
                        } else {
                            failed++
                        }
                        _bulkArchiveState.value = SharedBulkArchiveState(
                            platform = platName,
                            handle = cleanHandle,
                            running = true,
                            pagesScanned = pages,
                            discovered = discovered,
                            downloaded = downloaded,
                            skipped = skipped,
                            failed = failed,
                            message = ref.caption.ifBlank { "@$cleanHandle" }.take(60),
                        )
                    }
                }
                refreshLibrary()
                val stopped = bulkArchiveCancelRequested
                val endMsg = when {
                    stopped -> "Dihentikan: $downloaded diunduh, $skipped sudah ada"
                    summary.partialError != null -> "${summary.partialError} ($downloaded diunduh)"
                    else -> "Selesai: $downloaded diunduh, $skipped sudah ada"
                }
                _bulkArchiveState.value = SharedBulkArchiveState(
                    platform = platName,
                    handle = cleanHandle,
                    running = false,
                    pagesScanned = pages,
                    discovered = discovered,
                    downloaded = downloaded,
                    skipped = skipped,
                    failed = failed,
                    message = endMsg,
                )
                bridge.notify("Arsip $platShort @$cleanHandle", endMsg)
            }.onFailure { err ->
                if (err is CancellationException) return@onFailure
                val msg = err.message ?: "Gagal mengunduh semua postingan $platShort."
                _bulkArchiveState.value = SharedBulkArchiveState(
                    platform = platName,
                    handle = cleanHandle,
                    running = false,
                    pagesScanned = pages,
                    discovered = discovered,
                    downloaded = downloaded,
                    skipped = skipped,
                    failed = failed,
                    message = msg,
                    error = msg,
                )
                showBanner(msg)
            }
        }
    }

    fun cancelBulkArchive() {
        bulkArchiveCancelRequested = true
    }

    fun dismissBulkBanner() {
        if (_bulkArchiveState.value?.running != true) {
            _bulkArchiveState.value = null
        }
    }

    suspend fun checkAccountPostsNow(account: SharedAccount): Int {
        val s = _settings.value
        val refs: List<PostRef> = when (account.platform.uppercase()) {
            Platform.TIKTOK.name -> SharedPlatformApi.tiktokRecentPosts(account.handle, 12, s.tiktokCookie)
            Platform.TWITTER.name -> SharedPlatformApi.twitterRecentPosts(account.handle, 12, s.twitterSession)
            Platform.INSTAGRAM.name -> SharedPlatformApi.instagramRecentPosts(account.handle, 15, s.instagramSession)
            else -> emptyList()
        }
        if (refs.isEmpty()) return 0

        val existingKeys = _posts.value.map { it.postId }.toSet()
        var newlySaved = 0
        for (ref in refs) {
            val key = when (account.platform.uppercase()) {
                Platform.INSTAGRAM.name -> if (ref.isStory) "ig_story_${ref.id}" else "ig_${ref.id}"
                Platform.TWITTER.name -> "tw_${ref.id}"
                else -> ref.id
            }
            if (key in existingKeys) continue

            val sourceUrl = when (account.platform.uppercase()) {
                Platform.INSTAGRAM.name -> if (ref.isStory) {
                    "https://www.instagram.com/stories/${account.handle}/${ref.id.removePrefix("story_")}/"
                } else {
                    "https://www.instagram.com/p/${ref.id}/"
                }
                Platform.TWITTER.name -> "https://x.com/${account.handle}/status/${ref.id}"
                else -> "https://www.tiktok.com/@${account.handle}/video/${ref.id}"
            }

            if (savePostRefIfNeeded(account.id, account.platform, account.handle, ref, key, sourceUrl)) {
                newlySaved++
            }
        }
        if (newlySaved > 0) {
            bridge.notify(
                "Konten Baru @${account.handle}",
                "$newlySaved postingan/story berhasil disimpan.",
            )
            refreshLibrary()
        }
        return newlySaved
    }

    suspend fun watchPostsOnce() {
        val watched = _accounts.value.filter { it.watchPosts }
        for (acc in watched) {
            runCatching { checkAccountPostsNow(acc) }
            delay(500L)
        }
    }

    // ---------- Live Polling & Recording ----------
    suspend fun pollLiveOnce(): Boolean {
        val s = _settings.value
        val inSchedule = ScheduleWindow.inWindow(s.scheduleEnabled, s.scheduleStartMinutes, s.scheduleEndMinutes)
        val targets = _accounts.value.filter { it.recordLive || it.notifyOnly }
        val newLiveMap = LinkedHashMap<Long, ActiveLiveInfo>()
        var anyRecorded = false

        for (acc in targets) {
            val status = runCatching {
                when (acc.platform.uppercase()) {
                    Platform.TIKTOK.name -> SharedPlatformApi.tiktokLive(acc.handle, s.tiktokCookie)
                    Platform.INSTAGRAM.name -> SharedPlatformApi.instagramLive(acc.handle, s.instagramSession)
                    Platform.SHOWROOM.name -> SharedPlatformApi.showroomLive(acc.handle)
                    Platform.IDN.name -> SharedPlatformApi.idnLive(acc.handle)
                    else -> null
                }
            }.getOrNull() ?: continue

            if (!status.avatarUrl.isNullOrBlank() && SharedPlatformApi.isAvatarUrlExpiredOrBlank(acc.avatarUrl)) {
                updateAccount(acc.copy(avatarUrl = status.avatarUrl))
            }

            if (status.live) {
                val hasUrl = !status.streamUrl.isNullOrBlank()
                val isRec = activeRecordJobs[acc.id]?.isActive == true
                newLiveMap[acc.id] = ActiveLiveInfo(
                    accountId = acc.id,
                    handle = acc.handle,
                    platform = acc.platform,
                    title = status.title,
                    viewers = status.viewers,
                    bytesWritten = _activeRecordBytes.value[acc.id] ?: 0L,
                    isRecording = isRec,
                )
                updateAccount(acc.copy(lastLiveAt = TimeUtil.currentTimeMillis()))

                val shouldAutoRecord = acc.recordLive && !acc.notifyOnly && inSchedule
                if (shouldAutoRecord && hasUrl && !isRec) {
                    startRecordingFor(acc, status.streamUrl!!, status.title.orEmpty())
                    anyRecorded = true
                } else if (!shouldAutoRecord || !hasUrl) {
                    bridge.notify(
                        "${acc.displayName} sedang LIVE",
                        if (shouldAutoRecord && !hasUrl) {
                            "Live audio/terproteksi terdeteksi; menunggu URL stream (cek Session ID bila privat)"
                        } else {
                            status.title ?: "Siaran langsung dimulai"
                        },
                    )
                }
            }
        }
        _liveNow.value = newLiveMap
        return anyRecorded || newLiveMap.isNotEmpty()
    }

    fun startManualRecord(account: SharedAccount) {
        scope.launch {
            val s = _settings.value
            val status = runCatching {
                when (account.platform.uppercase()) {
                    Platform.TIKTOK.name -> SharedPlatformApi.tiktokLive(account.handle, s.tiktokCookie)
                    Platform.INSTAGRAM.name -> SharedPlatformApi.instagramLive(account.handle, s.instagramSession)
                    Platform.SHOWROOM.name -> SharedPlatformApi.showroomLive(account.handle)
                    Platform.IDN.name -> SharedPlatformApi.idnLive(account.handle)
                    else -> null
                }
            }.getOrNull()
            if (status == null || !status.live) {
                showBanner("@${account.handle} sedang tidak live.")
                return@launch
            }
            if (status.streamUrl.isNullOrBlank()) {
                showBanner("@${account.handle} sedang live, namun stream audio/privat belum tersedia untuk direkam.")
                return@launch
            }
            startRecordingFor(account, status.streamUrl!!, status.title.orEmpty())
        }
    }

    fun stopRecording(accountId: Long) {
        activeRecorderStopFlags[accountId] = true
    }

    private fun stopAllActiveRecordings() {
        activeRecorderStopFlags.keys.toList().forEach { activeRecorderStopFlags[it] = true }
    }

    private suspend fun startRecordingFor(account: SharedAccount, initialUrl: String, title: String) {
        if (activeRecordJobs[account.id]?.isActive == true) return
        val s = _settings.value
        val now = TimeUtil.currentTimeMillis()
        val baseFileName = StorageNaming.buildFileName(account.platform, "LIVE", account.handle, now, "mp4")
            .substringBeforeLast('.')

        val recId = upsertRecording(
            SharedRecording(
                accountId = account.id,
                platform = account.platform,
                title = title,
                startedAt = now,
                status = "RECORDING",
            ),
        )
        activeRecorderStopFlags[account.id] = false
        if (s.keepAwakeOnLive) bridge.setKeepScreenAwake(true)
        bridge.notify("Merekam Live ${account.displayName}", "Platform: ${account.platform}")

        val job = scope.launch {
            try {
                val cookie = when (account.platform.uppercase()) {
                    Platform.INSTAGRAM.name -> s.instagramSession
                    Platform.TIKTOK.name -> s.tiktokCookie
                    else -> null
                }
                val res = bridge.recordLiveStream(
                    platform = account.platform,
                    handle = account.handle,
                    initialStreamUrl = initialUrl,
                    quality = s.quality,
                    sessionCookie = cookie,
                    minFreeBytes = s.minFreeMb * 1024L * 1024L,
                    targetBaseName = baseFileName,
                    shouldStop = { activeRecorderStopFlags[account.id] == true },
                    onProgress = { bytes ->
                        _activeRecordBytes.value = _activeRecordBytes.value + (account.id to bytes)
                    },
                    refreshUrl = {
                        when (account.platform.uppercase()) {
                            Platform.TIKTOK.name -> SharedPlatformApi.tiktokLive(account.handle, _settings.value.tiktokCookie).streamUrl
                            Platform.INSTAGRAM.name -> SharedPlatformApi.instagramLive(account.handle, _settings.value.instagramSession).streamUrl
                            Platform.SHOWROOM.name -> SharedPlatformApi.showroomLive(account.handle).streamUrl
                            Platform.IDN.name -> SharedPlatformApi.idnLive(account.handle).streamUrl
                            else -> null
                        }
                    },
                )
                updateRecordingById(recId) {
                    it.copy(
                        endedAt = TimeUtil.currentTimeMillis(),
                        filePath = res.finalPath,
                        sizeBytes = res.sizeBytes,
                        status = if (res.success) "DONE" else "FAILED",
                        error = res.error,
                    )
                }
                if (res.success && _settings.value.autoSaveToPhotos && res.finalPath.endsWith(".mp4", true)) {
                    val savedName = res.finalPath.substringAfterLast('/')
                    bridge.saveToSystemGallery(
                        SharedMediaFile(
                            id = res.finalPath,
                            name = savedName,
                            path = res.finalPath,
                            relativeDir = StorageNaming.REC_DIR,
                            sizeBytes = res.sizeBytes,
                            dateModifiedSec = TimeUtil.currentTimeMillis() / 1000L,
                            mime = "video/mp4",
                            kind = "LIVE",
                        ),
                    )
                }
                refreshLibrary()
            } finally {
                activeRecordJobs.remove(account.id)
                activeRecorderStopFlags.remove(account.id)
                _activeRecordBytes.value = _activeRecordBytes.value - account.id
                if (activeRecordJobs.isEmpty()) bridge.setKeepScreenAwake(false)
            }
        }
        activeRecordJobs[account.id] = job
    }

    // ---------- Updates ----------
    fun checkForUpdates(manual: Boolean = true) {
        scope.launch {
            if (manual) _updateState.value = SharedUpdateState.Checking
            val s = _settings.value
            val repo = s.updateSource.ifBlank { "G1ts-3/RaKeepsake" }
            val now = TimeUtil.currentTimeMillis()
            runCatching {
                val out = AppReleaseParser.fetchLatestRelease(repo, bridge.assetExtension)
                updateSettings { it.copy(lastUpdateCheckAt = now) }
                when (out) {
                    null, is ReleaseFetchOutcome.NoReleaseYet -> {
                        _updateState.value = if (manual) SharedUpdateState.UpToDate("Belum ada rilis pembaruan tersedia.") else SharedUpdateState.Idle
                    }
                    is ReleaseFetchOutcome.MissingAsset -> {
                        _updateState.value = if (manual) {
                            SharedUpdateState.UpToDate("Rilis ${out.tagName} belum menyertakan berkas ${bridge.assetExtension}.")
                        } else SharedUpdateState.Idle
                    }
                    is ReleaseFetchOutcome.Found -> {
                        if (AppReleaseParser.isRemoteNewer(out.info, bridge.appVersionCode, bridge.appVersionName)) {
                            _updateState.value = SharedUpdateState.Available(out.info)
                        } else {
                            _updateState.value = if (manual) SharedUpdateState.UpToDate("Aplikasi sudah versi terbaru (v${bridge.appVersionName}).") else SharedUpdateState.Idle
                        }
                    }
                }
            }.onFailure { err ->
                if (manual) _updateState.value = SharedUpdateState.Error(err.message ?: "Gagal memeriksa pembaruan.")
            }
        }
    }

    // ---------- Persistence helpers ----------
    private suspend fun upsertPost(post: SharedPost): Long = stateMutex.withLock {
        val list = _posts.value.toMutableList()
        val nextId = if (post.id > 0L) post.id else ((list.maxOfOrNull { it.id } ?: 0L) + 1L)
        val existingIdx = list.indexOfFirst { it.postId == post.postId }
        val entry = if (existingIdx >= 0) {
            val keptId = list[existingIdx].id
            post.copy(id = keptId).also { list[existingIdx] = it }
        } else {
            post.copy(id = nextId).also { list.add(0, it) }
        }
        _posts.value = list
        bridge.savePosts(list)
        return entry.id
    }

    private suspend fun updatePost(post: SharedPost) = stateMutex.withLock {
        val list = _posts.value.map { if (it.id == post.id) post else it }
        _posts.value = list
        bridge.savePosts(list)
    }

    private suspend fun updatePostById(id: Long, block: (SharedPost) -> SharedPost) = stateMutex.withLock {
        val list = _posts.value.map { if (it.id == id) block(it) else it }
        _posts.value = list
        bridge.savePosts(list)
    }

    private suspend fun upsertRecording(rec: SharedRecording): Long = stateMutex.withLock {
        val list = _recordings.value.toMutableList()
        val id = (list.maxOfOrNull { it.id } ?: 0L) + 1L
        val item = rec.copy(id = id)
        list.add(0, item)
        _recordings.value = list
        bridge.saveRecordings(list)
        return id
    }

    private suspend fun updateRecordingById(id: Long, block: (SharedRecording) -> SharedRecording) = stateMutex.withLock {
        val list = _recordings.value.map { if (it.id == id) block(it) else it }
        _recordings.value = list
        bridge.saveRecordings(list)
    }
}
