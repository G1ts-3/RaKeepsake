package id.rakeepsake.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import id.rakeepsake.data.Account
import id.rakeepsake.data.AppContainer
import id.rakeepsake.data.Platform
import id.rakeepsake.data.Post
import id.rakeepsake.net.InstagramResolver
import id.rakeepsake.net.TiktokResolver
import id.rakeepsake.net.TwitterResolver
import id.rakeepsake.shared.net.SharedPlatformApi
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.util.MediaType
import id.rakeepsake.util.Storage
import id.rakeepsake.work.DownloadProgress
import id.rakeepsake.work.DownloadProgressHolder
import id.rakeepsake.work.MediaBulkProgressHolder
import id.rakeepsake.work.MediaBulkState
import id.rakeepsake.work.PlatformArchiveWorker
import id.rakeepsake.work.PostWatchWorker
import id.rakeepsake.work.YoutubeDownloadScheduler
import id.rakeepsake.work.YoutubeUrlHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ======================= POSTINGAN (tab 0) =======================

@Composable
fun PostScreen(
    container: AppContainer,
    modifier: Modifier,
    pendingLink: String?,
    onLinkConsumed: () -> Unit,
    snackbarHostState: SnackbarHostState? = null,
    bottomNavPadding: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    var link by rememberSaveable { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    val settings by container.settingsFlow.collectAsState()
    val audioOnly = settings.audioOnly
    val igSessionWarning by id.rakeepsake.monitor.LiveStateHolder.igSessionWarning.collectAsState()
    var postFilter by rememberSaveable { mutableStateOf("Semua") }
    var showHeaderMenu by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var confirmBulkArchiveTarget by remember { mutableStateOf<Pair<Platform, String>?>(null) }
    var clipboardSuggestion by remember { mutableStateOf<String?>(null) }
    var pendingPostDeleteId by remember { mutableStateOf<Long?>(null) }
    val deletePostLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        val postIdPending = pendingPostDeleteId
        pendingPostDeleteId = null
        if (result.resultCode == android.app.Activity.RESULT_OK && postIdPending != null) {
            scope.launch(Dispatchers.IO) {
                Storage.pruneRaKeepsakeEmptyDirs(context)
                container.syncDeletedPostsWithStorage()
                container.db.posts().markDeleted(postIdPending)
                container.refreshLibrary()
            }
            Toast.makeText(context, "Berkas berhasil dihapus dari penyimpanan", Toast.LENGTH_SHORT).show()
        }
    }

    if (pendingLink != null && link.isBlank()) {
        val profileTarget = SharedPlatformApi.detectBulkProfileTarget(pendingLink)
        if (profileTarget != null) {
            confirmBulkArchiveTarget = profileTarget
        } else {
            link = pendingLink
        }
        onLinkConsumed()
    }

    // Periksa papan klip setelah frame pertama selesai agar Binder IPC tidak menghambat render tab pertama
    LaunchedEffect(Unit) {
        if (link.isBlank()) {
            delay(150L)
            runCatching {
                val clip = clipboardManager.getText()?.text?.trim()
                if (
                    !clip.isNullOrBlank() && (
                        TiktokResolver.isTiktokUrl(clip) ||
                            TwitterResolver.isTwitterUrl(clip) ||
                            InstagramResolver.isInstagramUrl(clip)
                        )
                ) {
                    clipboardSuggestion = clip
                }
            }
        }
    }

    val posts by container.recentPostsFlow.collectAsState()
    val totalFailedCount by container.failedPostsCountFlow.collectAsState()
    var retryingAll by remember { mutableStateOf(false) }

    fun triggerRetryAllFailed() {
        if (retryingAll) return
        retryingAll = true
        if (postFilter == "Gagal") postFilter = "Semua"
        scope.launch(Dispatchers.IO) {
            val res = PostWatchWorker.retryAllFailedPosts(
                context = container.appContext,
                db = container.db,
                audioOnly = audioOnly,
            )
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                retryingAll = false
                message = when {
                    res.queuedCount > 0 && res.skippedCount > 0 ->
                        "Mengantrekan ulang ${res.queuedCount} unduhan (${res.skippedCount} tautan tidak tersedia)."
                    res.queuedCount > 0 ->
                        "Mengantrekan ulang ${res.queuedCount} unduhan yang gagal…"
                    res.totalFailed > 0 ->
                        "Tautan asli tidak tersimpan pada ${res.totalFailed} item yang gagal."
                    else -> "Tidak ada unduhan gagal untuk dicoba lagi."
                }
            }
        }
    }
    val accounts by container.accountsFlow.collectAsState()
    val (accountById, accountByPlatformHandle, accountByHandle) = remember(accounts) {
        val byId = HashMap<Long, Account>(accounts.size)
        val byPlatHandle = HashMap<String, Account>(accounts.size)
        val byHandle = HashMap<String, Account>(accounts.size)
        for (a in accounts) {
            if (a.id > 0L) byId[a.id] = a
            val h = a.handle.lowercase()
            byPlatHandle.putIfAbsent("${a.platform}_$h", a)
            byHandle.putIfAbsent(h, a)
        }
        Triple(byId, byPlatHandle, byHandle)
    }
    val progressMap by DownloadProgressHolder.progress.collectAsState()
    val batchProgress by DownloadProgressHolder.batch.collectAsState()
    val bulkArchive by MediaBulkProgressHolder.state.collectAsState()
    val activePosts = remember(posts) { posts.filter { it.status == "DOWNLOADING" || it.status == "QUEUED" } }
    val bulkBannerVisible = bulkArchive != null
    val nonBulkActivePosts = remember(activePosts, bulkArchive) {
        val activeBulk = bulkArchive?.takeIf { it.isActive }
        if (activeBulk != null) {
            val platPrefix = when (activeBulk.platform) {
                Platform.TWITTER -> "tw"
                Platform.INSTAGRAM -> "ig"
                else -> "tt"
            }
            val rowPrefix = "${platPrefix}_${activeBulk.handle}_"
            activePosts.filterNot { it.postId.startsWith(rowPrefix, ignoreCase = true) }
        } else activePosts
    }
    val showDownloadBanner = nonBulkActivePosts.isNotEmpty() || (progressMap.isNotEmpty() && bulkArchive?.isActive != true)

    Column(modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.fillMaxWidth()) {
            ScreenHeader(
                title = "Postingan",
                subtitle = "TikTok, X & Instagram · foto & video",
                actionIcon = Icons.Filled.Refresh,
                actionDesc = "Segarkan & cek akun",
                onAction = {
                    message = null
                    scope.launch(Dispatchers.IO) {
                        runCatching { PostWatchWorker.checkAccounts(container.appContext, container) }
                    }
                    Toast.makeText(context, "Memeriksa postingan & story baru...", Toast.LENGTH_SHORT).show()
                },
                secondActionIcon = if (posts.isNotEmpty()) Icons.Filled.MoreVert else null,
                secondActionDesc = "Opsi riwayat",
                onSecondAction = if (posts.isNotEmpty()) { { showHeaderMenu = true } } else null,
            )
            if (showHeaderMenu) {
                Box(Modifier.align(Alignment.TopEnd).padding(top = 56.dp, end = 64.dp)) {
                    DropdownMenu(
                        expanded = true,
                        onDismissRequest = { showHeaderMenu = false },
                        containerColor = Ra.colors.surfaceHigh,
                    ) {
                        if (totalFailedCount > 0) {
                            DropdownMenuItem(
                                text = { Text("Coba Lagi Semua Gagal ($totalFailedCount)", color = Ra.colors.sun) },
                                leadingIcon = { Icon(Icons.Filled.Refresh, null, tint = Ra.colors.sun) },
                                onClick = {
                                    showHeaderMenu = false
                                    triggerRetryAllFailed()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Bersihkan Riwayat Unduhan", color = Ra.colors.danger) },
                            leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Ra.colors.danger) },
                            onClick = {
                                showHeaderMenu = false
                                showClearConfirm = true
                            },
                        )
                    }
                }
            }
        }

        // Banner tempel otomatis dari papan klip
        clipboardSuggestion?.let { clipUrl ->
            if (link.isBlank()) {
                Surface(
                    color = Ra.colors.sunDim,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.ContentPaste, null, tint = Ra.colors.sun, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                TwitterResolver.isTwitterUrl(clipUrl) -> "Tautan X/Twitter terdeteksi di papan klip"
                                InstagramResolver.isInstagramUrl(clipUrl) -> "Tautan Instagram terdeteksi di papan klip"
                                else -> "Tautan TikTok terdeteksi di papan klip"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.text,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(
                            onClick = {
                                link = clipUrl
                                clipboardSuggestion = null
                            },
                            modifier = Modifier.heightIn(min = 42.dp),
                        ) {
                            Text("Tempel", color = Ra.colors.sun, style = MaterialTheme.typography.labelLarge)
                        }
                        IconButton(onClick = { clipboardSuggestion = null }, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.Close, "Tutup saran", tint = Ra.colors.textMuted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        // Kolom tempel + tombol Unduh (Outlined halus saat kosong, Emas penuh saat valid - Audit §4.5 #1)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            "Tempel link TikTok, X, atau IG…",
                            color = Ra.colors.textMuted,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    trailingIcon = {
                        if (link.isNotBlank()) {
                            IconButton(onClick = { link = "" }, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Filled.Close, "Hapus tautan", tint = Ra.colors.textSecondary)
                            }
                        } else {
                            TextButton(
                                onClick = {
                                    val clip = clipboardManager.getText()?.text?.trim()
                                    if (!clip.isNullOrBlank()) {
                                        link = clip
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("Tempel", style = MaterialTheme.typography.labelLarge, color = Ra.colors.sun)
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Ra.colors.text,
                        unfocusedTextColor = Ra.colors.text,
                        focusedBorderColor = Ra.colors.sun,
                        unfocusedBorderColor = Ra.colors.outline,
                        focusedContainerColor = Ra.colors.surfaceAlt,
                        unfocusedContainerColor = Ra.colors.surfaceAlt,
                        cursorColor = Ra.colors.sun,
                    ),
                )

                val hasLink = link.isNotBlank()
                if (hasLink) {
                    Button(
                        onClick = {
                            val isTwitter = TwitterResolver.isTwitterUrl(link)
                            val isInstagram = InstagramResolver.isInstagramUrl(link)
                            val isYoutube = !isTwitter && !isInstagram &&
                                YoutubeUrlHelper.isYoutubeUrl(link)
                            val isExternal = !isTwitter && !isInstagram && !isYoutube &&
                                id.rakeepsake.shared.net.SharedDirectVideoResolver.isSupportedUrl(link)
                            val u = when {
                                isTwitter -> TwitterResolver.extractUrl(link)
                                isInstagram -> InstagramResolver.extractUrl(link)
                                isYoutube -> YoutubeUrlHelper.extractUrl(link)
                                isExternal -> id.rakeepsake.shared.net.SharedDirectVideoResolver.extractUrl(link)
                                else -> TiktokResolver.extractUrl(link)
                            }
                            val isTiktok = !isTwitter && !isInstagram && !isYoutube && !isExternal && TiktokResolver.isTiktokUrl(u)
                            if (!isTwitter && !isInstagram && !isYoutube && !isExternal && !isTiktok) {
                                message = "Tautan ini belum didukung. Tempel tautan TikTok, X/Twitter, atau Instagram."
                                return@Button
                            }
                            val profileTarget = if (isExternal || isYoutube) null else SharedPlatformApi.detectBulkProfileTarget(link)
                            if (profileTarget != null) {
                                confirmBulkArchiveTarget = profileTarget
                                link = ""
                                clipboardSuggestion = null
                                return@Button
                            }
                            if (isYoutube && YoutubeUrlHelper.extractVideoId(u) == null) {
                                message = "Tempel tautan video yang valid."
                                return@Button
                            }
                            if (isExternal && id.rakeepsake.shared.net.SharedDirectVideoResolver.extractVideoKey(u) == null) {
                                message = "Tempel tautan video yang valid."
                                return@Button
                            }
                            if (isTwitter && TwitterResolver.tweetIdFrom(u) == null && !u.contains("t.co/", ignoreCase = true)) {
                                message = "Tempel tautan postingan (/status/...) atau profil akun X/Twitter."
                                return@Button
                            }
                            if (
                                isInstagram &&
                                InstagramResolver.shortcodeFrom(u) == null &&
                                !u.contains("/stories/", ignoreCase = true) &&
                                !u.contains("/share/", ignoreCase = true) &&
                                !u.contains("instagr.am", ignoreCase = true)
                            ) {
                                message = "Tempel tautan postingan, Reels, Story, atau profil Instagram."
                                return@Button
                            }
                            val initAuthor = when {
                                isTwitter -> TwitterResolver.extractAuthorHandle(u) ?: "twitter"
                                isInstagram -> InstagramResolver.extractAuthorHandle(u) ?: "instagram"
                                isYoutube || isExternal -> "video"
                                else -> TiktokResolver.extractAuthorHandle(u) ?: "tiktok"
                            }
                            val initType = when {
                                isYoutube || isExternal -> "VIDEO"
                                !isTwitter && !isInstagram && u.contains("/story/", ignoreCase = true) -> "STORY"
                                isInstagram && u.contains("/stories/", ignoreCase = true) -> "STORY"
                                else -> "VIDEO"
                            }
                            val platformName = when {
                                isTwitter -> Platform.TWITTER.name
                                isInstagram -> Platform.INSTAGRAM.name
                                isYoutube -> YoutubeUrlHelper.PLATFORM_NAME
                                isExternal -> id.rakeepsake.shared.net.SharedDirectVideoResolver.PLATFORM_NAME
                                else -> Platform.TIKTOK.name
                            }
                            val newPostId = when {
                                isTwitter -> "manual_tw_${System.currentTimeMillis()}"
                                isInstagram -> "manual_ig_${System.currentTimeMillis()}"
                                isYoutube -> "manual_yt_${System.currentTimeMillis()}"
                                isExternal -> "manual_ext_${System.currentTimeMillis()}"
                                else -> "manual_${System.currentTimeMillis()}"
                            }
                            val effectiveAudioOnly = audioOnly && !isTwitter && !isExternal
                            val startedLabel = when {
                                isTwitter -> "Unduhan media X/Twitter dimulai."
                                isInstagram && effectiveAudioOnly -> "Unduhan media & audio Instagram dimulai."
                                isInstagram -> "Unduhan media Instagram dimulai."
                                (isYoutube || isExternal) && effectiveAudioOnly -> "Unduhan media & audio dimulai."
                                isYoutube || isExternal -> "Unduhan media dimulai."
                                effectiveAudioOnly -> "Unduhan media & audio dimulai."
                                else -> "Unduhan dimulai."
                            }
                            scope.launch(Dispatchers.IO) {
                                val plan = id.rakeepsake.work.DownloadDeduplicator.prepareManualEnqueue(
                                    context = container.appContext,
                                    db = container.db,
                                    rawCleanUrl = u,
                                    platform = platformName,
                                    newPostId = newPostId,
                                )
                                when (plan) {
                                    is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.AlreadyDone -> {
                                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                                            message = "Postingan ini sudah ada di Pustaka (tidak diunduh ulang)."
                                        }
                                    }
                                    is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.AlreadyInProgress -> {
                                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                                            message = "Postingan ini sedang dalam antrean unduhan."
                                        }
                                    }
                                    is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.EnqueueNew,
                                    is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.ReuseExisting -> {
                                        val targetId = if (plan is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.postId else (plan as id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.EnqueueNew).postId
                                        val cleanUrl = if (plan is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.ReuseExisting) plan.cleanUrl else (plan as id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.EnqueueNew).cleanUrl
                                        if (plan is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.EnqueueNew) {
                                            container.db.posts().insert(
                                                Post(
                                                    postId = targetId,
                                                    type = initType,
                                                    caption = if (isExternal || isYoutube) "" else cleanUrl.take(200),
                                                    author = initAuthor,
                                                    status = "QUEUED",
                                                    sourceUrl = cleanUrl,
                                                ),
                                            )
                                        }
                                        if (isYoutube) {
                                            val wifiOnlySetting = runCatching { container.settings.wifiOnly.first() }.getOrDefault(true)
                                            YoutubeDownloadScheduler.enqueue(
                                                context = container.appContext,
                                                postId = targetId,
                                                url = cleanUrl,
                                                author = initAuthor,
                                                sourceUrl = cleanUrl,
                                                replaceExisting = plan is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                                                requiresUnmetered = wifiOnlySetting,
                                                preferUidtJob = true,
                                            )
                                        } else {
                                            PostWatchWorker.enqueueDownload(
                                                container.appContext,
                                                postId = targetId,
                                                url = cleanUrl,
                                                author = initAuthor,
                                                caption = "",
                                                type = initType,
                                                audioOnly = effectiveAudioOnly,
                                                sourceUrl = cleanUrl,
                                                platform = platformName,
                                                replaceExisting = plan is id.rakeepsake.work.DownloadDeduplicator.EnqueuePlan.ReuseExisting,
                                                requiresUnmetered = runCatching { container.settings.wifiOnly.first() }.getOrDefault(true),
                                            )
                                        }
                                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                                            message = startedLabel
                                        }
                                    }
                                }
                            }
                            link = ""
                            clipboardSuggestion = null
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Ra.colors.sun,
                            contentColor = Ra.colors.onSun,
                        ),
                        modifier = Modifier.height(54.dp),
                    ) { Text("Unduh", style = MaterialTheme.typography.labelLarge) }
                } else {
                    OutlinedButton(
                        enabled = false,
                        onClick = {},
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Ra.colors.outline.copy(alpha = 0.6f)),
                        modifier = Modifier.height(54.dp),
                    ) {
                        Text("Unduh", style = MaterialTheme.typography.labelLarge, color = Ra.colors.textMuted)
                    }
                }
            }

            message?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = Ra.colors.sun)
            }

            if (igSessionWarning != null && settings.instagramSession.isNotBlank()) {
                DismissibleNoticeBanner(
                    text = igSessionWarning!!,
                    accentColor = Ra.colors.danger,
                    onDismiss = {
                        val curSession = settings.instagramSession
                        id.rakeepsake.monitor.LiveStateHolder.dismissIgSessionWarning(curSession)
                        id.rakeepsake.work.Notifier.cancel(container.appContext, 998)
                        scope.launch {
                            container.settings.setDismissedIgWarningDigest(
                                id.rakeepsake.monitor.LiveStateHolder.sessionDigest(curSession),
                            )
                        }
                    },
                )
            }
        }

        // Filter chips & Riwayat
        val (storyCount, feedCount) = remember(posts) {
            posts.count { it.type == "STORY" } to posts.count { it.type != "STORY" }
        }
        val filteredPosts = remember(posts, postFilter) {
            when (postFilter) {
                "Gagal" -> posts.filter { it.status == "FAILED" }
                "Story" -> posts.filter { it.type == "STORY" }
                "Postingan" -> posts.filter { it.type != "STORY" }
                else -> posts
            }
        }

        val postListState = rememberLazyListState()
        val extraNavPx = with(androidx.compose.ui.platform.LocalDensity.current) { bottomNavPadding.roundToPx() }
        val topPostId = filteredPosts.firstOrNull()?.id
        var lastTopPostId by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(topPostId) {
            if (lastTopPostId != null && topPostId != null && topPostId != lastTopPostId) {
                postListState.scrollToItem(0)
            }
            lastTopPostId = topPostId
        }
        ScrollCollapsibleBody(
            canCollapse = { hdrPx ->
                (filteredPosts.isNotEmpty() || showDownloadBanner || bulkBannerVisible) && postListState.hasRealOverflow(hdrPx, extraNavPx)
            },
            resetKey = listOf(postFilter, posts.size),
            onAutoResetScroll = {
                if (postListState.firstVisibleItemIndex > 0 || postListState.firstVisibleItemScrollOffset > 0) {
                    postListState.animateScrollToItem(0)
                }
            },
            modifier = Modifier.weight(1f),
            header = {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Download Audio juga",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Ra.colors.textSecondary,
                            )
                            Text(
                                "Simpan berkas audio (.m4a) selain video/foto",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                color = Ra.colors.textMuted,
                            )
                        }
                        RaToggle(checked = audioOnly, labelDesc = "Download Audio juga") { on ->
                            scope.launch { container.settings.setAudioOnly(on) }
                        }
                    }

                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        RaChip("Semua (${posts.size})", active = postFilter == "Semua") { postFilter = "Semua" }
                        if (totalFailedCount > 0 || postFilter == "Gagal") {
                            RaChip("Gagal ($totalFailedCount)", active = postFilter == "Gagal") { postFilter = "Gagal" }
                        }
                        RaChip("Story ($storyCount)", active = postFilter == "Story") { postFilter = "Story" }
                        RaChip("Postingan ($feedCount)", active = postFilter == "Postingan") { postFilter = "Postingan" }
                    }
                    if (totalFailedCount > 0) {
                        Surface(
                            color = Ra.colors.danger.copy(alpha = 0.12f),
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, Ra.colors.danger.copy(alpha = 0.45f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "$totalFailedCount unduhan gagal",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = Ra.colors.danger,
                                    )
                                    Text(
                                        text = "Mencoba ulang otomatis tiap 30 dtk · ketuk untuk langsung",
                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                        color = Ra.colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Button(
                                    enabled = !retryingAll,
                                    onClick = { triggerRetryAllFailed() },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Ra.colors.sun,
                                        contentColor = Ra.colors.onSun,
                                    ),
                                    modifier = Modifier.heightIn(min = 40.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        if (retryingAll) "Mengantre…" else "Coba Lagi Semua",
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                }
            },
        ) { bottomPadding ->
            if (filteredPosts.isEmpty() && !showDownloadBanner && !bulkBannerVisible) {
                Box(Modifier.fillMaxSize().padding(bottom = bottomPadding + bottomNavPadding), contentAlignment = Alignment.Center) {
                    EmptyState(
                        if (postFilter != "Semua") "Tidak ada item untuk filter ini."
                        else "Belum ada unduhan.\nTempel tautan TikTok, X/Twitter, atau Instagram di atas untuk mulai menyimpan.",
                    )
                }
            } else {
                LazyColumn(
                    state = postListState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = bottomPadding + bottomNavPadding + 12.dp),
                ) {
                    bulkArchive?.let { bulk ->
                        item(key = "bulk_archive_banner", contentType = "dl_banner") {
                            val curFile = if (bulk.isActive) {
                                val platPrefix = when (bulk.platform) {
                                    Platform.TWITTER -> "tw"
                                    Platform.INSTAGRAM -> "ig"
                                    else -> "tt"
                                }
                                val rowPrefix = "${platPrefix}_${bulk.handle}_"
                                progressMap.values.firstOrNull { it.postId.startsWith(rowPrefix, ignoreCase = true) }
                            } else null
                            MediaArchiveProgressBanner(
                                state = bulk,
                                current = curFile,
                                onStop = { PlatformArchiveWorker.cancel(container.appContext, bulk.platform, bulk.handle) },
                                onDismiss = { MediaBulkProgressHolder.dismissIfFinished() },
                            )
                        }
                    }
                    if (showDownloadBanner) {
                        item(key = "dl_batch_banner", contentType = "dl_banner") {
                            DownloadSummaryBanner(
                                activeCount = nonBulkActivePosts.size,
                                batchCompleted = batchProgress.completed,
                                batchTotal = maxOf(batchProgress.total, nonBulkActivePosts.size),
                                current = progressMap.values.firstOrNull(),
                                onCancel = progressMap.values.firstOrNull()?.takeIf { it.cancellable }?.let { activeP ->
                                    { YoutubeDownloadScheduler.cancel(container.appContext, activeP.postId) }
                                },
                            )
                        }
                    }
                items(filteredPosts, key = { it.id }, contentType = { "post" }) { post ->
                    val isTwitterPost = post.postId.startsWith("tw_") ||
                        post.postId.startsWith("manual_tw_") ||
                        TwitterResolver.isTwitterUrl(post.sourceUrl)
                    val isInstagramPost = post.postId.startsWith("ig_") ||
                        post.postId.startsWith("manual_ig_") ||
                        InstagramResolver.isInstagramUrl(post.sourceUrl)
                    val isYoutubePost = post.postId.startsWith("yt_") ||
                        post.postId.startsWith("manual_yt_") ||
                        YoutubeUrlHelper.isYoutubeUrl(post.sourceUrl)
                    val postPlatform = when {
                        isTwitterPost -> Platform.TWITTER.name
                        isInstagramPost -> Platform.INSTAGRAM.name
                        isYoutubePost -> YoutubeUrlHelper.PLATFORM_NAME
                        else -> Platform.TIKTOK.name
                    }
                    val matchedAccount = (if (post.accountId > 0L) accountById[post.accountId] else null)
                        ?: accountByPlatformHandle["${postPlatform}_${post.author.lowercase()}"]
                        ?: accountByHandle[post.author.lowercase()]
                    val shareUrl = remember(post.postId, post.sourceUrl, post.caption, post.author, post.type) {
                        resolvePostShareUrl(post)
                    }
                    val cardProgress = progressMap[post.postId]
                    val canCancelCard = (post.status == "DOWNLOADING" || post.status == "QUEUED") &&
                        (isYoutubePost || cardProgress?.cancellable == true)
                    PostCard(
                        post = post,
                        authorAccount = matchedAccount,
                        progress = cardProgress,
                        onCopyLink = if (shareUrl.isNotBlank()) {
                            {
                                clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(shareUrl))
                                Toast.makeText(context, "Link disalin ke papan klip", Toast.LENGTH_SHORT).show()
                            }
                        } else null,
                        onCancel = if (canCancelCard) {
                            { YoutubeDownloadScheduler.cancel(container.appContext, post.postId) }
                        } else null,
                        onRetry = if (post.status == "FAILED") {
                            {
                                scope.launch(Dispatchers.IO) {
                                    val queued = PostWatchWorker.retryFailedPost(
                                        context = container.appContext,
                                        db = container.db,
                                        post = post,
                                        audioOnly = audioOnly,
                                    )
                                    if (!queued) {
                                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                                            Toast.makeText(context, "Tautan asli tidak tersimpan, silakan tempel ulang di atas", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            }
                        } else null,
                        onDelete = {
                            scope.launch(Dispatchers.IO) {
                                if (isYoutubePost && post.status != "DONE") {
                                    YoutubeDownloadScheduler.cancel(container.appContext, post.postId)
                                }
                                val res = Storage.deletePostMediaFiles(container.appContext, post.filePaths)
                                if (res.unownedUris.isNotEmpty() && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                                    val pi = runCatching {
                                        android.provider.MediaStore.createDeleteRequest(context.contentResolver, res.unownedUris)
                                    }.getOrNull()
                                    if (pi != null) {
                                        pendingPostDeleteId = post.id
                                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                                            deletePostLauncher.launch(
                                                androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build(),
                                            )
                                        }
                                        return@launch
                                    }
                                }
                                container.syncDeletedPostsWithStorage()
                                if (res.remainingPaths.isEmpty()) {
                                    container.db.posts().markDeleted(post.id)
                                    container.refreshLibrary()
                                } else {
                                    container.refreshLibrary()
                                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                                        Toast.makeText(context, "Sebagian berkas gagal dihapus dari penyimpanan", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        },
                    )
                }
            }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = Ra.colors.surfaceAlt,
            shape = RoundedCornerShape(24.dp),
            title = {
                Text("Bersihkan Riwayat Postingan?", style = MaterialTheme.typography.titleLarge, color = Ra.colors.text)
            },
            text = {
                Text(
                    "Catatan riwayat (${posts.size} item) akan dihapus dari daftar ini. Berkas yang sudah tersimpan di Pustaka tetap aman.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Ra.colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch(Dispatchers.IO) {
                            container.db.posts().markAllDeleted()
                        }
                        showClearConfirm = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.danger, contentColor = Ra.colors.onSun),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Bersihkan Riwayat")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Batal", color = Ra.colors.textMuted)
                }
            },
        )
    }

    confirmBulkArchiveTarget?.let { (targetPlatform, targetHandle) ->
        val matchedAcc = accountByPlatformHandle["${targetPlatform.name}_${targetHandle.lowercase()}"]
            ?: accountByHandle[targetHandle.lowercase()]?.takeIf { it.platform == targetPlatform.name }
        MediaArchiveConfirmDialog(
            platform = targetPlatform,
            handle = targetHandle,
            onConfirm = {
                PlatformArchiveWorker.enqueue(container.appContext, targetPlatform, targetHandle, matchedAcc?.id ?: 0L)
                confirmBulkArchiveTarget = null
                message = "Memindai & mengunduh semua postingan foto & video @$targetHandle…"
            },
            onDismiss = { confirmBulkArchiveTarget = null },
        )
    }
}

