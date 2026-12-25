package com.skydive.fold.core.routing

import android.util.Log
import com.skydive.fold.core.config.AgentConfig
import com.skydive.fold.core.config.AgentConfigStore
import com.skydive.fold.core.config.AgentMode
import com.skydive.fold.core.llm.GeminiClient
import com.skydive.fold.core.llm.SystemPrompts
import com.skydive.fold.core.memory.ExecutionTier
import com.skydive.fold.core.memory.TaskRecord
import com.skydive.fold.core.memory.ThreeTierMemoryManager
import com.skydive.fold.core.perception.NodeRect
import com.skydive.fold.core.perception.ScreenSnapshot
import com.skydive.fold.core.perception.UiTreePruner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

interface DeviceExecutorBridge {
    suspend fun captureSnapshot(
        includeScreenshot: Boolean,
        forceFresh: Boolean = false,
        drawMarks: Boolean = true,
        highRes: Boolean = false
    ): ScreenSnapshot

    /** Lightweight raw screen bitmap without UI tree traversal or Base64 JPEG roundtrip. */
    suspend fun captureRawLiveBitmap(): android.graphics.Bitmap? = null

    suspend fun executeAction(action: AgentAction, snapshot: ScreenSnapshot): String
    fun showTapIndicator(xNorm: Int, yNorm: Int)
    fun speakIfEnabled(text: String)
}

/**
 * Skydive Fold 4.0 — Lean Companion Orchestrator:
 * - Layer 0: Instant Local Fast-Path (Rp 0, <0.2s) for Quick Examples & typed commands
 * - Layer 1: Direct single-engine Gemini Flash Lite fallback when user types while Live is off
 * Zero multi-provider cascades, zero DeepBrain, zero Split-Brain delegation, zero 5-cursor bloat.
 */
