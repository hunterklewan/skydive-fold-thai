package com.skydive.fold.core.routing

import com.skydive.fold.core.config.AgentMode
import com.skydive.fold.core.memory.ExecutionTier
import com.skydive.fold.core.memory.PlanStep
import com.skydive.fold.core.perception.NodeRect
import kotlinx.serialization.Serializable

enum class SwipeDirection { UP, DOWN, LEFT, RIGHT }

enum class SystemKeyAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS }

enum class DeviceControlKind {
    VOLUME_UP,
    VOLUME_DOWN,
    VOLUME_SET,
    VOLUME_MUTE,
    VOLUME_UNMUTE,
    RINGER_SILENT,
    RINGER_VIBRATE,
    RINGER_NORMAL,
    MEDIA_PLAY_PAUSE,
    MEDIA_PAUSE,
    MEDIA_STOP,
    CLOSE_PIP,
    MEDIA_NEXT,
    MEDIA_PREVIOUS,
    TORCH_ON,
    TORCH_OFF,
    TORCH_TOGGLE,
    TAKE_SCREENSHOT,
    LOCK_SCREEN,
    QUICK_SETTINGS,
    SPLIT_SCREEN,
    POWER_DIALOG,
    ROTATION_ON,
    ROTATION_OFF,
    BRIGHTNESS_UP,
    BRIGHTNESS_DOWN,
    BRIGHTNESS_SET,
    SET_ALARM,
    SET_TIMER,
    SHOW_ALARMS,
    SHOW_TIMERS,
    OPEN_CAMERA_PHOTO,
    OPEN_CAMERA_VIDEO,
    OPEN_CAMERA_SELFIE,
    CLIPBOARD_COPY,
    CLIPBOARD_READ,
    CLIPBOARD_PASTE,
    CREATE_CALENDAR_EVENT,
    SHARE_TEXT,
    SEND_SMS,
    COMPOSE_EMAIL,
    OPEN_WIFI_PANEL,
    OPEN_VOLUME_PANEL,
    OPEN_BLUETOOTH_SETTINGS,
    OPEN_NFC_PANEL,
    OPEN_DISPLAY_SETTINGS,
    OPEN_AIRPLANE_SETTINGS,
    OPEN_HOTSPOT_SETTINGS,
    OPEN_DND_SETTINGS,
    DIAL_NUMBER,
    GET_TIME_DATE,
    GET_BATTERY_STATUS,
    GET_VOLUME_STATUS,
    GET_STORAGE_STATUS,
    GET_NETWORK_STATUS,
    HIDE_ORB,
    MOVE_ORB,
    BANKING_MODE,
    QUICK_CALCULATE,
    WIFI_ON,
    WIFI_OFF,
    BLUETOOTH_ON,
    BLUETOOTH_OFF,
    MOBILE_DATA_ON,
    MOBILE_DATA_OFF,
    DND_ON,
    DND_OFF,
    DARK_MODE_ON,
    DARK_MODE_OFF
}

enum class AgentPhase {
    IDLE,
    LISTENING,
    THINKING,
    ACTING,
    GUIDING,
    AWAITING_CONFIRMATION,
    SECURE_HANDOFF,
    DONE,
    ERROR
}

sealed interface AgentAction {
    val label: String
    val isSensitive: Boolean get() = false

    data class TapNode(
        val somId: Int,
        override val label: String,
        override val isSensitive: Boolean = false
    ) : AgentAction

    data class TapNormalized(
        val xNorm: Int,
        val yNorm: Int,
        override val label: String,
        override val isSensitive: Boolean = false
    ) : AgentAction

    data class LongPressNode(
        val somId: Int,
        val durationMs: Long = 750L,
        override val label: String,
        override val isSensitive: Boolean = false
    ) : AgentAction

    data class LongPressNormalized(
        val xNorm: Int,
        val yNorm: Int,
        val durationMs: Long = 750L,
        override val label: String,
        override val isSensitive: Boolean = false
    ) : AgentAction

    data class DoubleTapNode(
        val somId: Int,
        override val label: String
    ) : AgentAction

    data class DoubleTapNormalized(
        val xNorm: Int,
        val yNorm: Int,
        override val label: String
    ) : AgentAction

    data class DragNormalized(
        val startXNorm: Int,
        val startYNorm: Int,
        val endXNorm: Int,
        val endYNorm: Int,
        val durationMs: Long = 450L,
        override val label: String
    ) : AgentAction

