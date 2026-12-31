package id.rakeepsake.shared.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.onClick
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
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

/** Ikon SF-Symbol-inspired lintas-platform (Android & iOS) dengan varian aktif (Filled) dan nonaktif (Outline). */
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

    private fun ImageVector.Builder.strokePath(
        pathData: String,
        width: Float = 1.85f,
    ) {
        addPath(
            pathData = addPathNodes(pathData),
            stroke = White,
            strokeLineWidth = width,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }

    private fun ImageVector.Builder.fillPath(
        pathData: String,
        fillType: PathFillType = PathFillType.NonZero,
    ) {
        addPath(
            pathData = addPathNodes(pathData),
            fill = White,
            pathFillType = fillType,
        )
    }

    val LiveInactive: ImageVector by lazy {
        buildIcon("RaNavLiveInactive") {
            strokePath("M 4.93,18.7 A 9.8,9.8 0 1,1 19.07,18.7", width = 1.8f)
            strokePath("M 7.85,15.85 A 5.8,5.8 0 1,1 16.15,15.85", width = 1.8f)
            strokePath("M 12,10.2 A 1.7,1.7 0 1,1 11.99,13.6 A 1.7,1.7 0 1,1 12,10.2 Z", width = 1.8f)
            strokePath("M 12,13.7 L 12,19.2", width = 1.85f)
        }
    }

    val LiveActive: ImageVector by lazy {
        buildIcon("RaNavLiveActive") {
            strokePath("M 4.8,18.8 A 9.9,9.9 0 1,1 19.2,18.8", width = 2.25f)
            strokePath("M 7.75,15.9 A 5.9,5.9 0 1,1 16.25,15.9", width = 2.15f)
            fillPath("M 12,9.3 A 2.4,2.4 0 1,1 11.99,14.1 A 2.4,2.4 0 1,1 12,9.3 Z")
            fillPath("M 10.9,13.4 L 13.1,13.4 L 13.1,18.8 A 1.1,1.1 0 0,1 12,19.9 A 1.1,1.1 0 0,1 10.9,18.8 Z")
        }
    }

    val PostinganInactive: ImageVector by lazy {
        buildIcon("RaNavPostinganInactive") {
            strokePath("M 5.4,3.4 L 8.6,3.4 A 2,2 0 0,1 10.6,5.4 L 10.6,8.6 A 2,2 0 0,1 8.6,10.6 L 5.4,10.6 A 2,2 0 0,1 3.4,8.6 L 3.4,5.4 A 2,2 0 0,1 5.4,3.4 Z", width = 1.8f)
            strokePath("M 15.4,3.4 L 18.6,3.4 A 2,2 0 0,1 20.6,5.4 L 20.6,8.6 A 2,2 0 0,1 18.6,10.6 L 15.4,10.6 A 2,2 0 0,1 13.4,8.6 L 13.4,5.4 A 2,2 0 0,1 15.4,3.4 Z", width = 1.8f)
            strokePath("M 15.4,13.4 L 18.6,13.4 A 2,2 0 0,1 20.6,15.4 L 20.6,18.6 A 2,2 0 0,1 18.6,20.6 L 15.4,20.6 A 2,2 0 0,1 13.4,18.6 L 13.4,15.4 A 2,2 0 0,1 15.4,13.4 Z", width = 1.8f)
            strokePath("M 5.4,13.4 L 8.6,13.4 A 2,2 0 0,1 10.6,15.4 L 10.6,18.6 A 2,2 0 0,1 8.6,20.6 L 5.4,20.6 A 2,2 0 0,1 3.4,18.6 L 3.4,15.4 A 2,2 0 0,1 5.4,13.4 Z", width = 1.8f)
        }
    }

    val PostinganActive: ImageVector by lazy {
        buildIcon("RaNavPostinganActive") {
            fillPath("M 5.3,3.1 L 8.7,3.1 A 2.2,2.2 0 0,1 10.9,5.3 L 10.9,8.7 A 2.2,2.2 0 0,1 8.7,10.9 L 5.3,10.9 A 2.2,2.2 0 0,1 3.1,8.7 L 3.1,5.3 A 2.2,2.2 0 0,1 5.3,3.1 Z")
            fillPath("M 15.3,3.1 L 18.7,3.1 A 2.2,2.2 0 0,1 20.9,5.3 L 20.9,8.7 A 2.2,2.2 0 0,1 18.7,10.9 L 15.3,10.9 A 2.2,2.2 0 0,1 13.1,8.7 L 13.1,5.3 A 2.2,2.2 0 0,1 15.3,3.1 Z")
            fillPath("M 15.3,13.1 L 18.7,13.1 A 2.2,2.2 0 0,1 20.9,15.3 L 20.9,18.7 A 2.2,2.2 0 0,1 18.7,20.9 L 15.3,20.9 A 2.2,2.2 0 0,1 13.1,18.7 L 13.1,15.3 A 2.2,2.2 0 0,1 15.3,13.1 Z")
            fillPath("M 5.3,13.1 L 8.7,13.1 A 2.2,2.2 0 0,1 10.9,15.3 L 10.9,18.7 A 2.2,2.2 0 0,1 8.7,20.9 L 5.3,20.9 A 2.2,2.2 0 0,1 3.1,18.7 L 3.1,15.3 A 2.2,2.2 0 0,1 5.3,13.1 Z")
        }
    }

    val PustakaInactive: ImageVector by lazy {
        buildIcon("RaNavPustakaInactive") {
            strokePath("M 9.5,3.2 L 18.5,3.2 A 2.4,2.4 0 0,1 20.9,5.6 L 20.9,13.6 A 2.4,2.4 0 0,1 18.5,16.0 L 9.5,16.0 A 2.4,2.4 0 0,1 7.1,13.6 L 7.1,5.6 A 2.4,2.4 0 0,1 9.5,3.2 Z", width = 1.8f)
            fillPath("M 12.1,6.9 C 12.1,6.52 12.52,6.29 12.84,6.49 L 16.9,8.98 C 17.21,9.17 17.21,9.63 16.9,9.82 L 12.84,12.31 C 12.52,12.51 12.1,12.28 12.1,11.9 Z")
            strokePath("M 3.5,7.8 L 3.5,17.2 A 2.8,2.8 0 0,0 6.3,20.0 L 16.2,20.0", width = 1.85f)
        }
    }

    val PustakaActive: ImageVector by lazy {
        buildIcon("RaNavPustakaActive") {
            fillPath(
                "M 9.4,2.9 L 18.6,2.9 A 2.5,2.5 0 0,1 21.1,5.4 L 21.1,13.8 A 2.5,2.5 0 0,1 18.6,16.3 L 9.4,16.3 A 2.5,2.5 0 0,1 6.9,13.8 L 6.9,5.4 A 2.5,2.5 0 0,1 9.4,2.9 Z M 12.1,6.8 C 12.1,6.42 12.52,6.19 12.84,6.39 L 16.9,8.88 C 17.21,9.07 17.21,9.53 16.9,9.72 L 12.84,12.21 C 12.52,12.41 12.1,12.18 12.1,11.8 Z",
                fillType = PathFillType.EvenOdd,
            )
            strokePath("M 3.5,7.8 L 3.5,17.2 A 2.8,2.8 0 0,0 6.3,20.0 L 16.2,20.0", width = 2.15f)
        }
    }

    val AkunInactive: ImageVector by lazy {
        buildIcon("RaNavAkunInactive") {
            strokePath("M 12,3.8 A 3.9,3.9 0 1,1 11.99,11.6 A 3.9,3.9 0 1,1 12,3.8 Z", width = 1.8f)
            strokePath("M 5.4,19.8 C 5.4,16.0 8.3,13.9 12,13.9 C 15.7,13.9 18.6,16.0 18.6,19.8", width = 1.85f)
        }
    }

    val AkunActive: ImageVector by lazy {
        buildIcon("RaNavAkunActive") {
            fillPath("M 12,3.4 A 4.1,4.1 0 1,1 11.99,11.6 A 4.1,4.1 0 1,1 12,3.4 Z")
            fillPath("M 4.9,19.4 C 4.9,15.4 7.9,13.4 12,13.4 C 16.1,13.4 19.1,15.4 19.1,19.4 A 1.3,1.3 0 0,1 17.8,20.7 L 6.2,20.7 A 1.3,1.3 0 0,1 4.9,19.4 Z")
        }
    }

    val SetelanInactive: ImageVector by lazy {
        buildIcon("RaNavSetelanInactive") {
            strokePath("M 12.22,2 L 11.78,2 A 2,2 0 0,0 9.78,4 L 9.78,4.18 A 2,2 0 0,1 8.78,5.91 L 8.35,6.16 A 2,2 0 0,1 6.35,6.16 L 6.2,6.08 A 2,2 0 0,0 3.47,6.81 L 3.25,7.19 A 2,2 0 0,0 3.98,9.92 L 4.13,10.02 A 2,2 0 0,1 5.13,11.74 L 5.13,12.25 A 2,2 0 0,1 4.13,13.99 L 3.98,14.08 A 2,2 0 0,0 3.25,16.81 L 3.47,17.19 A 2,2 0 0,0 6.2,17.92 L 6.35,17.84 A 2,2 0 0,1 8.35,17.84 L 8.78,18.09 A 2,2 0 0,1 9.78,19.82 L 9.78,20 A 2,2 0 0,0 11.78,22 L 12.22,22 A 2,2 0 0,0 14.22,20 L 14.22,19.82 A 2,2 0 0,1 15.22,18.09 L 15.65,17.84 A 2,2 0 0,1 17.65,17.84 L 17.8,17.92 A 2,2 0 0,0 20.53,17.19 L 20.75,16.81 A 2,2 0 0,0 20.02,14.08 L 19.87,13.99 A 2,2 0 0,1 18.87,12.25 L 18.87,11.74 A 2,2 0 0,1 19.87,10.02 L 20.02,9.92 A 2,2 0 0,0 20.75,7.19 L 20.53,6.81 A 2,2 0 0,0 17.8,6.08 L 17.65,6.16 A 2,2 0 0,1 15.65,6.16 L 15.22,5.91 A 2,2 0 0,1 14.22,4.18 L 14.22,4 A 2,2 0 0,0 12.22,2 Z", width = 1.75f)
            strokePath("M 12,8.8 A 3.2,3.2 0 1,1 11.99,15.2 A 3.2,3.2 0 1,1 12,8.8 Z", width = 1.75f)
        }
    }

    val SetelanActive: ImageVector by lazy {
        buildIcon("RaNavSetelanActive") {
            fillPath(
                "M 12.22,2 L 11.78,2 A 2,2 0 0,0 9.78,4 L 9.78,4.18 A 2,2 0 0,1 8.78,5.91 L 8.35,6.16 A 2,2 0 0,1 6.35,6.16 L 6.2,6.08 A 2,2 0 0,0 3.47,6.81 L 3.25,7.19 A 2,2 0 0,0 3.98,9.92 L 4.13,10.02 A 2,2 0 0,1 5.13,11.74 L 5.13,12.25 A 2,2 0 0,1 4.13,13.99 L 3.98,14.08 A 2,2 0 0,0 3.25,16.81 L 3.47,17.19 A 2,2 0 0,0 6.2,17.92 L 6.35,17.84 A 2,2 0 0,1 8.35,17.84 L 8.78,18.09 A 2,2 0 0,1 9.78,19.82 L 9.78,20 A 2,2 0 0,0 11.78,22 L 12.22,22 A 2,2 0 0,0 14.22,20 L 14.22,19.82 A 2,2 0 0,1 15.22,18.09 L 15.65,17.84 A 2,2 0 0,1 17.65,17.84 L 17.8,17.92 A 2,2 0 0,0 20.53,17.19 L 20.75,16.81 A 2,2 0 0,0 20.02,14.08 L 19.87,13.99 A 2,2 0 0,1 18.87,12.25 L 18.87,11.74 A 2,2 0 0,1 19.87,10.02 L 20.02,9.92 A 2,2 0 0,0 20.75,7.19 L 20.53,6.81 A 2,2 0 0,0 17.8,6.08 L 17.65,6.16 A 2,2 0 0,1 15.65,6.16 L 15.22,5.91 A 2,2 0 0,1 14.22,4.18 L 14.22,4 A 2,2 0 0,0 12.22,2 Z M 12,8.7 A 3.3,3.3 0 1,1 11.99,15.3 A 3.3,3.3 0 1,1 12,8.7 Z",
                fillType = PathFillType.EvenOdd,
            )
        }
    }
}

