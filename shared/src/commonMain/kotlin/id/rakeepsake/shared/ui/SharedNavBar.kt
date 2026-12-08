package id.rakeepsake.shared.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Podcasts
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp

/** Spesifikasi satu item tab untuk navbar kapsul melayang gaya X. */
@Immutable
data class RaNavTabItem(
    val id: Int,
    val label: String,
    val activeIcon: ImageVector,
    val inactiveIcon: ImageVector,
    val showDot: Boolean = false,
)

/** Aksi utama opsional (tombol bulat kanan saat navbar menyusut). */
@Immutable
data class RaNavPrimaryAction(
    val icon: ImageVector,
    val contentDescription: String,
    val onClick: () -> Unit,
)

/** Daftar 5 tab default RaKeepsake dengan pasangan ikon Filled (aktif) dan Outlined (nonaktif). */
fun defaultRaNavTabs(
    liveId: Int = 0,
    postsId: Int = 1,
    libraryId: Int = 2,
    accountsId: Int = 3,
    settingsId: Int = 4,
    hasActiveLive: Boolean = false,
): List<RaNavTabItem> = listOf(
    RaNavTabItem(
        id = liveId,
        label = "Live",
        activeIcon = Icons.Filled.Podcasts,
        inactiveIcon = Icons.Outlined.Podcasts,
        showDot = hasActiveLive,
    ),
    RaNavTabItem(
        id = postsId,
        label = "Postingan",
        activeIcon = Icons.Filled.GridView,
        inactiveIcon = Icons.Outlined.GridView,
    ),
    RaNavTabItem(
        id = libraryId,
        label = "Pustaka",
        activeIcon = Icons.Filled.VideoLibrary,
        inactiveIcon = Icons.Outlined.VideoLibrary,
    ),
    RaNavTabItem(
        id = accountsId,
        label = "Akun",
        activeIcon = Icons.Filled.Group,
        inactiveIcon = Icons.Outlined.Group,
    ),
    RaNavTabItem(
        id = settingsId,
        label = "Setelan",
        activeIcon = Icons.Filled.Settings,
        inactiveIcon = Icons.Outlined.Settings,
    ),
)

/** Tinggi total ruang bawah yang perlu disisakan oleh konten daftar agar item terakhir tidak tertutup navbar. */
@Composable
fun rememberRaNavBarBottomPadding(extraMargin: Dp = 14.dp): Dp {
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    return 62.dp + 12.dp + extraMargin + navInset
}

/** Ekspos [RaNavScrollState] agar header collapsible di anak dapat melaporkan delta scroll yang dikonsumsinya. */
val LocalRaNavScrollState = compositionLocalOf<RaNavScrollState?> { null }

/**
 * Pengontrol status menyusut/melebar navbar berbasis `NestedScrollConnection` dengan hysteresis.
 * `isCollapsed` hanya dibaca oleh komponen navbar agar daftar di balik layar tidak ter-recompose saat scroll.
 */
@Stable
class RaNavScrollState(
    private val collapseThresholdPx: Float,
    private val expandThresholdPx: Float,
) {
    var isCollapsed by mutableStateOf(false)
        private set

    private var downAccumPx = 0f
    private var upAccumPx = 0f

    fun expand() {
        isCollapsed = false
        downAccumPx = 0f
        upAccumPx = 0f
    }

    /** Dipanggil oleh header collapsible yang mengonsumsi pre-scroll saat konten benar-benar overflow. */
    fun onScrollConsumedByParent(deltaY: Float) {
        if (deltaY != 0f) {
            onScrollDelta(consumedY = deltaY, availableY = 0f)
        }
    }

    internal fun onScrollDelta(consumedY: Float, availableY: Float) {
        if (!isCollapsed) {
            when {
                consumedY < 0f -> {
                    upAccumPx = 0f
                    downAccumPx += -consumedY
                    if (downAccumPx >= collapseThresholdPx) {
                        isCollapsed = true
                        downAccumPx = 0f
                    }
                }
                consumedY > 0f || availableY > 0f -> {
                    downAccumPx = 0f
                }
            }
        } else {
            val upwardSignal = consumedY.coerceAtLeast(0f) + availableY.coerceAtLeast(0f)
            when {
                upwardSignal > 0f -> {
                    downAccumPx = 0f
                    upAccumPx += upwardSignal
                    if (upAccumPx >= expandThresholdPx) {
                        isCollapsed = false
                        upAccumPx = 0f
                    }
                }
                consumedY < 0f -> {
                    upAccumPx = 0f
                }
            }
        }
    }

    internal fun onFlingEnd(velocityY: Float, consumedVelocityY: Float = velocityY) {
        if (isCollapsed && velocityY > 240f) {
            expand()
            return
        }
        if (!isCollapsed && consumedVelocityY < -480f) {
            isCollapsed = true
        }
        downAccumPx = 0f
        upAccumPx = 0f
    }

    val nestedScrollConnection: NestedScrollConnection = object : NestedScrollConnection {
        override fun onPostScroll(
            consumed: Offset,
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            onScrollDelta(consumed.y, available.y)
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            onFlingEnd(velocityY = consumed.y + available.y, consumedVelocityY = consumed.y)
            return Velocity.Zero
        }
    }
}

