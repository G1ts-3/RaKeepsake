package id.rakeepsake.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import id.rakeepsake.data.Platform
import id.rakeepsake.data.SharedAccount
import id.rakeepsake.shared.SharedAppController
import id.rakeepsake.shared.net.SharedDirectVideoResolver
import id.rakeepsake.shared.net.SharedInstagramResolver
import id.rakeepsake.shared.net.SharedPlatformApi
import id.rakeepsake.shared.net.SharedTiktokResolver
import id.rakeepsake.shared.net.SharedTwitterResolver
import id.rakeepsake.util.HumanizerCore
import id.rakeepsake.util.MediaType
import kotlinx.coroutines.launch

@Composable
fun SharedLiveTab(
    controller: SharedAppController,
    onGoAccounts: () -> Unit,
    bottomNavPadding: Dp = 16.dp,
) {
    val scope = rememberCoroutineScope()
    val running by controller.monitorRunning.collectAsState()
    val accounts by controller.accounts.collectAsState()
    val settings by controller.settings.collectAsState()
    val liveNow by controller.liveNow.collectAsState()
    val activeBytes by controller.activeRecordBytes.collectAsState()
    val recordings by controller.recordings.collectAsState()
    var refreshing by remember { mutableStateOf(false) }

    val watchedLive = remember(accounts) {
        accounts.filter { it.recordLive || it.notifyOnly }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomNavPadding + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Live", style = MaterialTheme.typography.displayLarge, color = Ra.colors.text)
                    Text(
                        if (running) "Pemantauan aktif di iPhone" else "Pemantauan dijeda",
                        style = MaterialTheme.typography.bodySmall,
                        color = Ra.colors.textSecondary,
                    )
                }
                IconButton(
                    onClick = {
                        if (!refreshing) {
                            refreshing = true
                            scope.launch {
                                controller.pollLiveOnce()
                                refreshing = false
                            }
                        }
                    },
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Periksa sekarang", tint = Ra.colors.sun)
                }
                Switch(
                    checked = running,
                    onCheckedChange = { controller.setMonitorRunning(it) },
                )
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                SharedStatCard("${liveNow.size}", "Sedang Live", Modifier.weight(1f), highlight = liveNow.isNotEmpty())
                SharedStatCard("${activeBytes.size}", "Merekam", Modifier.weight(1f))
                SharedStatCard("${watchedLive.size}", "Dipantau", Modifier.weight(1f))
            }
        }

        if (watchedLive.isEmpty()) {
            item {
                SharedEmptyState(
                    icon = Icons.Rounded.Podcasts,
                    title = "Belum Ada Akun Live Dipantau",
                    subtitle = if (settings.showMemberPresets) {
                        "Tambahkan akun TikTok, Instagram, SHOWROOM, atau IDN di tab Akun."
                    } else {
                        "Tambahkan akun TikTok atau Instagram di tab Akun."
                    },
                    actionLabel = "Buka Tab Akun",
                    onAction = onGoAccounts,
                )
            }
        } else {
            item { SharedSectionLabel("Akun Siaran Langsung (${watchedLive.size})") }
            items(watchedLive, key = { it.id }) { acc ->
                val live = liveNow[acc.id]
                val recBytes = activeBytes[acc.id]
                LiveAccountCard(
                    account = acc,
                    liveTitle = live?.title,
                    viewers = live?.viewers,
                    isLive = live != null,
                    recordingBytes = recBytes,
                    onRecord = { controller.startManualRecord(acc) },
                    onStop = { controller.stopRecording(acc.id) },
                )
            }
        }

        if (recordings.isNotEmpty()) {
            item { SharedSectionLabel("Riwayat Rekaman Terbaru") }
            items(recordings.take(8), key = { it.id }) { rec ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = Ra.colors.surface,
                    border = BorderStroke(1.dp, Ra.colors.outline),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                rec.title.ifBlank { "Rekaman Live (${rec.platform})" },
                                style = MaterialTheme.typography.titleSmall,
                                color = Ra.colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${rec.status} · ${formatFileSize(rec.sizeBytes)}${rec.error?.let { " · $it" }.orEmpty()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (rec.status == "FAILED") Ra.colors.danger else Ra.colors.textSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SharedPlatformBadge(rec.platform)
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveAccountCard(
    account: SharedAccount,
    liveTitle: String?,
    viewers: Long?,
    isLive: Boolean,
    recordingBytes: Long?,
    onRecord: () -> Unit,
    onStop: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = Ra.colors.surface,
        border = BorderStroke(
            1.dp,
            if (recordingBytes != null) Ra.colors.live else if (isLive) Ra.colors.sun else Ra.colors.outline,
        ),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SharedAccountAvatar(account.displayName, account.avatarUrl, size = 44.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.displayName, style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
                    Text(
                        "@${account.handle} · ${
                            if (isLive) "LIVE sekarang${viewers?.let { " ($it penonton)" }.orEmpty()}"
                            else HumanizerCore.formatRelativeLastLive(account.lastLiveAt)
                        }",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isLive) Ra.colors.live else Ra.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                SharedPlatformBadge(account.platform)
            }
            if (!liveTitle.isNullOrBlank()) {
                Text(liveTitle, style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary, maxLines = 2)
            }
            if (recordingBytes != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Merekam · ${formatFileSize(recordingBytes)}",
                        style = MaterialTheme.typography.labelLarge,
                        color = Ra.colors.live,
                    )
                    Button(
                        onClick = onStop,
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.liveSoft, contentColor = Ra.colors.live),
                    ) {
                        Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Hentikan")
                    }
                }
            } else if (isLive) {
                Button(
                    onClick = onRecord,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                ) {
                    Text("Rekam Siaran Sekarang")
                }
            }
        }
    }
}