/** Daftar 5 tab default RaKeepsake bergaya iOS UI Kit (aktif filled, nonaktif outline). */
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
        activeIcon = RaNavIcons.LiveActive,
        inactiveIcon = RaNavIcons.LiveInactive,
        showDot = hasActiveLive,
    ),
    RaNavTabItem(
        id = postsId,
        label = "Postingan",
        activeIcon = RaNavIcons.PostinganActive,
        inactiveIcon = RaNavIcons.PostinganInactive,
    ),
    RaNavTabItem(
        id = libraryId,
        label = "Pustaka",
        activeIcon = RaNavIcons.PustakaActive,
        inactiveIcon = RaNavIcons.PustakaInactive,
    ),
    RaNavTabItem(
        id = accountsId,
        label = "Akun",
        activeIcon = RaNavIcons.AkunActive,
        inactiveIcon = RaNavIcons.AkunInactive,
    ),
    RaNavTabItem(
        id = settingsId,
        label = "Setelan",
        activeIcon = RaNavIcons.SetelanActive,
        inactiveIcon = RaNavIcons.SetelanInactive,
    ),
)

/** Urutan slot visual navbar kiri ke kanan pada target iOS / `RaSharedApp`: Live, Postingan, Pustaka, Akun, Setelan. */
val SharedTabVisualOrder: List<Int> = listOf(0, 1, 2, 3, 4)

