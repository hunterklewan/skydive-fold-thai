package com.skydive.fold.ui.overlay

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.State
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.graphics.BitmapFactory
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import com.skydive.fold.SkydiveApp
import com.skydive.fold.core.routing.AgentPhase
import com.skydive.fold.ui.theme.SkydiveColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Full-screen 120Hz GPU cursor overlay (Joyride-inspired Smooth Minimalist 3D Pointer):
 * - Single-Finger Smooth Pearlescent Sky Cursor (#1) with curved Bézier glide & soft tap ripple.
 * - Simultaneous 2-Finger Multi-Touch Cursor (#1 Sky Pearlescent + #2 Coral Rose) for `pinch_zoom`
 *   and `two_finger_tap` — clean 2-finger limit with zero 5-cursor visual clutter!
 * - Guidance Mode: amber highlight box + pointer arrow + tooltip.
 */
@Composable
fun VisualAnnotationOverlay() {
    val annotation by remember {
        SkydiveApp.instance.orchestrator.uiState
            .map { it.visualAnnotation }
            .distinctUntilChanged()
    }.collectAsState(initial = SkydiveApp.instance.orchestrator.uiState.value.visualAnnotation)

    val phase by remember {
        SkydiveApp.instance.orchestrator.uiState
            .map { it.phase }
            .distinctUntilChanged()
    }.collectAsState(initial = SkydiveApp.instance.orchestrator.uiState.value.phase)

    val liveActive by remember {
        SkydiveApp.instance.liveEngine.state
            .map { it.isActive }
            .distinctUntilChanged()
    }.collectAsState(initial = SkydiveApp.instance.liveEngine.state.value.isActive)

    val enableGlidingCursor by remember {
        SkydiveApp.instance.configStore.config
            .map { it.enableGlidingCursor }
            .distinctUntilChanged()
    }.collectAsState(initial = SkydiveApp.instance.configStore.config.value.enableGlidingCursor)

    val sessionActive = liveActive || phase == AgentPhase.THINKING || phase == AgentPhase.ACTING

    // Joyride cursor: real pointer bitmap + continuous idle rocking phase.
    val context = LocalContext.current
    val cursorBitmap = remember {
        BitmapFactory.decodeResource(context.resources, com.skydive.fold.R.drawable.cursor)?.asImageBitmap()
    }
    val cursorIdle = remember { CursorIdle() }
    var cursorClockMs by remember { mutableLongStateOf(0L) }
    val cursorActive = sessionActive || annotation != null
    LaunchedEffect(cursorActive, enableGlidingCursor) {
        if (!cursorActive || !enableGlidingCursor) {
            cursorIdle.reset()
            return@LaunchedEffect
        }
        while (true) {
            withFrameNanos { frameNs -> cursorClockMs = frameNs / 1_000_000L }
        }
    }

    var startPt by remember { mutableStateOf(Offset(0.84f, 0.14f)) }
    var ctrlPt by remember { mutableStateOf(Offset(0.84f, 0.14f)) }
    var endPt by remember { mutableStateOf(Offset(0.84f, 0.14f)) }
    var secondaryStartPt by remember { mutableStateOf<Offset?>(null) }
    var secondaryEndPt by remember { mutableStateOf<Offset?>(null) }
    var curX by remember { mutableFloatStateOf(0.84f) }
    var curY by remember { mutableFloatStateOf(0.14f) }
    var gazeDir by remember { mutableStateOf(Offset.Zero) }

    val flightT = remember { Animatable(1f) }
    val cursorAlpha = remember { Animatable(if (annotation != null) 1f else 0f) }
    val pressScale = remember { Animatable(1f) }
    val tiltDeg = remember { Animatable(0f) }
    val rippleProgress = remember { Animatable(1f) }

    LaunchedEffect(annotation, sessionActive) {
        if (annotation == null) {
            if (!sessionActive) {
                cursorAlpha.animateTo(0f, tween(260, easing = FastOutSlowInEasing))
                curX = 0.84f
                curY = 0.14f
                endPt = Offset(0.84f, 0.14f)
            } else {
                delay(1600L)
                cursorAlpha.animateTo(0f, tween(320, easing = FastOutSlowInEasing))
            }
        }
    }

    LaunchedEffect(annotation?.createdAtMs) {
        val ann = annotation ?: return@LaunchedEffect
        val target = ann.tapPointNorm
        val secStart = ann.secondaryStartNorm
        val secEnd = ann.secondaryEndNorm

        // Simultaneous 2-Finger Multi-Touch Animation (Pinch-to-Zoom OR 2-Finger Tap)
        if (target != null && ann.swipeEndNorm != null && secStart != null && secEnd != null && !ann.isGuidance && enableGlidingCursor) {
            val sx1 = (target.first / 1000f).coerceIn(0.04f, 0.96f)
            val sy1 = (target.second / 1000f).coerceIn(0.04f, 0.96f)
            val ex1 = (ann.swipeEndNorm.first / 1000f).coerceIn(0.04f, 0.96f)
            val ey1 = (ann.swipeEndNorm.second / 1000f).coerceIn(0.04f, 0.96f)
            val sx2 = (secStart.first / 1000f).coerceIn(0.04f, 0.96f)
            val sy2 = (secStart.second / 1000f).coerceIn(0.04f, 0.96f)
            val ex2 = (secEnd.first / 1000f).coerceIn(0.04f, 0.96f)
            val ey2 = (secEnd.second / 1000f).coerceIn(0.04f, 0.96f)

            startPt = Offset(sx1, sy1)
            ctrlPt = Offset((sx1 + ex1) * 0.5f, (sy1 + ey1) * 0.5f)
            endPt = Offset(ex1, ey1)
            secondaryStartPt = Offset(sx2, sy2)
            secondaryEndPt = Offset(ex2, ey2)
            gazeDir = Offset((ex1 - sx1).coerceIn(-1f, 1f), (ey1 - sy1).coerceIn(-1f, 1f))

            flightT.snapTo(0f)
            cursorAlpha.snapTo(1f)
            cursorIdle.move(cursorClockMs, 400L)
            try {
                launch {
                    rippleProgress.snapTo(0f)
                    rippleProgress.animateTo(1f, tween(420, easing = FastOutSlowInEasing))
                }
                flightT.animateTo(1f, tween(400, easing = CubicBezierEasing(0.22f, 1.0f, 0.36f, 1.0f)))
                curX = ex1
                curY = ey1
                delay(220L)
            } finally {
                secondaryStartPt = null
                secondaryEndPt = null
            }
            return@LaunchedEffect
        }

        secondaryStartPt = null
        secondaryEndPt = null
        if (target != null && !ann.isGuidance && enableGlidingCursor) {
            val tx = (target.first / 1000f).coerceIn(0.03f, 0.94f)
            val ty = (target.second / 1000f).coerceIn(0.03f, 0.94f)
            val sx = curX
            val sy = curY
            val dx = tx - sx
            val dy = ty - sy
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(0.001f)

            val midX = (sx + tx) * 0.5f
            val midY = (sy + ty) * 0.5f
            val arcAmp = (dist * 0.13f).coerceIn(0.015f, 0.08f)
            startPt = Offset(sx, sy)
            ctrlPt = Offset(
                (midX + (-dy / dist) * arcAmp).coerceIn(0.02f, 0.96f),
                (midY + (dx / dist) * arcAmp).coerceIn(0.02f, 0.96f)
            )
            endPt = Offset(tx, ty)
            gazeDir = Offset((dx / dist).coerceIn(-1f, 1f), (dy / dist).coerceIn(-1f, 1f))

            val glideMs = (190 + (dist * 210f).roundToInt()).coerceIn(190, 360)
            val bankAngle = (dx * 20f).coerceIn(-10f, 10f)
            cursorIdle.move(cursorClockMs, glideMs.toLong())

            rippleProgress.snapTo(1f)
            flightT.snapTo(0f)
            cursorAlpha.snapTo(1f)

            val tiltJob = launch {
                tiltDeg.animateTo(bankAngle, tween(glideMs / 2, easing = FastOutSlowInEasing))
                tiltDeg.animateTo(0f, spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessLow))
            }

            try {
                flightT.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(glideMs, easing = CubicBezierEasing(0.22f, 1.0f, 0.36f, 1.0f))
                )
                curX = tx
                curY = ty

                val swipeEnd = ann.swipeEndNorm
                if (swipeEnd != null) {
                    val ex = (swipeEnd.first / 1000f).coerceIn(0.05f, 0.94f)
                    val ey = (swipeEnd.second / 1000f).coerceIn(0.05f, 0.94f)
                    startPt = Offset(tx, ty)
                    ctrlPt = Offset((tx + ex) * 0.5f, (ty + ey) * 0.5f)
                    endPt = Offset(ex, ey)
                    cursorIdle.move(cursorClockMs, 300L)
                    flightT.snapTo(0f)
                    launch {
                        rippleProgress.snapTo(0f)
                        rippleProgress.animateTo(1f, tween(340, easing = FastOutSlowInEasing))
                    }
                    flightT.animateTo(1f, tween(300, easing = CubicBezierEasing(0.25f, 0.9f, 0.35f, 1.0f)))
                    curX = ex
                    curY = ey
                } else {
                    launch {
                        rippleProgress.snapTo(0f)
                        rippleProgress.animateTo(1f, tween(400, easing = FastOutSlowInEasing))
                    }
                    pressScale.animateTo(0.85f, tween(70, easing = FastOutSlowInEasing))
                    pressScale.animateTo(1.0f, spring(dampingRatio = 0.52f, stiffness = Spring.StiffnessMedium))
                }
            } finally {
                val tNow = flightT.value.coerceIn(0f, 1f)
                val invNow = 1f - tNow
                curX = ((invNow * invNow * startPt.x) + (2f * invNow * tNow * ctrlPt.x) + (tNow * tNow * endPt.x)).coerceIn(0.03f, 0.94f)
                curY = ((invNow * invNow * startPt.y) + (2f * invNow * tNow * ctrlPt.y) + (tNow * tNow * endPt.y)).coerceIn(0.03f, 0.94f)
                tiltJob.cancel()
            }
            tiltDeg.animateTo(0f, tween(110))
        } else if (target != null) {
            rippleProgress.snapTo(0f)
            rippleProgress.animateTo(1f, tween(340, easing = FastOutSlowInEasing))
        }
    }

    val isActiveAnnotation = annotation != null
    if (!isActiveAnnotation && cursorAlpha.value <= 0.01f) return

    val bobPhaseState: State<Float> = if (isActiveAnnotation && annotation?.isGuidance != true && enableGlidingCursor) {
        val inf = rememberInfiniteTransition(label = "skyCursorHover")
        inf.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(2200, easing = LinearEasing), RepeatMode.Restart),
            label = "bob"
        )
    } else {
        remember { mutableFloatStateOf(0f) }
    }

    // Smooth Joyride-inspired soft rounded 3D pointer silhouette
    val mascotBodyPath = remember {
        Path().apply {
            moveTo(3f, 3f)
            cubicTo(20f, 3f, 51f, 15f, 59f, 28f)
            cubicTo(64f, 37f, 57f, 46f, 44f, 47f)
            cubicTo(36f, 48f, 32f, 52f, 28f, 58f)
            cubicTo(22f, 65f, 12f, 60f, 8f, 46f)
            cubicTo(3f, 30f, 0f, 10f, 3f, 3f)
            close()
        }
    }
    val guidanceArrowPath = remember { Path() }
    val badgeTextPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textAlign = android.graphics.Paint.Align.CENTER
            textSize = 22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val dpiScale = (density.density / 1.75f).coerceIn(1.12f, 1.85f)
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }

        Canvas(modifier = Modifier.fillMaxSize()) {
            // 1. Guidance Mode: highlight box + arrow
            if (annotation != null && annotation!!.isGuidance) {
                val accent = SkydiveColors.Amber
                annotation!!.boundsNorm?.let { b ->
                    val left = (b.left / 1000f) * size.width
                    val top = (b.top / 1000f) * size.height
                    val w = ((b.right - b.left) / 1000f) * size.width
                    val h = ((b.bottom - b.top) / 1000f) * size.height

                    drawRoundRect(
                        color = accent.copy(alpha = 0.14f),
                        topLeft = Offset(left, top),
                        size = Size(w.coerceAtLeast(16f), h.coerceAtLeast(16f)),
                        cornerRadius = CornerRadius(18f, 18f)
                    )
                    drawRoundRect(
                        color = accent.copy(alpha = 0.92f),
                        topLeft = Offset(left, top),
                        size = Size(w.coerceAtLeast(16f), h.coerceAtLeast(16f)),
                        cornerRadius = CornerRadius(18f, 18f),
                        style = Stroke(width = 4.5f)
                    )
                    val targetX = left + w / 2f
                    val pointFromAbove = top > size.height * 0.22f
                    val tipY = if (pointFromAbove) top - 12f else top + h + 12f
                    val tailY = if (pointFromAbove) tipY - 64f else tipY + 64f
                    drawLine(accent, Offset(targetX, tailY), Offset(targetX, tipY), strokeWidth = 6f, cap = StrokeCap.Round)
                    guidanceArrowPath.reset()
                    val dir = if (pointFromAbove) -1f else 1f
                    guidanceArrowPath.moveTo(targetX - 15f, tipY + 18f * dir)
                    guidanceArrowPath.lineTo(targetX, tipY)
                    guidanceArrowPath.lineTo(targetX + 15f, tipY + 18f * dir)
                    drawPath(guidanceArrowPath, accent, style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }

            // 2. Action / Live Mode: 1-Finger OR 2-Finger Smooth Minimalist 3D Sky Cursor
            if (annotation?.isGuidance != true) {
                val alpha = cursorAlpha.value
                if (enableGlidingCursor && alpha > 0.01f) {
                    val t = flightT.value
                    val inv = 1f - t
                    val floatBobPx = sin(bobPhaseState.value) * 3.0f
                    val s2Start = secondaryStartPt
                    val s2End = secondaryEndPt
                    val isTwoFinger = s2Start != null && s2End != null

                    val bx = (inv * inv * startPt.x) + (2f * inv * t * ctrlPt.x) + (t * t * endPt.x)
                    val by = (inv * inv * startPt.y) + (2f * inv * t * ctrlPt.y) + (t * t * endPt.y)
                    val maxTipX = (size.width - 74f * dpiScale).coerceAtLeast(16f)
                    val maxTipY = (size.height - 68f * dpiScale).coerceAtLeast(16f)
                    val tipPx = Offset(
                        (bx * size.width).coerceIn(8f, maxTipX),
                        (by * size.height + floatBobPx).coerceIn(18f, maxTipY)
                    )

                    val primaryStyle = SkyTwoFingerPalette.fingerOne
                    val rp = rippleProgress.value
                    val idleAngle = if (enableGlidingCursor) cursorIdle.angle(cursorClockMs) else 0f
                    if (rp in 0.01f..0.98f) {
                        val contactPx = Offset(endPt.x * size.width, endPt.y * size.height)
                        drawJoyridePulseRing(contactPx, rp, alpha)
                    }

                    drawJoyrideCursor(
                        bitmap = cursorBitmap,
                        tip = tipPx,
                        rotationDeg = tiltDeg.value + idleAngle,
                        scale = pressScale.value,
                        alpha = alpha,
                        badgeNumber = if (isTwoFinger) 1 else null,
                        badgeBg = primaryStyle.badgeBg,
                        badgeTextPaint = badgeTextPaint
                    )

                    // Second simultaneous finger (#2 Coral Pink) for PinchZoom & TwoFingerTap ONLY
                    if (isTwoFinger) {
                        val secondStyle = SkyTwoFingerPalette.fingerTwo
                        val bx2 = s2Start!!.x + (s2End!!.x - s2Start.x) * t
                        val by2 = s2Start.y + (s2End.y - s2Start.y) * t
                        val tip2Px = Offset(bx2 * size.width, by2 * size.height - floatBobPx * 0.5f)
                        if (rp in 0.01f..0.98f) {
                            drawJoyridePulseRing(tip2Px, rp, alpha)
                        }
                        drawJoyrideCursor(
                            bitmap = cursorBitmap,
                            tip = tip2Px,
                            rotationDeg = -tiltDeg.value - idleAngle,
                            scale = 0.98f,
                            alpha = alpha,
                            badgeNumber = 2,
                            badgeBg = secondStyle.badgeBg,
                            badgeTextPaint = badgeTextPaint
                        )
                    }
                } else if (!enableGlidingCursor && annotation?.tapPointNorm != null) {
                    val rp = rippleProgress.value
                    val cx = (annotation!!.tapPointNorm!!.first / 1000f) * size.width
                    val cy = (annotation!!.tapPointNorm!!.second / 1000f) * size.height
                    drawCircle(
                        color = SkydiveColors.Sky.copy(alpha = (1f - rp) * 0.45f),
                        radius = 18f + (rp * 48f),
                        center = Offset(cx, cy),
                        style = Stroke(width = 3.2f)
                    )
                }
            }
        }

        // 3. Guidance Tooltip
        if (annotation != null && annotation!!.isGuidance && annotation!!.caption.isNotBlank() && annotation!!.boundsNorm != null) {
            val b = annotation!!.boundsNorm!!
            val targetX = ((b.centerX / 1000f) * widthPx).roundToInt()
            val above = b.top > 260
            val tooltipEstW = with(density) { 260.dp.toPx() }
            val marginPx = with(density) { 12.dp.toPx() }
            val yPx = if (above) {
                (((b.top / 1000f) * heightPx) - with(density) { 78.dp.toPx() }).coerceAtLeast(with(density) { 64.dp.toPx() }).roundToInt()
            } else {
                (((b.bottom / 1000f) * heightPx) + with(density) { 42.dp.toPx() }).coerceAtMost((heightPx - with(density) { 96.dp.toPx() }).coerceAtLeast(with(density) { 64.dp.toPx() })).roundToInt()
            }
            val xPx = (targetX - (tooltipEstW / 2f)).coerceIn(marginPx, (widthPx - tooltipEstW - marginPx).coerceAtLeast(marginPx)).roundToInt()

            Box(
                modifier = Modifier
                    .offset { IntOffset(xPx, yPx) }
                    .widthIn(min = 160.dp, max = 280.dp)
                    .background(SkydiveColors.PillBackground, RoundedCornerShape(14.dp))
                    .border(1.dp, SkydiveColors.Amber.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    text = annotation!!.caption,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 18.sp
                )
            }
        }
    }
}

