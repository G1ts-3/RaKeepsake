package id.rakeepsake.ui

import android.animation.ValueAnimator
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import id.rakeepsake.R
import id.rakeepsake.data.AppContainer
import id.rakeepsake.monitor.LiveStateHolder
import id.rakeepsake.net.AppUpdater
import id.rakeepsake.util.Storage
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Scaffold utama RaKeepsake:
 * - Tiap tab dibungkus ComposeView malas (lazy) di dalam FrameLayout agar perpindahan antar tab cukup
 *   mengubah visibilitas Android View (`View.VISIBLE` / `View.GONE`) tanpa membangun ulang semantik,
 *   display-list gambar, atau SlotTable layar lain.
 * - State hangat (akun, pustaka, postingan, pengaturan) di-cache di `AppContainer` + `ComposeView` terpisah.
 * - Lencana & animasi navbar terisolasi agar tidak memicu rekomposisi layar konten maupun jank animasi frame.
 */
@Composable
fun RaScaffold(
    container: AppContainer,
    initialTab: Int,
    pendingLink: String?,
    onLinkConsumed: () -> Unit,
    onRequestNotif: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(initialTab.coerceIn(0, 4)) }
    LaunchedEffect(initialTab) {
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

    val onNavigateToAccounts = remember {
        { tab = 3 }
    }
    val onSelectTab: (Int) -> Unit = remember {
        { next ->
            if (tab != next) {
                tab = next
            }
        }
    }

    val parentCtx = rememberCompositionContext()
    val tabViews = remember { arrayOfNulls<ComposeView>(5) }
    val lastTabRef = remember { intArrayOf(-1) }
    val currentTab = tab

    Box(Modifier.fillMaxSize().background(Ra.colors.bg)) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                ),
        ) {
            Box(Modifier.weight(1f)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        FrameLayout(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                        }
                    },
                    update = { containerView ->
                        val prev = lastTabRef[0]
                        if (prev in 0..4 && prev != currentTab) {
                            tabViews[prev]?.let { oldView ->
                                if (oldView.hasFocus()) {
                                    oldView.clearFocus()
                                    val imm = oldView.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                                    imm?.hideSoftInputFromWindow(oldView.windowToken, 0)
                                }
                                if (oldView.visibility != View.GONE) {
                                    oldView.visibility = View.GONE
                                }
                            }
                        }
                        var cv = tabViews[currentTab]
                        if (cv == null) {
                            val targetTab = currentTab
                            cv = ComposeView(containerView.context).apply {
                                layoutParams = FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                                setParentCompositionContext(parentCtx)
                                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                                setContent {
                                    when (targetTab) {
                                        0 -> PostScreen(
                                            container = container,
                                            modifier = Modifier.fillMaxSize(),
                                            pendingLink = pendingLinkState.value,
                                            onLinkConsumed = { latestOnLinkConsumed.value() },
                                            snackbarHostState = snackbarHostState,
                                        )
                                        1 -> LibraryScreen(
                                            container = container,
                                            modifier = Modifier.fillMaxSize(),
                                            snackbarHostState = snackbarHostState,
                                            isActiveTab = true,
                                            isActiveFlow = libraryActiveFlow,
                                            onOpenMedia = { entry, title -> mediaViewerPayload = entry to title },
                                        )
                                        2 -> LiveScreen(
                                            container = container,
                                            modifier = Modifier.fillMaxSize(),
                                            isActiveTab = true,
                                            isActiveFlow = liveActiveFlow,
                                            onNavigateToAccounts = onNavigateToAccounts,
                                        )
                                        3 -> AccountsScreen(
                                            container = container,
                                            modifier = Modifier.fillMaxSize(),
                                            isActiveTab = true,
                                            isActiveFlow = accountsActiveFlow,
                                        )
                                        else -> SettingsScreen(
                                            container = container,
                                            modifier = Modifier.fillMaxSize(),
                                            onRequestNotif = onRequestNotif,
                                            isActiveTab = true,
                                            isActiveFlow = settingsActiveFlow,
                                        )
                                    }
                                }
                            }
                            tabViews[targetTab] = cv
                            containerView.addView(cv)
                        } else if (cv.visibility != View.VISIBLE) {
                            cv.visibility = View.VISIBLE
                        }
                        lastTabRef[0] = currentTab
                    },
                )

                SnackbarHost(
                    hostState = snackbarHostState,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) { data ->
                    Snackbar(
                        snackbarData = data,
                        containerColor = Ra.colors.surfaceHigh,
                        contentColor = Ra.colors.text,
                        actionColor = Ra.colors.sun,
                        shape = RoundedCornerShape(14.dp),
                    )
                }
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
                container = container,
                current = tab,
                onSelect = onSelectTab,
            )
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