/** Urutan slot visual navbar kiri ke kanan pada target Android: Live(2), Postingan(0), Pustaka(1), Akun(3), Setelan(4). */
val AndroidTabVisualOrder: List<Int> = listOf(2, 0, 1, 3, 4)

internal val RaNavCapsuleHeight = 74.dp
internal val RaNavBarBottomMargin = 16.dp
internal val RaNavBarHorizontalMargin = 14.dp
internal val RaNavCircleButtonSize = 62.dp

/** Tinggi total ruang bawah yang perlu disisakan oleh konten daftar agar item terakhir tidak tertutup navbar. */
@Composable
fun rememberRaNavBarBottomPadding(extraMargin: Dp = 14.dp): Dp {
    val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    return RaNavCapsuleHeight + RaNavBarBottomMargin + extraMargin + navInset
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

private val NavLensLeadSpring = spring<Float>(
    dampingRatio = 0.78f,
    stiffness = 680f,
    visibilityThreshold = 0.002f,
)
private val NavLensTrailSpring = spring<Float>(
    dampingRatio = 0.68f,
    stiffness = 285f,
    visibilityThreshold = 0.002f,
)
private val NavGlassSpring = spring<Float>(
    dampingRatio = 0.84f,
    stiffness = 460f,
    visibilityThreshold = 0.002f,
)
private val NavPageSettleSpring = spring<Float>(
    dampingRatio = 0.90f,
    stiffness = 480f,
    visibilityThreshold = 0.002f,
)
private val NavCollapseSpring = spring<Float>(
    dampingRatio = 0.86f,
    stiffness = 440f,
    visibilityThreshold = 0.002f,
)
private val NavCollapseOrigin = TransformOrigin(0.085f, 0.5f)
private val NavInactiveColor = Color.White.copy(alpha = 0.72f)

private val GlassSurfaceBrush = Brush.verticalGradient(
    colors = listOf(
        Color(0xFF2B231F).copy(alpha = 0.78f),
        Color(0xFF1D1714).copy(alpha = 0.82f),
        Color(0xFF130E0C).copy(alpha = 0.86f),
    ),
)

private val GlassCausticBrush = Brush.verticalGradient(
    colorStops = arrayOf(
        0.00f to Color.White.copy(alpha = 0.045f),
        0.28f to Color.White.copy(alpha = 0.012f),
        0.72f to Color.Transparent,
        1.00f to Color.White.copy(alpha = 0.015f),
    ),
)

private val GlassBorderBrush = Brush.verticalGradient(
    colorStops = arrayOf(
        0.00f to Color.White.copy(alpha = 0.13f),
        0.45f to Color.White.copy(alpha = 0.045f),
        1.00f to Color.White.copy(alpha = 0.06f),
    ),
)

private val GlassDropShadowColor = Color.Black.copy(alpha = 0.24f)

/** Menggambar permukaan iOS Liquid Glass (lift bayangan tepi, badan kaca tembus pandang, pantulan kaustik, & tepi spekular). */
private fun DrawScope.drawLiquidGlassCapsule(
    scrubAlpha: Float = 0f,
    scrubRimBrush: Brush? = null,
) {
    val corner = CornerRadius(size.height / 2f, size.height / 2f)
    val shadowStroke = 3.dp.toPx()
    drawRoundRect(
        color = GlassDropShadowColor,
        topLeft = Offset(0f, 2.dp.toPx()),
        size = size,
        cornerRadius = corner,
        style = Stroke(width = shadowStroke),
    )
    drawRoundRect(
        brush = GlassSurfaceBrush,
        cornerRadius = corner,
    )
    drawRoundRect(
        brush = GlassCausticBrush,
        cornerRadius = corner,
    )
    val borderStroke = 1.0.dp.toPx()
    drawRoundRect(
        brush = GlassBorderBrush,
        topLeft = Offset(borderStroke / 2f, borderStroke / 2f),
        size = Size(
            (size.width - borderStroke).coerceAtLeast(0f),
            (size.height - borderStroke).coerceAtLeast(0f),
        ),
        cornerRadius = corner,
        style = Stroke(width = borderStroke),
    )
    if (scrubAlpha > 0.01f && scrubRimBrush != null) {
        val scrubStroke = 1.15.dp.toPx()
        drawRoundRect(
            brush = scrubRimBrush,
            alpha = scrubAlpha,
            topLeft = Offset(scrubStroke / 2f, scrubStroke / 2f),
            size = Size(
                (size.width - scrubStroke).coerceAtLeast(0f),
                (size.height - scrubStroke).coerceAtLeast(0f),
            ),
            cornerRadius = corner,
            style = Stroke(width = scrubStroke),
        )
    }
}

/**
 * State ringan untuk gestur geser horizontal antar halaman menu (gaya Instagram) di atas slot tab
 * yang tetap dipertahankan di memori. Posisi frame dibaca hanya di fase draw (`graphicsLayer`)
 * sehingga proses geser 60fps tidak memicu rekomposisi halaman.
 */
@Stable
class RaTabSwipeState(
    val tabOrder: List<Int>,
    initialTabId: Int,
) {
    init {
        require(tabOrder.isNotEmpty()) { "tabOrder tidak boleh kosong" }
    }

    val pageCount: Int get() = tabOrder.size
    private val maxSlotIndex: Int get() = (pageCount - 1).coerceAtLeast(0)

    fun slotForTabId(tabId: Int): Int = tabOrder.indexOf(tabId).coerceAtLeast(0)

    fun tabIdForSlot(slot: Int): Int = tabOrder[slot.coerceIn(0, maxSlotIndex)]

    var targetSlot by mutableIntStateOf(slotForTabId(initialTabId))
        private set

    var isDragging by mutableStateOf(false)
        private set

    var isSettling by mutableStateOf(false)
        private set

    val isTransitioning: Boolean
        get() = isDragging || isSettling

    private var dragOffset by mutableFloatStateOf(slotForTabId(initialTabId).toFloat())
    private val settleAnim = Animatable(slotForTabId(initialTabId).toFloat())
    private var settleJob: Job? = null

    /** Posisi kontinyu `0f..(pageCount - 1)` untuk dibaca pada `Modifier.graphicsLayer`. */
    val currentPageOffset: Float
        get() = when {
            isDragging -> dragOffset
            isSettling -> settleAnim.value
            else -> targetSlot.toFloat()
        }

    /** Sinkronisasi instan sebelum frame baru digambar ketika tab berubah lewat tap atau geser navbar. */
    fun snapToTabImmediate(tabId: Int) {
        val nextSlot = slotForTabId(tabId)
        if (targetSlot == nextSlot && (isDragging || isSettling)) {
            return
        }
        settleJob?.cancel()
        settleJob = null
        targetSlot = nextSlot
        isDragging = false
        isSettling = false
        dragOffset = nextSlot.toFloat()
    }

    /** Selisih relatif slot terhadap posisi halaman saat ini (`0f` = aktif penuh). */
    fun relativeOffsetForSlot(slot: Int): Float = slot.toFloat() - currentPageOffset

    internal fun adjacentPreviewSlot(anchorSlot: Int, offset: Float): Int? {
        val clampedAnchor = anchorSlot.coerceIn(0, maxSlotIndex)
        return when {
            offset > clampedAnchor + 0.005f && clampedAnchor < maxSlotIndex -> clampedAnchor + 1
            offset < clampedAnchor - 0.005f && clampedAnchor > 0 -> clampedAnchor - 1
            else -> null
        }
    }

    internal fun beginDrag(startOffset: Float) {
        settleJob?.cancel()
        settleJob = null
        isSettling = false
        dragOffset = startOffset
        isDragging = true
    }

    internal fun dragBy(
        anchorSlot: Int,
        startOffset: Float,
        totalDxPx: Float,
        containerWidthPx: Float,
    ): Float {
        val next = computeDragPageOffset(
            anchorSlot = anchorSlot,
            startOffset = startOffset,
            totalDxPx = totalDxPx,
            containerWidthPx = containerWidthPx,
            maxSlotIndex = maxSlotIndex,
        )
        dragOffset = next
        return next
    }

    private fun launchSettleTo(
        scope: CoroutineScope,
        finalOffset: Float,
        targetSlotValue: Float,
        initialSlotVelocity: Float = 0f,
    ) {
        settleJob?.cancel()
        val launched = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val selfJob = coroutineContext[Job]
            try {
                settleAnim.snapTo(finalOffset)
                isDragging = false
                settleAnim.animateTo(
                    targetValue = targetSlotValue,
                    animationSpec = NavPageSettleSpring,
                    initialVelocity = initialSlotVelocity,
                )
            } finally {
                if (settleJob === selfJob) {
                    isDragging = false
                    isSettling = false
                }
            }
        }
        settleJob = launched
    }

    internal fun finishDragAndSettle(
        startSlot: Int,
        velocityXPxPerSec: Float,
        flingVelocityThresholdPx: Float,
        containerWidthPx: Float,
        scope: CoroutineScope,
        onCommitTab: (Int) -> Unit,
    ): Int {
        val finalOffset = dragOffset
        val nextSlot = computeSnapTargetSlot(
            currentOffset = finalOffset,
            startSlot = startSlot,
            velocityXPxPerSec = velocityXPxPerSec,
            flingVelocityThresholdPx = flingVelocityThresholdPx,
            maxSlotIndex = maxSlotIndex,
        )
        targetSlot = nextSlot
        isSettling = true
        if (nextSlot != startSlot) {
            onCommitTab(tabIdForSlot(nextSlot))
        }
        val slotVelocity = (-velocityXPxPerSec / containerWidthPx.coerceAtLeast(1f)).coerceIn(-6f, 6f)
        launchSettleTo(
            scope = scope,
            finalOffset = finalOffset,
            targetSlotValue = nextSlot.toFloat(),
            initialSlotVelocity = slotVelocity,
        )
        return nextSlot
    }

    internal fun cancelDragToAnchor(anchorSlot: Int, scope: CoroutineScope) {
        val safeAnchor = anchorSlot.coerceIn(0, maxSlotIndex)
        val finalOffset = dragOffset
        targetSlot = safeAnchor
        isSettling = true
        launchSettleTo(
            scope = scope,
            finalOffset = finalOffset,
            targetSlotValue = safeAnchor.toFloat(),
        )
    }

    /** Dipanggil saat tab berubah dari sumber non-swipe (tap navbar / tautan masuk). */
    suspend fun syncExternalTab(tabId: Int) {
        val nextSlot = slotForTabId(tabId)
        if (targetSlot == nextSlot && (isDragging || isSettling)) {
            return
        }
        snapToTabImmediate(tabId)
        settleAnim.snapTo(nextSlot.toFloat())
    }

    companion object {
        internal fun computeDragPageOffset(
            anchorSlot: Int,
            startOffset: Float,
            totalDxPx: Float,
            containerWidthPx: Float,
            maxSlotIndex: Int,
        ): Float {
            if (containerWidthPx <= 0f || maxSlotIndex <= 0) return 0f
            val raw = startOffset - (totalDxPx / containerWidthPx)
            val gestureMin = (anchorSlot - 1).coerceAtLeast(0).toFloat()
            val gestureMax = (anchorSlot + 1).coerceAtMost(maxSlotIndex).toFloat()
            val bounded = raw.coerceIn(gestureMin - 0.5f, gestureMax + 0.5f)
            return when {
                bounded < 0f -> (bounded * 0.22f).coerceAtLeast(-0.10f)
                bounded > maxSlotIndex -> (maxSlotIndex + (bounded - maxSlotIndex) * 0.22f).coerceAtMost(maxSlotIndex + 0.10f)
                bounded < gestureMin -> gestureMin
                bounded > gestureMax -> gestureMax
                else -> bounded
            }
        }

        internal fun computeSnapTargetSlot(
            currentOffset: Float,
            startSlot: Int,
            velocityXPxPerSec: Float,
            flingVelocityThresholdPx: Float,
            maxSlotIndex: Int,
        ): Int {
            val safeStart = startSlot.coerceIn(0, maxSlotIndex)
            val delta = currentOffset - safeStart
            if (velocityXPxPerSec <= -flingVelocityThresholdPx && delta > -0.12f) {
                return (safeStart + 1).coerceAtMost(maxSlotIndex)
            }
            if (velocityXPxPerSec >= flingVelocityThresholdPx && delta < 0.12f) {
                return (safeStart - 1).coerceAtLeast(0)
            }
            return when {
                delta >= 0.30f -> (safeStart + 1).coerceAtMost(maxSlotIndex)
                delta <= -0.30f -> (safeStart - 1).coerceAtLeast(0)
                else -> safeStart
            }
        }
    }
}

