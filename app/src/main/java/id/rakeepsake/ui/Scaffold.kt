package id.rakeepsake.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import id.rakeepsake.data.AppContainer
import id.rakeepsake.monitor.LiveStateHolder
import id.rakeepsake.net.AppUpdater
import id.rakeepsake.shared.ui.AndroidTabVisualOrder
import id.rakeepsake.shared.ui.LocalRaNavScrollState
import id.rakeepsake.shared.ui.RaNavPrimaryAction
import id.rakeepsake.shared.ui.RaNavScrollState
import id.rakeepsake.shared.ui.RaTabSwipeState
import id.rakeepsake.shared.ui.SharedXStyleNavBar
import id.rakeepsake.shared.ui.defaultRaNavTabs
import id.rakeepsake.shared.ui.raTabHorizontalSwipe
import id.rakeepsake.shared.ui.rememberRaNavBarBottomPadding
import id.rakeepsake.shared.ui.rememberRaNavScrollState
import id.rakeepsake.shared.ui.rememberRaTabSwipeState
import id.rakeepsake.util.Storage
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Scaffold utama RaKeepsake:
 * - Tiap tab dikomposisi malas (lazy) saat pertama dibuka dan dipertahankan di memori (`SlotTable` &
 *   `RenderNode` tetap hangat dengan `graphicsLayer { alpha }` + penempatan `zIndex` di fase draw/place)
 *   tanpa overdraw background ganda maupun `AndroidView.requestLayout()`, sehingga perpindahan antar tab
 *   tidak membongkar komposisi atau merekam ulang display-list tab lain.
 */