private val NavTabSpecs = listOf(
    TabSpec("Live", R.drawable.ic_nav_live),
    TabSpec("Postingan", R.drawable.ic_nav_postingan),
    TabSpec("Pustaka", R.drawable.ic_nav_pustaka),
    TabSpec("Akun", R.drawable.ic_nav_akun),
    TabSpec("Setelan", R.drawable.ic_nav_setelan),
)
private val NavScreenIndices = intArrayOf(2, 0, 1, 3, 4)
private val NavInactiveColor = Color(0xFFEDE0DA)
private val NavSurfaceBorder = BorderStroke(1.dp, Color(0xFF322822))
private val NavAnimatorsEnabled by lazy(LazyThreadSafetyMode.NONE) {
    runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
}

/** Kontainer terisolasi untuk lencana navbar agar pembaruan status live/unduh tidak memicu rekomposisi layar konten. */
@Composable
private fun RaNavBarContainer(
    container: AppContainer,
    current: Int,
    onSelect: (Int) -> Unit,
) {
    val recentPosts by container.recentPostsFlow.collectAsState()
    val updateState by container.updater.state.collectAsState()
    val activeDownloadCount = remember(recentPosts) {
        recentPosts.count { it.status == "DOWNLOADING" || it.status == "QUEUED" }
    }
    val hasUpdateBadge = remember(updateState) {
        updateState is AppUpdater.UpdateState.Available ||
            updateState is AppUpdater.UpdateState.ReadyToInstall ||
            updateState is AppUpdater.UpdateState.Downloading
    }
    val liveActiveCount by produceState(initialValue = countLiveActive()) {
        while (true) {
            delay(2500L)
            val next = countLiveActive()
            if (value != next) value = next
        }
    }

    RaNavBar(
        current = current,
        liveBadge = liveActiveCount,
        downloadBadge = activeDownloadCount,
        updateBadge = hasUpdateBadge,
        onSelect = onSelect,
    )
}

private data class TabSpec(
    val label: String,
    val iconRes: Int,
)

@Composable
fun RaNavBar(
    current: Int,
    liveBadge: Int,
    downloadBadge: Int = 0,
    updateBadge: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    val pulseAlphaState: State<Float>? = if (liveBadge > 0 && NavAnimatorsEnabled) {
        val t = rememberInfiniteTransition(label = "nav_live_pulse")
        t.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
            label = "nav_pulse_alpha",
        )
    } else null

    val activeLabelStyle = MaterialTheme.typography.labelMedium.let { base ->
        remember(base) { base.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.1.sp) }
    }
    val inactiveLabelStyle = MaterialTheme.typography.labelMedium.let { base ->
        remember(base) { base.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp) }
    }
    val badgeTextStyle = MaterialTheme.typography.labelMedium.let { base ->
        remember(base) { base.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold) }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(bottom = 12.dp)
            .padding(WindowInsets.navigationBars.asPaddingValues()),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            color = Ra.colors.navBg,
            shape = CircleShape,
            border = NavSurfaceBorder,
            shadowElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NavTabSpecs.forEachIndexed { i, spec ->
                    val targetIdx = NavScreenIndices[i]
                    val active = current == targetIdx
                    val itemColor = if (active) Ra.colors.sun else NavInactiveColor

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                onSelect(targetIdx)
                            },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                painter = painterResource(spec.iconRes),
                                contentDescription = spec.label,
                                tint = itemColor,
                                modifier = Modifier.size(22.dp),
                            )
                            if (i == 0 && liveBadge > 0) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 9.dp, y = (-4).dp)
                                        .graphicsLayer { alpha = pulseAlphaState?.value ?: 1f }
                                        .background(Ra.colors.live, CircleShape)
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                ) {
                                    Text(
                                        text = "$liveBadge",
                                        color = Color.White,
                                        style = badgeTextStyle,
                                    )
                                }
                            } else if (i == 1 && downloadBadge > 0) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 9.dp, y = (-4).dp)
                                        .background(Ra.colors.sun, CircleShape)
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                ) {
                                    Text(
                                        text = "$downloadBadge",
                                        color = Ra.colors.onSun,
                                        style = badgeTextStyle,
                                    )
                                }
                            } else if (i == 4 && updateBadge) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 3.dp, y = (-2).dp)
                                        .size(8.dp)
                                        .background(Ra.colors.sun, CircleShape),
                                )
                            }
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = spec.label,
                            style = if (active) activeLabelStyle else inactiveLabelStyle,
                            color = itemColor,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Spacer(Modifier.height(2.dp))
                        Box(
                            modifier = Modifier
                                .size(4.dp)
                                .background(
                                    color = if (active) Ra.colors.sun else Color.Transparent,
                                    shape = CircleShape,
                                ),
                        )
                    }
                }
            }
        }
    }
}