@Composable
internal fun MediaArchiveConfirmDialog(
    platform: Platform,
    handle: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val platformShort = SharedPlatformApi.bulkPlatformShortName(platform)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ra.colors.surfaceAlt,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text("Unduh Semua Postingan $platformShort?", style = MaterialTheme.typography.titleLarge, color = Ra.colors.text)
        },
        text = {
            Text(
                "Semua postingan foto dan video yang ada pada akun $platformShort @$handle akan dipindai halaman demi halaman dan diunduh ke Pustaka.\n\nPostingan yang sudah tersimpan akan dilewati otomatis.",
                style = MaterialTheme.typography.bodyMedium,
                color = Ra.colors.textSecondary,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("Unduh Semua")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Batal", color = Ra.colors.textMuted)
            }
        },
    )
}

@Composable
internal fun MediaArchiveProgressBanner(
    state: MediaBulkState,
    current: DownloadProgress?,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val platformShort = SharedPlatformApi.bulkPlatformShortName(state.platform)
    val borderColor = when (state.phase) {
        MediaBulkState.Phase.FAILED -> Ra.colors.danger.copy(alpha = 0.65f)
        MediaBulkState.Phase.COMPLETED -> Ra.colors.postFg.copy(alpha = 0.6f)
        else -> Ra.colors.sun.copy(alpha = 0.6f)
    }
    val bgColor = when (state.phase) {
        MediaBulkState.Phase.FAILED -> Ra.colors.danger.copy(alpha = 0.12f)
        else -> Ra.colors.sunDim
    }
    val titleColor = when (state.phase) {
        MediaBulkState.Phase.FAILED -> Ra.colors.danger
        MediaBulkState.Phase.COMPLETED -> Ra.colors.postFg
        else -> Ra.colors.sun
    }
    val titleText = when (state.phase) {
        MediaBulkState.Phase.SCANNING -> "Memindai semua $platformShort @${state.handle}…"
        MediaBulkState.Phase.DOWNLOADING -> "Arsip $platformShort @${state.handle}"
        MediaBulkState.Phase.PAUSED_WIFI -> "Arsip $platformShort @${state.handle} (Menunggu Wi-Fi)"
        MediaBulkState.Phase.COMPLETED -> "Arsip $platformShort @${state.handle} selesai"
        MediaBulkState.Phase.CANCELLED -> "Arsip $platformShort @${state.handle} dihentikan"
        MediaBulkState.Phase.FAILED -> "Arsip $platformShort @${state.handle} berhenti"
    }
    val countsLabel = buildString {
        append("${state.downloadedCount} diunduh")
        if (state.skippedCount > 0) append(" · ${state.skippedCount} ada")
        if (state.failedCount > 0) append(" · ${state.failedCount} gagal")
        if (state.pagesScanned > 0) append(" · Hal. ${state.pagesScanned}")
    }

    Surface(
        color = bgColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(8.dp).background(titleColor, CircleShape))
                Column(Modifier.weight(1f)) {
                    Text(
                        titleText,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        countsLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = Ra.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.isActive) {
                    TextButton(onClick = onStop, modifier = Modifier.heightIn(min = 36.dp)) {
                        Text("Hentikan", color = Ra.colors.danger, style = MaterialTheme.typography.labelLarge)
                    }
                } else {
                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Filled.Close, "Tutup", tint = Ra.colors.textMuted, modifier = Modifier.size(16.dp))
                    }
                }
            }
            if (state.isActive) {
                val frac = if (current != null && current.totalBytes > 0L) {
                    (current.bytesRead.toFloat() / current.totalBytes.toFloat()).coerceIn(0f, 1f)
                } else -1f
                if (frac >= 0f) {
                    LinearProgressIndicator(
                        progress = { frac },
                        color = Ra.colors.sun,
                        trackColor = Ra.colors.surfaceHigh,
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                    )
                } else {
                    LinearProgressIndicator(
                        color = Ra.colors.sun,
                        trackColor = Ra.colors.surfaceHigh,
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                    )
                }
            }
            val subMsg = state.error ?: state.currentCaption
            if (subMsg.isNotBlank()) {
                val rightFileMetric = if (current != null && current.currentFile > 0) " · ${formatProgressMetric(current)}" else ""
                Text(
                    "$subMsg$rightFileMetric",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                    color = Ra.colors.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DownloadSummaryBanner(
    activeCount: Int,
    batchCompleted: Int,
    batchTotal: Int,
    current: DownloadProgress?,
    onCancel: (() -> Unit)? = null,
) {
    val total = maxOf(batchTotal, activeCount).coerceAtLeast(1)
    val done = batchCompleted.coerceIn(0, total)
    val headline = when {
        total > 1 -> "Mengunduh $done/$total item selesai"
        current != null && current.totalFiles > 1 && current.currentFile > 0 ->
            "Mengunduh berkas ${current.currentFile}/${current.totalFiles}"
        else -> current?.stage ?: "Mengunduh media…"
    }
    val detailRight = when {
        current != null && current.currentFile > 0 -> {
            val filePart = if (total > 1 && current.totalFiles > 1) "Berkas ${current.currentFile}/${current.totalFiles} · " else ""
            filePart + formatProgressMetric(current)
        }
        total > 1 -> "$activeCount aktif"
        else -> "Menunggu…"
    }

    Surface(
        color = Ra.colors.sunDim,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(8.dp).background(Ra.colors.sun, CircleShape))
                Text(
                    headline,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Ra.colors.sun,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    detailRight,
                    style = MaterialTheme.typography.labelMedium,
                    color = Ra.colors.textSecondary,
                )
                if (onCancel != null) {
                    TextButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 32.dp),
                    ) {
                        Text("Batalkan", style = MaterialTheme.typography.labelMedium, color = Ra.colors.danger)
                    }
                }
            }
            val fileFraction = if (current != null && current.totalBytes > 0L) {
                (current.bytesRead.toFloat() / current.totalBytes.toFloat()).coerceIn(0f, 1f)
            } else if (total > 1) {
                done.toFloat() / total.toFloat()
            } else -1f

            if (fileFraction >= 0f) {
                LinearProgressIndicator(
                    progress = { fileFraction },
                    color = Ra.colors.sun,
                    trackColor = Ra.colors.surfaceHigh,
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                )
            } else {
                LinearProgressIndicator(
                    color = Ra.colors.sun,
                    trackColor = Ra.colors.surfaceHigh,
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                )
            }
        }
    }
}