@Composable
fun RaScaffold(
    container: AppContainer,
    initialTab: Int,
    pendingLink: String?,
    onLinkConsumed: () -> Unit,
    onRequestNotif: () -> Unit,
    tabRequestNonce: Int = 0,
) {
    var tab by remember { mutableIntStateOf(initialTab.coerceIn(0, 4)) }
    LaunchedEffect(initialTab, tabRequestNonce) {
        tab = initialTab.coerceIn(0, 4)
    }

    val snackbarHostState = remember { SnackbarHostState() }
    var mediaViewerPayload by remember { mutableStateOf<Pair<Storage.LibEntry, String>?>(null) }

    val latestOnLinkConsumed = rememberUpdatedState(onLinkConsumed)
    val pendingLinkState = remember { mutableStateOf(pendingLink) }
    pendingLinkState.value = pendingLink

    val libraryActiveFlow = remember { MutableStateFlow(tab == 1 && mediaViewerPayload == null) }
    val liveActiveFlow = remember { MutableStateFlow(tab == 2 && mediaViewerPayload == null) }
    val accountsActiveFlow = remember { MutableStateFlow(tab == 3 && mediaViewerPayload == null) }
    val settingsActiveFlow = remember { MutableStateFlow(tab == 4 && mediaViewerPayload == null) }

    val viewerOpen = mediaViewerPayload != null
    libraryActiveFlow.value = (tab == 1 && !viewerOpen)
    liveActiveFlow.value = (tab == 2 && !viewerOpen)
    accountsActiveFlow.value = (tab == 3 && !viewerOpen)
    settingsActiveFlow.value = (tab == 4 && !viewerOpen)

    val swipeState = rememberRaTabSwipeState(
        tabOrder = AndroidTabVisualOrder,
        initialTabId = tab,
    )
    val onNavigateToAccounts = remember(swipeState) {
        {
            swipeState.snapToTabImmediate(3)
            tab = 3
        }
    }
    val onSelectTab: (Int) -> Unit = remember(swipeState) {
        { next ->
            if (tab != next) {
                swipeState.snapToTabImmediate(next)
                tab = next
            }
        }
    }

    val focusManager = LocalFocusManager.current
    val currentTabState = remember { mutableIntStateOf(tab) }
    currentTabState.intValue = tab
    val openedTabs = remember {
        mutableStateListOf(false, false, false, false, false).also {
            it[tab] = true
        }
    }
    if (!openedTabs[tab]) {
        openedTabs[tab] = true
    }

    val navScrollState = rememberRaNavScrollState()
    LaunchedEffect(tab) {
        focusManager.clearFocus(force = true)
        navScrollState.expand()
        swipeState.syncExternalTab(tab)
    }
    val bottomNavPadding = rememberRaNavBarBottomPadding()
    val accountsAddTriggerState = remember { mutableIntStateOf(0) }
    val onLinkConsumedCallback = remember {
        { latestOnLinkConsumed.value() }
    }
    val onOpenMediaCallback = remember {
        { entry: Storage.LibEntry, title: String -> mediaViewerPayload = entry to title }
    }

    Box(Modifier.fillMaxSize().background(Ra.colors.bg)) {
        Box(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                ),
        ) {
            CompositionLocalProvider(LocalRaNavScrollState provides navScrollState) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .raTabHorizontalSwipe(
                            state = swipeState,
                            enabled = !viewerOpen,
                            onPreviewSlot = { previewTabId ->
                                if (!openedTabs[previewTabId]) {
                                    openedTabs[previewTabId] = true
                                }
                            },
                            onCommitTab = onSelectTab,
                        )
                        .nestedScroll(navScrollState.nestedScrollConnection),
                ) {
                    for (tabIndex in 0..4) {
                        if (!openedTabs[tabIndex]) continue
                        key(tabIndex) {
                            val slotIndex = remember(tabIndex) {
                                swipeState.slotForTabId(tabIndex)
                            }
                            RetainedTabSlot(
                                tabIndex = tabIndex,
                                slotIndex = slotIndex,
                                currentTabState = currentTabState,
                                swipeState = swipeState,
                            ) {
                                when (tabIndex) {
                                    0 -> PostScreen(
                                        container = container,
                                        modifier = Modifier.fillMaxSize(),
                                        pendingLink = pendingLinkState.value,
                                        onLinkConsumed = onLinkConsumedCallback,
                                        snackbarHostState = snackbarHostState,
                                        bottomNavPadding = bottomNavPadding,
                                    )
                                    1 -> LibraryScreen(
                                        container = container,
                                        modifier = Modifier.fillMaxSize(),
                                        snackbarHostState = snackbarHostState,
                                        isActiveTab = true,
                                        isActiveFlow = libraryActiveFlow,
                                        onOpenMedia = onOpenMediaCallback,
                                        bottomNavPadding = bottomNavPadding,
                                    )
                                    2 -> LiveScreen(
                                        container = container,
                                        modifier = Modifier.fillMaxSize(),
                                        isActiveTab = true,
                                        isActiveFlow = liveActiveFlow,
                                        onNavigateToAccounts = onNavigateToAccounts,
                                        bottomNavPadding = bottomNavPadding,
                                    )
                                    3 -> AccountsScreen(
                                        container = container,
                                        modifier = Modifier.fillMaxSize(),
                                        isActiveTab = true,
                                        isActiveFlow = accountsActiveFlow,
                                        bottomNavPadding = bottomNavPadding,
                                        openAddTrigger = accountsAddTriggerState.intValue,
                                    )
                                    else -> SettingsScreen(
                                        container = container,
                                        modifier = Modifier.fillMaxSize(),
                                        onRequestNotif = onRequestNotif,
                                        isActiveTab = true,
                                        isActiveFlow = settingsActiveFlow,
                                        bottomNavPadding = bottomNavPadding,
                                    )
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
                ) { data ->
                    Snackbar(
                        snackbarData = data,
                        containerColor = Ra.colors.surfaceHigh,
                        contentColor = Ra.colors.text,
                        actionColor = Ra.colors.sun,
                        shape = RoundedCornerShape(14.dp),
                    )
                }

                RaUpdateBannerContainer(
                    container = container,
                    currentTab = tab,
                    onOpenSettingsUpdate = {
                        container.updater.requestOpenDialog()
                        onSelectTab(4)
                    },
                )

                RaNavBarContainer(
                    current = tab,
                    navScrollState = navScrollState,
                    swipeState = swipeState,
                    onSelect = onSelectTab,
                    onAddAccount = { accountsAddTriggerState.intValue++ },
                )
            }
        }

        mediaViewerPayload?.let { (entry, title) ->
            FullScreenMediaViewer(
                entry = entry,
                humanTitle = title,
                onDismiss = { mediaViewerPayload = null },
                onRepaired = { container.refreshLibrary() },
                modifier = Modifier.fillMaxSize().zIndex(50f),
            )
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RetainedTabSlot(
    tabIndex: Int,
    slotIndex: Int,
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
                val rel = swipeState.relativeOffsetForSlot(slotIndex)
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

/** Banner pengingat ringan di atas navbar jika versi baru terdeteksi dan belum ditutup. */
@Composable
private fun RaUpdateBannerContainer(
    container: AppContainer,
    currentTab: Int,
    onOpenSettingsUpdate: () -> Unit,
) {
    val updateState by container.updater.state.collectAsState()
    var dismissedTag by remember { mutableStateOf<String?>(null) }

    val bannerInfo: Pair<String, String>? = when (val st = updateState) {
        is AppUpdater.UpdateState.Available -> st.info.tagName to "Versi baru v${st.info.versionName} tersedia"
        is AppUpdater.UpdateState.ReadyToInstall -> st.info.tagName to "Pembaruan v${st.info.versionName} siap dipasang"
        is AppUpdater.UpdateState.Downloading -> {
            val pct = if (st.totalBytes > 0L) ((st.downloadedBytes * 100L) / st.totalBytes).coerceIn(0L, 100L) else 0L
            st.info.tagName to "Mengunduh v${st.info.versionName} ($pct%)…"
        }
        else -> null
    }

    if (currentTab != 4 && bannerInfo != null && dismissedTag != bannerInfo.first) {
        Surface(
            color = Ra.colors.surfaceHigh,
            shape = RoundedCornerShape(16.dp),
            border = BorderStroke(1.dp, Ra.colors.sun.copy(alpha = 0.5f)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.SystemUpdate, contentDescription = null, tint = Ra.colors.sun, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = bannerInfo.second,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = Ra.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onOpenSettingsUpdate,
                    colors = ButtonDefaults.buttonColors(containerColor = Ra.colors.sun, contentColor = Ra.colors.onSun),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.heightIn(min = 36.dp),
                ) {
                    Text(
                        text = if (updateState is AppUpdater.UpdateState.ReadyToInstall) "Pasang" else "Update",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    )
                }
                IconButton(
                    onClick = { dismissedTag = bannerInfo.first },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Tutup pengingat", tint = Ra.colors.textMuted, modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

private fun countLiveActive(): Int {
    val rec = LiveStateHolder.recording
    val live = LiveStateHolder.liveNow
    var count = rec.size
    for (id in live.keys) {
        if (!rec.containsKey(id)) count++
    }
    return count
}

/** Kontainer terisolasi untuk status titik Live & gulir navbar agar tidak memicu rekomposisi layar konten. */
@Composable
private fun RaNavBarContainer(
    current: Int,
    navScrollState: RaNavScrollState,
    swipeState: RaTabSwipeState,
    onSelect: (Int) -> Unit,
    onAddAccount: () -> Unit,
) {
    val liveActiveCount by produceState(initialValue = countLiveActive()) {
        while (true) {
            delay(2500L)
            val next = countLiveActive()
            if (value != next) value = next
        }
    }
    val addAccountAction = remember(onAddAccount) {
        RaNavPrimaryAction(
            icon = Icons.Filled.Add,
            contentDescription = "Tambah akun",
            onClick = onAddAccount,
        )
    }

    RaNavBar(
        current = current,
        liveBadge = liveActiveCount,
        onSelect = onSelect,
        isCollapsed = navScrollState.isCollapsed,
        onExpand = { navScrollState.expand() },
        primaryAction = if (current == 3) addAccountAction else null,
        isSwipeActive = swipeState.isTransitioning,
        swipeOffsetProvider = { swipeState.currentPageOffset },
    )
}

@Composable
fun RaNavBar(
    current: Int,
    liveBadge: Int,
    downloadBadge: Int = 0,
    updateBadge: Boolean = false,
    onSelect: (Int) -> Unit,
    isCollapsed: Boolean = false,
    onExpand: () -> Unit = {},
    primaryAction: RaNavPrimaryAction? = null,
    isSwipeActive: Boolean = false,
    swipeOffsetProvider: (() -> Float)? = null,
) {
    val tabs = remember(liveBadge > 0) {
        defaultRaNavTabs(
            liveId = 2,
            postsId = 0,
            libraryId = 1,
            accountsId = 3,
            settingsId = 4,
            hasActiveLive = liveBadge > 0,
        )
    }
    SharedXStyleNavBar(
        tabs = tabs,
        selectedId = current,
        onSelect = onSelect,
        isCollapsed = isCollapsed,
        onExpand = onExpand,
        primaryAction = primaryAction,
        accentColor = Ra.colors.sun,
        onAccentColor = Ra.colors.onSun,
        liveDotColor = Ra.colors.live,
        navBgColor = Ra.colors.navBg,
        isSwipeActive = isSwipeActive,
        swipeOffsetProvider = swipeOffsetProvider,
    )
}