    /**
     * Simultaneous 2-Finger Multi-Touch Pinch-to-Zoom (Finger #1 Cyan + Finger #2 Coral).
     */
    data class PinchZoom(
        val centerXNorm: Int = 500,
        val centerYNorm: Int = 500,
        val zoomIn: Boolean = true,
        val spreadNorm: Int = 220,
        val durationMs: Long = 420L,
        override val label: String = if (zoomIn) "ซูมเข้า (2 นิ้ว)" else "ซูมออก (2 นิ้ว)"
    ) : AgentAction {
        fun computeTwoFingerEndpoints(): Pair<Pair<Pair<Int, Int>, Pair<Int, Int>>, Pair<Pair<Int, Int>, Pair<Int, Int>>> {
            val cx = centerXNorm.coerceIn(180, 820)
            val cy = centerYNorm.coerceIn(180, 820)
            val nearR = 65f
            val farR = (65 + spreadNorm.coerceIn(100, 360)).coerceAtMost(410).toFloat()
            val cosA = 0.819f
            val sinA = 0.574f
            val dxNear = (nearR * cosA).toInt()
            val dyNear = (nearR * sinA).toInt()
            val dxFar = (farR * cosA).toInt()
            val dyFar = (farR * sinA).toInt()

            val f1Near = (cx - dxNear).coerceIn(40, 960) to (cy + dyNear).coerceIn(40, 960)
            val f1Far = (cx - dxFar).coerceIn(40, 960) to (cy + dyFar).coerceIn(40, 960)
            val f2Near = (cx + dxNear).coerceIn(40, 960) to (cy - dyNear).coerceIn(40, 960)
            val f2Far = (cx + dxFar).coerceIn(40, 960) to (cy - dyFar).coerceIn(40, 960)

            return if (zoomIn) {
                (f1Near to f1Far) to (f2Near to f2Far)
            } else {
                (f1Far to f1Near) to (f2Far to f2Near)
            }
        }
    }

    /**
     * True Simultaneous 2-Finger Multi-Touch Tap (e.g. pressing 2 visible buttons, dual-joystick/game buttons,
     * or tapping 2 items at the exact same millisecond with Finger #1 Cyan + Finger #2 Coral!).
     */
    data class TwoFingerTap(
        val x1Norm: Int,
        val y1Norm: Int,
        val x2Norm: Int,
        val y2Norm: Int,
        val durationMs: Long = 110L,
        override val label: String = "แตะสองนิ้วพร้อมกัน"
    ) : AgentAction

    data class TypeText(
        val somId: Int?,
        val text: String,
        val submit: Boolean = false,
        val append: Boolean = false,
        val clearOnly: Boolean = false,
        val xNorm: Int? = null,
        val yNorm: Int? = null,
        override val label: String = if (clearOnly) "ล้างข้อความในช่อง" else "พิมพ์ \"$text\"",
        override val isSensitive: Boolean = false
    ) : AgentAction

    data class PressKey(
        val keyName: String,
        override val label: String = "ปุ่ม $keyName"
    ) : AgentAction

    data class ScrollAndFind(
        val query: String,
        val direction: SwipeDirection = SwipeDirection.DOWN,
        val maxScrolls: Int = 5,
        val tapWhenFound: Boolean = true,
        val pane: String = "full",
        override val label: String = "ค้นหา '$query'"
    ) : AgentAction

    data class Swipe(
        val direction: SwipeDirection,
        override val label: String = when (direction) {
            SwipeDirection.UP -> "ปัดขึ้น"
            SwipeDirection.DOWN -> "ปัดลง"
            SwipeDirection.LEFT -> "ปัดซ้าย"
            SwipeDirection.RIGHT -> "ปัดขวา"
        },
        val distanceFraction: Float = 0.50f,
        val repeat: Int = 1,
        val pane: String = "full"
    ) : AgentAction

    data class SystemKey(
        val key: SystemKeyAction,
        override val label: String = key.name
    ) : AgentAction

    data class OpenApp(
        val packageName: String,
        val appName: String,
        override val label: String = "เปิด $appName"
    ) : AgentAction

    data class LaunchDeepIntent(
        val intentKind: DeepIntentKind,
        val queryOrUri: String,
        override val label: String
    ) : AgentAction

