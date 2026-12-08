package id.rakeepsake.shared.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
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
            val upwardSignal = when {
                consumedY > 0f -> consumedY
                availableY > 0f -> availableY
                else -> 0f
            }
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

    internal fun onFlingEnd(velocityY: Float) {
        if (isCollapsed && velocityY > 360f) {
            expand()
            return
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
            if (source == NestedScrollSource.UserInput) {
                onScrollDelta(consumed.y, available.y)
            }
            return Offset.Zero
        }

        override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
            onFlingEnd(consumed.y + available.y)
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
 * yang otomatis menyusut menjadi tombol bulat saat konten digulir ke bawah.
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

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(WindowInsets.navigationBars.asPaddingValues())
            .padding(horizontal = 18.dp)
            .padding(bottom = 12.dp)
            .heightIn(min = 62.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = isCollapsed,
            transitionSpec = {
                (fadeIn(tween(200)) + scaleIn(initialScale = 0.94f, animationSpec = tween(220)))
                    .togetherWith(fadeOut(tween(150)) + scaleOut(targetScale = 0.94f, animationSpec = tween(180)))
            },
            label = "x_style_nav_collapse",
        ) { collapsed ->
            if (collapsed) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(62.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlassCircleNavButton(
                        icon = activeTab.activeIcon,
                        iconTint = accentColor,
                        showDot = activeTab.showDot,
                        liveDotColor = liveDotColor,
                        navBgColor = navBgColor,
                        contentDescription = "Buka navigasi (${activeTab.label})",
                        onClick = onExpand,
                    )
                    if (primaryAction != null) {
                        Box(
                            modifier = Modifier
                                .size(54.dp)
                                .shadow(
                                    elevation = 10.dp,
                                    shape = CircleShape,
                                    ambientColor = Color.Black.copy(alpha = 0.45f),
                                    spotColor = Color.Black.copy(alpha = 0.45f),
                                )
                                .clip(CircleShape)
                                .background(accentColor)
                                .border(1.dp, Color.White.copy(alpha = 0.20f), CircleShape)
                                .clickable(onClick = primaryAction.onClick),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = primaryAction.icon,
                                contentDescription = primaryAction.contentDescription,
                                tint = onAccentColor,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }
            } else {
                ExpandedGlassCapsuleNav(
                    tabs = tabs,
                    selectedIndex = activeTabIndex,
                    onSelect = onSelect,
                    accentColor = accentColor,
                    liveDotColor = liveDotColor,
                    navBgColor = navBgColor,
                )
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
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(54.dp)
            .shadow(
                elevation = 10.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.45f),
                spotColor = Color.Black.copy(alpha = 0.45f),
            )
            .clip(CircleShape)
            .background(GlassSurfaceBrush)
            .border(BorderStroke(1.dp, GlassBorderBrush), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        NavIconWithDot(
            icon = icon,
            tint = iconTint,
            showDot = showDot,
            liveDotColor = liveDotColor,
            navBgColor = navBgColor,
            contentDescription = contentDescription,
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
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(62.dp)
            .shadow(
                elevation = 10.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.45f),
                spotColor = Color.Black.copy(alpha = 0.45f),
            )
            .clip(CircleShape)
            .background(GlassSurfaceBrush)
            .border(BorderStroke(1.dp, GlassBorderBrush), CircleShape),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 6.dp),
        ) {
            val slotWidth = maxWidth / tabs.size
            val pillOffsetX by animateDpAsState(
                targetValue = slotWidth * selectedIndex,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
                label = "nav_pill_slide",
            )

            Box(
                modifier = Modifier
                    .offset(x = pillOffsetX)
                    .size(width = slotWidth, height = 62.dp)
                    .padding(horizontal = 4.dp, vertical = 8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.17f)),
                )
            }

            Row(
                modifier = Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { idx, tab ->
                    val active = idx == selectedIndex
                    val iconTint by animateColorAsState(
                        targetValue = if (active) accentColor else Color.White.copy(alpha = 0.70f),
                        animationSpec = tween(durationMillis = 220),
                        label = "nav_icon_tint",
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(CircleShape)
                            .semantics {
                                role = Role.Tab
                                selected = active
                                contentDescription = tab.label
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                onSelect(tab.id)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        NavIconWithDot(
                            icon = if (active) tab.activeIcon else tab.inactiveIcon,
                            tint = iconTint,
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
    Box(contentAlignment = Alignment.Center) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
        if (showDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 3.dp, y = (-2).dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(liveDotColor)
                    .border(1.dp, navBgColor, CircleShape),
            )
        }
    }
}
