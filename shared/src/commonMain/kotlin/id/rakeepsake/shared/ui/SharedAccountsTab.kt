package id.rakeepsake.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import id.rakeepsake.data.Platform
import id.rakeepsake.data.SharedAccount
import id.rakeepsake.data.SharedRosterTransfer
import id.rakeepsake.shared.SharedAppController
import id.rakeepsake.shared.net.SharedPlatformApi
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SharedAccountsTab(
    controller: SharedAppController,
    bottomNavPadding: Dp = 92.dp,
    openAddTrigger: Int = 0,
    hideFab: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val accounts by controller.accounts.collectAsState()
    val settings by controller.settings.collectAsState()
    val members by controller.jktMembers.collectAsState()
    val showMemberPresets = settings.showMemberPresets

    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("Semua") }
    var groupByOshi by remember { mutableStateOf(true) }
    var showAddDialog by remember { mutableStateOf(false) }
    var detailAccount by remember { mutableStateOf<SharedAccount?>(null) }
    var showJsonDialog by remember { mutableStateOf(false) }

    LaunchedEffect(openAddTrigger) {
        if (openAddTrigger > 0) showAddDialog = true
    }
    LaunchedEffect(showMemberPresets) {
        if (!showMemberPresets && (filter == "SHOWROOM" || filter == "IDN Live")) {
            filter = "Semua"
        }
    }

    val filters = remember(showMemberPresets) {
        if (showMemberPresets) {
            listOf("Semua", "Favorit", "TikTok", "Twitter / X", "Instagram", "SHOWROOM", "IDN Live")
        } else {
            listOf("Semua", "Favorit", "TikTok", "Twitter / X", "Instagram")
        }
    }

    val filtered = remember(accounts, query, filter) {
        val q = query.trim().lowercase()
        accounts.filter { a ->
            val matchFilter = when (filter) {
                "Favorit" -> a.isFavorite
                "TikTok" -> a.platform == Platform.TIKTOK.name
                "Twitter / X" -> a.platform == Platform.TWITTER.name
                "Instagram" -> a.platform == Platform.INSTAGRAM.name
                "SHOWROOM" -> a.platform == Platform.SHOWROOM.name
                "IDN Live" -> a.platform == Platform.IDN.name
                else -> true
            }
            val matchQ = q.isBlank() ||
                a.displayName.lowercase().contains(q) ||
                a.handle.lowercase().contains(q) ||
                a.platform.lowercase().contains(q)
            matchFilter && matchQ
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = bottomNavPadding + 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Akun", style = MaterialTheme.typography.displayLarge, color = Ra.colors.text)
                        Text("${accounts.size} akun dipantau", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(onClick = { controller.syncMissingAvatars() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Perbarui Foto Profil", tint = Ra.colors.sun)
                        }
                        IconButton(onClick = { showJsonDialog = true }) {
                            Icon(Icons.Rounded.Code, contentDescription = "Import/Export JSON", tint = Ra.colors.textSecondary)
                        }
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = {
                        Text(
                            if (showMemberPresets) "Cari nama oshi atau handle..." else "Cari nama kreator atau handle...",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textMuted,
                        )
                    },
                    leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Ra.colors.textMuted) },
                    trailingIcon = if (query.isNotBlank()) {
                        {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Rounded.Close, null, tint = Ra.colors.textMuted)
                            }
                        }
                    } else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    filters.forEach { f ->
                        val count = when (f) {
                            "Semua" -> accounts.size
                            "Favorit" -> accounts.count { it.isFavorite }
                            "TikTok" -> accounts.count { it.platform == Platform.TIKTOK.name }
                            "Twitter / X" -> accounts.count { it.platform == Platform.TWITTER.name }
                            "Instagram" -> accounts.count { it.platform == Platform.INSTAGRAM.name }
                            "SHOWROOM" -> accounts.count { it.platform == Platform.SHOWROOM.name }
                            "IDN Live" -> accounts.count { it.platform == Platform.IDN.name }
                            else -> 0
                        }
                        FilterChip(
                            selected = filter == f,
                            onClick = { filter = f },
                            label = { Text("$f ($count)", style = MaterialTheme.typography.labelMedium) },
                        )
                    }
                }
            }

            if (accounts.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (showMemberPresets) "Kelompokkan per Oshi / Nama" else "Kelompokkan per Kreator",
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textSecondary,
                        )
                        Switch(checked = groupByOshi, onCheckedChange = { groupByOshi = it })
                    }
                }
            }

            if (filtered.isEmpty()) {
                item {
                    SharedEmptyState(
                        icon = Icons.Rounded.Groups,
                        title = if (accounts.isEmpty()) "Belum Ada Akun Dipantau" else "Tidak Ditemukan",
                        subtitle = if (accounts.isEmpty()) {
                            if (showMemberPresets) "Ketuk tombol + di bawah untuk menambah dari preset member atau link profil."
                            else "Ketuk tombol + di bawah untuk menambah kreator dari link profil atau username."
                        } else "Ubah filter atau kata kunci pencarian.",
                        actionLabel = if (accounts.isEmpty()) "Tambah Akun" else null,
                        onAction = if (accounts.isEmpty()) { { showAddDialog = true } } else null,
                    )
                }
            } else if (groupByOshi) {
                val grouped = filtered.groupBy { it.displayName.ifBlank { it.handle } }
                items(grouped.entries.toList(), key = { it.key }) { (oshi, accList) ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = Ra.colors.surface,
                        border = BorderStroke(1.dp, Ra.colors.outline),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                SharedAccountAvatar(oshi, accList.firstOrNull { !it.avatarUrl.isNullOrBlank() }?.avatarUrl, size = 40.dp)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(oshi, style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
                                    Text("${accList.size} platform terhubung", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                                }
                            }
                            accList.forEach { acc ->
                                AccountMiniRow(
                                    account = acc,
                                    onClick = { detailAccount = acc },
                                    onToggleFav = { controller.updateAccount(acc.copy(isFavorite = !acc.isFavorite)) },
                                )
                            }
                        }
                    }
                }
            } else {
                items(filtered, key = { it.id }) { acc ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable { detailAccount = acc },
                        shape = RoundedCornerShape(16.dp),
                        color = Ra.colors.surface,
                        border = BorderStroke(1.dp, Ra.colors.outline),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            SharedAccountAvatar(acc.displayName, acc.avatarUrl, size = 44.dp)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(acc.displayName, style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
                                Text("@${acc.handle}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                            }
                            SharedPlatformBadge(acc.platform)
                            IconButton(onClick = { controller.updateAccount(acc.copy(isFavorite = !acc.isFavorite)) }) {
                                Icon(
                                    if (acc.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                    contentDescription = "Favorit",
                                    tint = if (acc.isFavorite) Ra.colors.sun else Ra.colors.textMuted,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!hideFab) {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = Ra.colors.sun,
                contentColor = Ra.colors.onSun,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = bottomNavPadding + 12.dp),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Tambah Akun")
            }
        }
    }

    if (showAddDialog) {
        SharedAddAccountDialog(
            controller = controller,
            members = if (showMemberPresets) members else emptyList(),
            showMemberPresets = showMemberPresets,
            onDismiss = { showAddDialog = false },
        )
    }

    val bulkArchive by controller.bulkArchiveState.collectAsState()
    detailAccount?.let { acc ->
        val fresh = accounts.firstOrNull { it.id == acc.id } ?: acc
        SharedAccountDetailDialog(
            account = fresh,
            bulkState = bulkArchive?.takeIf {
                it.platform.equals(fresh.platform, ignoreCase = true) &&
                    it.handle.equals(fresh.handle, ignoreCase = true)
            },
            onUpdate = { controller.updateAccount(it) },
            onCheckPosts = {
                scope.launch {
                    val added = runCatching { controller.checkAccountPostsNow(fresh) }.getOrDefault(0)
                    controller.showBanner(if (added > 0) "$added postingan/story baru diunduh." else "Tidak ada postingan/story baru.")
                }
            },
            onDownloadAllMedia = {
                runCatching { Platform.valueOf(fresh.platform.uppercase()) }.getOrNull()?.let { plat ->
                    controller.startBulkArchive(plat, fresh.handle, fresh.id)
                    controller.showBanner("Mengunduh semua postingan foto & video @${fresh.handle}…")
                }
            },
            onCancelDownloadAllMedia = { controller.cancelBulkArchive() },
            onOpenProfile = {
                val url = when (fresh.platform) {
                    Platform.TIKTOK.name -> "https://www.tiktok.com/@${fresh.handle}"
                    Platform.TWITTER.name -> "https://x.com/${fresh.handle}"
                    Platform.INSTAGRAM.name -> "https://www.instagram.com/${fresh.handle}/"
                    Platform.SHOWROOM.name -> "https://www.showroom-live.com/r/${fresh.handle}"
                    Platform.IDN.name -> "https://www.idn.app/${fresh.handle}"
                    else -> ""
                }
                if (url.isNotBlank()) controller.bridge.openExternalUrl(url)
            },
            onDelete = {
                controller.deleteAccount(fresh.id)
                detailAccount = null
            },
            onDismiss = { detailAccount = null },
        )
    }

    if (showJsonDialog) {
        SharedRosterJsonDialog(
            controller = controller,
            onDismiss = { showJsonDialog = false },
        )
    }
}

@Composable
private fun AccountMiniRow(
    account: SharedAccount,
    onClick: () -> Unit,
    onToggleFav: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(12.dp),
        color = Ra.colors.surfaceAlt,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SharedPlatformBadge(account.platform)
            Text(
                "@${account.handle}",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = Ra.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildList {
                    if (account.recordLive) add("Live")
                    if (account.watchPosts) add("Post")
                    if (account.deleteAfterUpload) add("Hapus Lokal")
                }.joinToString("·").ifBlank { "Monitor" },
                style = MaterialTheme.typography.labelMedium,
                color = Ra.colors.textMuted,
            )
            IconButton(onClick = onToggleFav, modifier = Modifier.size(32.dp)) {
                Icon(
                    if (account.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = null,
                    tint = if (account.isFavorite) Ra.colors.sun else Ra.colors.textMuted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SharedAddAccountDialog(
    controller: SharedAppController,
    members: List<SharedRosterTransfer.MemberEntry>,
    showMemberPresets: Boolean = false,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var rawInput by remember { mutableStateOf("") }
    var selectedPlatform by remember { mutableStateOf(Platform.TIKTOK) }
    var displayName by remember { mutableStateOf("") }
    var recordLive by remember { mutableStateOf(true) }
    var watchPosts by remember { mutableStateOf(true) }
    var notifyOnly by remember { mutableStateOf(false) }
    var deleteAfterUpload by remember { mutableStateOf(false) }
    var memberQuery by remember { mutableStateOf("") }
    var pickedMember by remember { mutableStateOf<SharedRosterTransfer.MemberEntry?>(null) }
    var checking by remember { mutableStateOf(false) }
    var errMsg by remember { mutableStateOf<String?>(null) }

    val matchingMembers = remember(members, memberQuery) {
        val q = memberQuery.trim().lowercase()
        val list = if (q.isBlank()) members else members.filter {
            it.name.lowercase().contains(q) || it.fullName.lowercase().contains(q)
        }
        list.take(30)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ra.colors.surface,
        title = { Text("Tambah Akun Pantauan", color = Ra.colors.text) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                item {
                    OutlinedTextField(
                        value = rawInput,
                        onValueChange = { txt ->
                            rawInput = txt
                            SharedPlatformApi.detectPlatformHint(txt)?.let { selectedPlatform = it }
                            errMsg = null
                        },
                        label = { Text("Username atau URL Profil") },
                        placeholder = { Text(selectedPlatform.hint, style = MaterialTheme.typography.bodySmall) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    val selectablePlatforms = remember(showMemberPresets) {
                        if (showMemberPresets) Platform.entries
                        else listOf(Platform.TIKTOK, Platform.TWITTER, Platform.INSTAGRAM)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        selectablePlatforms.forEach { plat ->
                            FilterChip(
                                selected = selectedPlatform == plat,
                                onClick = {
                                    selectedPlatform = plat
                                    recordLive = plat != Platform.TWITTER
                                    watchPosts = plat in listOf(Platform.TIKTOK, Platform.TWITTER, Platform.INSTAGRAM)
                                    pickedMember?.let { m ->
                                        val h = handleForMember(m, plat)
                                        if (h.isNotBlank()) rawInput = h
                                    }
                                },
                                label = { Text(plat.label, style = MaterialTheme.typography.labelMedium) },
                            )
                        }
                    }
                }
                item {
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text(if (showMemberPresets) "Nama Panggilan / Oshi (opsional)" else "Nama Tampilan (opsional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = recordLive, onCheckedChange = { recordLive = it })
                            Text("Auto-Record Live", style = MaterialTheme.typography.bodySmall, color = Ra.colors.text)
                            Spacer(Modifier.width(12.dp))
                            Checkbox(checked = watchPosts, onCheckedChange = { watchPosts = it })
                            Text("Auto Post/Story", style = MaterialTheme.typography.bodySmall, color = Ra.colors.text)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = deleteAfterUpload, onCheckedChange = { deleteAfterUpload = it })
                            Text("Hapus file lokal usai upload", style = MaterialTheme.typography.bodySmall, color = Ra.colors.text)
                        }
                    }
                }
                if (showMemberPresets && members.isNotEmpty()) {
                    item {
                        SharedSectionLabel("Pilih Cepat Member JKT48 (${members.size})")
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = memberQuery,
                            onValueChange = { memberQuery = it },
                            placeholder = { Text("Cari nama member JKT48...", style = MaterialTheme.typography.bodySmall) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            matchingMembers.forEach { m ->
                                val badges = buildList {
                                    if (m.tiktokUser.isNotBlank()) add("TT")
                                    if (m.twitterUser.isNotBlank()) add("X")
                                    if (m.instagramUser.isNotBlank()) add("IG")
                                    if (m.showroomKey.isNotBlank()) add("SR")
                                    if (m.idnUser.isNotBlank()) add("IDN")
                                }.joinToString("·")
                                FilterChip(
                                    selected = pickedMember?.name == m.name,
                                    onClick = {
                                        pickedMember = m
                                        displayName = m.name
                                        val plat = firstPlatformForMember(m, selectedPlatform)
                                        selectedPlatform = plat
                                        rawInput = handleForMember(m, plat)
                                        recordLive = plat != Platform.TWITTER
                                        watchPosts = plat in listOf(Platform.TIKTOK, Platform.TWITTER, Platform.INSTAGRAM)
                                    },
                                    label = { Text("${m.name} ($badges)", style = MaterialTheme.typography.labelMedium) },
                                )
                            }
                        }
                    }
                }
                if (!errMsg.isNullOrBlank()) {
                    item {
                        Text(errMsg!!, style = MaterialTheme.typography.bodySmall, color = Ra.colors.danger)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (checking || rawInput.isBlank()) return@Button
                    checking = true
                    errMsg = null
                    scope.launch {
                        controller.addAccountSmart(
                            rawInput = rawInput,
                            preferredPlatform = selectedPlatform,
                            customDisplayName = displayName,
                            recordLive = recordLive,
                            watchPosts = watchPosts,
                            notifyOnly = notifyOnly,
                            deleteAfterUpload = deleteAfterUpload,
                        ).onSuccess {
                            checking = false
                            controller.showBanner("Akun @${it.handle} berhasil ditambahkan.")
                            onDismiss()
                        }.onFailure { err ->
                            checking = false
                            errMsg = err.message ?: "Gagal memeriksa akun."
                        }
                    }
                },
                enabled = !checking && rawInput.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
            ) {
                if (checking) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Ra.colors.onSun)
                    Spacer(Modifier.width(6.dp))
                }
                Text("Tambah")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Batal") }
        },
    )
}

private fun handleForMember(m: SharedRosterTransfer.MemberEntry, p: Platform): String = when (p) {
    Platform.TIKTOK -> m.tiktokUser
    Platform.TWITTER -> m.twitterUser
    Platform.INSTAGRAM -> m.instagramUser
    Platform.SHOWROOM -> m.showroomKey
    Platform.IDN -> m.idnUser
}

private fun firstPlatformForMember(m: SharedRosterTransfer.MemberEntry, current: Platform): Platform {
    if (handleForMember(m, current).isNotBlank()) return current
    return listOf(Platform.TIKTOK, Platform.TWITTER, Platform.INSTAGRAM, Platform.SHOWROOM, Platform.IDN)
        .firstOrNull { handleForMember(m, it).isNotBlank() } ?: Platform.TIKTOK
}

@Composable
private fun SharedAccountDetailDialog(
    account: SharedAccount,
    bulkState: id.rakeepsake.shared.SharedBulkArchiveState?,
    onUpdate: (SharedAccount) -> Unit,
    onCheckPosts: () -> Unit,
    onDownloadAllMedia: () -> Unit,
    onCancelDownloadAllMedia: () -> Unit,
    onOpenProfile: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmBulkAll by remember { mutableStateOf(false) }
    val platformShort = SharedPlatformApi.bulkPlatformShortName(account.platform)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ra.colors.surface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SharedAccountAvatar(account.displayName, account.avatarUrl, size = 40.dp)
                Column {
                    Text(account.displayName, style = MaterialTheme.typography.titleMedium, color = Ra.colors.text)
                    Text("@${account.handle} · ${account.platform}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Rekam Live Otomatis", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.text)
                    Switch(checked = account.recordLive, onCheckedChange = { onUpdate(account.copy(recordLive = it)) })
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Unduh Post & Story Otomatis", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.text)
                    Switch(checked = account.watchPosts, onCheckedChange = { onUpdate(account.copy(watchPosts = it)) })
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Notifikasi Saja", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.text)
                    Switch(checked = account.notifyOnly, onCheckedChange = { onUpdate(account.copy(notifyOnly = it)) })
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Hapus Lokal Usai Upload Drive", style = MaterialTheme.typography.bodyMedium, color = Ra.colors.text)
                    Switch(checked = account.deleteAfterUpload, onCheckedChange = { onUpdate(account.copy(deleteAfterUpload = it)) })
                }
                if (account.platform in listOf(Platform.TIKTOK.name, Platform.TWITTER.name, Platform.INSTAGRAM.name)) {
                    OutlinedButton(onClick = onCheckPosts, modifier = Modifier.fillMaxWidth()) {
                        Text(if (account.platform == Platform.TWITTER.name) "Cek Postingan Terbaru" else "Cek Postingan & Story Sekarang")
                    }
                }
                if (SharedPlatformApi.supportsBulkArchive(account.platform)) {
                    if (bulkState?.running == true) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "Mengunduh semua (${bulkState.downloaded} selesai · Hal. ${bulkState.pagesScanned})",
                                style = MaterialTheme.typography.bodySmall,
                                color = Ra.colors.sun,
                            )
                            LinearProgressIndicator(
                                color = Ra.colors.sun,
                                trackColor = Ra.colors.surfaceAlt,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedButton(onClick = onCancelDownloadAllMedia, modifier = Modifier.fillMaxWidth()) {
                                Text("Hentikan Unduh Semua", color = Ra.colors.danger)
                            }
                        }
                    } else {
                        Button(
                            onClick = { confirmBulkAll = true },
                            colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Rounded.Download, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Unduh Semua Postingan")
                        }
                    }
                }
                OutlinedButton(onClick = onOpenProfile, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Buka Profil di Safari / App")
                }
                TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Rounded.Delete, null, tint = Ra.colors.danger)
                    Spacer(Modifier.width(6.dp))
                    Text("Hapus Akun", color = Ra.colors.danger)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        },
    )
    if (confirmBulkAll) {
        AlertDialog(
            onDismissRequest = { confirmBulkAll = false },
            containerColor = Ra.colors.surface,
            title = { Text("Unduh Semua Postingan $platformShort?", color = Ra.colors.text) },
            text = {
                Text(
                    "Semua foto & video milik @${account.handle} akan dipindai dan diunduh secara bertahap (postingan yang sudah tersimpan akan dilewati).",
                    color = Ra.colors.textSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmBulkAll = false
                        onDownloadAllMedia()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                ) {
                    Text("Unduh Semua")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmBulkAll = false }) { Text("Batal") }
            },
        )
    }
}

@Composable
private fun SharedRosterJsonDialog(
    controller: SharedAppController,
    onDismiss: () -> Unit,
) {
    var rawJson by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ra.colors.surface,
        title = { Text("Import / Export Roster JSON", color = Ra.colors.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        val exported = controller.exportRosterJson()
                        controller.bridge.shareText(exported)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Ekspor & Bagikan Roster Akun Sekarang")
                }
                OutlinedTextField(
                    value = rawJson,
                    onValueChange = { rawJson = it },
                    label = { Text("Tempel JSON roster untuk impor") },
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val count = controller.importRosterJson(rawJson)
                    controller.showBanner(if (count > 0) "$count akun berhasil diimpor." else "Tidak ada akun baru pada JSON tersebut.")
                    onDismiss()
                },
                enabled = rawJson.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
            ) {
                Text("Impor")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Tutup") }
        },
    )
}