/**
 * Joyride pulse ring: dark ink halo plus a crisp white inner ring, expanding from 25% to 100%
 * of its 27dp radius while fading out.
 */
private fun DrawScope.drawJoyridePulseRing(center: Offset, progress: Float, alpha: Float) {
    val d = density
    val fade = ((1f - progress) * alpha).coerceIn(0f, 1f)
    val radius = 27f * d * (0.25f + 0.75f * progress)
    drawCircle(
        color = Color(0xFF161522).copy(alpha = fade),
        radius = radius,
        center = center,
        style = Stroke(width = 5f * d)
    )
    drawCircle(
        color = Color.White.copy(alpha = fade),
        radius = radius,
        center = center,
        style = Stroke(width = 3f * d)
    )
}

/**
 * Joyride pointer: 44dp cursor bitmap whose rounded tip (4dp, 4dp) sits on the target point.
 * Rotation (idle rocking + bank) and press scale happen around that tip.
 */
private fun DrawScope.drawJoyrideCursor(
    bitmap: ImageBitmap?,
    tip: Offset,
    rotationDeg: Float,
    scale: Float,
    alpha: Float,
    badgeNumber: Int? = null,
    badgeBg: Color = Color(0xFF2563EB),
    badgeTextPaint: android.graphics.Paint? = null
) {
    val d = density
    if (bitmap != null) {
        val pivot = 4f * d
        val cursorSize = (44f * d).roundToInt().coerceAtLeast(1)
        withTransform({
            translate(left = tip.x, top = tip.y)
            rotate(degrees = rotationDeg, pivot = Offset.Zero)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
            translate(left = -pivot, top = -pivot)
        }) {
            drawImage(
                image = bitmap,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(cursorSize, cursorSize),
                alpha = alpha
            )
        }
    }
    if (badgeNumber != null) {
        val c = Offset(tip.x + 2f * d * scale, tip.y - 14f * d * scale)
        val r = 9f * d * scale
        drawCircle(color = Color.White.copy(alpha = 0.95f * alpha), radius = r, center = c)
        drawCircle(color = badgeBg.copy(alpha = alpha), radius = r * 0.82f, center = c)
        if (badgeTextPaint != null) {
            badgeTextPaint.textSize = 11f * d * scale
            badgeTextPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawText(badgeNumber.toString(), c.x, c.y + 3.8f * d * scale, badgeTextPaint)
            }
        }
    }
}