    data class DeviceControl(
        val kind: DeviceControlKind,
        val valueInt: Int? = null,
        val secondaryInt: Int? = null,
        val valueStr: String? = null,
        override val label: String,
        override val isSensitive: Boolean = false
    ) : AgentAction

    data class GuideHighlight(
        val somId: Int?,
        val boundsNorm: NodeRect?,
        val instruction: String,
        override val label: String = instruction
    ) : AgentAction

    data class Wait(
        val durationMs: Long = 1000L,
        val expectedText: String? = null,
        override val label: String = "กำลังรอหน้าจอ..."
    ) : AgentAction

    data class AskUser(
        val question: String,
        override val label: String = question
    ) : AgentAction

    data class UnknownAction(
        val rawAction: String,
        override val label: String = "ไม่รู้จักการกระทำ: $rawAction"
    ) : AgentAction

    data class RequestSecureHandoff(
        val reason: String,
        override val label: String = reason
    ) : AgentAction

    data class Done(
        val answer: String,
        override val label: String = answer
    ) : AgentAction
}

enum class DeepIntentKind {
    MAPS_SEARCH,
    MAPS_NAVIGATION,
    YOUTUBE_SEARCH,
    SPOTIFY_SEARCH,
    PLAY_STORE_SEARCH,
    SHOPEE_SEARCH,
    TOKOPEDIA_SEARCH,
    WEB_URL,
    WEB_SEARCH,
    SETTINGS_PAGE,
    WHATSAPP_CHAT
}

/**
 * Clean 1-finger or 2-finger simultaneous visual cursor state for `VisualAnnotationOverlay`.
 */
data class VisualAnnotation(
    val boundsNorm: NodeRect? = null,
    val tapPointNorm: Pair<Int, Int>? = null,
    val swipeEndNorm: Pair<Int, Int>? = null,
    val secondaryStartNorm: Pair<Int, Int>? = null,
    val secondaryEndNorm: Pair<Int, Int>? = null,
    val caption: String = "",
    val isGuidance: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class PendingConfirmation(
    val action: AgentAction,
    val description: String,
    val secondsRemaining: Int
)

data class AgentUiState(
    val phase: AgentPhase = AgentPhase.IDLE,
    val mode: AgentMode = AgentMode.ACTION,
    val currentGoal: String = "",
    val statusHeadline: String = "พร้อมช่วยเหลือ",
    val detailMessage: String = "",
    val activeTier: ExecutionTier? = null,
    val lastLatencyMs: Long = 0L,
    val stepNumber: Int = 0,
    val maxSteps: Int = 20,
    val plan: List<PlanStep> = emptyList(),
    val sessionCostUsd: Double = 0.0,
    val localActionsSaved: Int = 0,
    val cloudCallsMade: Int = 0,
    val visualAnnotation: VisualAnnotation? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val handoffReason: String? = null,
    val liveTranscript: String = "",
    val lastAnswer: String = ""
)

@Serializable
data class LlmActionPayload(
    val thought: String = "",
    val action: String = "done",
    val som_id: Int? = null,
    val target_text: String? = null,
    val x: Int? = null,
    val y: Int? = null,
    val x1: Int? = null,
    val y1: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val duration_ms: Int? = null,
    val zoom_in: Boolean? = null,
    val spread: Int? = null,
    val text: String? = null,
    val submit: Boolean? = null,
    val append: Boolean? = null,
    val clear_only: Boolean? = null,
    val direction: String? = null,
    val amount: String? = null,
    val repeat: Int? = null,
    val max_scrolls: Int? = null,
    val tap_when_found: Boolean? = null,
    val pane: String? = null,
    val intent_kind: String? = null,
    val query: String? = null,
    val message: String? = null,
    val expected_text: String? = null,
    val key: String? = null,
    val control: String? = null,
    val value: Int? = null,
    val minutes: Int? = null,
    val stream: String? = null,
    val app_name: String? = null,
    val package_name: String? = null,
    val instruction: String? = null,
    val answer: String? = null,
    val sensitive: Boolean? = null,
    val remember_fact: RememberFactPayload? = null,
    val save_skill: SaveSkillPayload? = null,
    val learn_playbook: String? = null
)

@Serializable
data class SaveSkillPayload(
    val name: String = "",
    val steps: String = "",
    val trigger_phrases: String = ""
)

@Serializable
data class RememberFactPayload(
    val key: String = "",
    val value: String = ""
)
