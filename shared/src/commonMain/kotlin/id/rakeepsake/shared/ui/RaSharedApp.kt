package id.rakeepsake.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import id.rakeepsake.shared.SharedAppController
import id.rakeepsake.shared.SharedUpdateState
import id.rakeepsake.shared.net.SharedPlatformApi
import kotlin.math.abs

@Composable
fun RaSharedApp(controller: SharedAppController) {
    RaSharedTheme {
        var tabIdx by rememberSaveable { mutableIntStateOf(0) }
        var accountsAddTrigger by remember { mutableIntStateOf(0) }
        val snackbarHostState = remember { SnackbarHostState() }
        val banner by controller.bannerMessage.collectAsState()
        val pendingUrl by controller.pendingIncomingUrl.collectAsState()
        val updateState by controller.updateState.collectAsState()
        var showLaunchSplash by rememberSaveable { mutableStateOf(pendingUrl == null) }
        var mainUiMounted by remember { mutableStateOf(!showLaunchSplash) }
        LaunchedEffect(showLaunchSplash, pendingUrl) {
            if (!showLaunchSplash || pendingUrl != null) {
                mainUiMounted = true
            } else if (!mainUiMounted) {
                kotlinx.coroutines.delay(260L)
                mainUiMounted = true
            }
        }

        val focusManager = LocalFocusManager.current
        val currentTabState = remember { mutableIntStateOf(tabIdx) }
        currentTabState.intValue = tabIdx
        val openedTabs = remember {
            mutableStateListOf(false, false, false, false, false).also {
                it[tabIdx] = true
            }
        }
        if (!openedTabs[tabIdx]) {
            openedTabs[tabIdx] = true
        }
        val navScrollState = rememberRaNavScrollState()
        val swipeState = rememberRaTabSwipeState(
            tabOrder = SharedTabVisualOrder,
            initialTabId = tabIdx,
        )
        val selectTabImmediate: (Int) -> Unit = remember(swipeState) {
            { next ->
                if (tabIdx != next) {
                    swipeState.snapToTabImmediate(next)
                    tabIdx = next
                }
            }
        }
        val bottomNavPadding = rememberRaNavBarBottomPadding()
        LaunchedEffect(tabIdx) {
            focusManager.clearFocus(force = true)
            navScrollState.expand()
            swipeState.syncExternalTab(tabIdx)
        }

        LaunchedEffect(banner) {
            val msg = banner ?: return@LaunchedEffect
            snackbarHostState.showSnackbar(msg)
            controller.consumeBanner()
        }

        LaunchedEffect(pendingUrl) {
            val u = pendingUrl ?: return@LaunchedEffect
            tabIdx = 1 // Langsung pindah ke tab Postingan untuk menempel / memproses tautan
            val profileTarget = SharedPlatformApi.detectBulkProfileTarget(u)
            if (profileTarget != null) {
                controller.requestBulkArchiveConfirm(profileTarget.first, profileTarget.second)
            } else {
                controller.enqueueManualUrl(u)
            }
            controller.consumePendingIncomingUrl()
        }

        Box(modifier = Modifier.fillMaxSize().background(Ra.colors.bg)) {
            if (mainUiMounted) {
                CompositionLocalProvider(LocalRaNavScrollState provides navScrollState) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .statusBarsPadding()
                            .raTabHorizontalSwipe(
                                state = swipeState,
                                enabled = updateState !is SharedUpdateState.Available,
                                onPreviewSlot = { previewTabId ->
                                    if (!openedTabs[previewTabId]) {
                                        openedTabs[previewTabId] = true
                                    }
                                },
                                onCommitTab = { tabIdx = it },
                            )
                            .nestedScroll(navScrollState.nestedScrollConnection),
                    ) {
                        for (i in 0..4) {
                            if (!openedTabs[i]) continue
                            key(i) {
                                RetainedSharedTabSlot(
                                    tabIndex = i,
                                    currentTabState = currentTabState,
                                    swipeState = swipeState,
                                ) {
                                    when (i) {
                                        0 -> SharedLiveTab(controller, onGoAccounts = { tabIdx = 3 }, bottomNavPadding = bottomNavPadding)
                                        1 -> SharedPostsTab(controller, bottomNavPadding = bottomNavPadding)
                                        2 -> SharedLibraryTab(controller, bottomNavPadding = bottomNavPadding)
                                        3 -> SharedAccountsTab(
                                            controller = controller,
                                            bottomNavPadding = bottomNavPadding,
                                            openAddTrigger = accountsAddTrigger,
                                            hideFab = navScrollState.isCollapsed,
                                        )
                                        4 -> SharedSettingsTab(controller, bottomNavPadding = bottomNavPadding)
                                    }
                                }
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    SharedNavBarOverlay(
                        controller = controller,
                        tabIdx = tabIdx,
                        navScrollState = navScrollState,
                        swipeState = swipeState,
                        onSelectTab = selectTabImmediate,
                        onAddAccount = { accountsAddTrigger++ },
                    )
                }
            }

            if (showLaunchSplash) {
                SharedLaunchSplashOverlay(
                    onFinished = {
                        showLaunchSplash = false
                        mainUiMounted = true
                    },
                )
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
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SharedUpdateChangelogBox(
                            versionName = avail.info.versionName,
                            changelog = avail.info.changelog,
                            containerColor = Ra.colors.surfaceAlt,
                            maxHeight = 240.dp,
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

@Composable
private fun RetainedSharedTabSlot(
    tabIndex: Int,
    currentTabState: State<Int>,
    swipeState: RaTabSwipeState,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                layout(placeable.width, placeable.height) {
                    val active = currentTabState.value == tabIndex
                    placeable.placeRelative(0, 0, zIndex = if (active) 1f else 0f)
                }
            }
            .graphicsLayer {
                val rel = swipeState.relativeOffsetForSlot(tabIndex)
                val visible = abs(rel) < 0.999f
                alpha = if (visible) 1f else 0f
                translationX = if (visible) rel * size.width else 0f
            }
            .focusProperties {
                canFocus = currentTabState.value == tabIndex
            }
            .pointerInput(tabIndex) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (currentTabState.value != tabIndex) {
                            event.changes.forEach { it.consume() }
                        }
                    }
                }
            },
    ) {
        content()
    }
}

@Composable
private fun SharedNavBarOverlay(
    controller: SharedAppController,
    tabIdx: Int,
    navScrollState: RaNavScrollState,
    swipeState: RaTabSwipeState,
    onSelectTab: (Int) -> Unit,
    onAddAccount: () -> Unit,
) {
    val liveNow by controller.liveNow.collectAsState()
    val activeBytes by controller.activeRecordBytes.collectAsState()
    val hasActiveLive = liveNow.isNotEmpty() || activeBytes.isNotEmpty()

    val tabs = remember(hasActiveLive) {
        defaultRaNavTabs(
            liveId = 0,
            postsId = 1,
            libraryId = 2,
            accountsId = 3,
            settingsId = 4,
            hasActiveLive = hasActiveLive,
        )
    }
    val addAccountAction = remember(onAddAccount) {
        RaNavPrimaryAction(
            icon = Icons.Filled.Add,
            contentDescription = "Tambah akun",
            onClick = onAddAccount,
        )
    }

    SharedXStyleNavBar(
        tabs = tabs,
        selectedId = tabIdx,
        onSelect = onSelectTab,
        isCollapsed = navScrollState.isCollapsed,
        onExpand = { navScrollState.expand() },
        primaryAction = if (tabIdx == 3) addAccountAction else null,
        isSwipeActive = swipeState.isTransitioning,
        swipeOffsetProvider = { swipeState.currentPageOffset },
    )
}