data class SkyCursorStyle(
    val bodyTop: Color,
    val bodyMid: Color,
    val bodyBottom: Color,
    val rimStart: Color,
    val rimEnd: Color,
    val glow: Color,
    val badgeBg: Color
)

/**
 * Clean 2-Finger Palette ONLY: Finger #1 (Joyride Pearlescent Sky-Periwinkle) + Finger #2 (Soft Coral Rose).
 */
object SkyTwoFingerPalette {
    val fingerOne = SkyCursorStyle(
        bodyTop = Color(0xFFFFFFFF),
        bodyMid = Color(0xFFF0F5FF),
        bodyBottom = Color(0xFFC7D8FF),
        rimStart = Color(0xFF93C5FD),
        rimEnd = Color(0xFF6366F1),
        glow = Color(0xFF38BDF8),
        badgeBg = Color(0xFF2563EB)
    )
    val fingerTwo = SkyCursorStyle(
        bodyTop = Color(0xFFFFF5F7),
        bodyMid = Color(0xFFFFD9E2),
        bodyBottom = Color(0xFFFDA4AF),
        rimStart = Color(0xFFFB7185),
        rimEnd = Color(0xFFE11D48),
        glow = Color(0xFFF43F5E),
        badgeBg = Color(0xFFE11D48)
    )
}