@Composable
fun SharedPostsTab(
    controller: SharedAppController,
    bottomNavPadding: Dp = 16.dp,
) {
    val scope = rememberCoroutineScope()
    val posts by controller.posts.collectAsState()
    val bulkArchive by controller.bulkArchiveState.collectAsState()
    val pendingBulk by controller.pendingBulkTarget.collectAsState()
    var inputUrl by remember { mutableStateOf("") }
    var confirmBulkTarget by remember { mutableStateOf<Pair<Platform, String>?>(null) }
    val failedCount = remember(posts) { posts.count { it.status == "FAILED" } }

    LaunchedEffect(pendingBulk) {
        val target = pendingBulk ?: return@LaunchedEffect
        confirmBulkTarget = target
        controller.consumePendingBulkTarget()
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomNavPadding + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text("Postingan", style = MaterialTheme.typography.displayLarge, color = Ra.colors.text)
                Text(
                    "Unduh video, foto carousel, Reels, & Story TikTok / X / Instagram.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ra.colors.textSecondary,
                )
            }
        }

        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = Ra.colors.surface,
                border = BorderStroke(1.dp, Ra.colors.outline),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = inputUrl,
                        onValueChange = { inputUrl = it },
                        placeholder = {
                            Text(
                                "Tempel link TikTok, X/Twitter, atau Instagram",
                                style = MaterialTheme.typography.bodySmall,
                                color = Ra.colors.textMuted,
                            )
                        },
                        singleLine = true,
                        trailingIcon = {
                            IconButton(onClick = {
                                val clip = controller.bridge.readClipboard().orEmpty()
                                if (clip.isNotBlank()) inputUrl = clip
                            }) {
                                Icon(Icons.Rounded.ContentPaste, contentDescription = "Tempel", tint = Ra.colors.sun)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = {
                                val raw = inputUrl.trim()
                                val profileTarget = SharedPlatformApi.detectBulkProfileTarget(raw)
                                val valid = profileTarget != null ||
                                    SharedTiktokResolver.isTiktokUrl(raw) ||
                                    SharedTwitterResolver.isTwitterUrl(raw) ||
                                    SharedInstagramResolver.isInstagramUrl(raw) ||
                                    SharedDirectVideoResolver.isSupportedUrl(raw) ||
                                    SharedTiktokResolver.videoIdFrom(raw) != null
                                if (!valid) {
                                    controller.showBanner("Masukkan tautan TikTok, X/Twitter, atau Instagram yang valid.")
                                } else if (profileTarget != null) {
                                    confirmBulkTarget = profileTarget
                                    inputUrl = ""
                                } else {
                                    controller.enqueueManualUrl(raw)
                                    inputUrl = ""
                                }
                            },
                            enabled = inputUrl.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                        ) {
                            Icon(Icons.Rounded.Download, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Unduh Sekarang")
                        }
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    controller.watchPostsOnce()
                                    controller.showBanner("Pemeriksaan postingan & story akun dipantau selesai.")
                                }
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        bulkArchive?.let { st ->
            item(key = "bulk_archive_banner") {
                val platShort = SharedPlatformApi.bulkPlatformShortName(st.platform)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = Ra.colors.surface,
                    border = BorderStroke(1.dp, if (st.error != null) Ra.colors.danger else Ra.colors.sun.copy(alpha = 0.6f)),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "Arsip $platShort @${st.handle} · ${st.downloaded} selesai (${st.skipped} ada)",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (st.error != null) Ra.colors.danger else Ra.colors.sun,
                                modifier = Modifier.weight(1f),
                            )
                            if (st.running) {
                                TextButton(onClick = { controller.cancelBulkArchive() }) {
                                    Text("Hentikan", color = Ra.colors.danger)
                                }
                            } else {
                                IconButton(onClick = { controller.dismissBulkBanner() }, modifier = Modifier.size(32.dp)) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Tutup", tint = Ra.colors.textMuted)
                                }
                            }
                        }
                        if (st.running) {
                            LinearProgressIndicator(
                                color = Ra.colors.sun,
                                trackColor = Ra.colors.surfaceAlt,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (st.message.isNotBlank()) {
                            Text(st.message, style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary, maxLines = 2)
                        }
                    }
                }
            }
        }

        if (posts.isEmpty()) {
            item {
                SharedEmptyState(
                    icon = Icons.Rounded.Download,
                    title = "Belum Ada Riwayat Unduhan",
                    subtitle = "Tempel link postingan di atas atau aktifkan pantau postingan di tab Akun.",
                )
            }
        } else {
            if (failedCount > 0) {
                item(key = "retry_all_failed_banner") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = Ra.colors.danger.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, Ra.colors.danger.copy(alpha = 0.5f)),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                "$failedCount unduhan gagal",
                                style = MaterialTheme.typography.labelLarge,
                                color = Ra.colors.danger,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = { controller.retryAllFailedPosts() },
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            ) {
                                Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Coba Lagi Semua")
                            }
                        }
                    }
                }
            }
            item { SharedSectionLabel("Riwayat (${posts.size})") }
            items(posts, key = { it.id }) { post ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = Ra.colors.surface,
                    border = BorderStroke(1.dp, Ra.colors.outline),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SharedPlatformBadge(post.platform)
                            SharedMediaBadge(
                                when {
                                    post.isStory -> MediaType.STORY
                                    post.type == "PHOTO" -> MediaType.PHOTO
                                    else -> MediaType.POST
                                },
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                post.status,
                                style = MaterialTheme.typography.labelSmall,
                                color = when (post.status) {
                                    "DONE" -> Ra.colors.postFg
                                    "FAILED" -> Ra.colors.danger
                                    else -> Ra.colors.sun
                                },
                            )
                        }
                        Text(
                            post.caption.ifBlank { post.sourceUrl },
                            style = MaterialTheme.typography.titleSmall,
                            color = Ra.colors.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!post.error.isNullOrBlank()) {
                            Text(post.error!!, style = MaterialTheme.typography.bodySmall, color = Ra.colors.danger, maxLines = 3)
                        }
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            if (post.status == "FAILED") {
                                OutlinedButton(onClick = { controller.retryPost(post) }, shape = RoundedCornerShape(8.dp)) {
                                    Text("Coba Lagi")
                                }
                                Spacer(Modifier.width(8.dp))
                            }
                            if (post.sourceUrl.isNotBlank()) {
                                IconButton(onClick = {
                                    controller.bridge.copyToClipboard("link", post.sourceUrl)
                                    controller.showBanner("Link disalin ke papan klip.")
                                }) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = "Salin link", tint = Ra.colors.textSecondary)
                                }
                            }
                            IconButton(onClick = { controller.deletePostHistory(post) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Hapus riwayat", tint = Ra.colors.textMuted)
                            }
                        }
                    }
                }
            }
        }
    }

    confirmBulkTarget?.let { (targetPlatform, targetHandle) ->
        val platShort = SharedPlatformApi.bulkPlatformShortName(targetPlatform)
        AlertDialog(
            onDismissRequest = { confirmBulkTarget = null },
            containerColor = Ra.colors.surface,
            title = { Text("Unduh Semua Postingan $platShort?", color = Ra.colors.text) },
            text = {
                Text(
                    "Semua foto & video yang ada pada akun $platShort @$targetHandle akan dipindai dan diunduh secara bertahap (postingan yang sudah tersimpan akan dilewati).",
                    color = Ra.colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmBulkTarget = null
                        controller.startBulkArchive(targetPlatform, targetHandle)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                ) {
                    Text("Unduh Semua")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmBulkTarget = null }) { Text("Batal") }
            },
        )
    }
}
