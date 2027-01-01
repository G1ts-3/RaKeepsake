package id.rakeepsake.shared.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal const val LAUNCH_SPLASH_TIMELINE_MS = 1480f

private val SplashBgDark = Color(0xFF18120F)
private val SplashBgYellow = Color(0xFFFFC85A)
private val SplashTitleWhite = Color(0xFFFAF3E6)
private val SplashPaperCream = Color(0xFFFFF1C2)
private val SplashDarkWindow = Color(0xFF1A1411)
private val SplashInk = Color(0xFF18120F)
private val SplashTapeRed = Color(0xFFE5484D)
private val SplashFlameRed = Color(0xFFFC5243)
private val SplashFlameCore = Color(0xFFFFD86B)
private val SplashStarBlue = Color(0xFF61BBE9)
private val SplashHeartPink = Color(0xFFFFC1E9)
private val SplashBadgeHalo = Color(0xFFFFF9E8)
private val SplashCardShadow = Color.Black.copy(alpha = 0.42f)

/** Parameter pose satu frame animasi peluncuran RaKeepsake (`tMs` dalam `0..1480`). */
@Immutable
internal data class LaunchSplashPose(
    val stackOffsetYDp: Float,
    val leftXFactor: Float,
    val leftYDp: Float,
    val leftRotDeg: Float,
    val rightXFactor: Float,
    val rightYDp: Float,
    val rightRotDeg: Float,
    val centerRotDeg: Float,
    val tapeOffsetXDp: Float,
    val tapeOffsetYDp: Float,
    val tapeRotDeg: Float,
    val playScale: Float,
    val starScale: Float,
    val titleAlpha: Float,
    val titleOffsetYDp: Float,
    val titleScale: Float,
    val recLit: Boolean,
)

private fun easeOutCubic(x: Float): Float {
    val c = x.coerceIn(0f, 1f)
    val inv = 1f - c
    return 1f - inv * inv * inv
}

private fun easeOutBack(x: Float, overshoot: Float = 1.35f): Float {
    val c = x.coerceIn(0f, 1f) - 1f
    return (1f + (overshoot + 1f) * c * c * c + overshoot * c * c).coerceAtLeast(0f)
}

private fun smoothStep(x: Float): Float {
    val c = x.coerceIn(0f, 1f)
    return c * c * (3f - 2f * c)
}

private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

private fun segmentProgress(tMs: Float, startMs: Float, endMs: Float): Float {
    if (endMs <= startMs) return if (tMs >= endMs) 1f else 0f
    return ((tMs - startMs) / (endMs - startMs)).coerceIn(0f, 1f)
}

/** Menghitung pose deterministik seluruh elemen Polaroid, selotip, ikon, dan judul berdasarkan waktu `tMs`. */
internal fun computeLaunchSplashPose(tMs: Float): LaunchSplashPose {
    val fanOut = easeOutCubic(segmentProgress(tMs, 100f, 250f))
    val fanIn = smoothStep(segmentProgress(tMs, 615f, 810f))
    val fan = (fanOut - fanIn).coerceIn(0f, 1f)

    val tapeUp = easeOutBack(segmentProgress(tMs, 75f, 200f), overshoot = 1.15f)
    val tapeDown = smoothStep(segmentProgress(tMs, 790f, 885f))
    val tapeLift = (tapeUp - tapeDown).coerceIn(0f, 1.1f)

    val playShrink = smoothStep(segmentProgress(tMs, 75f, 145f))
    val playReturn = easeOutBack(segmentProgress(tMs, 775f, 875f), overshoot = 1.45f)
    val playScale = if (tMs < 775f) (1f - playShrink) else playReturn

    val starPop = easeOutBack(segmentProgress(tMs, 140f, 260f), overshoot = 1.45f)
    val starHide = smoothStep(segmentProgress(tMs, 695f, 780f))
    val starScale = if (tMs < 695f) starPop else (1f - starHide).coerceAtLeast(0f)

    val titleP = easeOutCubic(segmentProgress(tMs, 595f, 775f))
    val stackLift = smoothStep(segmentProgress(tMs, 595f, 790f))

    val recLit = tMs < 105f || tMs in 295f..530f || tMs >= 840f

    return LaunchSplashPose(
        stackOffsetYDp = lerp(0f, -24f, stackLift),
        leftXFactor = lerp(-0.135f, -0.98f, fan),
        leftYDp = lerp(2.5f, 4f, fan),
        leftRotDeg = lerp(-13f, -10.5f, fan),
        rightXFactor = lerp(0.065f, 0.98f, fan),
        rightYDp = lerp(4.5f, 4.5f, fan),
        rightRotDeg = lerp(8.5f, 10.5f, fan),
        centerRotDeg = lerp(-7f, 0f, fan),
        tapeOffsetXDp = lerp(-2f, 0f, tapeLift),
        tapeOffsetYDp = lerp(-53f, -72f, tapeLift),
        tapeRotDeg = lerp(-4.5f, -1.2f, tapeLift),
        playScale = playScale.coerceAtLeast(0f),
        starScale = starScale.coerceAtLeast(0f),
        titleAlpha = titleP,
        titleOffsetYDp = lerp(14f, 0f, titleP),
        titleScale = lerp(0.92f, 1f, titleP),
        recLit = recLit,
    )
}