class AgentOrchestrator(
    private val configStore: AgentConfigStore,
    private val memory: ThreeTierMemoryManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeJob: Job? = null
    private var confirmationGate: CompletableDeferred<Boolean>? = null
    private var handoffResumeGate: CompletableDeferred<Boolean>? = null

    @Volatile
    private var bridge: DeviceExecutorBridge? = null

    private val _uiState = MutableStateFlow(
        AgentUiState(mode = configStore.config.value.defaultMode)
    )
    val uiState: StateFlow<AgentUiState> = _uiState.asStateFlow()

    fun attachBridge(deviceBridge: DeviceExecutorBridge?) {
        bridge = deviceBridge
    }

    fun setMode(mode: AgentMode) {
        configStore.update { it.copy(defaultMode = mode) }
        _uiState.update { it.copy(mode = mode) }
    }

    fun updateLiveTranscript(text: String, isListening: Boolean) {
        _uiState.update {
            it.copy(
                phase = if (isListening) AgentPhase.LISTENING else if (it.phase == AgentPhase.LISTENING) AgentPhase.IDLE else it.phase,
                liveTranscript = text,
                statusHeadline = if (isListening) "กำลังฟัง..." else it.statusHeadline
            )
        }
    }

    fun confirmPendingAction(proceed: Boolean) {
        confirmationGate?.complete(proceed)
        confirmationGate = null
        if (!proceed) stop("ยกเลิกแล้ว")
    }

    fun resumeFromSecureHandoff() {
        handoffResumeGate?.complete(true)
        handoffResumeGate = null
    }

    fun stop(reason: String = "หยุดแล้ว") {
        confirmationGate?.complete(false)
        confirmationGate = null
        handoffResumeGate?.complete(false)
        handoffResumeGate = null
        activeJob?.cancel()
        activeJob = null
        _uiState.update {
            it.copy(
                phase = AgentPhase.IDLE,
                statusHeadline = reason,
                detailMessage = "",
                pendingConfirmation = null,
                handoffReason = null,
                visualAnnotation = null
            )
        }
    }

    fun clearTransientMessage() {
        _uiState.update { s ->
            if (s.phase == AgentPhase.DONE || s.phase == AgentPhase.IDLE || s.phase == AgentPhase.ERROR) {
                s.copy(
                    phase = AgentPhase.IDLE,
                    statusHeadline = "",
                    detailMessage = "",
                    liveTranscript = "",
                    visualAnnotation = null
                )
            } else s
        }
    }

    fun showGlidingAnnotation(action: AgentAction, snapshot: ScreenSnapshot) {
        when (action) {
            is AgentAction.TapNode -> {
                snapshot.nodes.firstOrNull { it.somId == action.somId }?.let { n ->
                    updateAnnotation(VisualAnnotation(boundsNorm = n.boundsNorm, tapPointNorm = n.boundsNorm.centerX to n.boundsNorm.centerY, caption = action.label))
                }
            }
            is AgentAction.TapNormalized -> updateAnnotation(VisualAnnotation(tapPointNorm = action.xNorm to action.yNorm, caption = action.label))
            is AgentAction.LongPressNode -> {
                snapshot.nodes.firstOrNull { it.somId == action.somId }?.let { n ->
                    updateAnnotation(VisualAnnotation(boundsNorm = n.boundsNorm, tapPointNorm = n.boundsNorm.centerX to n.boundsNorm.centerY, caption = action.label))
                }
            }
            is AgentAction.LongPressNormalized -> updateAnnotation(VisualAnnotation(tapPointNorm = action.xNorm to action.yNorm, caption = action.label))
            is AgentAction.DoubleTapNode -> {
                snapshot.nodes.firstOrNull { it.somId == action.somId }?.let { n ->
                    updateAnnotation(VisualAnnotation(boundsNorm = n.boundsNorm, tapPointNorm = n.boundsNorm.centerX to n.boundsNorm.centerY, caption = action.label))
                }
            }
            is AgentAction.DoubleTapNormalized -> updateAnnotation(VisualAnnotation(tapPointNorm = action.xNorm to action.yNorm, caption = action.label))
            is AgentAction.DragNormalized -> updateAnnotation(
                VisualAnnotation(
                    tapPointNorm = action.startXNorm to action.startYNorm,
                    swipeEndNorm = action.endXNorm to action.endYNorm,
                    caption = action.label
                )
            )
            is AgentAction.PinchZoom -> {
                val (f1, f2) = action.computeTwoFingerEndpoints()
                updateAnnotation(
                    VisualAnnotation(
                        tapPointNorm = f1.first,
                        swipeEndNorm = f1.second,
                        secondaryStartNorm = f2.first,
                        secondaryEndNorm = f2.second,
                        caption = action.label
                    )
                )
            }
            is AgentAction.TwoFingerTap -> updateAnnotation(
                VisualAnnotation(
                    tapPointNorm = action.x1Norm to action.y1Norm,
                    swipeEndNorm = action.x1Norm to action.y1Norm,
                    secondaryStartNorm = action.x2Norm to action.y2Norm,
                    secondaryEndNorm = action.x2Norm to action.y2Norm,
                    caption = action.label
                )
            )
            is AgentAction.Swipe -> {
                val (s, e) = when (action.direction) {
                    SwipeDirection.DOWN -> (500 to 720) to (500 to 260)
                    SwipeDirection.UP -> (500 to 260) to (500 to 720)
                    SwipeDirection.LEFT -> (780 to 520) to (220 to 520)
                    SwipeDirection.RIGHT -> (220 to 520) to (780 to 520)
                }
                updateAnnotation(VisualAnnotation(tapPointNorm = s, swipeEndNorm = e, caption = action.label))
            }
            is AgentAction.GuideHighlight -> updateAnnotation(
                VisualAnnotation(boundsNorm = action.boundsNorm, caption = action.instruction, isGuidance = true)
            )
            else -> Unit
        }
    }

    private fun updateAnnotation(ann: VisualAnnotation?) {
        _uiState.update { it.copy(visualAnnotation = ann) }
    }

    fun clearVisualAnnotation() {
        _uiState.update { it.copy(visualAnnotation = null) }
    }

    fun syncLiveStatus(phase: AgentPhase, headline: String, detail: String = "") {
        _uiState.update {
            it.copy(
                phase = phase,
                statusHeadline = headline,
                detailMessage = detail,
                activeTier = if (phase == AgentPhase.IDLE) null else ExecutionTier.CLOUD_FRONTIER
            )
        }
    }

    fun submitCommand(rawGoal: String) {
        val goal = rawGoal.trim()
        if (goal.isEmpty()) return
        val currentBridge = bridge
        if (currentBridge == null) {
            _uiState.update {
                it.copy(
                    phase = AgentPhase.ERROR,
                    statusHeadline = "บริการการเข้าถึงยังไม่เปิดใช้งาน",
                    detailMessage = "กรุณาเปิดใช้งานบริการการเข้าถึงของ Skydive Fold ก่อน"
                )
            }
            return
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            runLeanTaskLoop(goal, currentBridge)
        }
    }

    private suspend fun runLeanTaskLoop(goal: String, currentBridge: DeviceExecutorBridge) {
        val startedAt = System.currentTimeMillis()
        val cfg = configStore.config.value
        val mode = _uiState.value.mode
        memory.startNewTask(goal)
        _uiState.update {
            it.copy(
                phase = AgentPhase.THINKING,
                currentGoal = goal,
                statusHeadline = "กำลังประมวลผล...",
                detailMessage = "",
                stepNumber = 0,
                visualAnnotation = null
            )
        }

        try {
            // Layer 0: Instant Local Fast-Path (Rp 0, <0.2s)
            val snap0 = currentBridge.captureSnapshot(includeScreenshot = false, forceFresh = true)
            if (cfg.enableFastPath && mode == AgentMode.ACTION) {
                val fast = FastPathEngine.tryMatch(goal, snap0.nodes, mode)
                if (fast != null) {
                    showGlidingAnnotation(fast.action, snap0)
                    val out = currentBridge.executeAction(fast.action, snap0)
                    val latency = System.currentTimeMillis() - startedAt
                    val doneLabel = out.ifBlank { fast.action.label }
                    _uiState.update {
                        it.copy(
                            phase = AgentPhase.DONE,
                            activeTier = ExecutionTier.LOCAL_FAST,
                            statusHeadline = doneLabel,
                            detailMessage = doneLabel,
                            lastAnswer = doneLabel,
                            localActionsSaved = it.localActionsSaved + 1,
                            lastLatencyMs = latency
                        )
                    }
                    memory.recordCompletedTask(
                        TaskRecord(
                            goal = goal,
                            dominantTier = ExecutionTier.LOCAL_FAST,
                            stepsCount = 1,
                            totalLatencyMs = latency,
                            estimatedCostUsd = 0.0,
                            status = doneLabel
                        )
                    )
                    return
                }
            }

            // Layer 1: Direct Gemini Cloud fallback for typed commands
            val apiKey = cfg.activeApiKey
            if (apiKey.isBlank()) {
                _uiState.update {
                    it.copy(
                        phase = AgentPhase.ERROR,
                        statusHeadline = "ไม่มี Gemini API Key",
                        detailMessage = "กรุณากรอก Gemini API Key ในการตั้งค่าสำหรับคำสั่งที่ซับซ้อน"
                    )
                }
                return
            }

            val client = GeminiClient(
                baseUrl = AgentConfig.GEMINI_BASE_URL,
                apiKey = apiKey,
                modelId = cfg.activeClassicModelId
            )
            val sysPrompt = SystemPrompts.buildMainSystemPrompt(mode, cfg.speechLanguage)
            val maxSteps = 16
            var totalCost = 0.0
            var stepsDone = 0

            for (step in 1..maxSteps) {
                _uiState.update { it.copy(phase = AgentPhase.THINKING, stepNumber = step, statusHeadline = "ขั้นตอนที่ $step...") }
                val snap = currentBridge.captureSnapshot(includeScreenshot = true, forceFresh = true, drawMarks = true)
                if (snap.isFlagSecureDetected) {
                    val resumed = pauseForSecureHandoff("ตรวจพบหน้าจอปลอดภัย กรุณาดำเนินการด้วยตนเอง")
                    if (!resumed) return
                    continue
                }

                val uiTree = UiTreePruner.formatCompactPrompt(snap)
                val userPrompt = buildString {
                    appendLine(memory.buildMemoryContextPrompt(snap.packageName))
                    appendLine()
                    appendLine(uiTree)
                }

                val resp = client.decideNextAction(
                    systemPrompt = sysPrompt,
                    userPrompt = userPrompt,
                    screenshotBase64Jpeg = snap.screenshotBase64Jpeg
                )
                totalCost += resp.estimatedCostUsd
                _uiState.update {
                    it.copy(
                        activeTier = ExecutionTier.CLOUD_FRONTIER,
                        cloudCallsMade = it.cloudCallsMade + 1,
                        sessionCostUsd = it.sessionCostUsd + resp.estimatedCostUsd,
                        lastLatencyMs = resp.latencyMs
                    )
                }

                val action = parseAction(resp.payload, snap)
                if (action is AgentAction.Done) {
                    val ans = action.answer.ifBlank { "เสร็จแล้ว" }
                    _uiState.update {
                        it.copy(
                            phase = AgentPhase.DONE,
                            statusHeadline = ans,
                            detailMessage = ans,
                            lastAnswer = ans,
                            visualAnnotation = null
                        )
                    }
                    memory.recordCompletedTask(
                        TaskRecord(
                            goal = goal,
                            dominantTier = ExecutionTier.CLOUD_FRONTIER,
                            stepsCount = stepsDone,
                            totalLatencyMs = System.currentTimeMillis() - startedAt,
                            estimatedCostUsd = totalCost,
                            status = ans
                        )
                    )
                    return
                }
                if (action is AgentAction.GuideHighlight) {
                    showGlidingAnnotation(action, snap)
                    _uiState.update {
                        it.copy(
                            phase = AgentPhase.GUIDING,
                            statusHeadline = action.instruction,
                            detailMessage = action.instruction,
                            lastAnswer = action.instruction
                        )
                    }
                    return
                }
                if (action is AgentAction.RequestSecureHandoff) {
                    val ok = pauseForSecureHandoff(action.reason)
                    if (!ok) return
                    continue
                }
                if (action is AgentAction.AskUser) {
                    _uiState.update {
                        it.copy(
                            phase = AgentPhase.DONE,
                            statusHeadline = action.question,
                            detailMessage = action.question,
                            lastAnswer = action.question
                        )
                    }
                    return
                }

                if (action.isSensitive && cfg.confirmSensitiveActions) {
                    val approved = awaitConfirmation(action)
                    if (!approved) return
                }

                _uiState.update { it.copy(phase = AgentPhase.ACTING, statusHeadline = action.label) }
                showGlidingAnnotation(action, snap)
                val out = currentBridge.executeAction(action, snap)
                stepsDone++
                delay(280L)
                val afterSnap = currentBridge.captureSnapshot(includeScreenshot = false, forceFresh = true)
                memory.recordStep(
                    tier = ExecutionTier.CLOUD_FRONTIER,
                    actionSummary = action.label,
                    outcome = out,
                    latencyMs = resp.latencyMs,
                    newFingerprint = afterSnap.stateFingerprint,
                    beforeFingerprint = snap.stateFingerprint,
                    thought = resp.payload.thought,
                    packageName = afterSnap.packageName
                )
            }

            _uiState.update {
                it.copy(
                    phase = AgentPhase.DONE,
                    statusHeadline = "ถึงขีดจำกัดจำนวนขั้นตอนแล้ว",
                    detailMessage = "กรุณาดำเนินการต่อด้วยคำสั่งถัดไป"
                )
            }
        } catch (_: CancellationException) {
            // Cancelled cleanly
        } catch (t: Throwable) {
            Log.e(TAG, "Task loop error: ${t.message}", t)
            _uiState.update {
                it.copy(
                    phase = AgentPhase.ERROR,
                    statusHeadline = "รันคำสั่งไม่สำเร็จ",
                    detailMessage = t.message?.take(120).orEmpty()
                )
            }
        }
    }

    private suspend fun awaitConfirmation(action: AgentAction): Boolean {
        val gate = CompletableDeferred<Boolean>()
        confirmationGate = gate
        _uiState.update {
            it.copy(
                phase = AgentPhase.AWAITING_CONFIRMATION,
                pendingConfirmation = PendingConfirmation(action, action.label, 0)
            )
        }
        val approved = withTimeoutOrNull(30_000L) { gate.await() } ?: false
        _uiState.update { it.copy(pendingConfirmation = null) }
        return approved
    }

    private suspend fun pauseForSecureHandoff(reason: String): Boolean {
        val gate = CompletableDeferred<Boolean>()
        handoffResumeGate = gate
        _uiState.update {
            it.copy(phase = AgentPhase.SECURE_HANDOFF, handoffReason = reason, statusHeadline = reason)
        }
        val resumed = withTimeoutOrNull(120_000L) { gate.await() } ?: false
        _uiState.update { it.copy(handoffReason = null) }
        return resumed
    }

    private fun parseAction(p: LlmActionPayload, snap: ScreenSnapshot): AgentAction {
        val act = p.action.lowercase().trim()
        val sensitive = p.sensitive == true
        return when (act) {
            "tap" -> {
                val id = p.som_id
                if (id != null) AgentAction.TapNode(id, p.instruction ?: "แตะ #$id", sensitive)
                else AgentAction.TapNormalized(p.x ?: 500, p.y ?: 500, p.instruction ?: "แตะ", sensitive)
            }
            "tap_xy" -> AgentAction.TapNormalized((p.x ?: 500).coerceIn(0, 1000), (p.y ?: 500).coerceIn(0, 1000), p.instruction ?: "แตะ", sensitive)
            "long_press" -> {
                val id = p.som_id
                if (id != null) AgentAction.LongPressNode(id, (p.duration_ms ?: 750).toLong(), p.instruction ?: "แตะค้าง", sensitive)
                else AgentAction.LongPressNormalized(p.x ?: 500, p.y ?: 500, (p.duration_ms ?: 750).toLong(), p.instruction ?: "แตะค้าง", sensitive)
            }
            "long_press_xy" -> AgentAction.LongPressNormalized(p.x ?: 500, p.y ?: 500, (p.duration_ms ?: 750).toLong(), p.instruction ?: "แตะค้าง", sensitive)
            "double_tap" -> {
                val id = p.som_id
                if (id != null) AgentAction.DoubleTapNode(id, p.instruction ?: "แตะสองครั้ง")
                else AgentAction.DoubleTapNormalized(p.x ?: 500, p.y ?: 500, p.instruction ?: "แตะสองครั้ง")
            }
            "drag_xy" -> AgentAction.DragNormalized(p.x1 ?: p.x ?: 500, p.y1 ?: p.y ?: 500, p.x2 ?: 500, p.y2 ?: 500, (p.duration_ms ?: 450).toLong(), p.instruction ?: "ลาก")
            "pinch_zoom" -> AgentAction.PinchZoom(p.x ?: 500, p.y ?: 500, p.zoom_in ?: true, p.spread ?: 220, (p.duration_ms ?: 420).toLong())
            "two_finger_tap" -> AgentAction.TwoFingerTap(p.x1 ?: 350, p.y1 ?: 500, p.x2 ?: 650, p.y2 ?: 500, (p.duration_ms ?: 110).toLong())
            "type" -> AgentAction.TypeText(p.som_id, p.text.orEmpty(), p.submit == true, p.append == true, p.clear_only == true, p.x, p.y)
            "swipe" -> {
                val dir = when (p.direction?.lowercase()) {
                    "up" -> SwipeDirection.UP
                    "left" -> SwipeDirection.LEFT
                    "right" -> SwipeDirection.RIGHT
                    else -> SwipeDirection.DOWN
                }
                AgentAction.Swipe(dir, repeat = (p.repeat ?: 1).coerceIn(1, 4), pane = p.pane ?: "full")
            }
            "scroll_and_find" -> AgentAction.ScrollAndFind(
                query = p.query.orEmpty(),
                direction = if (p.direction.equals("up", true)) SwipeDirection.UP else SwipeDirection.DOWN,
                maxScrolls = (p.max_scrolls ?: 5).coerceIn(1, 7),
                tapWhenFound = p.tap_when_found ?: true,
                pane = p.pane ?: "full"
            )
            "key" -> {
                val k = when (p.key?.lowercase()) {
                    "home" -> SystemKeyAction.HOME
                    "recents" -> SystemKeyAction.RECENTS
                    "notifications" -> SystemKeyAction.NOTIFICATIONS
                    "quick_settings" -> SystemKeyAction.QUICK_SETTINGS
                    else -> SystemKeyAction.BACK
                }
                AgentAction.SystemKey(k)
            }
            "press_key" -> AgentAction.PressKey(p.key.orEmpty())
            "open_app" -> AgentAction.OpenApp(p.package_name.orEmpty(), p.app_name.orEmpty())
            "deep_action" -> {
                val kind = when (p.intent_kind?.lowercase()) {
                    "youtube_search" -> DeepIntentKind.YOUTUBE_SEARCH
                    "spotify_search" -> DeepIntentKind.SPOTIFY_SEARCH
                    "shopee_search" -> DeepIntentKind.SHOPEE_SEARCH
                    "tokopedia_search" -> DeepIntentKind.TOKOPEDIA_SEARCH
                    "maps_navigate" -> DeepIntentKind.MAPS_NAVIGATION
                    "maps_search" -> DeepIntentKind.MAPS_SEARCH
                    "whatsapp_chat" -> DeepIntentKind.WHATSAPP_CHAT
                    "play_store_search" -> DeepIntentKind.PLAY_STORE_SEARCH
                    "open_url" -> DeepIntentKind.WEB_URL
                    "settings_page" -> DeepIntentKind.SETTINGS_PAGE
                    else -> DeepIntentKind.WEB_SEARCH
                }
                val q = if (kind == DeepIntentKind.WHATSAPP_CHAT && !p.message.isNullOrBlank()) "${p.query}|${p.message}" else p.query.orEmpty()
                AgentAction.LaunchDeepIntent(kind, q, p.instruction ?: "การทำงานด่วน")
            }
            "device_control" -> {
                val kind = runCatching { DeviceControlKind.valueOf(p.control.orEmpty().uppercase()) }.getOrNull()
                    ?: return AgentAction.Done(p.answer ?: "ไม่รู้จักการควบคุม")
                AgentAction.DeviceControl(kind, p.value, p.minutes, p.text ?: p.stream, p.instruction ?: kind.name, sensitive)
            }
            "guide" -> {
                val b: NodeRect? = p.som_id?.let { id -> snap.nodes.firstOrNull { it.somId == id }?.boundsNorm }
                AgentAction.GuideHighlight(p.som_id, b, p.instruction ?: "แตะตรงนี้")
            }
            "wait" -> AgentAction.Wait((p.duration_ms ?: 1000).toLong(), p.expected_text)
            "handoff" -> AgentAction.RequestSecureHandoff(p.instruction ?: "หน้าจอปลอดภัย")
            "ask_user" -> AgentAction.AskUser(p.answer ?: p.instruction ?: "ต้องการการยืนยัน")
            "done" -> AgentAction.Done(p.answer ?: p.instruction ?: "เสร็จแล้ว")
            else -> AgentAction.UnknownAction(act)
        }
    }

    companion object {
        private const val TAG = "SkydiveOrch"
    }
}