@Composable
fun rememberRaTabSwipeState(
    tabOrder: List<Int>,
    initialTabId: Int,
): RaTabSwipeState = remember(tabOrder) {
    RaTabSwipeState(tabOrder = tabOrder, initialTabId = initialTabId)
}

/**
 * Mengaktifkan geser horizontal antar halaman menu seperti Instagram sambil menghormati `horizontalScroll` anak.
 * Tidak memicu rekomposisi selama drag/settle karena `currentPageOffset` hanya dibaca di `graphicsLayer`.
 */
fun Modifier.raTabHorizontalSwipe(
    state: RaTabSwipeState,
    enabled: Boolean = true,
    onPreviewSlot: (tabId: Int) -> Unit,
    onCommitTab: (tabId: Int) -> Unit,
): Modifier = composed {
    val coroutineScope = rememberCoroutineScope()
    val viewConfig = LocalViewConfiguration.current
    val density = LocalDensity.current
    val latestOnPreview = rememberUpdatedState(onPreviewSlot)
    val latestOnCommit = rememberUpdatedState(onCommitTab)

    Modifier
        .clipToBounds()
        .pointerInput(state, enabled) {
            if (!enabled || state.pageCount <= 1) return@pointerInput
            val touchSlop = viewConfig.touchSlop
            val flingVelocityThreshold = with(density) { 360.dp.toPx() }
            val velocityTracker = VelocityTracker()

            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Main,
                )
                val containerWidth = size.width.toFloat().coerceAtLeast(1f)
                var startOffset = state.currentPageOffset
                var anchorSlot = startOffset.roundToInt().coerceIn(0, state.pageCount - 1)
                var totalDx = 0f
                var lastX = down.position.x
                var lockedHorizontal = false
                var completedNormally = false
                var previewedSlot = -1
                velocityTracker.resetTracking()
                velocityTracker.addPosition(down.uptimeMillis, down.position)

                try {
                    while (true) {
                        val pass = if (lockedHorizontal) PointerEventPass.Initial else PointerEventPass.Main
                        val ev = awaitPointerEvent(pass = pass)
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) {
                            completedNormally = true
                            if (lockedHorizontal) {
                                velocityTracker.addPosition(ch.uptimeMillis, ch.position)
                                ch.consume()
                                val vx = velocityTracker.calculateVelocity().x
                                val nextSlot = state.finishDragAndSettle(
                                    startSlot = anchorSlot,
                                    velocityXPxPerSec = vx,
                                    flingVelocityThresholdPx = flingVelocityThreshold,
                                    containerWidthPx = containerWidth,
                                    scope = coroutineScope,
                                    onCommitTab = { latestOnCommit.value(it) },
                                )
                                if (nextSlot != anchorSlot) {
                                    latestOnPreview.value(state.tabIdForSlot(nextSlot))
                                }
                            }
                            break
                        }

                        val stepDx = ch.position.x - lastX
                        lastX = ch.position.x

                        if (!lockedHorizontal) {
                            if (ch.isConsumed) {
                                completedNormally = true
                                break
                            }
                            val rawDx = ch.position.x - down.position.x
                            val rawDy = ch.position.y - down.position.y
                            val absDx = abs(rawDx)
                            val absDy = abs(rawDy)
                            val horizontalSlop = touchSlop * 1.15f
                            if (absDy > touchSlop && absDy >= absDx * 0.9f) {
                                completedNormally = true
                                break
                            }
                            if (absDx > horizontalSlop && absDx > absDy * 1.35f) {
                                lockedHorizontal = true
                                startOffset = state.currentPageOffset
                                anchorSlot = startOffset.roundToInt().coerceIn(0, state.pageCount - 1)
                                state.beginDrag(startOffset)
                                totalDx = rawDx - (if (rawDx > 0f) horizontalSlop else -horizontalSlop)
                                val next = state.dragBy(
                                    anchorSlot = anchorSlot,
                                    startOffset = startOffset,
                                    totalDxPx = totalDx,
                                    containerWidthPx = containerWidth,
                                )
                                val neighbor = state.adjacentPreviewSlot(anchorSlot, next)
                                if (neighbor != null && neighbor != previewedSlot) {
                                    previewedSlot = neighbor
                                    latestOnPreview.value(state.tabIdForSlot(neighbor))
                                }
                                velocityTracker.addPosition(ch.uptimeMillis, ch.position)
                                ch.consume()
                            }
                        } else {
                            totalDx += stepDx
                            velocityTracker.addPosition(ch.uptimeMillis, ch.position)
                            val next = state.dragBy(
                                anchorSlot = anchorSlot,
                                startOffset = startOffset,
                                totalDxPx = totalDx,
                                containerWidthPx = containerWidth,
                            )
                            val neighbor = state.adjacentPreviewSlot(anchorSlot, next)
                            if (neighbor != null && neighbor != previewedSlot) {
                                previewedSlot = neighbor
                                latestOnPreview.value(state.tabIdForSlot(neighbor))
                            }
                            ch.consume()
                        }
                    }
                } finally {
                    if (lockedHorizontal && !completedNormally) {
                        state.cancelDragToAnchor(anchorSlot, coroutineScope)
                    }
                }
            }
        }
}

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
    isSwipeActive: Boolean = false,
    swipeOffsetProvider: (() -> Float)? = null,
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
            collapseProgress.animateTo(target, animationSpec = NavCollapseSpring)
        }
    }
    val expandedHitEnabled by remember { derivedStateOf { collapseProgress.value < 0.6f } }
    val collapsedHitEnabled by remember { derivedStateOf { collapseProgress.value > 0.4f } }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(WindowInsets.navigationBars.asPaddingValues())
            .padding(horizontal = RaNavBarHorizontalMargin)
            .padding(bottom = RaNavBarBottomMargin)
            .height(RaNavCapsuleHeight),
        contentAlignment = Alignment.Center,
    ) {
        ExpandedGlassCapsuleNav(
            tabs = tabs,
            selectedIndex = activeTabIndex,
            onSelect = onSelect,
            accentColor = accentColor,
            liveDotColor = liveDotColor,
            navBgColor = navBgColor,
            progressProvider = { collapseProgress.value.coerceIn(0f, 1f) },
            hitEnabled = expandedHitEnabled,
            isSwipeActive = isSwipeActive,
            swipeOffsetProvider = swipeOffsetProvider,
        )

        Box(
            modifier = Modifier
                .fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .graphicsLayer {
                        val p = collapseProgress.value.coerceIn(0f, 1f)
                        val c = ((p - 0.12f) / 0.88f).coerceIn(0f, 1f)
                        alpha = c
                        val s = 0.80f + 0.20f * c
                        scaleX = s
                        scaleY = s
                        translationX = (1f - c) * 10.dp.toPx()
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
                val actionGlossBrush = remember {
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.White.copy(alpha = 0.11f),
                            0.45f to Color.White.copy(alpha = 0.02f),
                            1.0f to Color.Transparent,
                        ),
                    )
                }
                val actionBorderBrush = remember {
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.16f),
                            Color.White.copy(alpha = 0.05f),
                        ),
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .graphicsLayer {
                            val p = collapseProgress.value.coerceIn(0f, 1f)
                            val c = ((p - 0.12f) / 0.88f).coerceIn(0f, 1f)
                            alpha = c
                            val s = 0.74f + 0.26f * c
                            scaleX = s
                            scaleY = s
                            translationX = (1f - p) * 18.dp.toPx()
                        }
                        .size(RaNavCircleButtonSize)
                        .drawBehind {
                            val r = size.minDimension / 2f
                            drawCircle(
                                color = GlassDropShadowColor,
                                radius = r + 1.5.dp.toPx(),
                                center = Offset(center.x, center.y + 2.dp.toPx()),
                            )
                            drawCircle(color = accentColor, radius = r)
                            drawCircle(brush = actionGlossBrush, radius = r)
                            val strokeW = 1.1.dp.toPx()
                            drawCircle(
                                brush = actionBorderBrush,
                                radius = (r - strokeW / 2f).coerceAtLeast(0f),
                                style = Stroke(width = strokeW),
                            )
                        }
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
            .size(RaNavCircleButtonSize)
            .drawBehind { drawLiquidGlassCapsule() }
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
    isSwipeActive: Boolean,
    swipeOffsetProvider: (() -> Float)?,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val viewConfig = LocalViewConfiguration.current
    val coroutineScope = rememberCoroutineScope()
    val latestOnSelect = rememberUpdatedState(onSelect)
    val latestTabs = rememberUpdatedState(tabs)
    val latestSelectedIndex = rememberUpdatedState(selectedIndex)
    val latestIsSwipeActive = rememberUpdatedState(isSwipeActive)
    val latestSwipeOffsetProvider = rememberUpdatedState(swipeOffsetProvider)

    val leadEdgeAnim = remember { Animatable(selectedIndex.toFloat()) }
    val trailEdgeAnim = remember { Animatable(selectedIndex.toFloat()) }
    val glassScrubAnim = remember { Animatable(0f) }
    var isScrubbingActive by remember { mutableStateOf(false) }
    var highlightedScrubIdx by remember { mutableIntStateOf(selectedIndex) }
    val handoff = remember {
        object {
            var preferSwipe = false
            var lastSlot = selectedIndex
            var lastLeadPos = selectedIndex.toFloat()
            var lastTrailPos = selectedIndex.toFloat()
        }
    }
    var dragPillFloat by remember { mutableFloatStateOf(selectedIndex.toFloat()) }
    var dragTrailFloat by remember { mutableFloatStateOf(selectedIndex.toFloat()) }

    fun currentPillEdges(): Pair<Float, Float> {
        val swActive = latestIsSwipeActive.value
        val swProvider = latestSwipeOffsetProvider.value
        val curSel = latestSelectedIndex.value
        return when {
            isScrubbingActive -> dragPillFloat to dragTrailFloat
            swActive && swProvider != null -> swProvider() to dragTrailFloat
            handoff.preferSwipe && swProvider != null -> {
                val pos = if (curSel == handoff.lastSlot) swProvider() else handoff.lastLeadPos
                pos to pos
            }
            else -> leadEdgeAnim.value to trailEdgeAnim.value
        }
    }

    if (isSwipeActive && swipeOffsetProvider != null) {
        handoff.preferSwipe = true
        handoff.lastSlot = selectedIndex
    }

    LaunchedEffect(isScrubbingActive, isSwipeActive) {
        if (!isScrubbingActive && !isSwipeActive) return@LaunchedEffect
        var lastNs = 0L
        while (isScrubbingActive || isSwipeActive) {
            withFrameNanos { ns ->
                val target = if (isScrubbingActive) {
                    dragPillFloat
                } else {
                    latestSwipeOffsetProvider.value?.invoke() ?: dragTrailFloat
                }
                if (lastNs == 0L) {
                    lastNs = ns
                } else {
                    val dt = ((ns - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                    lastNs = ns
                    val k = if (isScrubbingActive) 20f else 24f
                    dragTrailFloat += (target - dragTrailFloat) * (1f - exp(-k * dt))
                }
            }
        }
    }

    LaunchedEffect(selectedIndex, isSwipeActive, isScrubbingActive) {
        if (isScrubbingActive) {
            handoff.preferSwipe = false
            return@LaunchedEffect
        }
        if (isSwipeActive && swipeOffsetProvider != null) {
            handoff.preferSwipe = true
            handoff.lastSlot = selectedIndex
            dragTrailFloat = swipeOffsetProvider()
            return@LaunchedEffect
        }
        val target = selectedIndex.toFloat()
        if (handoff.preferSwipe) {
            val snapLead = if (selectedIndex == handoff.lastSlot) {
                swipeOffsetProvider?.invoke() ?: target
            } else {
                handoff.lastLeadPos
            }
            val snapTrail = if (selectedIndex == handoff.lastSlot) {
                dragTrailFloat
            } else {
                handoff.lastTrailPos
            }
            leadEdgeAnim.snapTo(snapLead)
            trailEdgeAnim.snapTo(snapTrail)
            handoff.preferSwipe = false
            if (abs(snapLead - target) > 0.002f || abs(snapTrail - target) > 0.002f) {
                launch { leadEdgeAnim.animateTo(target, animationSpec = NavLensLeadSpring) }
                launch { trailEdgeAnim.animateTo(target, animationSpec = NavLensTrailSpring) }
            } else {
                if (leadEdgeAnim.value != target) leadEdgeAnim.snapTo(target)
                if (trailEdgeAnim.value != target) trailEdgeAnim.snapTo(target)
            }
        } else if (
            leadEdgeAnim.targetValue != target ||
            trailEdgeAnim.targetValue != target ||
            (!leadEdgeAnim.isRunning && abs(leadEdgeAnim.value - target) > 0.002f) ||
            (!trailEdgeAnim.isRunning && abs(trailEdgeAnim.value - target) > 0.002f)
        ) {
            launch { leadEdgeAnim.animateTo(target, animationSpec = NavLensLeadSpring) }
            launch { trailEdgeAnim.animateTo(target, animationSpec = NavLensTrailSpring) }
        }
    }
    var innerWidthPx by remember { mutableIntStateOf(0) }
    val tabCount = tabs.size.coerceAtLeast(1)
    val slotWidthPx = innerWidthPx.toFloat() / tabCount
    val slotWidthDp = with(density) { slotWidthPx.toDp() }
    val pillRestFillBrush = remember(accentColor) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.035f),
                0.45f to accentColor.copy(alpha = 0.19f),
                1.00f to accentColor.copy(alpha = 0.11f),
            ),
        )
    }
    val pillRestRimBrush = remember(accentColor) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.12f),
                0.45f to accentColor.copy(alpha = 0.24f),
                1.00f to Color.White.copy(alpha = 0.04f),
            ),
        )
    }
    val capsuleScrubRimBrush = remember {
        Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.14f),
                Color.White.copy(alpha = 0.03f),
            ),
        )
    }
    val pillScrubFillBrush = remember(accentColor) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.07f),
                0.48f to accentColor.copy(alpha = 0.20f),
                1.00f to accentColor.copy(alpha = 0.12f),
            ),
        )
    }
    val pillScrubRimBrush = remember(accentColor) {
        Brush.verticalGradient(
            colorStops = arrayOf(
                0.00f to Color.White.copy(alpha = 0.22f),
                0.45f to accentColor.copy(alpha = 0.34f),
                1.00f to Color.White.copy(alpha = 0.06f),
            ),
        )
    }
    val pillHaloColor = remember(accentColor) { accentColor.copy(alpha = 0.14f) }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(RaNavCapsuleHeight)
            .graphicsLayer {
                val p = progressProvider()
                transformOrigin = if (p > 0.001f) NavCollapseOrigin else TransformOrigin.Center
                scaleX = 1f - 0.78f * p
                scaleY = 1f - 0.16f * p
                alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
            }
            .drawBehind {
                drawLiquidGlassCapsule(
                    scrubAlpha = glassScrubAnim.value.coerceIn(0f, 1f),
                    scrubRimBrush = capsuleScrubRimBrush,
                )
            }
            .padding(horizontal = 8.dp)
            .onSizeChanged { if (innerWidthPx != it.width) innerWidthPx = it.width },
    ) {
        if (slotWidthPx > 0f) {
            val restHeightDp = minOf((slotWidthDp - 2.dp).coerceAtLeast(0.dp), 66.dp)
            val restWidthDp = minOf((slotWidthDp + 8.dp).coerceAtLeast(0.dp), restHeightDp + 12.dp)
            val heldWidthDp = (restWidthDp + 8.dp).coerceAtLeast(84.dp)
            val heldHeightDp = (RaNavCapsuleHeight + 8.dp).coerceAtLeast(restHeightDp + 16.dp)
            val canvasWidthDp = heldWidthDp + 68.dp
            val canvasHeightDp = heldHeightDp + 8.dp
            Box(
                modifier = Modifier
                    .width(slotWidthDp)
                    .fillMaxHeight()
                    .graphicsLayer {
                        val (leadPos, trailPos) = currentPillEdges()
                        handoff.lastLeadPos = leadPos
                        handoff.lastTrailPos = trailPos
                        val centerSlot = (leadPos + trailPos) * 0.5f
                        val maxIdx = (tabCount - 1).toFloat()
                        val clampedCenter = centerSlot.coerceIn(-0.10f, maxIdx + 0.10f)
                        translationX = clampedCenter * slotWidthPx
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .requiredSize(width = canvasWidthDp, height = canvasHeightDp)
                        .drawBehind {
                            val (leadPos, trailPos) = currentPillEdges()
                            val spanSlots = abs(leadPos - trailPos)
                            val maxStretchPx = 64.dp.toPx()
                            val elasticPx = (spanSlots * slotWidthPx * 0.82f).coerceAtMost(maxStretchPx)
                            val e = (elasticPx / maxStretchPx).coerceIn(0f, 1f)
                            val s = glassScrubAnim.value.coerceIn(0f, 1.06f)
                            val restW = restWidthDp.toPx()
                            val restH = restHeightDp.toPx()
                            val heldW = heldWidthDp.toPx()
                            val heldH = heldHeightDp.toPx()
                            val baseW = restW + (heldW - restW) * s
                            val baseH = restH + (heldH - restH) * s
                            val w = (baseW + elasticPx).coerceAtLeast(0f)
                            val h = (baseH - 8.5.dp.toPx() * (1f - 0.30f * s) * e).coerceAtLeast(36.dp.toPx())
                            if (w <= 0f || h <= 0f) return@drawBehind
                            val topLeft = Offset((size.width - w) / 2f, (size.height - h) / 2f)
                            val pillSize = Size(w, h)
                            val corner = CornerRadius(h / 2f, h / 2f)
                            val scrubAlpha = s.coerceIn(0f, 1f)
                            val lensGlowAlpha = maxOf(scrubAlpha, e * 0.85f)
                            if (lensGlowAlpha > 0.02f) {
                                val haloStroke = 2.4.dp.toPx()
                                drawRoundRect(
                                    color = pillHaloColor,
                                    alpha = lensGlowAlpha,
                                    topLeft = Offset(topLeft.x - 1.dp.toPx(), topLeft.y - 1.dp.toPx()),
                                    size = Size(w + 2.dp.toPx(), h + 2.dp.toPx()),
                                    cornerRadius = corner,
                                    style = Stroke(width = haloStroke),
                                )
                            }
                            drawRoundRect(
                                brush = pillRestFillBrush,
                                topLeft = topLeft,
                                size = pillSize,
                                cornerRadius = corner,
                            )
                            val restStroke = 0.95.dp.toPx()
                            drawRoundRect(
                                brush = pillRestRimBrush,
                                topLeft = Offset(topLeft.x + restStroke / 2f, topLeft.y + restStroke / 2f),
                                size = Size(
                                    (w - restStroke).coerceAtLeast(0f),
                                    (h - restStroke).coerceAtLeast(0f),
                                ),
                                cornerRadius = corner,
                                style = Stroke(width = restStroke),
                            )
                            if (lensGlowAlpha > 0.01f) {
                                drawRoundRect(
                                    brush = pillScrubFillBrush,
                                    alpha = lensGlowAlpha,
                                    topLeft = topLeft,
                                    size = pillSize,
                                    cornerRadius = corner,
                                )
                                val scrubStroke = 1.3.dp.toPx()
                                drawRoundRect(
                                    brush = pillScrubRimBrush,
                                    alpha = lensGlowAlpha,
                                    topLeft = Offset(topLeft.x + scrubStroke / 2f, topLeft.y + scrubStroke / 2f),
                                    size = Size(
                                        (w - scrubStroke).coerceAtLeast(0f),
                                        (h - scrubStroke).coerceAtLeast(0f),
                                    ),
                                    cornerRadius = corner,
                                    style = Stroke(width = scrubStroke),
                                )
                            }
                        },
                )
            }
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
                            raw < 0f -> (raw * 0.25f).coerceAtLeast(-0.10f)
                            raw > maxIdx -> (maxIdx + (raw - maxIdx) * 0.25f).coerceAtMost(maxIdx + 0.10f)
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
                            var maxHorizontalTravel = 0f
                            var scrubbing = false
                            var released = false
                            var cancelledByVertical = false
                            var lastHoveredIdx = latestSelectedIndex.value.coerceIn(0, curTabs.lastIndex)
                            var pendingSelectJob: Job? = null
                            val downSlotIdx = (down.position.x / slotWidthPx).toInt().coerceIn(0, curTabs.lastIndex)
                            val initialBias = continuousSlot(down.position.x) - downSlotIdx.toFloat()

                            fun scrubSlot(xPx: Float): Float {
                                maxHorizontalTravel = maxOf(maxHorizontalTravel, abs(xPx - down.position.x))
                                val raw = continuousSlot(xPx)
                                val travelRatio = (maxHorizontalTravel / (slotWidthPx * 0.65f)).coerceIn(0f, 1f)
                                val maxIdx = curTabs.lastIndex.toFloat()
                                return (raw - initialBias * (1f - travelRatio)).coerceIn(-0.10f, maxIdx + 0.10f)
                            }

                            fun updateScrubSelection(nextIdx: Int) {
                                if (nextIdx == lastHoveredIdx) return
                                lastHoveredIdx = nextIdx
                                highlightedScrubIdx = nextIdx
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                // Tunda perpindahan layar penuh sampai jeda 190ms (atau rilis jari) agar geser kiri-kanan tetap 60fps tanpa jank.
                                pendingSelectJob?.cancel()
                                pendingSelectJob = coroutineScope.launch {
                                    delay(190L)
                                    if (!released) {
                                        latestOnSelect.value(curTabs[nextIdx].id)
                                    }
                                }
                            }

                            fun activateScrub(xPos: Float) {
                                if (scrubbing) return
                                scrubbing = true
                                val cont = scrubSlot(xPos)
                                val nextIdx = cont.roundToInt().coerceIn(0, curTabs.lastIndex)
                                highlightedScrubIdx = nextIdx
                                dragTrailFloat = trailEdgeAnim.value
                                isScrubbingActive = true
                                dragPillFloat = cont
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    glassScrubAnim.animateTo(1f, animationSpec = NavGlassSpring)
                                }
                                if (nextIdx != lastHoveredIdx) {
                                    updateScrubSelection(nextIdx)
                                }
                            }

                            val holdJob = coroutineScope.launch {
                                delay(120L)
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
                                    pendingSelectJob?.cancel()
                                    if (scrubbing) {
                                        change.consume()
                                        val finalCont = scrubSlot(change.position.x)
                                        val targetIdx = finalCont.roundToInt().coerceIn(0, curTabs.lastIndex)
                                        highlightedScrubIdx = targetIdx
                                        dragPillFloat = finalCont
                                        val finalTrail = dragTrailFloat
                                        latestOnSelect.value(curTabs[targetIdx].id)
                                        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                                            leadEdgeAnim.snapTo(finalCont)
                                            trailEdgeAnim.snapTo(finalTrail)
                                            isScrubbingActive = false
                                            launch { glassScrubAnim.animateTo(0f, animationSpec = NavGlassSpring) }
                                            launch { leadEdgeAnim.animateTo(targetIdx.toFloat(), animationSpec = NavLensLeadSpring) }
                                            launch { trailEdgeAnim.animateTo(targetIdx.toFloat(), animationSpec = NavLensTrailSpring) }
                                        }
                                    } else if (!cancelledByVertical && maxMovement < touchSlop * 1.25f) {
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
                                    if (dx > touchSlop * 0.7f && dx >= dy) {
                                        holdJob.cancel()
                                        activateScrub(lastX)
                                    } else if (dy > touchSlop * 1.25f) {
                                        cancelledByVertical = true
                                        holdJob.cancel()
                                    }
                                }
                                if (scrubbing) {
                                    change.consume()
                                    val cont = scrubSlot(lastX)
                                    dragPillFloat = cont
                                    val nextIdx = cont.roundToInt().coerceIn(0, curTabs.lastIndex)
                                    updateScrubSelection(nextIdx)
                                }
                            }
                            if (!released) {
                                holdJob.cancel()
                                pendingSelectJob?.cancel()
                                if (scrubbing) {
                                    val fallbackIdx = lastHoveredIdx.coerceIn(0, curTabs.lastIndex)
                                    val finalTrail = dragTrailFloat
                                    latestOnSelect.value(curTabs[fallbackIdx].id)
                                    coroutineScope.launch {
                                        leadEdgeAnim.snapTo(dragPillFloat)
                                        trailEdgeAnim.snapTo(finalTrail)
                                        isScrubbingActive = false
                                        launch { glassScrubAnim.animateTo(0f, animationSpec = NavGlassSpring) }
                                        launch { leadEdgeAnim.animateTo(fallbackIdx.toFloat(), animationSpec = NavLensLeadSpring) }
                                        launch { trailEdgeAnim.animateTo(fallbackIdx.toFloat(), animationSpec = NavLensTrailSpring) }
                                    }
                                }
                            }
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { idx, tab ->
                val active = idx == (if (isScrubbingActive) highlightedScrubIdx else selectedIndex)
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
                            val (leadPos, trailPos) = currentPillEdges()
                            val s = glassScrubAnim.value.coerceIn(0f, 1f)
                            val elasticNorm = if (slotWidthPx > 0f) {
                                ((abs(leadPos - trailPos) * slotWidthPx * 0.82f) / 64.dp.toPx()).coerceIn(0f, 1f)
                            } else 0f
                            if (s > 0.01f || elasticNorm > 0.01f) {
                                val centerSlot = (leadPos + trailPos) * 0.5f
                                val prox = (1f - abs(idx - centerSlot) / 0.95f).coerceIn(0f, 1f)
                                val bump = 1f + (0.12f * s + 0.07f * elasticNorm) * prox
                                scaleX = bump
                                scaleY = bump
                                translationY = -1.5.dp.toPx() * s * prox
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
                .size(30.dp)
                .drawWithContent {
                    drawContent()
                    val dotRadius = 4.2.dp.toPx()
                    val ringStroke = 1.1.dp.toPx()
                    val center = Offset(size.width - 2.dp.toPx(), 4.dp.toPx())
                    drawCircle(color = navBgColor, radius = dotRadius + ringStroke, center = center)
                    drawCircle(color = liveDotColor, radius = dotRadius, center = center)
                }
        } else {
            Modifier.size(26.dp)
        },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(26.dp),
        )
    }
}