@Composable
fun rememberRaNavScrollState(): RaNavScrollState {
    val density = LocalDensity.current
    val collapsePx = remember(density) { with(density) { 28.dp.toPx() } }
    val expandPx = remember(density) { with(density) { 16.dp.toPx() } }
    return remember(collapsePx, expandPx) {
        RaNavScrollState(
            collapseThresholdPx = collapsePx,
            expandThresholdPx = expandPx,
        )
    }
}

private val NavPillSpring = spring<Float>(dampingRatio = 0.84f, stiffness = 420f)
private val NavCollapseTween = tween<Float>(durationMillis = 220, easing = FastOutSlowInEasing)
private val NavCollapseOrigin = TransformOrigin(0.08f, 0.5f)
private val NavInactiveColor = Color.White.copy(alpha = 0.70f)

private val GlassSurfaceBrush = Brush.verticalGradient(
    colors = listOf(
        Color(0xFF28201C).copy(alpha = 0.88f),
        Color(0xFF140F0D).copy(alpha = 0.84f),
    ),
)

private val GlassBorderBrush = Brush.verticalGradient(
    colors = listOf(
        Color.White.copy(alpha = 0.14f),
        Color.White.copy(alpha = 0.06f),
    ),
)

/**
 * Navbar bawah kapsul kaca semi-transparan gaya X (berisi ikon saja tanpa label)
 * yang otomatis menyusut mulus (interpolasi progres `0f..1f` di fase draw/graphicsLayer)
 * menjadi tombol bulat saat konten digulir ke bawah.
 */