private fun formatSpeedMetric(bytesPerSec: Long): String = when {
    bytesPerSec >= 1L shl 20 -> "%.1f MB/s".format(bytesPerSec.toDouble() / (1L shl 20))
    bytesPerSec >= 1L shl 10 -> "%.0f KB/s".format(bytesPerSec.toDouble() / (1L shl 10))
    bytesPerSec > 0L -> "$bytesPerSec B/s"
    else -> ""
}

private fun formatProgressMetric(p: DownloadProgress): String {
    val speedSuffix = if (p.speedBytesPerSec > 0L) " · ${formatSpeedMetric(p.speedBytesPerSec)}" else ""
    if (p.totalBytes > 0L) {
        val pct = ((p.bytesRead * 100L) / p.totalBytes).coerceIn(0L, 100L)
        return "$pct% (${formatBytes(p.bytesRead)} / ${formatBytes(p.totalBytes)})$speedSuffix"
    }
    return when {
        p.bytesRead > 0L -> "${formatBytes(p.bytesRead)}$speedSuffix"
        p.stage.isNotBlank() -> "${p.stage}$speedSuffix"
        else -> speedSuffix.removePrefix(" · ")
    }
}

internal fun resolvePostShareUrl(post: Post): String =
    PostWatchWorker.resolvePostShareUrl(post)