/**
 * Renders the Joyride-inspired smooth satin-porcelain 3D minimalist cursor with glossy dark oval eyes.
 */
private fun DrawScope.drawSmooth3dSkyCursor(
    bodyPath: Path,
    tip: Offset,
    scale: Float,
    rotationDeg: Float,
    gaze: Offset,
    alpha: Float,
    style: SkyCursorStyle,
    badgeNumber: Int? = null,
    badgeTextPaint: android.graphics.Paint? = null
) {
    withTransform({
        translate(left = tip.x, top = tip.y)
        rotate(degrees = rotationDeg, pivot = Offset.Zero)
        scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
    }) {
        // Soft ambient drop shadow
        withTransform({ translate(left = 2.5f, top = 5.5f) }) {
            drawPath(path = bodyPath, color = Color(0xFF0B1226).copy(alpha = 0.24f * alpha))
        }

        // Smooth porcelain 3D gradient fill
        drawPath(
            path = bodyPath,
            brush = Brush.linearGradient(
                colors = listOf(
                    style.bodyTop.copy(alpha = alpha),
                    style.bodyMid.copy(alpha = alpha),
                    style.bodyBottom.copy(alpha = alpha)
                ),
                start = Offset(4f, 4f),
                end = Offset(58f, 58f)
            )
        )

        // Subtle studio rim shading
        drawPath(
            path = bodyPath,
            brush = Brush.linearGradient(
                colors = listOf(
                    style.rimStart.copy(alpha = 0.72f * alpha),
                    style.rimEnd.copy(alpha = 0.85f * alpha)
                ),
                start = Offset(2f, 2f),
                end = Offset(58f, 58f)
            ),
            style = Stroke(width = 2.6f, join = StrokeJoin.Round, cap = StrokeCap.Round)
        )

        // Minimalist glossy oval eyes (like Joyride's iconic smooth 3D pointer!)
        val gx = gaze.x * 2.0f
        val gy = gaze.y * 2.0f
        drawOval(
            color = Color(0xFF0F172A).copy(alpha = alpha),
            topLeft = Offset(19f + gx, 23f + gy),
            size = Size(7.2f, 10.5f)
        )
        drawOval(
            color = Color(0xFF0F172A).copy(alpha = alpha),
            topLeft = Offset(32.5f + gx, 23f + gy),
            size = Size(7.2f, 10.5f)
        )
        // Tiny crisp white specular catchlights
        drawCircle(color = Color.White.copy(alpha = 0.92f * alpha), radius = 1.6f, center = Offset(21.4f + gx, 25.8f + gy))
        drawCircle(color = Color.White.copy(alpha = 0.92f * alpha), radius = 1.6f, center = Offset(34.9f + gx, 25.8f + gy))

        // Optional #1 / #2 badge ONLY during simultaneous 2-finger gestures
        if (badgeNumber != null) {
            val c = Offset(52f, 12f)
            drawCircle(color = Color.White.copy(alpha = 0.95f * alpha), radius = 13f, center = c)
            drawCircle(color = style.badgeBg.copy(alpha = alpha), radius = 10.8f, center = c)
            if (badgeTextPaint != null) {
                badgeTextPaint.alpha = (alpha * 255f).roundToInt().coerceIn(0, 255)
                drawIntoCanvas { canvas ->
                    canvas.nativeCanvas.drawText(badgeNumber.toString(), c.x, c.y + 7.5f, badgeTextPaint)
                }
            }
        }
    }
}
