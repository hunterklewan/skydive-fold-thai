package com.skydive.fold.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skydive.fold.R
import com.skydive.fold.core.live.LiveConnectionStatus
import com.skydive.fold.core.routing.AgentPhase
import com.skydive.fold.ui.theme.SkydiveColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

enum class SkyMood(
    @DrawableRes val drawableRes: Int,
    val badgeText: String,
    val greetingBubble: String
) {
    IDLE(
        drawableRes = R.drawable.sky_mascot_idle,
        badgeText = "พร้อม",
        greetingBubble = "แตะออร์บที่ใดก็ได้บนหน้าจอเพื่อเริ่ม Live"
    ),
    LISTENING(
        drawableRes = R.drawable.sky_mascot_listening,
        badgeText = "กำลังฟัง",
        greetingBubble = "กำลังฟังคุณอยู่นะ~"
    ),
    WORKING(
        drawableRes = R.drawable.sky_mascot_working,
        badgeText = "กำลังทำงาน",
        greetingBubble = "กำลังดำเนินการตามคำสั่งของคุณ..."
    ),
    DONE(
        drawableRes = R.drawable.sky_mascot_done,
        badgeText = "ยินดี",
        greetingBubble = "เสร็จแล้ว! มีอะไรให้ช่วยอีกไหม?"
    );

    companion object {
        fun resolve(
            phase: AgentPhase,
            liveStatus: LiveConnectionStatus,
            handsFreeOn: Boolean
        ): SkyMood = when {
            liveStatus == LiveConnectionStatus.ACTING ||
                liveStatus == LiveConnectionStatus.CONNECTING ||
                phase == AgentPhase.ACTING ||
                phase == AgentPhase.THINKING -> WORKING
            phase == AgentPhase.DONE || liveStatus == LiveConnectionStatus.SPEAKING -> DONE
            liveStatus == LiveConnectionStatus.LISTENING || handsFreeOn || phase == AgentPhase.LISTENING -> LISTENING
            else -> IDLE
        }
    }
}

private data class MascotSparkleSpec(
    val dxDp: Float,
    val dyDp: Float,
    val radiusDp: Float,
    val phaseOffset: Float,
    val color: Color
)

private val OrbSparkles = listOf(
    MascotSparkleSpec(-17f, -17f, 3.0f, 0.0f, Color(0xFFFFF59D)),
    MascotSparkleSpec(17f, -19f, 2.4f, 1.4f, Color(0xFF7DD3FC)),
    MascotSparkleSpec(19f, 5f, 2.5f, 2.7f, Color(0xFFF9A8D4)),
    MascotSparkleSpec(-18f, 12f, 2.2f, 3.8f, Color(0xFFA7F3D0)),
    MascotSparkleSpec(4f, 20f, 2.1f, 5.0f, Color(0xFFFFF59D))
)

private val CardSparkles = listOf(
    MascotSparkleSpec(-48f, -48f, 6.2f, 0.0f, Color(0xFFFFF59D)),
    MascotSparkleSpec(44f, -54f, 4.8f, 1.1f, Color(0xFF7DD3FC)),
    MascotSparkleSpec(58f, 2f, 5.2f, 2.3f, Color(0xFFF9A8D4)),
    MascotSparkleSpec(-58f, 22f, 4.2f, 3.1f, Color(0xFFA7F3D0)),
    MascotSparkleSpec(20f, 50f, 4.6f, 4.2f, Color(0xFFFFF59D)),
    MascotSparkleSpec(-24f, 52f, 3.6f, 5.1f, Color(0xFF93C5FD)),
    MascotSparkleSpec(2f, -68f, 3.4f, 1.7f, Color(0xFFFFFFFF))
)

