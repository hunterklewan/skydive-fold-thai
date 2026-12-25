package com.skydive.fold.ui.overlay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skydive.fold.SkydiveApp
import com.skydive.fold.core.config.AgentMode
import com.skydive.fold.core.live.LiveConnectionStatus
import com.skydive.fold.core.routing.AgentPhase
import com.skydive.fold.ui.components.SkyMascotOrbAvatar
import com.skydive.fold.ui.components.SkyMood
import com.skydive.fold.ui.theme.SkydiveColors
import com.skydive.fold.ui.theme.SkydiveIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.PI
import kotlin.math.sin

/**
 * WINDOW A: Pure transparent floating 62dp smooth minimalist 3D Sky Orb (ZERO black circle backdrop!).
 * 1 tap starts/stops Skydive Live directly from ANY screen (or barges in while speaking).
 */
@Composable
fun OverlayOrbOnly() {
    val orchestrator = SkydiveApp.instance.orchestrator
    val voice = SkydiveApp.instance.voiceController
    val liveEngine = SkydiveApp.instance.liveEngine

    val agentPhase by remember {
        orchestrator.uiState.map { it.phase }.distinctUntilChanged()
    }.collectAsState(initial = orchestrator.uiState.value.phase)

    val liveStatus by remember {
        liveEngine.state.map { it.status }.distinctUntilChanged()
    }.collectAsState(initial = liveEngine.state.value.status)

    val handsFreeOn by voice.handsFreeEnabled.collectAsState()
    val isListening by voice.isListening.collectAsState()

    val isLiveActive = liveStatus != LiveConnectionStatus.DISCONNECTED && liveStatus != LiveConnectionStatus.ERROR
    val isLiveSpeaking = liveStatus == LiveConnectionStatus.SPEAKING
    val isWorking = agentPhase == AgentPhase.THINKING || agentPhase == AgentPhase.ACTING ||
        liveStatus == LiveConnectionStatus.CONNECTING || liveStatus == LiveConnectionStatus.ACTING

    val smoothAudio = remember { Animatable(0f) }
    val activeAudioFlow: StateFlow<Float>? = when {
        liveStatus == LiveConnectionStatus.SPEAKING -> liveEngine.aiSpeechLevel
        liveStatus == LiveConnectionStatus.LISTENING -> liveEngine.micLevel
        handsFreeOn && isListening && !isWorking -> voice.audioLevel
        else -> null
    }
    LaunchedEffect(activeAudioFlow, isLiveSpeaking) {
        if (activeAudioFlow == null) {
            smoothAudio.animateTo(0f, tween(150))
            return@LaunchedEffect
        }
        activeAudioFlow.collectLatest { raw ->
            val target = if (isLiveSpeaking) raw.coerceAtLeast(0.24f) else raw
            smoothAudio.animateTo(
                targetValue = target,
                animationSpec = spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMediumLow)
            )
        }
    }

    val currentMood = SkyMood.resolve(
        phase = agentPhase,
        liveStatus = liveStatus,
        handsFreeOn = handsFreeOn
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(64.dp)
    ) {
        SkyMascotOrbAvatar(
            mood = currentMood,
            isActiveOrListening = handsFreeOn || isLiveActive,
            isSpinningWork = isWorking,
            isError = agentPhase == AgentPhase.ERROR || liveStatus == LiveConnectionStatus.ERROR,
            audioLevelProvider = { smoothAudio.value },
            size = 58.dp
        )
    }
}

/**
 * WINDOW B: Joyride-inspired ultra-minimal floating HUD & Long-Press Quick Drawer.
 * - When Live is actively listening without speech text -> compact Joyride capsule `[ ||||| | ■ ]`
 *   so you immediately know Live is active AND can stop in 1 tap!
 * - When Sky speaks, executes a tool, or asks confirmation -> sleek minimal caption card.
 */
