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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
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

/**
 * Pure transparent floating smooth minimalist 3D Sky avatar (ZERO dark/black circle backdrop!).
 * Subtle airy glow + gentle float & voice-reactive scale when Live is active.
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
    val floatY = if (isActiveOrListening || isSpinningWork) (sin(breathPhase) * 2.2f) else 0f
    val dynamicScale = 1f + (audio * 0.11f) + if (isActiveOrListening) (sin(breathPhase) * 0.024f) else 0f

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size)
    ) {
        if (isActiveOrListening || isSpinningWork || isError) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = this.size.width / 2f
                val cy = this.size.height / 2f
                val r = this.size.minDimension * 0.45f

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
                }
            }
        }

        Image(
            painter = painterResource(id = mood.drawableRes),
            contentDescription = "Sky (${mood.badgeText})",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(size * 0.92f)
                .offset { IntOffset(0, floatY.roundToInt()) }
                .scale(dynamicScale)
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

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(216.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        Color(0xFF0B142C),
                        Color(0xFF13254C),
                        Color(0xFF0A1226)
                    )
                )
            )
            .border(1.dp, Color(0x3360A5FA), RoundedCornerShape(28.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                tickledHappy = true
                onTapSky?.invoke()
                scope.launch {
                    jumpOffset.animateTo(-14f, tween(130, easing = FastOutSlowInEasing))
                    jumpOffset.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = Spring.StiffnessMedium))
                    delay(1200L)
                    tickledHappy = false
                }
            }
    ) {
        // Soft studio ambient sapphire glow behind 3D Sky
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color(0x5538BDF8), Color(0x226366F1), Color.Transparent),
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
                    .background(Color(0x99091124))
                    .border(1.dp, Color(0x4093C5FD), RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "Sky · ${displayedMood.badgeText}",
                    color = Color(0xFFF8FAFC),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0x99091124))
                    .border(1.dp, Color(0x36FFFFFF), RoundedCornerShape(999.dp))
                    .padding(horizontal = 11.dp, vertical = 5.dp)
            ) {
                Text(
                    text = brainLabel,
                    color = Color(0xFF93C5FD),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
        }

        // Smooth minimalist 3D Sky floating softly in center
        val gentleY = sin(breathBob) * 4.0f + jumpOffset.value
        Image(
            painter = painterResource(id = displayedMood.drawableRes),
            contentDescription = "ตัวละคร Sky",
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .size(124.dp)
                .align(Alignment.Center)
                .offset { IntOffset(0, ((-8).dp.toPx() + gentleY.dp.toPx()).roundToInt()) }
        )

        // Minimal frosted bottom status pill
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color(0xCC0B1224))
                .border(1.dp, Color(0x3393C5FD), RoundedCornerShape(999.dp))
                .padding(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(
                text = if (tickledHappy) "สวัสดี! พร้อมช่วยทันที~"
                else statusTitle.ifBlank { displayedMood.greetingBubble },
                color = Color(0xFFF8FAFC),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
