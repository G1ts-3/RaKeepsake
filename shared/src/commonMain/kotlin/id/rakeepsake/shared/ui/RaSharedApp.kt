package id.rakeepsake.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import id.rakeepsake.shared.SharedAppController
import id.rakeepsake.shared.SharedUpdateState

private data class NavTab(val label: String, val icon: ImageVector)

@Composable
fun RaSharedApp(controller: SharedAppController) {
    RaSharedTheme {
        var tabIdx by rememberSaveable { mutableIntStateOf(0) }
        val snackbarHostState = remember { SnackbarHostState() }
        val banner by controller.bannerMessage.collectAsState()
        val pendingUrl by controller.pendingIncomingUrl.collectAsState()
        val updateState by controller.updateState.collectAsState()

        LaunchedEffect(banner) {
            val msg = banner ?: return@LaunchedEffect
            snackbarHostState.showSnackbar(msg)
            controller.consumeBanner()
        }

        LaunchedEffect(pendingUrl) {
            val u = pendingUrl ?: return@LaunchedEffect
            tabIdx = 1 // Langsung pindah ke tab Postingan untuk menempel / memproses tautan
            controller.enqueueManualUrl(u)
            controller.consumePendingIncomingUrl()
        }

        val tabs = remember {
            listOf(
                NavTab("Live", Icons.Rounded.Podcasts),
                NavTab("Postingan", Icons.Rounded.Download),
                NavTab("Pustaka", Icons.Rounded.CollectionsBookmark),
                NavTab("Akun", Icons.Rounded.Groups),
                NavTab("Setelan", Icons.Rounded.Settings),
            )
        }

        Scaffold(
            modifier = Modifier.fillMaxSize().background(Ra.colors.bg),
            containerColor = Ra.colors.bg,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                Surface(
                    color = Ra.colors.navBg,
                    tonalElevation = 4.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        tabs.forEachIndexed { idx, tab ->
                            val selected = idx == tabIdx
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (selected) Ra.colors.sun.copy(alpha = 0.16f) else androidx.compose.ui.graphics.Color.Transparent,
                                    )
                                    .clickable { tabIdx = idx }
                                    .padding(vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    tint = if (selected) Ra.colors.sun else Ra.colors.textMuted,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(Modifier.height(3.dp))
                                Text(
                                    text = tab.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (selected) Ra.colors.sun else Ra.colors.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(innerPadding),
            ) {
                when (tabIdx) {
                    0 -> SharedLiveTab(controller, onGoAccounts = { tabIdx = 3 })
                    1 -> SharedPostsTab(controller)
                    2 -> SharedLibraryTab(controller)
                    3 -> SharedAccountsTab(controller)
                    4 -> SharedSettingsTab(controller)
                }
            }
        }

        val avail = updateState as? SharedUpdateState.Available
        if (avail != null) {
            AlertDialog(
                onDismissRequest = { controller.checkForUpdates(manual = false) },
                containerColor = Ra.colors.surface,
                title = {
                    Text("Pembaruan Tersedia (v${avail.info.versionName})", color = Ra.colors.text)
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            avail.info.changelog,
                            style = MaterialTheme.typography.bodySmall,
                            color = Ra.colors.textSecondary,
                        )
                        Text(
                            "Unduh berkas ${avail.info.apkFileName} dari GitHub Releases lalu pasang ulang lewat Sideloadly, AltStore, atau SideStore.",
                            style = MaterialTheme.typography.labelMedium,
                            color = Ra.colors.sun,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            val target = avail.info.apkUrl.ifBlank { avail.info.htmlUrl }
                            if (target.isNotBlank()) controller.bridge.openExternalUrl(target)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                    ) {
                        Text("Buka Rilis GitHub")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { controller.checkForUpdates(manual = false) }) {
                        Text("Nanti")
                    }
                },
            )
        }
    }
}