@Composable
fun SharedXStyleNavBar(
    tabs: List<RaNavTabItem>,
    selectedId: Int,
    onSelect: (Int) -> Unit,
    isCollapsed: Boolean = false,
    onExpand: () -> Unit = {},
    primaryAction: RaNavPrimaryAction? = null,
    accentColor: Color = Ra.colors.sun,
    onAccentColor: Color = Ra.colors.onSun,
    liveDotColor: Color = Ra.colors.live,
    navBgColor: Color = Ra.colors.navBg,
    modifier: Modifier = Modifier,
) {
    if (tabs.isEmpty()) return
    val activeTabIndex = remember(tabs, selectedId) {
        tabs.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
    }
    val activeTab = tabs[activeTabIndex]

    val collapseProgress = remember { Animatable(if (isCollapsed) 1f else 0f) }
    LaunchedEffect(isCollapsed) {
        val target = if (isCollapsed) 1f else 0f
        if (collapseProgress.targetValue != target) {
            collapseProgress.animateTo(target, animationSpec = NavCollapseTween)
        }
    }
    val expandedHitEnabled by remember { derivedStateOf { collapseProgress.value < 0.6f } }
    val collapsedHitEnabled by remember { derivedStateOf { collapseProgress.value > 0.4f } }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(WindowInsets.navigationBars.asPaddingValues())
            .padding(horizontal = 18.dp)
            .padding(bottom = 12.dp)
            .height(62.dp),
        contentAlignment = Alignment.Center,
    ) {
        ExpandedGlassCapsuleNav(
            tabs = tabs,
            selectedIndex = activeTabIndex,
            onSelect = onSelect,
            accentColor = accentColor,
            liveDotColor = liveDotColor,
            navBgColor = navBgColor,
            progressProvider = { collapseProgress.value },
            hitEnabled = expandedHitEnabled,
        )

        Box(
            modifier = Modifier
                .fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .graphicsLayer {
                        val p = collapseProgress.value
                        val c = ((p - 0.15f) / 0.85f).coerceIn(0f, 1f)
                        alpha = c
                        val s = 0.78f + 0.22f * c
                        scaleX = s
                        scaleY = s
                    },
            ) {
                GlassCircleNavButton(
                    icon = activeTab.activeIcon,
                    iconTint = accentColor,
                    showDot = activeTab.showDot,
                    liveDotColor = liveDotColor,
                    navBgColor = navBgColor,
                    contentDescription = "Buka navigasi (${activeTab.label})",
                    hitEnabled = collapsedHitEnabled,
                    onClick = onExpand,
                )
            }

            if (primaryAction != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .graphicsLayer {
                            val p = collapseProgress.value
                            val c = ((p - 0.15f) / 0.85f).coerceIn(0f, 1f)
                            alpha = c
                            val s = 0.72f + 0.28f * c
                            scaleX = s
                            scaleY = s
                            translationX = (1f - p) * 20.dp.toPx()
                        }
                        .size(54.dp)
                        .background(accentColor, CircleShape)
                        .border(1.dp, Color.White.copy(alpha = 0.20f), CircleShape)
                        .then(
                            if (collapsedHitEnabled) {
                                Modifier
                                    .semantics {
                                        contentDescription = primaryAction.contentDescription
                                    }
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = primaryAction.onClick,
                                    )
                            } else {
                                Modifier
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    NavIconWithDot(
                        icon = primaryAction.icon,
                        tint = onAccentColor,
                        showDot = false,
                        liveDotColor = liveDotColor,
                        navBgColor = navBgColor,
                        contentDescription = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassCircleNavButton(
    icon: ImageVector,
    iconTint: Color,
    showDot: Boolean,
    liveDotColor: Color,
    navBgColor: Color,
    contentDescription: String,
    hitEnabled: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(54.dp)
            .background(GlassSurfaceBrush, CircleShape)
            .border(1.dp, GlassBorderBrush, CircleShape)
            .then(
                if (hitEnabled) {
                    Modifier
                        .semantics {
                            this.contentDescription = contentDescription
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onClick,
                        )
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        NavIconWithDot(
            icon = icon,
            tint = iconTint,
            showDot = showDot,
            liveDotColor = liveDotColor,
            navBgColor = navBgColor,
            contentDescription = null,
        )
    }
}

@Composable
private fun ExpandedGlassCapsuleNav(
    tabs: List<RaNavTabItem>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    accentColor: Color,
    liveDotColor: Color,
    navBgColor: Color,
    progressProvider: () -> Float,
    hitEnabled: Boolean,
) {
    val density = LocalDensity.current
    val pillAnim = remember { Animatable(selectedIndex.toFloat()) }
    LaunchedEffect(selectedIndex) {
        val target = selectedIndex.toFloat()
        if (pillAnim.targetValue != target) {
            pillAnim.animateTo(target, animationSpec = NavPillSpring)
        }
    }
    var innerWidthPx by remember { mutableIntStateOf(0) }
    val tabCount = tabs.size.coerceAtLeast(1)
    val slotWidthPx = innerWidthPx.toFloat() / tabCount
    val slotWidthDp = with(density) { slotWidthPx.toDp() }
    val pillColor = remember(accentColor) { accentColor.copy(alpha = 0.17f) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(62.dp)
            .graphicsLayer {
                val p = progressProvider()
                transformOrigin = NavCollapseOrigin
                scaleX = 1f - 0.85f * p
                scaleY = 1f - 0.13f * p
                alpha = (1f - p * 1.35f).coerceIn(0f, 1f)
            }
            .background(GlassSurfaceBrush, CircleShape)
            .border(1.dp, GlassBorderBrush, CircleShape)
            .padding(horizontal = 6.dp)
            .onSizeChanged { if (innerWidthPx != it.width) innerWidthPx = it.width },
    ) {
        if (slotWidthPx > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .graphicsLayer {
                        translationX = pillAnim.value.coerceIn(0f, (tabCount - 1).toFloat()) * slotWidthPx
                    }
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .size(width = (slotWidthDp - 8.dp).coerceAtLeast(0.dp), height = 46.dp)
                    .background(pillColor, CircleShape),
            )
        }

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { idx, tab ->
                val active = idx == selectedIndex
                val interactionSource = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .then(
                            if (hitEnabled) {
                                Modifier
                                    .semantics {
                                        role = Role.Tab
                                        selected = active
                                        contentDescription = tab.label
                                    }
                                    .clickable(
                                        interactionSource = interactionSource,
                                        indication = null,
                                    ) {
                                        onSelect(tab.id)
                                    }
                            } else {
                                Modifier
                            },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    NavIconWithDot(
                        icon = if (active) tab.activeIcon else tab.inactiveIcon,
                        tint = if (active) accentColor else NavInactiveColor,
                        showDot = tab.showDot,
                        liveDotColor = liveDotColor,
                        navBgColor = navBgColor,
                        contentDescription = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun NavIconWithDot(
    icon: ImageVector,
    tint: Color,
    showDot: Boolean,
    liveDotColor: Color,
    navBgColor: Color,
    contentDescription: String?,
) {
    Box(
        modifier = if (showDot) {
            Modifier
                .size(28.dp)
                .drawWithContent {
                    drawContent()
                    val dotRadius = 4.dp.toPx()
                    val ringStroke = 1.dp.toPx()
                    val center = Offset(size.width - 2.dp.toPx(), 4.dp.toPx())
                    drawCircle(color = navBgColor, radius = dotRadius + ringStroke, center = center)
                    drawCircle(color = liveDotColor, radius = dotRadius, center = center)
                }
        } else {
            Modifier.size(24.dp)
        },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
    }
}