@Composable
fun OverlayCaptionAndDrawerHud(
    showQuickDrawerFlow: StateFlow<Boolean>,
    onDismissQuickDrawer: () -> Unit,
    onHudWindowModeChanged: (touchable: Boolean, focusable: Boolean) -> Unit,
    onHideOrb: () -> Unit,
    onEnterBankingMode: () -> Unit = {}
) {
    val orchestrator = SkydiveApp.instance.orchestrator
    val liveEngine = SkydiveApp.instance.liveEngine
    val uiState by orchestrator.uiState.collectAsState()
    val liveState by liveEngine.state.collectAsState()
    val showQuickInput by showQuickDrawerFlow.collectAsState()

    var textCommand by remember { mutableStateOf("") }

    val isLiveActive = liveState.isActive
    val isLiveError = liveState.status == LiveConnectionStatus.ERROR && liveState.errorMessage.isNotBlank()
    val isLiveSpeaking = liveState.status == LiveConnectionStatus.SPEAKING
    val liveConfirm = liveState.pendingConfirmation
    val needsInteraction = liveConfirm != null ||
        uiState.phase == AgentPhase.AWAITING_CONFIRMATION ||
        uiState.phase == AgentPhase.SECURE_HANDOFF

    LaunchedEffect(needsInteraction) {
        if (needsInteraction && showQuickInput) onDismissQuickDrawer()
    }

    // Auto-clear Classic replies
    LaunchedEffect(uiState.phase, uiState.detailMessage, uiState.statusHeadline, isLiveActive) {
        if (!isLiveActive && (uiState.phase == AgentPhase.DONE || uiState.phase == AgentPhase.ERROR)) {
            val len = uiState.detailMessage.ifBlank { uiState.statusHeadline }.length
            delay(if (uiState.phase == AgentPhase.ERROR) 6000L else if (len >= 55) 9000L else 3800L)
            orchestrator.clearTransientMessage()
        }
    }

    // Auto-fade Live caption back to sleek Joyride waveform capsule
    LaunchedEffect(liveState.status, liveState.aiTranscript, liveState.userTranscript, liveState.errorMessage) {
        if (liveState.status == LiveConnectionStatus.LISTENING && liveState.aiTranscript.isNotBlank()) {
            delay(if (liveState.aiTranscript.length <= 10) 1400L else 3600L)
            liveEngine.clearTransientTranscript()
        } else if (liveState.status == LiveConnectionStatus.LISTENING && liveState.userTranscript.isNotBlank()) {
            delay(2600L)
            liveEngine.clearTransientTranscript()
        } else if (liveState.status == LiveConnectionStatus.ERROR && liveState.errorMessage.isNotBlank()) {
            delay(6500L)
            liveEngine.clearTransientTranscript()
        }
    }

    val countdownProgress = remember { Animatable(1f) }
    var countdownDisplaySec by remember { mutableIntStateOf(3) }
    LaunchedEffect(liveConfirm?.startedAtMs, liveConfirm?.isAutoCountdown, liveConfirm?.totalMs) {
        val confirm = liveConfirm
        if (confirm != null && confirm.isAutoCountdown && confirm.totalMs > 0L) {
            val now = System.currentTimeMillis()
            val rem = confirm.remainingMsAt(now)
            countdownDisplaySec = confirm.secondsLeftAt(now)
            countdownProgress.snapTo((rem.toFloat() / confirm.totalMs.toFloat()).coerceIn(0f, 1f))
            countdownProgress.animateTo(0f, tween(rem.toInt().coerceAtLeast(16), easing = LinearEasing))
        } else {
            countdownProgress.snapTo(1f)
        }
    }
    LaunchedEffect(liveConfirm?.startedAtMs, liveConfirm?.isAutoCountdown) {
        val confirm = liveConfirm ?: return@LaunchedEffect
        if (!confirm.isAutoCountdown) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            countdownDisplaySec = confirm.secondsLeftAt(now)
            if (confirm.remainingMsAt(now) <= 0L) break
            delay(200L)
        }
    }

    // Compact Live control pill is touchable so the red Stop button works in 1 tap!
    LaunchedEffect(showQuickInput, needsInteraction, isLiveError, isLiveActive) {
        onHudWindowModeChanged(
            showQuickInput || needsInteraction || isLiveError || isLiveActive,
            showQuickInput
        )
    }

    val activeCaptionText = remember(liveState, countdownDisplaySec, uiState) {
        when {
            liveConfirm != null ->
                if (liveConfirm.isAutoCountdown) "${liveConfirm.title} ในอีก $countdownDisplaySec วินาที"
                else liveConfirm.title
            uiState.phase == AgentPhase.SECURE_HANDOFF ->
                uiState.handoffReason ?: "จัดการหน้าจอปลอดภัยด้วยตนเอง"
            liveState.status == LiveConnectionStatus.CONNECTING ->
                liveState.toolStatus.ifBlank { "กำลังเชื่อมต่อ..." }
            liveState.status == LiveConnectionStatus.ACTING && liveState.toolStatus.isNotBlank() ->
                liveState.toolStatus
            liveState.isActive && liveState.aiTranscript.isNotBlank() && liveState.aiTranscript != "พร้อม" ->
                liveState.aiTranscript
            liveState.isActive && liveState.userTranscript.isNotBlank() ->
                liveState.userTranscript
            liveState.status == LiveConnectionStatus.ERROR && liveState.errorMessage.isNotBlank() ->
                liveState.errorMessage
            liveState.isActive -> ""
            uiState.liveTranscript.isNotBlank() -> uiState.liveTranscript
            uiState.phase == AgentPhase.THINKING || uiState.phase == AgentPhase.ACTING -> uiState.statusHeadline
            uiState.phase == AgentPhase.DONE || uiState.phase == AgentPhase.GUIDING || uiState.phase == AgentPhase.ERROR ->
                uiState.detailMessage.ifBlank { uiState.statusHeadline }
            uiState.phase == AgentPhase.AWAITING_CONFIRMATION ->
                uiState.pendingConfirmation?.description ?: "ยืนยันการทำงาน"
            else -> ""
        }.trim()
    }

    val showCompactJoyrideCapsule = isLiveActive && !showQuickInput && activeCaptionText.isBlank() && !needsInteraction
    val showExpandedCaption = !showQuickInput && (activeCaptionText.isNotBlank() || needsInteraction)
    val pillMood = SkyMood.resolve(uiState.phase, liveState.status, isLiveActive)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(horizontal = 16.dp)
    ) {
        // 1A. JOYRIDE-STYLE ULTRA-MINIMAL LIVE WAVEFORM CAPSULE `[ ||||| | ■ ]`
        AnimatedVisibility(
            visible = showCompactJoyrideCapsule,
            enter = fadeIn(tween(160)) + slideInVertically(tween(180)) { -it / 4 },
            exit = fadeOut(tween(140))
        ) {
            val micLvl by liveEngine.micLevel.collectAsState()
            val aiLvl by liveEngine.aiSpeechLevel.collectAsState()
            val liveLevel = if (isLiveSpeaking) aiLvl.coerceAtLeast(0.35f) else micLvl

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xEB11131A))
                    .border(1.dp, Color(0x3393C5FD), RoundedCornerShape(999.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                LiveWaveformBars(
                    level = liveLevel,
                    tint = if (isLiveSpeaking) Color(0xFF93C5FD) else Color(0xFF38BDF8)
                )
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(16.dp)
                        .background(Color(0x38FFFFFF))
                )
                // Crisp red stop square (just like Joyride's session capsule!)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable { liveEngine.stopSession("ปิดเซสชัน Live แล้ว") }
                ) {
                    Box(
                        modifier = Modifier
                            .size(11.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0xFFEF4444))
                    )
                }
            }
        }

        // 1B. SLEEK MINIMAL CAPTION / CONFIRMATION PILL
        AnimatedVisibility(
            visible = showExpandedCaption,
            enter = fadeIn(tween(170)) + slideInVertically(tween(190)) { -it / 6 },
            exit = fadeOut(tween(180))
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .widthIn(min = 160.dp, max = 328.dp)
                    .heightIn(max = 220.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xEB11131A))
                    .border(1.dp, Color(0x3893C5FD), RoundedCornerShape(24.dp))
                    .then(
                        if (isLiveError) Modifier.clickable { liveEngine.clearTransientTranscript() }
                        else Modifier
                    )
                    .padding(start = 10.dp, end = 14.dp, top = 8.dp, bottom = 9.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                ) {
                    // Pure transparent floating mini 3D Sky (ZERO black circle!)
                    Image(
                        painter = painterResource(id = pillMood.drawableRes),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(34.dp)
                    )
                    Column(
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                        modifier = Modifier.weight(1f, fill = false)
                    ) {
                        val sub = when {
                            liveConfirm != null -> if (liveConfirm.isAutoCountdown) "ยืนยันด่วน" else "ยืนยันความปลอดภัย"
                            uiState.phase == AgentPhase.SECURE_HANDOFF -> "หน้าจอปลอดภัย"
                            isLiveError || uiState.phase == AgentPhase.ERROR -> "สกายน้อย · ข้อมูล"
                            isLiveActive && liveState.transport.badge.isNotBlank() -> "สกายน้อย · Live ${liveState.transport.badge}"
                            else -> "สกายน้อย · ${pillMood.badgeText}"
                        }
                        Text(
                            text = sub,
                            color = Color(0xFF93C5FD),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = activeCaptionText,
                            color = Color(0xFFF8FAFC),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            lineHeight = 18.sp,
                            maxLines = 7,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Start
                        )
                    }
                    if (isLiveActive && liveConfirm == null) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(Color(0x26EF4444))
                                .clickable { liveEngine.stopSession("ปิดเซสชัน Live แล้ว") }
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(Color(0xFFEF4444))
                            )
                        }
                    }
                }

                if (liveConfirm != null) {
                    if (liveConfirm.isAutoCountdown) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(999.dp))
                        ) {
                            drawRect(color = Color(0x28FFFFFF))
                            drawRect(
                                color = SkydiveColors.Sky,
                                size = Size(size.width * countdownProgress.value.coerceIn(0.01f, 1f), size.height)
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        MiniChip(
                            label = if (liveConfirm.isAutoCountdown) "ตอนนี้" else "ดำเนินการต่อ",
                            tint = SkydiveColors.Emerald,
                            modifier = Modifier.weight(1f),
                            onClick = { liveEngine.resolveLiveConfirmation(true) }
                        )
                        MiniChip(
                            label = "ยกเลิก",
                            tint = SkydiveColors.Rose,
                            modifier = Modifier.weight(1f),
                            onClick = { liveEngine.resolveLiveConfirmation(false) }
                        )
                    }
                }

                if (liveConfirm == null && uiState.phase == AgentPhase.AWAITING_CONFIRMATION) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        MiniChip("ดำเนินการต่อ", SkydiveColors.Emerald, Modifier.weight(1f)) { orchestrator.confirmPendingAction(true) }
                        MiniChip("ยกเลิก", SkydiveColors.Rose, Modifier.weight(1f)) { orchestrator.confirmPendingAction(false) }
                    }
                }

                if (uiState.phase == AgentPhase.SECURE_HANDOFF) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        MiniChip("เสร็จสิ้น · ดำเนินการต่อ", SkydiveColors.Sky, Modifier.weight(1f)) { orchestrator.resumeFromSecureHandoff() }
                        MiniChip("ปิด", SkydiveColors.Rose) { orchestrator.stop("") }
                    }
                }
            }
        }

        // 2. LONG-PRESS QUICK DRAWER
        AnimatedVisibility(
            visible = showQuickInput,
            enter = fadeIn(tween(170)) + slideInVertically(tween(190)) { -it / 6 },
            exit = fadeOut(tween(150))
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .widthIn(min = 264.dp, max = 320.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xF211131A))
                    .border(1.dp, Color(0x3893C5FD), RoundedCornerShape(24.dp))
                    .onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyUp && ev.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                            onDismissQuickDrawer()
                            true
                        } else false
                    }
                    .padding(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MiniChip(
                            label = "m-Banking",
                            tint = SkydiveColors.Amber,
                            onClick = {
                                onDismissQuickDrawer()
                                onEnterBankingMode()
                            }
                        )
                        MiniChip(
                            label = "ซ่อนออร์บ",
                            tint = SkydiveColors.Rose,
                            onClick = {
                                onDismissQuickDrawer()
                                onHideOrb()
                            }
                        )
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF1F2433))
                            .clickable { onDismissQuickDrawer() }
                    ) {
                        Icon(SkydiveIcons.Close, contentDescription = "ปิด", tint = Color(0xFFA1A1AA), modifier = Modifier.size(15.dp))
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    MiniModeToggle("Action", SkydiveIcons.TouchApp, uiState.mode == AgentMode.ACTION) {
                        orchestrator.setMode(AgentMode.ACTION)
                    }
                    MiniModeToggle("Guidance", SkydiveIcons.Visibility, uiState.mode == AgentMode.GUIDANCE) {
                        orchestrator.setMode(AgentMode.GUIDANCE)
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF1A1E2B))
                        .padding(start = 12.dp, end = 5.dp, top = 5.dp, bottom = 5.dp)
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        if (textCommand.isEmpty()) {
                            Text(
                                text = if (isLiveActive) "พิมพ์ถึง Live..." else "พิมพ์คำสั่ง...",
                                color = Color(0xFF71717A),
                                fontSize = 13.sp
                            )
                        }
                        BasicTextField(
                            value = textCommand,
                            onValueChange = { textCommand = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                            cursorBrush = SolidColor(SkydiveColors.Sky),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    if (textCommand.isNotBlank()) {
                                        val cmd = textCommand
                                        textCommand = ""
                                        onDismissQuickDrawer()
                                        if (isLiveActive) liveEngine.sendUserText(cmd) else orchestrator.submitCommand(cmd)
                                    }
                                }
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(if (textCommand.isNotBlank()) SkydiveColors.Sky else Color(0xFF272C3D))
                            .clickable(enabled = textCommand.isNotBlank()) {
                                val cmd = textCommand
                                textCommand = ""
                                onDismissQuickDrawer()
                                if (isLiveActive) liveEngine.sendUserText(cmd) else orchestrator.submitCommand(cmd)
                            }
                    ) {
                        Icon(
                            SkydiveIcons.Send,
                            contentDescription = "ส่ง",
                            tint = if (textCommand.isNotBlank()) Color(0xFF04131A) else Color(0xFF71717A),
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveWaveformBars(level: Float, tint: Color) {
    val inf = rememberInfiniteTransition(label = "liveBars")
    val phase by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "barPhase"
    )
    Canvas(modifier = Modifier.size(width = 34.dp, height = 18.dp)) {
        val barCount = 5
        val barW = 3.2.dp.toPx()
        val gap = (size.width - barW * barCount) / (barCount - 1)
        val baseHeights = floatArrayOf(0.42f, 0.72f, 1.0f, 0.72f, 0.42f)
        for (i in 0 until barCount) {
            val wave = (sin(phase + i * 0.9f) + 1f) * 0.5f
            val hFrac = (0.28f + baseHeights[i] * (0.28f + level.coerceIn(0f, 1f) * 0.65f + wave * 0.25f))
                .coerceIn(0.24f, 1f)
            val bh = size.height * hFrac
            val x = i * (barW + gap)
            val y = (size.height - bh) * 0.5f
            drawRoundRect(
                color = tint,
                topLeft = Offset(x, y),
                size = Size(barW, bh),
                cornerRadius = CornerRadius(barW / 2f, barW / 2f)
            )
        }
    }
}

@Composable
private fun MiniChip(
    label: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(tint.copy(alpha = 0.16f))
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.MiniModeToggle(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier
            .weight(1f)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) SkydiveColors.Sky.copy(alpha = 0.16f) else Color(0xFF1A1E2B))
            .border(1.dp, if (selected) SkydiveColors.Sky.copy(alpha = 0.55f) else Color(0x22FFFFFF), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 7.dp)
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) SkydiveColors.Sky else Color(0xFF94A3B8), modifier = Modifier.size(14.dp))
        Box(modifier = Modifier.width(5.dp))
        Text(label, color = if (selected) Color.White else Color(0xFF94A3B8), fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}