/** Four-point twinkle star drawn straight into the Canvas (no extra composables). */
private fun DrawScope.drawCuteSparkle(
    center: Offset,
    radiusPx: Float,
    color: Color,
    alpha: Float,
    rotationDeg: Float
) {
    if (alpha <= 0.01f || radiusPx <= 0.2f) return
    val path = Path()
    val inner = radiusPx * 0.28f
    rotate(degrees = rotationDeg, pivot = center) {
        for (i in 0 until 8) {
            val r = if (i % 2 == 0) radiusPx else inner
            val angle = i * (PI.toFloat() / 4f) - (PI.toFloat() / 2f)
            val x = center.x + cos(angle) * r
            val y = center.y + sin(angle) * r
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        drawPath(path = path, color = color.copy(alpha = alpha.coerceIn(0f, 1f)))
    }
}

/** Twinkling sparkle halo orbiting the mascot. */
private fun DrawScope.drawSparkleCluster(
    cx: Float,
    cy: Float,
    phase: Float,
    energy: Float,
    specs: List<MascotSparkleSpec>,
    orbitDeg: Float = 0f
) {
    val orbitRad = (orbitDeg * PI / 180.0).toFloat()
    val oc = cos(orbitRad)
    val os = sin(orbitRad)
    specs.forEachIndexed { idx, spec ->
        val dx = spec.dxDp.dp.toPx()
        val dy = spec.dyDp.dp.toPx()
        val rx = dx * oc - dy * os
        val ry = dx * os + dy * oc
        val twinkle = ((sin(phase * 2f + spec.phaseOffset) + 1f) * 0.5f)
        val alpha = energy * (0.22f + 0.78f * twinkle)
        val radius = spec.radiusDp.dp.toPx() * (0.55f + 0.55f * twinkle)
        drawCuteSparkle(
            center = Offset(cx + rx, cy + ry),
            radiusPx = radius,
            color = spec.color,
            alpha = alpha,
            rotationDeg = (phase * 35f + idx * 22f + orbitDeg * 0.5f)
        )
    }
}

/** Pop of tiny stars and a soft ring when the user tickles/pats the mascot. */
private fun DrawScope.drawHappyBurst(cx: Float, cy: Float, progress: Float) {
    if (progress <= 0.001f || progress >= 0.999f) return
    val eased = 1f - (1f - progress) * (1f - progress)
    val fade = (1f - progress).coerceIn(0f, 1f)
    val baseDist = (44.dp.toPx() + eased * 48.dp.toPx())
    val colors = listOf(
        Color(0xFFFFE082),
        Color(0xFF7DD3FC),
        Color(0xFFF9A8D4),
        Color(0xFFA7F3D0),
        Color(0xFFFFFFFF),
        Color(0xFFFFB74D)
    )
    for (i in 0 until 10) {
        val angle = i * (2f * PI.toFloat() / 10f) + 0.3f
        val dist = baseDist * (0.82f + 0.18f * ((i % 3) / 2f))
        val px = cx + cos(angle) * dist
        val py = cy + sin(angle) * dist * 0.86f
        val radius = (5.8f - eased * 2.4f).dp.toPx() * (if (i % 2 == 0) 1.12f else 0.78f)
        drawCuteSparkle(
            center = Offset(px, py),
            radiusPx = radius,
            color = colors[i % colors.size],
            alpha = fade,
            rotationDeg = eased * 140f + i * 18f
        )
    }
    drawCircle(
        color = Color(0xFFFFF59D).copy(alpha = fade * 0.5f),
        radius = (30f + eased * 26f).dp.toPx(),
        center = Offset(cx, cy),
        style = Stroke(width = 2.2.dp.toPx())
    )
}

/**
 * Pure transparent floating smooth minimalist 3D Nong Sky avatar (ZERO dark/black circle backdrop!).
 * Cute animated sparkle halo + gentle breathing bob + tilt + listening ripples + orbit dots while working.
 */
@Composable
fun SkyMascotOrbAvatar(
    mood: SkyMood,
    isActiveOrListening: Boolean,
    isSpinningWork: Boolean,
    isError: Boolean = false,
    audioLevelProvider: () -> Float = { 0f },
    size: Dp = 58.dp,
    modifier: Modifier = Modifier
) {
    val infinite = rememberInfiniteTransition(label = "skyOrbMotion")
    val spinDeg by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart),
        label = "orbSpin"
    )
    val breathPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Restart),
        label = "orbBreath"
    )

    val glowTint = when {
        isError -> SkydiveColors.Rose
        mood == SkyMood.DONE -> SkydiveColors.Emerald
        mood == SkyMood.WORKING -> SkydiveColors.Sky
        isActiveOrListening -> Color(0xFF60A5FA)
        else -> Color.Transparent
    }

    val audio = audioLevelProvider().coerceIn(0f, 1f)
    val busy = isActiveOrListening || isSpinningWork
    val bobDp = sin(breathPhase) * when {
        isError -> 1.0f
        isSpinningWork -> 2.8f
        busy -> 2.2f
        else -> 1.1f
    }
    val orbitTilt = sin(breathPhase * 0.5f) * when {
        isError -> 4.5f
        isSpinningWork -> 4.0f
        busy -> 2.8f
        else -> 1.5f
    }
    val dynamicScale = 1f + (audio * 0.11f) +
        if (busy) (sin(breathPhase) * 0.028f) else (sin(breathPhase) * 0.012f)

    // Single-character smooth morph: circle -> rounded triangle when tapped/live.
    // No crossfade, no second Image, no warp/teleport: the same Sky is squeezed continuously.
    val morphTarget = if (busy) 1f else 0f
    val morph = remember { Animatable(morphTarget) }
    LaunchedEffect(morphTarget) {
        morph.animateTo(
            targetValue = morphTarget,
            animationSpec = tween(durationMillis = 560, easing = FastOutSlowInEasing)
        )
    }
    val morphProgress = morph.value.coerceIn(0f, 1f)
    val orbitPainter = painterResource(id = mood.drawableRes)

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val r = this.size.minDimension * 0.45f

            if (isActiveOrListening || isSpinningWork || isError) {
                // Whisper-soft luminous aura ONLY while active/error (NEVER a dark circle!)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            glowTint.copy(alpha = 0.28f + audio * 0.22f),
                            Color.Transparent
                        ),
                        center = Offset(cx, cy),
                        radius = r * (1.10f + audio * 0.18f)
                    ),
                    radius = r * (1.10f + audio * 0.18f),
                    center = Offset(cx, cy)
                )

                if (mood == SkyMood.LISTENING && !isSpinningWork) {
                    for (i in 0 until 2) {
                        val p = ((breathPhase / (2f * PI.toFloat())) + i * 0.5f) % 1f
                        drawCircle(
                            color = Color(0xFF7DD3FC).copy(alpha = (1f - p) * 0.42f),
                            radius = r * (0.72f + p * 0.58f),
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.6.dp.toPx())
                        )
                    }
                }

                if (isSpinningWork) {
                    rotate(degrees = spinDeg, pivot = Offset(cx, cy)) {
                        drawArc(
                            brush = Brush.sweepGradient(
                                0.0f to Color.Transparent,
                                0.45f to Color(0xFF38BDF8).copy(alpha = 0.65f),
                                0.85f to Color(0xFF818CF8),
                                1.0f to Color.White,
                                center = Offset(cx, cy)
                            ),
                            startAngle = 0f,
                            sweepAngle = 230f,
                            useCenter = false,
                            topLeft = Offset(cx - r * 0.96f, cy - r * 0.96f),
                            size = Size(r * 1.92f, r * 1.92f),
                            style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                    // Two tiny orbiting cuties while thinking/working
                    rotate(degrees = spinDeg, pivot = Offset(cx, cy)) {
                        drawCircle(
                            color = Color(0xFF7DD3FC).copy(alpha = 0.9f),
                            radius = 2.1.dp.toPx(),
                            center = Offset(cx + r * 0.98f, cy)
                        )
                        drawCircle(
                            color = Color(0xFFF9A8D4).copy(alpha = 0.8f),
                            radius = 1.8.dp.toPx(),
                            center = Offset(cx - r * 0.98f, cy)
                        )
                    }
                }
            }

            drawSparkleCluster(
                cx = cx,
                cy = cy,
                phase = breathPhase,
                energy = if (busy || isError) 1f else 0.62f,
                specs = OrbSparkles,
                orbitDeg = breathPhase * 14f
            )
        }

        // Same single mascot/image drawn inside an animated clip shape (circle -> rounded triangle).
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val drawSize = this.size.minDimension
            val bobPx = bobDp.dp.toPx()
            val shape = Path()
            val samples = 96
            val baseRadius = drawSize * (0.472f - 0.076f * morphProgress)
            val triangleAmp = 0.23f * morphProgress
            for (i in 0 until samples) {
                val theta = (i.toFloat() / samples.toFloat()) * 2f * PI.toFloat()
                // Three soft rounded vertices: top, lower-right, lower-left.
                val radial = baseRadius * (1f + triangleAmp * cos(3f * (theta + PI.toFloat() / 2f)))
                val px = cx + cos(theta) * radial
                val py = cy + bobPx + sin(theta) * radial
                if (i == 0) shape.moveTo(px, py) else shape.lineTo(px, py)
            }
            shape.close()

            withTransform({
                rotate(degrees = orbitTilt, pivot = Offset(cx, cy + bobPx))
                scale(scaleX = dynamicScale, scaleY = dynamicScale, pivot = Offset(cx, cy + bobPx))
            }) {
                clipPath(shape) {
                    translate(
                        left = cx - drawSize / 2f,
                        top = cy - drawSize / 2f + bobPx
                    ) {
                        with(orbitPainter) {
                            draw(
                                size = Size(drawSize, drawSize),
                                alpha = 1f
                            )
                        }
                    }
                }
            }
        }

        // Joyride-style "standby dot": soft sapphire pulse with white core while idle.
        if (!busy && !isError) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = this.size.width / 2f
                val cy = this.size.height / 2f
                val r = this.size.minDimension * 0.45f
                val pulse = ((sin(breathPhase * 2f) + 1f) * 0.5f)
                val dotCenter = Offset(cx + r * 0.78f, cy + r * 0.78f)
                val dotR = 1.75.dp.toPx()
                // Outer breathing halo
                drawCircle(
                    color = Color(0xFF459DFF).copy(alpha = 0.22f + 0.16f * pulse),
                    radius = dotR * (2.15f + 0.55f * pulse),
                    center = dotCenter
                )
                // Dark cut-out rim keeps the dot crisp over any background
                drawCircle(
                    color = Color(0xFF111111).copy(alpha = 0.92f),
                    radius = dotR * 1.48f,
                    center = dotCenter
                )
                // Bright white inner halo
                drawCircle(
                    color = Color(0xFFF5F5F7),
                    radius = dotR * 0.96f,
                    center = dotCenter
                )
                // Joyride blue core
                drawCircle(
                    color = Color(0xFF0088FF),
                    radius = dotR * 0.62f,
                    center = dotCenter
                )
            }
        }
    }
}