/**
 * Layar pembuka animasi peluncuran RaKeepsake lintas platform (Android & iOS) bergaya vector 60fps:
 * selotip terangkat, tiga kartu Polaroid mengembang (api, bintang, hati), kata merek muncul,
 * lalu kartu tersusun kembali terkunci sebelum memudar masuk ke aplikasi utama.
 */
@Composable
fun SharedLaunchSplashOverlay(
    onFadeStart: () -> Unit = {},
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val timelineMs = remember { Animatable(0f) }
    val exitProgress = remember { Animatable(0f) }
    val vectorCache = remember { LaunchVectorCache() }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        timelineMs.animateTo(
            targetValue = LAUNCH_SPLASH_TIMELINE_MS,
            animationSpec = tween(
                durationMillis = LAUNCH_SPLASH_TIMELINE_MS.toInt(),
                easing = LinearEasing,
            ),
        )
        onFadeStart()
        exitProgress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing),
        )
        onFinished()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(
                if (exitProgress.value < 0.1f) {
                    Modifier.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                ev.changes.forEach { it.consume() }
                            }
                        }
                    }
                } else {
                    Modifier
                },
            )
            .graphicsLayer {
                val e = exitProgress.value.coerceIn(0f, 1f)
                alpha = 1f - e
                val s = 1f + 0.04f * e
                scaleX = s
                scaleY = s
            }
            .background(SplashBgDark),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(width = 340.dp, height = 270.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val pose = computeLaunchSplashPose(timelineMs.value)
                        translationY = pose.stackOffsetYDp.dp.toPx()
                    },
            ) {
                val pose = computeLaunchSplashPose(timelineMs.value)
                val cardW = 104.dp.toPx()
                val cardH = 112.dp.toPx()
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                vectorCache.ensurePrepared(cx = cx, cy = cy, cardW = cardW, cardH = cardH)

                // Kartu kiri (Api)
                drawPolaroidCard(
                    center = Offset(cx + pose.leftXFactor * cardW, cy + pose.leftYDp.dp.toPx()),
                    cache = vectorCache,
                    rotationDeg = pose.leftRotDeg,
                    showCornerBadges = false,
                    showRecDot = false,
                    recLit = false,
                ) { winCenter ->
                    drawFlameBadge(cache = vectorCache, center = winCenter, big = true)
                }

                // Kartu kanan (Hati)
                drawPolaroidCard(
                    center = Offset(cx + pose.rightXFactor * cardW, cy + pose.rightYDp.dp.toPx()),
                    cache = vectorCache,
                    rotationDeg = pose.rightRotDeg,
                    showCornerBadges = false,
                    showRecDot = false,
                    recLit = false,
                ) { winCenter ->
                    drawHeartBadge(cache = vectorCache, center = winCenter, big = true)
                }

                // Kartu utama tengah (Play <-> Bintang)
                drawPolaroidCard(
                    center = Offset(cx, cy),
                    cache = vectorCache,
                    rotationDeg = pose.centerRotDeg,
                    showCornerBadges = true,
                    showRecDot = true,
                    recLit = pose.recLit,
                ) { winCenter ->
                    if (pose.playScale > 0.01f) {
                        scale(scale = pose.playScale, pivot = winCenter) {
                            drawPath(path = vectorCache.playPath, color = SplashBgYellow)
                        }
                    }
                    if (pose.starScale > 0.01f) {
                        scale(scale = pose.starScale, pivot = winCenter) {
                            drawStarBadge(cache = vectorCache, center = winCenter, big = true)
                        }
                    }
                }

                // Selotip bergaris merah di atas kartu utama
                drawWashiTape(
                    cache = vectorCache,
                    center = Offset(cx + pose.tapeOffsetXDp.dp.toPx(), cy + pose.tapeOffsetYDp.dp.toPx()),
                    rotationDeg = pose.tapeRotDeg,
                )
            }

            val titleText = remember {
                buildAnnotatedString {
                    withStyle(SpanStyle(color = SplashBgYellow)) {
                        append("Ra")
                    }
                    withStyle(SpanStyle(color = SplashTitleWhite)) {
                        append("Keepsake")
                    }
                }
            }
            Text(
                text = titleText,
                style = MaterialTheme.typography.displayLarge.copy(
                    fontSize = 31.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.6).sp,
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 18.dp)
                    .graphicsLayer {
                        val pose = computeLaunchSplashPose(timelineMs.value)
                        alpha = pose.titleAlpha
                        translationY = pose.titleOffsetYDp.dp.toPx()
                        scaleX = pose.titleScale
                        scaleY = pose.titleScale
                    },
            )
        }
    }
}

