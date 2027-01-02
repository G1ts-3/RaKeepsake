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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import id.rakeepsake.shared.SharedAppController
import id.rakeepsake.shared.SharedMediaFile
import id.rakeepsake.shared.SharedUpdateState
import id.rakeepsake.util.HumanMediaInfo
import id.rakeepsake.util.HumanizerCore
import id.rakeepsake.util.MediaType

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SharedLibraryTab(
    controller: SharedAppController,
    bottomNavPadding: Dp = 16.dp,
) {
    val files by controller.libraryFiles.collectAsState()
    val accounts by controller.accounts.collectAsState()

    var search by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("Semua") }
    var viewingImage by remember { mutableStateOf<SharedMediaFile?>(null) }
    var infoTarget by remember { mutableStateOf<Pair<SharedMediaFile, HumanMediaInfo>?>(null) }
    var deleteTarget by remember { mutableStateOf<SharedMediaFile?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    val handleMap = remember(accounts) {
        accounts.associate { it.handle.lowercase() to it.displayName }
    }

    val enriched = remember(files, handleMap) {
        files.map { f ->
            f to HumanizerCore.humanizeRaw(
                name = f.name,
                relativeDir = f.relativeDir,
                dateModified = f.dateModifiedSec,
                mime = f.mime,
                kind = f.kind,
                displayNameByHandle = handleMap,
            )
        }
    }

    val filtered = remember(enriched, search, filter) {
        val q = search.trim().lowercase()
        enriched.filter { (file, info) ->
            val matchFilter = when (filter) {
                "Favorit" -> file.isFavorite
                "Live" -> info.mediaType == MediaType.LIVE
                "Story" -> info.mediaType == MediaType.STORY
                "Postingan" -> info.mediaType == MediaType.POST
                "Foto" -> info.mediaType == MediaType.PHOTO
                "Audio" -> info.mediaType == MediaType.AUDIO
                else -> true
            }
            val matchQ = q.isBlank() ||
                info.title.lowercase().contains(q) ||
                file.name.lowercase().contains(q) ||
                info.creatorLabel.lowercase().contains(q) ||
                info.platformLabel.lowercase().contains(q)
            matchFilter && matchQ
        }
    }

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
                    Text("Pustaka", style = MaterialTheme.typography.displayLarge, color = Ra.colors.text)
                    val totalSize = files.sumOf { it.sizeBytes }
                    Text(
                        "${files.size} berkas · ${formatFileSize(totalSize)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Ra.colors.textSecondary,
                    )
                }
                Row {
                    IconButton(onClick = { controller.refreshLibrary() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Muat ulang", tint = Ra.colors.sun)
                    }
                    if (files.isNotEmpty()) {
                        IconButton(onClick = { confirmClear = true }) {
                            Icon(Icons.Rounded.CleaningServices, contentDescription = "Kosongkan", tint = Ra.colors.danger)
                        }
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Cari rekaman atau postingan...", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textMuted) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Ra.colors.textMuted) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Semua", "Favorit", "Live", "Story", "Postingan", "Foto", "Audio").forEach { label ->
                    FilterChip(
                        selected = filter == label,
                        onClick = { filter = label },
                        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            item {
                SharedEmptyState(
                    icon = Icons.Rounded.CollectionsBookmark,
                    title = if (files.isEmpty()) "Pustaka Masih Kosong" else "Tidak Ada Hasil",
                    subtitle = if (files.isEmpty()) "Rekaman live maupun postingan yang kamu unduh di iPhone akan muncul di sini."
                    else "Coba ubah filter atau kata kunci pencarian.",
                )
            }
        } else {
            val grouped = filtered.groupBy { HumanizerCore.formatDateSectionHeader(it.first.dateModifiedSec) }
            grouped.forEach { (section, sectionItems) ->
                item { SharedSectionLabel(section) }
                items(sectionItems, key = { it.first.path }) { (file, info) ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().clickable {
                            if (file.mime.startsWith("image/")) {
                                viewingImage = file
                            } else {
                                if (!controller.bridge.openMediaPlayer(file)) {
                                    controller.showBanner("Format belum didukung pemutar bawaan; gunakan Bagikan untuk membuka via VLC / Files.")
                                }
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        color = Ra.colors.surface,
                        border = BorderStroke(1.dp, Ra.colors.outline),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                val thumbSource = when {
                                    file.mime.startsWith("image/") -> file.path
                                    !file.thumbnailPath.isNullOrBlank() -> file.thumbnailPath
                                    else -> null
                                }
                                Box(
                                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Ra.colors.surfaceHigh),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (thumbSource != null) {
                                        AsyncImage(
                                            model = thumbSource,
                                            contentDescription = info.title,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop,
                                        )
                                    }
                                    if (!file.mime.startsWith("image/")) {
                                        Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(28.dp))
                                    }
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        SharedMediaBadge(info.mediaType)
                                        SharedPlatformBadge(info.platformLabel)
                                    }
                                    Text(
                                        info.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = Ra.colors.text,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        buildList {
                                            add(info.dateTimeLabel)
                                            if (file.durationMs > 0L) add(HumanizerCore.formatElapsedDuration(file.durationMs))
                                            add(formatFileSize(file.sizeBytes))
                                        }.joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Ra.colors.textSecondary,
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(onClick = { controller.toggleFavoriteFile(file) }) {
                                    Icon(
                                        if (file.isFavorite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                                        contentDescription = "Favorit",
                                        tint = if (file.isFavorite) Ra.colors.sun else Ra.colors.textMuted,
                                    )
                                }
                                if (file.mime.startsWith("image/") || file.name.endsWith(".mp4", true)) {
                                    IconButton(onClick = { controller.saveFileToPhotos(file) }) {
                                        Icon(Icons.Rounded.PhotoLibrary, contentDescription = "Simpan ke Galeri iPhone", tint = Ra.colors.textSecondary)
                                    }
                                }
                                IconButton(onClick = { controller.bridge.shareFile(file) }) {
                                    Icon(Icons.Rounded.Share, contentDescription = "Bagikan", tint = Ra.colors.textSecondary)
                                }
                                IconButton(onClick = { infoTarget = file to info }) {
                                    Icon(Icons.Rounded.Info, contentDescription = "Info", tint = Ra.colors.textSecondary)
                                }
                                IconButton(onClick = { deleteTarget = file }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Hapus", tint = Ra.colors.danger)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    viewingImage?.let { imgFile ->
        Dialog(
            onDismissRequest = { viewingImage = null },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                AsyncImage(
                    model = imgFile.path,
                    contentDescription = imgFile.name,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
                Row(
                    modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { controller.saveFileToPhotos(imgFile) }) {
                        Text("Simpan Galeri", color = Color.White)
                    }
                    IconButton(onClick = { viewingImage = null }) {
                        Icon(Icons.Rounded.Close, contentDescription = "Tutup", tint = Color.White)
                    }
                }
            }
        }
    }

    infoTarget?.let { (file, info) ->
        AlertDialog(
            onDismissRequest = { infoTarget = null },
            containerColor = Ra.colors.surface,
            title = { Text("Detail Berkas", color = Ra.colors.text) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(info.title, style = MaterialTheme.typography.titleSmall, color = Ra.colors.text)
                    Text("Nama berkas: ${file.name}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                    Text("Ukuran: ${formatFileSize(file.sizeBytes)}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                    Text("Folder: Documents/RaKeepsake/${file.relativeDir}", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
                }
            },
            confirmButton = {
                TextButton(onClick = { infoTarget = null }) { Text("Tutup") }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = Ra.colors.surface,
            title = { Text("Hapus Berkas?", color = Ra.colors.text) },
            text = { Text("Berkas ${target.name} akan dihapus dari Pustaka iPhone.", color = Ra.colors.textSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        controller.deleteFile(target)
                        deleteTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.danger, contentColor = Color.White),
                ) { Text("Hapus") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Batal") }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = Ra.colors.surface,
            title = { Text("Kosongkan Pustaka?", color = Ra.colors.text) },
            text = { Text("Semua berkas lokal di aplikasi akan dihapus permanen.", color = Ra.colors.textSecondary) },
            confirmButton = {
                Button(
                    onClick = {
                        controller.clearAllFiles()
                        confirmClear = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.danger, contentColor = Color.White),
                ) { Text("Kosongkan") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Batal") }
            },
        )
    }
}

@Composable
fun SharedSettingsTab(
    controller: SharedAppController,
    bottomNavPadding: Dp = 16.dp,
) {
    val settings by controller.settings.collectAsState()
    val updateState by controller.updateState.collectAsState()
    var showAdvanced by remember { mutableStateOf(false) }
    var showQualityDialog by remember { mutableStateOf(false) }
    var showIntervalDialog by remember { mutableStateOf(false) }

    val qualityOptions = remember {
        listOf(
            IosOptionItem("ASLI", "Sumber asli", "Kualitas penuh sesuai siaran asli", badge = "Terbaik"),
            IosOptionItem("1080", "1080p", "Full HD tajam & jernih"),
            IosOptionItem("720", "720p", "Seimbang antara kualitas & ukuran berkas"),
            IosOptionItem("480", "480p", "Hemat penyimpanan & kuota"),
        )
    }
    val intervalOptions = remember {
        listOf(
            IosOptionItem(20, "20 detik", "Deteksi paling cepat saat live dimulai"),
            IosOptionItem(45, "45 detik", "Responsif dan tetap hemat daya"),
            IosOptionItem(60, "60 detik", "Interval standar pemantauan iOS", badge = "Disarankan"),
            IosOptionItem(120, "120 detik", "Sangat hemat baterai di latar belakang"),
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 16.dp, bottom = bottomNavPadding + 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                Text("Setelan", style = MaterialTheme.typography.displayLarge, color = Ra.colors.text)
                Text("Pengaturan perekam, Galeri iPhone, & sesi privat", style = MaterialTheme.typography.bodySmall, color = Ra.colors.textSecondary)
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("Pembaruan Aplikasi")
                IosSettingGroup {
                    val subtitle = when (val st = updateState) {
                        is SharedUpdateState.Checking -> "Memeriksa pembaruan terbaru..."
                        is SharedUpdateState.Available -> "Versi baru v${st.info.versionName} tersedia"
                        is SharedUpdateState.UpToDate -> st.note ?: "Sudah versi terbaru (v${controller.bridge.appVersionName})"
                        is SharedUpdateState.Error -> st.message
                        else -> "RaKeepsake v${controller.bridge.appVersionName} (build ${controller.bridge.appVersionCode})"
                    }
                    IosSettingRow(
                        title = "Cek Pembaruan",
                        subtitle = subtitle,
                        value = when (updateState) {
                            is SharedUpdateState.Checking -> "Memeriksa..."
                            is SharedUpdateState.Available -> "Unduh"
                            else -> "Cek"
                        },
                        valueColor = if (updateState is SharedUpdateState.Available) Ra.colors.sun else Ra.colors.textSecondary,
                        showChevron = true,
                        onClick = {
                            val st = updateState
                            if (st is SharedUpdateState.Available) {
                                controller.bridge.openExternalUrl(st.info.apkUrl.ifBlank { st.info.htmlUrl })
                            } else {
                                controller.checkForUpdates(manual = true)
                            }
                        },
                    )
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("Perekaman & Penyimpanan iPhone")
                IosSettingGroup {
                    IosSettingRow(
                        title = "Simpan Otomatis ke Apple Photos",
                        subtitle = "Salin MP4/Foto ke Galeri Photos iPhone setelah diunduh",
                        toggle = true,
                        toggleValue = settings.autoSaveToPhotos,
                        onToggle = { v -> controller.updateSettings { it.copy(autoSaveToPhotos = v) } },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Layar Tetap Menyala Saat Merekam",
                        subtitle = "Mencegah iOS memutus rekaman live berdurasi panjang",
                        toggle = true,
                        toggleValue = settings.keepAwakeOnLive,
                        onToggle = { v -> controller.updateSettings { it.copy(keepAwakeOnLive = v) } },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Kualitas Video Live",
                        subtitle = "Resolusi prioritas saat merekam siaran",
                        value = if (settings.quality == "ASLI") "Sumber asli" else "${settings.quality}p",
                        valueColor = Ra.colors.sun,
                        showChevron = true,
                        onClick = { showQualityDialog = true },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Interval Cek Live",
                        subtitle = "Seberapa sering pemantau memeriksa status live",
                        value = "${settings.pollSeconds} detik",
                        valueColor = Ra.colors.sun,
                        showChevron = true,
                        onClick = { showIntervalDialog = true },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Sertakan Audio saat Foto Slideshow",
                        subtitle = "Simpan audio latar postingan slide jika tersedia",
                        toggle = true,
                        toggleValue = settings.includeAudioOnPhoto,
                        onToggle = { v -> controller.updateSettings { it.copy(includeAudioOnPhoto = v) } },
                    )
                    IosSettingInsetDivider()
                    IosSettingRow(
                        title = "Daftar preset member",
                        subtitle = "Tampilkan pilihan cepat daftar member idol di menu Tambah Akun",
                        toggle = true,
                        toggleValue = settings.showMemberPresets,
                        onToggle = { v -> controller.updateSettings { it.copy(showMemberPresets = v) } },
                    )
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                IosSectionLabel("Lanjutan · Session Privat & Akun")
                IosSettingGroup {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showAdvanced = !showAdvanced }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Pengaturan Session Privat",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = Ra.colors.text,
                            )
                            Text(
                                "TikTok, X/Twitter, dan Instagram Session ID",
                                style = MaterialTheme.typography.bodySmall,
                                color = Ra.colors.textMuted,
                            )
                        }
                        Icon(
                            imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null,
                            tint = Ra.colors.textSecondary,
                        )
                    }

                    if (showAdvanced) {
                        IosSettingInsetDivider()
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            SharedSecretField(
                                label = "TikTok Session ID",
                                placeholder = "Isi cookie sessionid...",
                                helper = "Opsional untuk Story & konten dengan batas usia.",
                                value = settings.tiktokCookie,
                                onSave = { v ->
                                    controller.updateSettings { it.copy(tiktokCookie = v) }
                                    controller.showBanner(if (v.isBlank()) "Session ID TikTok dikosongkan." else "Session ID TikTok disimpan.")
                                },
                            )
                            SharedSecretField(
                                label = "Twitter / X Session ID",
                                placeholder = "Isi cookie auth_token...",
                                helper = "Untuk akun X privat yang sudah Anda follow dan ACC (opsional tambahkan ct0=...).",
                                value = settings.twitterSession,
                                onSave = { v ->
                                    controller.updateSettings { it.copy(twitterSession = v) }
                                    controller.showBanner(if (v.isBlank()) "Session ID X/Twitter dikosongkan." else "Session ID X/Twitter disimpan.")
                                },
                            )
                            SharedSecretField(
                                label = "Instagram Session ID",
                                placeholder = "Isi cookie sessionid...",
                                helper = "Untuk Post/Carousel/Reels/Story & Live akun Instagram privat yang sudah Anda follow dan ACC.",
                                value = settings.instagramSession,
                                onSave = { v ->
                                    val clean = id.rakeepsake.shared.net.SharedInstagramResolver.normalizeSessionInput(v)
                                    controller.updateSettings { it.copy(instagramSession = clean) }
                                    if (clean.isBlank()) {
                                        controller.showBanner("Session ID Instagram dikosongkan.")
                                    } else {
                                        controller.verifyInstagramSession(clean)
                                    }
                                },
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        controller.showBanner(
                                            "Login WebView belum didukung di iOS. Masuk ke instagram.com lewat Safari, salin cookie sessionid, tempel di atas lalu tekan Tes Session IG.",
                                        )
                                    },
                                ) {
                                    Text("Login Instagram")
                                }
                                if (settings.instagramSession.isNotBlank()) {
                                    OutlinedButton(onClick = { controller.verifyInstagramSession() }) {
                                        Text("Tes Session IG")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showQualityDialog) {
        IosFloatingOptionPickerDialog(
            title = "Kualitas Video Live",
            subtitle = "Pilih resolusi prioritas saat merekam",
            options = qualityOptions,
            selectedValue = settings.quality,
            onSelect = { q ->
                controller.updateSettings { it.copy(quality = q) }
                showQualityDialog = false
            },
            onDismiss = { showQualityDialog = false },
        )
    }

    if (showIntervalDialog) {
        IosFloatingOptionPickerDialog(
            title = "Interval Cek Live",
            subtitle = "Frekuensi pemeriksaan status siaran kreator",
            options = intervalOptions,
            selectedValue = settings.pollSeconds,
            onSelect = { sec ->
                controller.updateSettings { it.copy(pollSeconds = sec) }
                showIntervalDialog = false
            },
            onDismiss = { showIntervalDialog = false },
        )
    }
}