/** Small reusable Joyride standby dot (blue pulse + white core) for captions/cards. */
@Composable
fun JoyrideStandbyDot(
    modifier: Modifier = Modifier,
    size: Dp = 9.dp,
    active: Boolean = false
) {
    val infinite = rememberInfiniteTransition(label = "standbyDot")
    val pulse by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "standbyPulse"
    )
    Canvas(modifier = modifier.size(size)) {
        val c = Offset(this.size.width / 2f, this.size.height / 2f)
        val dotR = this.size.minDimension * 0.28f
        val p = if (active) 1f else pulse
        drawCircle(
            color = Color(0xFF459DFF).copy(alpha = 0.20f + 0.18f * p),
            radius = dotR * (1.75f + 0.35f * p),
            center = c
        )
        drawCircle(color = Color(0xFFF5F5F7), radius = dotR * 0.95f, center = c)
        drawCircle(
            color = if (active) Color(0xFFFF3B30) else Color(0xFF0088FF),
            radius = dotR * 0.58f,
            center = c
        )
    }
}

/**
 * Sleek Joyride-inspired minimalist smooth 3D hero card for `HomeScreen`.
 */
@Composable
fun SkyStorybookPortraitCard(
    mood: SkyMood,
    statusTitle: String,
    brainLabel: String,
    onTapSky: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var tickledHappy by remember { mutableStateOf(false) }
    val jumpOffset = remember { Animatable(0f) }

    val infinite = rememberInfiniteTransition(label = "skyPortraitBreath")
    val breathBob by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(3200, easing = LinearEasing), RepeatMode.Restart),
        label = "portraitBob"
    )

    val displayedMood = if (tickledHappy) SkyMood.DONE else mood
    val wiggle = remember { Animatable(0f) }
    val burst = remember { Animatable(0f) }
    val burstProgress = burst.value

    val swayDeg = sin(breathBob * 0.5f) * when {
        displayedMood == SkyMood.WORKING -> 3.6f
        displayedMood == SkyMood.LISTENING -> 2.4f
        displayedMood == SkyMood.DONE -> 3.0f
        else -> 1.7f
    }
    val breathScale = 1f + sin(breathBob) * 0.022f + if (tickledHappy) 0.035f else 0f

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(216.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color(0xFF111111),
                        Color(0xFF161616),
                        Color(0xFF0D0D0D)
                    )
                )
            )
            .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(24.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                tickledHappy = true
                onTapSky?.invoke()
                scope.launch {
                    launch {
                        jumpOffset.animateTo(-18f, tween(130, easing = FastOutSlowInEasing))
                        jumpOffset.animateTo(0f, spring(dampingRatio = 0.42f, stiffness = Spring.StiffnessMedium))
                    }
                    launch {
                        wiggle.animateTo(10f, tween(80, easing = LinearEasing))
                        wiggle.animateTo(-9f, tween(110, easing = LinearEasing))
                        wiggle.animateTo(7f, tween(110, easing = LinearEasing))
                        wiggle.animateTo(-4f, tween(100, easing = LinearEasing))
                        wiggle.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium))
                    }
                    launch {
                        burst.snapTo(0f)
                        burst.animateTo(1f, tween(900, easing = LinearEasing))
                        burst.snapTo(0f)
                    }
                    delay(1180L)
                    tickledHappy = false
                }
            }
    ) {
        // Soft studio ambient sapphire glow behind 3D Nong Sky
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0x4438BDF8), Color(0x1F6366F1), Color.Transparent),
                    center = Offset(size.width * 0.5f, size.height * 0.46f),
                    radius = size.minDimension * 0.56f
                ),
                center = Offset(size.width * 0.5f, size.height * 0.46f),
                radius = size.minDimension * 0.56f
            )
        }

        // Top badges (Mood + Live Transport)
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF1C1C1E))
                    .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(999.dp))
                    .padding(horizontal = 11.dp, vertical = 5.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    JoyrideStandbyDot(
                        size = 8.dp,
                        active = displayedMood == SkyMood.WORKING || displayedMood == SkyMood.LISTENING
                    )
                    Text(
                        text = "สกายน้อย · ${displayedMood.badgeText}",
                        color = Color(0xFFF5F5F7),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.1).sp
                    )
                }
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xFF1C1C1E))
                    .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(999.dp))
                    .padding(horizontal = 11.dp, vertical = 5.dp)
            ) {
                Text(
                    text = brainLabel,
                    color = Color(0xFF459DFF),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        // Smooth minimalist 3D Nong Sky floating, swaying and sparkling in center
        val gentleY = sin(breathBob) * (if (displayedMood == SkyMood.WORKING) 5.6f else 4.2f) + jumpOffset.value
        Image(
            painter = painterResource(id = displayedMood.drawableRes),
            contentDescription = "ตัวละครสกายน้อย",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(124.dp)
                .align(Alignment.Center)
                .offset { IntOffset(0, ((-8).dp.toPx() + gentleY.dp.toPx()).roundToInt()) }
                .graphicsLayer {
                    rotationZ = swayDeg + wiggle.value
                    scaleX = breathScale
                    scaleY = breathScale
                }
        )

        // Cute animated layer: twinkling stars, listening ripples, work orbit dots, tap burst
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f - 8.dp.toPx() + gentleY.dp.toPx()
            val center = Offset(cx, cy)

            if (displayedMood == SkyMood.LISTENING) {
                for (i in 0 until 3) {
                    val p = ((breathBob / (2f * PI.toFloat())) + i / 3f) % 1f
                    drawCircle(
                        color = Color(0xFF7DD3FC).copy(alpha = (1f - p) * 0.34f),
                        radius = (40f + p * 28f).dp.toPx(),
                        center = center,
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }

            if (displayedMood == SkyMood.WORKING) {
                val orbitR = 56.dp.toPx()
                val angle = breathBob * 1.35f
                drawCircle(
                    color = Color(0xFF7DD3FC).copy(alpha = 0.9f),
                    radius = 3.4.dp.toPx(),
                    center = Offset(cx + cos(angle) * orbitR, cy + sin(angle) * orbitR * 0.86f)
                )
                drawCircle(
                    color = Color(0xFFF9A8D4).copy(alpha = 0.8f),
                    radius = 2.8.dp.toPx(),
                    center = Offset(cx + cos(angle + PI.toFloat()) * orbitR, cy + sin(angle + PI.toFloat()) * orbitR * 0.86f)
                )
            }

            val energy = when {
                tickledHappy -> 1f
                displayedMood == SkyMood.LISTENING || displayedMood == SkyMood.WORKING -> 0.95f
                displayedMood == SkyMood.DONE -> 0.9f
                else -> 0.72f
            }
            val orbitDeg = breathBob * 18f
            drawSparkleCluster(
                cx = cx,
                cy = cy,
                phase = breathBob,
                energy = energy,
                specs = CardSparkles,
                orbitDeg = if (displayedMood == SkyMood.WORKING) orbitDeg else orbitDeg * 0.35f
            )
            if (burstProgress > 0.001f && burstProgress < 0.999f) {
                drawHappyBurst(cx, cy, burstProgress)
            }
        }

        // Minimal frosted bottom status pill
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xFF1C1C1E))
                .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(999.dp))
                .padding(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                text = if (tickledHappy) "สวัสดี! พร้อมช่วยทันที~"
                else statusTitle.ifBlank { displayedMood.greetingBubble },
                color = Color(0xFFF5F5F7),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