/** Cache path vektor pra-kalkulasi agar loop animasi 60fps bebas alokasi `Path` dan `PathEffect`. */
private class LaunchVectorCache {
    private var preparedCardW = -1f
    private var preparedCardH = -1f

    var cardW = 0f
    var cardH = 0f
    var corner = CornerRadius.Zero
    var winCorner = CornerRadius.Zero
    var winLeftOffset = 0f
    var winTopOffset = 0f
    var winW = 0f
    var winH = 0f
    var winCenterOffsetY = 0f
    var chinYOffset = 0f
    var tapeW = 0f
    var tapeH = 0f
    var tapeCorner = CornerRadius.Zero
    var cardStroke = Stroke(width = 1f, join = StrokeJoin.Round)
    var waveStroke = Stroke(width = 1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    var tapeStroke = Stroke(width = 1f, join = StrokeJoin.Round)

    var haloStrokeBig = Stroke(width = 1f, join = StrokeJoin.Round)
    var inkStrokeBig = Stroke(width = 1f, join = StrokeJoin.Round)
    var inkStrokeMini = Stroke(width = 1f, join = StrokeJoin.Round)

    val wavePath = Path()
    val playPath = Path()
    val starBigPath = Path()
    val starMiniPath = Path()
    val flameOuterBigPath = Path()
    val flameCoreBigPath = Path()
    val flameOuterMiniPath = Path()
    val flameCoreMiniPath = Path()
    val heartBigPath = Path()
    val heartMiniPath = Path()
    val tapeStripePaths = List(3) { Path() }

    fun ensurePrepared(cx: Float, cy: Float, cardW: Float, cardH: Float) {
        if (preparedCardW == cardW && preparedCardH == cardH) return
        preparedCardW = cardW
        preparedCardH = cardH
        this.cardW = cardW
        this.cardH = cardH

        val winMargin = cardW * 0.105f
        val chinH = cardH * 0.245f
        winW = cardW - winMargin * 2f
        winH = cardH - winMargin - chinH
        winLeftOffset = -cardW * 0.5f + winMargin
        winTopOffset = -cardH * 0.5f + winMargin
        winCenterOffsetY = winTopOffset + winH * 0.5f
        chinYOffset = winTopOffset + winH + chinH * 0.52f

        corner = CornerRadius(cardW * 0.105f, cardW * 0.105f)
        winCorner = CornerRadius(cardW * 0.075f, cardW * 0.075f)
        cardStroke = Stroke(width = cardW * 0.023f, join = StrokeJoin.Round)
        waveStroke = Stroke(width = cardW * 0.022f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        tapeW = cardW * 0.365f
        tapeH = cardW * 0.115f
        tapeCorner = CornerRadius(tapeH * 0.18f, tapeH * 0.18f)
        tapeStroke = Stroke(width = tapeH * 0.16f, join = StrokeJoin.Round)

        val bigR = winW * 0.26f
        haloStrokeBig = Stroke(width = bigR * 0.22f, join = StrokeJoin.Round)
        inkStrokeBig = Stroke(width = bigR * 0.13f, join = StrokeJoin.Round)
        val miniR = cardW * 0.036f
        inkStrokeMini = Stroke(width = miniR * 0.20f, join = StrokeJoin.Round)

        val waveLeft = -cardW * 0.31f
        val waveW = cardW * 0.23f
        val waveAmp = cardW * 0.042f
        wavePath.reset()
        wavePath.moveTo(waveLeft, waveAmp * 0.15f)
        wavePath.cubicTo(
            waveLeft + waveW * 0.28f, -waveAmp,
            waveLeft + waveW * 0.45f, waveAmp * 0.8f,
            waveLeft + waveW * 0.68f, waveAmp * 0.35f,
        )
        wavePath.cubicTo(
            waveLeft + waveW * 0.84f, waveAmp * 0.05f,
            waveLeft + waveW * 0.94f, -waveAmp * 0.4f,
            waveLeft + waveW, -waveAmp * 0.2f,
        )

        val wc = Offset(cx, cy + winCenterOffsetY)
        buildRoundedPlayPath(playPath, wc, radius = winW * 0.18f)
        buildRoundedStarPath(starBigPath, center = Offset.Zero, radius = winW * 0.275f)
        buildRoundedStarPath(starMiniPath, center = Offset.Zero, radius = miniR * 1.08f)
        buildFlamePaths(flameOuterBigPath, flameCoreBigPath, center = Offset.Zero, radius = winW * 0.255f)
        buildFlamePaths(flameOuterMiniPath, flameCoreMiniPath, center = Offset.Zero, radius = miniR)
        buildHeartPath(heartBigPath, center = Offset.Zero, radius = winW * 0.245f)
        buildHeartPath(heartMiniPath, center = Offset.Zero, radius = miniR * 0.98f)

        val stripeHalfW = tapeH * 0.11f
        val skew = tapeH * 0.16f
        val fracs = floatArrayOf(0.22f, 0.52f, 0.82f)
        for (i in fracs.indices) {
            val sx = -tapeW * 0.5f + tapeW * fracs[i]
            val p = tapeStripePaths[i]
            p.reset()
            p.moveTo(sx - skew - stripeHalfW, tapeH * 0.5f)
            p.lineTo(sx + skew - stripeHalfW, -tapeH * 0.5f)
            p.lineTo(sx + skew + stripeHalfW, -tapeH * 0.5f)
            p.lineTo(sx - skew + stripeHalfW, tapeH * 0.5f)
            p.close()
        }
    }
}

private fun DrawScope.drawPolaroidCard(
    center: Offset,
    cache: LaunchVectorCache,
    rotationDeg: Float,
    showCornerBadges: Boolean,
    showRecDot: Boolean,
    recLit: Boolean,
    drawWindowContent: DrawScope.(winCenter: Offset) -> Unit,
) {
    rotate(degrees = rotationDeg, pivot = center) {
        val left = center.x - cache.cardW * 0.5f
        val top = center.y - cache.cardH * 0.5f

        drawRoundRect(
            color = SplashCardShadow,
            topLeft = Offset(left + cache.cardW * 0.032f, top + cache.cardW * 0.042f),
            size = Size(cache.cardW, cache.cardH),
            cornerRadius = cache.corner,
        )
        drawRoundRect(
            color = SplashPaperCream,
            topLeft = Offset(left, top),
            size = Size(cache.cardW, cache.cardH),
            cornerRadius = cache.corner,
        )
        drawRoundRect(
            color = SplashInk,
            topLeft = Offset(left, top),
            size = Size(cache.cardW, cache.cardH),
            cornerRadius = cache.corner,
            style = cache.cardStroke,
        )

        val winLeft = center.x + cache.winLeftOffset
        val winTop = center.y + cache.winTopOffset
        drawRoundRect(
            color = SplashDarkWindow,
            topLeft = Offset(winLeft, winTop),
            size = Size(cache.winW, cache.winH),
            cornerRadius = cache.winCorner,
        )

        val winCenter = Offset(center.x, center.y + cache.winCenterOffsetY)
        drawWindowContent(winCenter)

        if (showRecDot) {
            val dotCenter = Offset(winLeft + cache.winW * 0.875f, winTop + cache.winH * 0.145f)
            val ringR = cache.winW * 0.062f
            drawCircle(color = SplashBgYellow, radius = ringR, center = dotCenter)
            drawCircle(
                color = if (recLit) SplashTapeRed else SplashDarkWindow,
                radius = ringR * 0.58f,
                center = dotCenter,
            )
        }

        val chinY = center.y + cache.chinYOffset
        withTranslate(x = center.x, y = chinY) {
            drawPath(path = cache.wavePath, color = SplashInk, style = cache.waveStroke)
        }

        if (showCornerBadges) {
            drawFlameBadge(cache = cache, center = Offset(left + cache.cardW * 0.65f, chinY), big = false)
            drawStarBadge(cache = cache, center = Offset(left + cache.cardW * 0.755f, chinY), big = false)
            drawHeartBadge(cache = cache, center = Offset(left + cache.cardW * 0.86f, chinY), big = false)
        }
    }
}

private inline fun DrawScope.withTranslate(x: Float, y: Float, block: DrawScope.() -> Unit) {
    drawContext.transform.translate(x, y)
    try {
        block()
    } finally {
        drawContext.transform.translate(-x, -y)
    }
}

private fun DrawScope.drawWashiTape(
    cache: LaunchVectorCache,
    center: Offset,
    rotationDeg: Float,
) {
    rotate(degrees = rotationDeg, pivot = center) {
        val left = center.x - cache.tapeW * 0.5f
        val top = center.y - cache.tapeH * 0.5f
        drawRoundRect(
            color = SplashTapeRed,
            topLeft = Offset(left, top),
            size = Size(cache.tapeW, cache.tapeH),
            cornerRadius = cache.tapeCorner,
        )
        withTranslate(center.x, center.y) {
            for (stripe in cache.tapeStripePaths) {
                drawPath(path = stripe, color = SplashBgYellow)
            }
        }
        drawRoundRect(
            color = SplashInk,
            topLeft = Offset(left, top),
            size = Size(cache.tapeW, cache.tapeH),
            cornerRadius = cache.tapeCorner,
            style = cache.tapeStroke,
        )
    }
}

private fun DrawScope.drawStarBadge(cache: LaunchVectorCache, center: Offset, big: Boolean) {
    val p = if (big) cache.starBigPath else cache.starMiniPath
    withTranslate(center.x, center.y) {
        if (big) {
            drawPath(path = p, color = SplashBadgeHalo, style = cache.haloStrokeBig)
            drawPath(path = p, color = SplashInk, style = cache.inkStrokeBig)
        } else {
            drawPath(path = p, color = SplashInk, style = cache.inkStrokeMini)
        }
        drawPath(path = p, color = SplashStarBlue)
    }
}

private fun DrawScope.drawFlameBadge(cache: LaunchVectorCache, center: Offset, big: Boolean) {
    val outer = if (big) cache.flameOuterBigPath else cache.flameOuterMiniPath
    val core = if (big) cache.flameCoreBigPath else cache.flameCoreMiniPath
    withTranslate(center.x, center.y) {
        if (big) {
            drawPath(path = outer, color = SplashBadgeHalo, style = cache.haloStrokeBig)
            drawPath(path = outer, color = SplashInk, style = cache.inkStrokeBig)
        } else {
            drawPath(path = outer, color = SplashInk, style = cache.inkStrokeMini)
        }
        drawPath(path = outer, color = SplashFlameRed)
        drawPath(path = core, color = SplashFlameCore)
    }
}

private fun DrawScope.drawHeartBadge(cache: LaunchVectorCache, center: Offset, big: Boolean) {
    val p = if (big) cache.heartBigPath else cache.heartMiniPath
    withTranslate(center.x, center.y) {
        if (big) {
            drawPath(path = p, color = SplashBadgeHalo, style = cache.haloStrokeBig)
            drawPath(path = p, color = SplashInk, style = cache.inkStrokeBig)
        } else {
            drawPath(path = p, color = SplashInk, style = cache.inkStrokeMini)
        }
        drawPath(path = p, color = SplashHeartPink)
    }
}

private fun buildRoundedPlayPath(target: Path, center: Offset, radius: Float) {
    val x0 = center.x - radius * 0.46f
    val yTop = center.y - radius * 0.78f
    val yBot = center.y + radius * 0.78f
    val xTip = center.x + radius * 0.86f
    val r = radius * 0.24f
    target.reset()
    target.moveTo(x0, yTop + r)
    target.quadraticTo(x0, yTop, x0 + r * 1.1f, yTop + r * 0.55f)
    target.lineTo(xTip - r * 1.1f, center.y - r * 0.55f)
    target.quadraticTo(xTip + r * 0.15f, center.y, xTip - r * 1.1f, center.y + r * 0.55f)
    target.lineTo(x0 + r * 1.1f, yBot - r * 0.55f)
    target.quadraticTo(x0, yBot, x0, yBot - r)
    target.close()
}

private fun buildRoundedStarPath(target: Path, center: Offset, radius: Float) {
    val pts = Array(10) { i ->
        val angle = -PI / 2.0 + i * (PI / 5.0)
        val r = if (i % 2 == 0) radius else radius * 0.50f
        Offset(
            x = center.x + (cos(angle) * r).toFloat(),
            y = center.y + (sin(angle) * r).toFloat(),
        )
    }
    target.reset()
    val roundFrac = 0.24f
    for (i in 0 until 10) {
        val prev = pts[(i + 9) % 10]
        val cur = pts[i]
        val next = pts[(i + 1) % 10]
        val inPt = Offset(
            cur.x + (prev.x - cur.x) * roundFrac,
            cur.y + (prev.y - cur.y) * roundFrac,
        )
        val outPt = Offset(
            cur.x + (next.x - cur.x) * roundFrac,
            cur.y + (next.y - cur.y) * roundFrac,
        )
        if (i == 0) target.moveTo(inPt.x, inPt.y) else target.lineTo(inPt.x, inPt.y)
        target.quadraticTo(cur.x, cur.y, outPt.x, outPt.y)
    }
    target.close()
}

private fun buildFlamePaths(outer: Path, core: Path, center: Offset, radius: Float) {
    outer.reset()
    outer.moveTo(center.x - radius * 0.04f, center.y - radius * 1.05f)
    outer.cubicTo(
        center.x + radius * 0.52f, center.y - radius * 0.55f,
        center.x + radius * 0.92f, center.y - radius * 0.08f,
        center.x + radius * 0.78f, center.y + radius * 0.48f,
    )
    outer.cubicTo(
        center.x + radius * 0.62f, center.y + radius * 1.0f,
        center.x - radius * 0.62f, center.y + radius * 1.0f,
        center.x - radius * 0.78f, center.y + radius * 0.45f,
    )
    outer.cubicTo(
        center.x - radius * 0.90f, center.y - radius * 0.08f,
        center.x - radius * 0.45f, center.y - radius * 0.48f,
        center.x - radius * 0.04f, center.y - radius * 1.05f,
    )
    outer.close()

    core.reset()
    val cx = center.x
    val cy = center.y + radius * 0.30f
    val r = radius * 0.42f
    core.moveTo(cx, cy - r * 1.15f)
    core.cubicTo(cx + r * 0.85f, cy - r * 0.2f, cx + r * 0.75f, cy + r * 0.95f, cx, cy + r * 0.95f)
    core.cubicTo(cx - r * 0.75f, cy + r * 0.95f, cx - r * 0.85f, cy - r * 0.2f, cx, cy - r * 1.15f)
    core.close()
}

private fun buildHeartPath(target: Path, center: Offset, radius: Float) {
    val topDipY = center.y - radius * 0.42f
    target.reset()
    target.moveTo(center.x, center.y + radius * 0.92f)
    target.cubicTo(
        center.x - radius * 1.05f, center.y + radius * 0.30f,
        center.x - radius * 1.12f, center.y - radius * 0.88f,
        center.x - radius * 0.45f, center.y - radius * 0.88f,
    )
    target.cubicTo(
        center.x - radius * 0.16f, center.y - radius * 0.88f,
        center.x - radius * 0.02f, topDipY - radius * 0.18f,
        center.x, topDipY,
    )
    target.cubicTo(
        center.x + radius * 0.02f, topDipY - radius * 0.18f,
        center.x + radius * 0.16f, center.y - radius * 0.88f,
        center.x + radius * 0.45f, center.y - radius * 0.88f,
    )
    target.cubicTo(
        center.x + radius * 1.12f, center.y - radius * 0.88f,
        center.x + radius * 1.05f, center.y + radius * 0.30f,
        center.x, center.y + radius * 0.92f,
    )
    target.close()
}
