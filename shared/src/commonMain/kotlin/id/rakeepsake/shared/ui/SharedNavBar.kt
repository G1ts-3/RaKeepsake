package id.rakeepsake.shared.ui

import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.onClick
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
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

/** Ikon vektor kustom lintas-platform (Android & iOS) identik dengan bentuk ikon asli RaKeepsake (`ic_nav_*.xml`). */
private object RaNavIcons {
    private val White = SolidColor(Color.White)

    private fun buildIcon(
        name: String,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()

    private fun ImageVector.Builder.strokePath(pathData: String) {
        addPath(
            pathData = addPathNodes(pathData),
            stroke = White,
            strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }

    private fun ImageVector.Builder.fillPath(pathData: String) {
        addPath(
            pathData = addPathNodes(pathData),
            fill = White,
        )
    }

    val Live: ImageVector by lazy {
        buildIcon("RaNavLive") {
            strokePath("M 4.93,19.07 A 10,10 0 1,1 19.07,19.07")
            strokePath("M 7.76,16.24 A 6,6 0 1,1 16.24,16.24")
            fillPath("M 12,10 A 1,1 0 1,1 12,12 A 1,1 0 1,1 12,10 Z")
            strokePath("M 12,12 L 12,19")
        }
    }

    val Postingan: ImageVector by lazy {
        buildIcon("RaNavPostingan") {
            strokePath("M 4.5,3 L 8.5,3 A 1.5,1.5 0 0,1 10,4.5 L 10,8.5 A 1.5,1.5 0 0,1 8.5,10 L 4.5,10 A 1.5,1.5 0 0,1 3,8.5 L 3,4.5 A 1.5,1.5 0 0,1 4.5,3 Z")
            strokePath("M 15.5,3 L 19.5,3 A 1.5,1.5 0 0,1 21,4.5 L 21,8.5 A 1.5,1.5 0 0,1 19.5,10 L 15.5,10 A 1.5,1.5 0 0,1 14,8.5 L 14,4.5 A 1.5,1.5 0 0,1 15.5,3 Z")
            strokePath("M 15.5,14 L 19.5,14 A 1.5,1.5 0 0,1 21,15.5 L 21,19.5 A 1.5,1.5 0 0,1 19.5,21 L 15.5,21 A 1.5,1.5 0 0,1 14,19.5 L 14,15.5 A 1.5,1.5 0 0,1 15.5,14 Z")
            strokePath("M 4.5,14 L 8.5,14 A 1.5,1.5 0 0,1 10,15.5 L 10,19.5 A 1.5,1.5 0 0,1 8.5,21 L 4.5,21 A 1.5,1.5 0 0,1 3,19.5 L 3,15.5 A 1.5,1.5 0 0,1 4.5,14 Z")
        }
    }

    val Pustaka: ImageVector by lazy {
        buildIcon("RaNavPustaka") {
            strokePath("M 9,3 L 19,3 A 2,2 0 0,1 21,5 L 21,13 A 2,2 0 0,1 19,15 L 9,15 A 2,2 0 0,1 7,13 L 7,5 A 2,2 0 0,1 9,3 Z")
            fillPath("M 12,6.5 L 17,9.5 L 12,12.5 Z")
            strokePath("M 3,7 L 3,17 A 2,2 0 0,0 5,19 L 16,19")
        }
    }

    val Akun: ImageVector by lazy {
        buildIcon("RaNavAkun") {
            strokePath("M 12,4 A 4,4 0 1,1 12,12 A 4,4 0 1,1 12,4")
            strokePath("M 6,20 L 6,19 A 5,5 0 0,1 11,14 L 13,14 A 5,5 0 0,1 18,19 L 18,20")
        }
    }

    val Setelan: ImageVector by lazy {
        buildIcon("RaNavSetelan") {
            strokePath("M 12.22,2 L 11.78,2 A 2,2 0 0,0 9.78,4 L 9.78,4.18 A 2,2 0 0,1 8.78,5.91 L 8.35,6.16 A 2,2 0 0,1 6.35,6.16 L 6.2,6.08 A 2,2 0 0,0 3.47,6.81 L 3.25,7.19 A 2,2 0 0,0 3.98,9.92 L 4.13,10.02 A 2,2 0 0,1 5.13,11.74 L 5.13,12.25 A 2,2 0 0,1 4.13,13.99 L 3.98,14.08 A 2,2 0 0,0 3.25,16.81 L 3.47,17.19 A 2,2 0 0,0 6.2,17.92 L 6.35,17.84 A 2,2 0 0,1 8.35,17.84 L 8.78,18.09 A 2,2 0 0,1 9.78,19.82 L 9.78,20 A 2,2 0 0,0 11.78,22 L 12.22,22 A 2,2 0 0,0 14.22,20 L 14.22,19.82 A 2,2 0 0,1 15.22,18.09 L 15.65,17.84 A 2,2 0 0,1 17.65,17.84 L 17.8,17.92 A 2,2 0 0,0 20.53,17.19 L 20.75,16.81 A 2,2 0 0,0 20.02,14.08 L 19.87,13.99 A 2,2 0 0,1 18.87,12.25 L 18.87,11.74 A 2,2 0 0,1 19.87,10.02 L 20.02,9.92 A 2,2 0 0,0 20.75,7.19 L 20.53,6.81 A 2,2 0 0,0 17.8,6.08 L 17.65,6.16 A 2,2 0 0,1 15.65,6.16 L 15.22,5.91 A 2,2 0 0,1 14.22,4.18 L 14.22,4 A 2,2 0 0,0 12.22,2 Z")
            strokePath("M 12,9 A 3,3 0 1,1 12,15 A 3,3 0 1,1 12,9")
        }
    }
}

/** Daftar 5 tab default RaKeepsake dengan bentuk ikon kustom konsisten (Android & iOS). */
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
        activeIcon = RaNavIcons.Live,
        inactiveIcon = RaNavIcons.Live,
        showDot = hasActiveLive,
    ),
    RaNavTabItem(
        id = postsId,
        label = "Postingan",
        activeIcon = RaNavIcons.Postingan,
        inactiveIcon = RaNavIcons.Postingan,
    ),
    RaNavTabItem(
        id = libraryId,
        label = "Pustaka",
        activeIcon = RaNavIcons.Pustaka,
        inactiveIcon = RaNavIcons.Pustaka,
    ),
    RaNavTabItem(
        id = accountsId,
        label = "Akun",
        activeIcon = RaNavIcons.Akun,
        inactiveIcon = RaNavIcons.Akun,
    ),
    RaNavTabItem(
        id = settingsId,
        label = "Setelan",
        activeIcon = RaNavIcons.Setelan,
        inactiveIcon = RaNavIcons.Setelan,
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
private val NavGlassSpring = spring<Float>(dampingRatio = 0.78f, stiffness = 480f)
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
    val haptic = LocalHapticFeedback.current
    val viewConfig = LocalViewConfiguration.current
    val coroutineScope = rememberCoroutineScope()
    val latestOnSelect = rememberUpdatedState(onSelect)
    val latestTabs = rememberUpdatedState(tabs)
    val latestSelectedIndex = rememberUpdatedState(selectedIndex)

    val pillAnim = remember { Animatable(selectedIndex.toFloat()) }
    val glassScrubAnim = remember { Animatable(0f) }
    var isScrubbingActive by remember { mutableStateOf(false) }
    var dragPillFloat by remember { mutableFloatStateOf(selectedIndex.toFloat()) }

    LaunchedEffect(selectedIndex) {
        if (!isScrubbingActive) {
            val target = selectedIndex.toFloat()
            if (pillAnim.targetValue != target) {
                pillAnim.animateTo(target, animationSpec = NavPillSpring)
            }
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
                val s = glassScrubAnim.value
                transformOrigin = NavCollapseOrigin
                scaleX = (1f - 0.85f * p) * (1f + 0.015f * s)
                scaleY = (1f - 0.13f * p) * (1f + 0.025f * s)
                alpha = (1f - p * 1.35f).coerceIn(0f, 1f)
            }
            .background(GlassSurfaceBrush, CircleShape)
            .drawBehind {
                val s = glassScrubAnim.value
                if (s > 0.01f) {
                    val corner = size.height / 2f
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.24f * s),
                                Color.White.copy(alpha = 0.04f * s),
                            ),
                        ),
                        cornerRadius = CornerRadius(corner, corner),
                        style = Stroke(width = 1.25.dp.toPx()),
                    )
                }
            }
            .border(1.dp, GlassBorderBrush, CircleShape)
            .padding(horizontal = 6.dp)
            .onSizeChanged { if (innerWidthPx != it.width) innerWidthPx = it.width },
    ) {
        if (slotWidthPx > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .graphicsLayer {
                        val s = glassScrubAnim.value
                        val activePos = if (isScrubbingActive) dragPillFloat else pillAnim.value
                        val maxIdx = (tabCount - 1).toFloat()
                        val clampedPos = activePos.coerceIn(-0.16f, maxIdx + 0.16f)
                        translationX = clampedPos * slotWidthPx
                        scaleX = 1f + 0.14f * s
                        scaleY = 1f + 0.18f * s
                        translationY = (-1.5).dp.toPx() * s
                    }
                    .padding(horizontal = 4.dp, vertical = 8.dp)
                    .size(width = (slotWidthDp - 8.dp).coerceAtLeast(0.dp), height = 46.dp)
                    .drawBehind {
                        val s = glassScrubAnim.value
                        val r = size.height / 2f
                        val corner = CornerRadius(r, r)
                        if (s <= 0.01f) {
                            drawRoundRect(color = pillColor, cornerRadius = corner)
                        } else {
                            drawRoundRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        accentColor.copy(alpha = 0.17f + 0.14f * s),
                                        accentColor.copy(alpha = 0.17f + 0.04f * s),
                                    ),
                                ),
                                cornerRadius = corner,
                            )
                            drawRoundRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.24f * s),
                                        Color.Transparent,
                                    ),
                                ),
                                cornerRadius = corner,
                            )
                            drawRoundRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.52f * s),
                                        accentColor.copy(alpha = 0.55f * s),
                                        Color.White.copy(alpha = 0.12f * s),
                                    ),
                                ),
                                cornerRadius = corner,
                                style = Stroke(width = 1.2.dp.toPx()),
                            )
                        }
                    },
            )
        }

        Row(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(hitEnabled, tabCount, slotWidthPx) {
                    if (!hitEnabled || slotWidthPx <= 0f) return@pointerInput
                    fun continuousSlot(xPx: Float): Float {
                        val raw = (xPx / slotWidthPx) - 0.5f
                        val maxIdx = (tabCount - 1).toFloat()
                        return when {
                            raw < 0f -> (raw * 0.25f).coerceAtLeast(-0.16f)
                            raw > maxIdx -> (maxIdx + (raw - maxIdx) * 0.25f).coerceAtMost(maxIdx + 0.16f)
                            else -> raw
                        }
                    }

                    val touchSlop = viewConfig.touchSlop
                    awaitPointerEventScope {
                        while (true) {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val curTabs = latestTabs.value
                            if (curTabs.isEmpty()) continue
                            var lastX = down.position.x
                            var maxMovement = 0f
                            var scrubbing = false
                            var released = false
                            var cancelledByVertical = false
                            var lastHoveredIdx = latestSelectedIndex.value.coerceIn(0, curTabs.lastIndex)

                            fun activateScrub(xPos: Float) {
                                if (scrubbing) return
                                scrubbing = true
                                isScrubbingActive = true
                                val cont = continuousSlot(xPos)
                                dragPillFloat = cont
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    glassScrubAnim.animateTo(1f, animationSpec = NavGlassSpring)
                                }
                                val nextIdx = cont.roundToInt().coerceIn(0, curTabs.lastIndex)
                                if (nextIdx != lastHoveredIdx) {
                                    lastHoveredIdx = nextIdx
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    latestOnSelect.value(curTabs[nextIdx].id)
                                }
                            }

                            val holdJob = coroutineScope.launch {
                                delay(130L)
                                if (!released && !cancelledByVertical && !scrubbing) {
                                    activateScrub(lastX)
                                }
                            }

                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break

                                if (!change.pressed) {
                                    released = true
                                    holdJob.cancel()
                                    if (scrubbing) {
                                        change.consume()
                                        val finalCont = continuousSlot(change.position.x)
                                        val targetIdx = finalCont.roundToInt().coerceIn(0, curTabs.lastIndex)
                                        dragPillFloat = finalCont
                                        latestOnSelect.value(curTabs[targetIdx].id)
                                        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            pillAnim.snapTo(dragPillFloat)
                                            isScrubbingActive = false
                                            launch { glassScrubAnim.animateTo(0f, animationSpec = NavGlassSpring) }
                                            pillAnim.animateTo(targetIdx.toFloat(), animationSpec = NavPillSpring)
                                        }
                                    } else if (!cancelledByVertical && maxMovement < touchSlop) {
                                        change.consume()
                                        val tapIdx = (change.position.x / slotWidthPx).toInt().coerceIn(0, curTabs.lastIndex)
                                        latestOnSelect.value(curTabs[tapIdx].id)
                                    }
                                    break
                                }

                                lastX = change.position.x
                                val dx = abs(lastX - down.position.x)
                                val dy = abs(change.position.y - down.position.y)
                                val dist = maxOf(dx, dy)
                                if (dist > maxMovement) maxMovement = dist

                                if (!scrubbing && !cancelledByVertical) {
                                    if (dx > touchSlop * 0.65f && dx >= dy) {
                                        holdJob.cancel()
                                        activateScrub(lastX)
                                    } else if (dy > touchSlop * 1.25f) {
                                        cancelledByVertical = true
                                        holdJob.cancel()
                                    }
                                }
                                if (scrubbing) {
                                    change.consume()
                                    val cont = continuousSlot(lastX)
                                    dragPillFloat = cont
                                    val nextIdx = cont.roundToInt().coerceIn(0, curTabs.lastIndex)
                                    if (nextIdx != lastHoveredIdx) {
                                        lastHoveredIdx = nextIdx
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        latestOnSelect.value(curTabs[nextIdx].id)
                                    }
                                }
                            }
                            if (!released) {
                                holdJob.cancel()
                                if (scrubbing) {
                                    val fallbackIdx = lastHoveredIdx.coerceIn(0, curTabs.lastIndex)
                                    coroutineScope.launch {
                                        pillAnim.snapTo(dragPillFloat)
                                        isScrubbingActive = false
                                        launch { glassScrubAnim.animateTo(0f, animationSpec = NavGlassSpring) }
                                        pillAnim.animateTo(fallbackIdx.toFloat(), animationSpec = NavPillSpring)
                                    }
                                }
                            }
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { idx, tab ->
                val active = idx == selectedIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics {
                            role = Role.Tab
                            selected = active
                            contentDescription = tab.label
                            if (hitEnabled) {
                                onClick {
                                    onSelect(tab.id)
                                    true
                                }
                            }
                        }
                        .graphicsLayer {
                            val s = glassScrubAnim.value
                            if (s > 0.01f) {
                                val activePos = if (isScrubbingActive) dragPillFloat else pillAnim.value
                                val prox = (1f - abs(idx - activePos)).coerceIn(0f, 1f)
                                val bump = 1f + 0.10f * prox * s
                                scaleX = bump
                                scaleY = bump
                            }
                        },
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