@Composable
private fun PostCard(
    post: Post,
    authorAccount: Account?,
    progress: DownloadProgress? = null,
    onCopyLink: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val savedFileCount = remember(post.filePaths) {
        post.filePaths.split("\n").count { it.startsWith("content://") }
    }

    val firstMediaUri = remember(post.filePaths) {
        post.filePaths.split("\n")
            .firstOrNull { it.startsWith("content://") }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }
    val guessMime = remember(post.type, post.filePaths, firstMediaUri) {
        val uriStr = firstMediaUri?.toString().orEmpty()
        when {
            post.type == "AUDIO" || uriStr.contains("/audio/") -> "audio/mp4"
            post.type == "PHOTO" || uriStr.contains("/images/") || post.filePaths.contains(".jpg", true) -> "image/jpeg"
            post.filePaths.contains(".mkv", true) -> "video/x-matroska"
            post.type == "VIDEO" || post.type == "STORY" || uriStr.contains("/video/") || post.filePaths.contains(".mp4", true) -> "video/mp4"
            post.filePaths.contains(".m4a", true) -> "audio/mp4"
            else -> "video/mp4"
        }
    }
    val badgeType = when {
        post.type == "STORY" -> MediaType.STORY
        post.type == "PHOTO" -> MediaType.PHOTO
        post.type == "AUDIO" -> MediaType.AUDIO
        else -> MediaType.POST
    }
    val displayAuthor = authorAccount?.displayName?.takeIf { it.isNotBlank() } ?: "@${post.author}"
    val cleanCaption = remember(post.caption, post.author) {
        val c = post.caption.trim()
        if (c.equals("Story @${post.author}", true) || c.equals("Postingan @${post.author}", true)) ""
        else c
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Ra.colors.surfaceAlt),
        border = BorderStroke(
            width = 1.dp,
            color = if (post.status == "FAILED") Ra.colors.danger.copy(alpha = 0.5f) else Ra.colors.outline.copy(alpha = 0.35f),
        ),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                MediaThumb(
                    uri = firstMediaUri,
                    mime = guessMime,
                    durationMs = 0L,
                    size = 64.dp,
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            displayAuthor,
                            style = MaterialTheme.typography.titleMedium,
                            color = Ra.colors.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (post.status == "DONE") {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Selesai diunduh",
                                tint = Ra.colors.postFg,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }

                    if (cleanCaption.isNotBlank()) {
                        Text(
                            cleanCaption,
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MediaBadge(badgeType)
                        if (savedFileCount > 1 && post.status == "DONE") {
                            Text(
                                "$savedFileCount berkas",
                                style = MaterialTheme.typography.labelMedium,
                                color = Ra.colors.sun,
                            )
                        }
                        if (post.downloadedAt > 0L) {
                            val dateLabel = remember(post.downloadedAt) {
                                postDateFormatter.format(Date(post.downloadedAt))
                            }
                            Text(
                                dateLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = Ra.colors.textMuted,
                            )
                        }
                    }
                }

                if (onDelete != null || onCopyLink != null || onRetry != null) {
                    val copyLabel = if (post.type == "STORY" || post.postId.contains("story", ignoreCase = true)) {
                        "Salin Link Story"
                    } else {
                        "Salin Link Postingan"
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Filled.MoreVert, "Menu item", tint = Ra.colors.textSecondary)
                        }
                        if (menuExpanded) {
                            DropdownMenu(
                                expanded = true,
                                onDismissRequest = { menuExpanded = false },
                                containerColor = Ra.colors.surfaceHigh,
                            ) {
                                if (onRetry != null) {
                                    DropdownMenuItem(
                                        text = { Text("Coba Unduh Lagi", color = Ra.colors.sun) },
                                        leadingIcon = { Icon(Icons.Filled.Refresh, null, tint = Ra.colors.sun) },
                                        onClick = {
                                            menuExpanded = false
                                            onRetry()
                                        },
                                    )
                                }
                                if (onCopyLink != null) {
                                    DropdownMenuItem(
                                        text = { Text(copyLabel, color = Ra.colors.text) },
                                        leadingIcon = { Icon(Icons.Filled.ContentCopy, null, tint = Ra.colors.textSecondary) },
                                        onClick = {
                                            menuExpanded = false
                                            onCopyLink()
                                        },
                                    )
                                }
                                if (onDelete != null) {
                                    DropdownMenuItem(
                                        text = { Text("Hapus dari Riwayat", color = Ra.colors.danger) },
                                        leadingIcon = { Icon(Icons.Filled.Delete, null, tint = Ra.colors.danger) },
                                        onClick = {
                                            menuExpanded = false
                                            onDelete()
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (post.status == "DOWNLOADING" || post.status == "QUEUED" || progress != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val p = progress
                    if (p != null && p.totalBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { (p.bytesRead.toFloat() / p.totalBytes.toFloat()).coerceIn(0f, 1f) },
                            color = Ra.colors.sun,
                            trackColor = Ra.colors.surfaceHigh,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                        )
                    } else {
                        LinearProgressIndicator(
                            color = Ra.colors.sun,
                            trackColor = Ra.colors.surfaceHigh,
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(99.dp)),
                        )
                    }
                    val statusLabel = when {
                        p != null && p.currentFile > 0 ->
                            "Mengunduh berkas ${p.currentFile}/${p.totalFiles} · ${formatProgressMetric(p)}"
                        p != null -> formatProgressMetric(p)
                        post.status == "DOWNLOADING" -> "Mengunduh media…"
                        else -> "Dalam antrean…"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            statusLabel,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                            color = Ra.colors.sun,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (onCancel != null) {
                            OutlinedButton(
                                onClick = onCancel,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, Ra.colors.danger.copy(alpha = 0.65f)),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.heightIn(min = 36.dp),
                            ) {
                                Icon(Icons.Filled.Close, null, tint = Ra.colors.danger, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Batalkan", style = MaterialTheme.typography.labelMedium, color = Ra.colors.danger)
                            }
                        }
                    }
                }
            }

            if (post.status == "FAILED") {
                if (!post.error.isNullOrBlank()) {
                    val isUnavailable = post.error.contains("dihapus", ignoreCase = true) ||
                        post.error.contains("privat", ignoreCase = true) ||
                        post.error.contains("tidak tersedia", ignoreCase = true)
                    Text(
                        text = post.error,
                        color = if (isUnavailable) Ra.colors.textSecondary else Ra.colors.danger,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (onRetry != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(
                            onClick = onRetry,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.6f)),
                            modifier = Modifier.heightIn(min = 42.dp),
                        ) {
                            Text("Coba Lagi", style = MaterialTheme.typography.labelLarge, color = Ra.colors.sun)
                        }
                    }
                }
            }
        }
    }
}

private val postDateFormatter by lazy { SimpleDateFormat("dd MMM · HH:mm", Locale("id", "ID")) }

internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes.toDouble() / (1L shl 30))
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes.toDouble() / (1L shl 20))
    bytes >= 1L shl 10 -> "%.1f KB".format(bytes.toDouble() / (1L shl 10))
    else -> "$bytes B"
}

internal fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val sec = totalSec % 60
    val min = (totalSec / 60) % 60
    val hour = totalSec / 3600
    return if (hour > 0) {
        "%d:%02d:%02d".format(hour, min, sec)
    } else {
        "%02d:%02d".format(min, sec)
    }
}
