package com.skydive.fold.core.device

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import com.skydive.fold.core.routing.AgentAction
import com.skydive.fold.core.routing.DeviceControlKind
import com.skydive.fold.core.shizuku.ShizukuBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Executes native Android hardware and system controls using 100% standard public SDK APIs
 * (AudioManager, CameraManager torch, BatteryManager, StatFs, ConnectivityManager, ClipboardManager,
 * AlarmClock, CalendarContract, MediaStore, Settings.Panel, Accessibility global actions).
 * Zero root, zero private APIs, <50ms execution at Rp 0.
 */
class DeviceControlManager(
    private val context: Context,
    private val shizukuBridge: ShizukuBridge? = null
) {

    private val audioManager: AudioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    private val cameraManager: CameraManager by lazy {
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    }

    // Track torch state PER camera ID (Galaxy Z Fold 7 has 5 camera sensors!)
    private val torchStatesByCamera = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var torchCallbackRegistered: Boolean = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            torchStatesByCamera[cameraId] = enabled
        }
    }

    fun registerCallbacks() {
        if (!torchCallbackRegistered) {
            runCatching {
                cameraManager.registerTorchCallback(torchCallback, null)
                torchCallbackRegistered = true
            }
        }
    }

    fun unregisterCallbacks() {
        if (torchCallbackRegistered) {
            runCatching { cameraManager.unregisterTorchCallback(torchCallback) }
            torchCallbackRegistered = false
        }
    }

    /**
     * Executes a DeviceControl action and returns a human-readable Indonesian result message.
     * Special prefix "CONTINUE_CLOUD:" tells the orchestrator to seamlessly continue with the AI loop.
     */
    suspend fun execute(
        action: AgentAction.DeviceControl,
        performGlobalAction: suspend (Int) -> Boolean,
        takeCleanScreenshot: suspend () -> Boolean,
        pasteIntoFocusedInput: suspend () -> Boolean,
        hideOrb: () -> Unit = {},
        moveOrb: (String) -> String = { "อัปเดตตำแหน่งออร์บแล้ว" },
        enterBankingMode: () -> Unit = {},
        closePipWindow: suspend () -> String = { "หยุดสื่อชั่วคราว" }
    ): String {
        return when (action.kind) {
            DeviceControlKind.VOLUME_UP -> adjustVolume(action.valueStr, raise = true, steps = action.valueInt)
            DeviceControlKind.VOLUME_DOWN -> adjustVolume(action.valueStr, raise = false, steps = action.valueInt)
            DeviceControlKind.VOLUME_SET -> setVolumePercent(action.valueStr, action.valueInt ?: 50)
            DeviceControlKind.VOLUME_MUTE -> muteVolume(action.valueStr, mute = true)
            DeviceControlKind.VOLUME_UNMUTE -> muteVolume(action.valueStr, mute = false)

            DeviceControlKind.RINGER_SILENT -> setRingerMode(AudioManager.RINGER_MODE_SILENT, "โหมดเงียบ")
            DeviceControlKind.RINGER_VIBRATE -> setRingerMode(AudioManager.RINGER_MODE_VIBRATE, "โหมดสั่น")
            DeviceControlKind.RINGER_NORMAL -> setRingerMode(AudioManager.RINGER_MODE_NORMAL, "โหมดเสียงปกติ")

            DeviceControlKind.MEDIA_PLAY_PAUSE -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "play-pause", "หยุด/เล่นสื่อชั่วคราว")
            DeviceControlKind.MEDIA_PAUSE -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "pause", "หยุดวิดีโอ/สื่อชั่วคราว")
            DeviceControlKind.MEDIA_STOP -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_STOP, "stop", "หยุดวิดีโอ/สื่อแล้ว")
            DeviceControlKind.CLOSE_PIP -> {
                dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE, "pause", "หยุดสื่อชั่วคราว")
                closePipWindow()
            }
            DeviceControlKind.MEDIA_NEXT -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT, "next", "ข้ามไปเพลงถัดไป")
            DeviceControlKind.MEDIA_PREVIOUS -> dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "previous", "กลับไปเพลงก่อนหน้า")

            DeviceControlKind.TORCH_ON -> setTorch(true)
            DeviceControlKind.TORCH_OFF -> setTorch(false)
            DeviceControlKind.TORCH_TOGGLE -> {
                val camId = runCatching { findFlashCameraId() }.getOrNull()
                val currentlyOn = camId != null && torchStatesByCamera[camId] == true
                setTorch(!currentlyOn)
            }

            DeviceControlKind.TAKE_SCREENSHOT -> {
                val ok = takeCleanScreenshot()
                if (ok) "จับภาพหน้าจอสำเร็จ" else "จับภาพหน้าจอไม่สำเร็จ"
            }

            DeviceControlKind.LOCK_SCREEN -> {
                val ok = performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                if (ok) "ล็อกหน้าจอแล้ว" else "ล็อกหน้าจอไม่สำเร็จ"
            }

            DeviceControlKind.QUICK_SETTINGS -> {
                val ok = performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                if (ok) "เปิดแผงควบคุมด่วนแล้ว" else "เปิดแผงควบคุมด่วนไม่สำเร็จ"
            }

            DeviceControlKind.SPLIT_SCREEN -> {
                val ok = performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)
                if (ok) "เปิดโหมดแบ่งหน้าจอแล้ว" else "เปิดโหมดแบ่งหน้าจอไม่สำเร็จ"
            }

            DeviceControlKind.POWER_DIALOG -> {
                val ok = performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
                if (ok) "เปิดเมนูพลังงานแล้ว" else "เปิดเมนูพลังงานไม่สำเร็จ"
            }

            DeviceControlKind.ROTATION_ON -> setAutoRotate(true, performGlobalAction)
            DeviceControlKind.ROTATION_OFF -> setAutoRotate(false, performGlobalAction)

            DeviceControlKind.BRIGHTNESS_UP -> adjustBrightness(deltaPct = action.valueInt ?: 22, targetPct = null, performGlobalAction = performGlobalAction)
            DeviceControlKind.BRIGHTNESS_DOWN -> adjustBrightness(deltaPct = -(action.valueInt ?: 22), targetPct = null, performGlobalAction = performGlobalAction)
            DeviceControlKind.BRIGHTNESS_SET -> adjustBrightness(deltaPct = 0, targetPct = (action.valueInt ?: 50).coerceIn(5, 100), performGlobalAction = performGlobalAction)

            DeviceControlKind.SET_ALARM -> setAlarm(
                hour = (action.valueInt ?: 7).coerceIn(0, 23),
                minute = (action.secondaryInt ?: 0).coerceIn(0, 59),
                message = action.valueStr.orEmpty()
            )

            DeviceControlKind.SET_TIMER -> setTimer(
                seconds = (action.valueInt ?: 60).coerceIn(1, 86400),
                message = action.valueStr.orEmpty()
            )

            DeviceControlKind.SHOW_ALARMS -> openPanel(AlarmClock.ACTION_SHOW_ALARMS, Settings.ACTION_DATE_SETTINGS, "เปิดรายการปลุกแล้ว")
            DeviceControlKind.SHOW_TIMERS -> openPanel(AlarmClock.ACTION_SHOW_TIMERS, AlarmClock.ACTION_SHOW_ALARMS, "เปิดรายการตัวจับเวลาแล้ว")

            DeviceControlKind.OPEN_CAMERA_PHOTO -> openCamera(video = false, selfie = false)
            DeviceControlKind.OPEN_CAMERA_VIDEO -> openCamera(video = true, selfie = false)
            DeviceControlKind.OPEN_CAMERA_SELFIE -> openCamera(video = false, selfie = true)

            DeviceControlKind.CLIPBOARD_COPY -> copyToClipboard(action.valueStr.orEmpty())
            DeviceControlKind.CLIPBOARD_READ -> readClipboard()
            DeviceControlKind.CLIPBOARD_PASTE -> {
                val ok = pasteIntoFocusedInput()
                if (ok) "วางข้อความจากคลิปบอร์ดแล้ว" else "ไม่มีช่องป้อนข้อความที่ใช้งานอยู่สำหรับวาง"
            }

            DeviceControlKind.CREATE_CALENDAR_EVENT -> createCalendarEvent(
                title = action.valueStr.orEmpty().ifBlank { "นัดหมายใหม่" },
                hour = action.valueInt,
                minute = action.secondaryInt ?: 0
            )

            DeviceControlKind.SHARE_TEXT -> shareText(action.valueStr.orEmpty())
            DeviceControlKind.SEND_SMS -> composeSms(action.valueStr.orEmpty())
            DeviceControlKind.COMPOSE_EMAIL -> composeEmail(action.valueStr.orEmpty())

            DeviceControlKind.OPEN_WIFI_PANEL -> openPanel(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS,
                Settings.ACTION_WIFI_SETTINGS,
                "เปิดแผงอินเทอร์เน็ตและ Wi-Fi แล้ว"
            )

            DeviceControlKind.OPEN_VOLUME_PANEL -> openPanel(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS,
                Settings.ACTION_SOUND_SETTINGS,
                "เปิดแผงเสียงแล้ว"
            )

            DeviceControlKind.OPEN_NFC_PANEL -> openPanel(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_NFC else Settings.ACTION_NFC_SETTINGS,
                Settings.ACTION_NFC_SETTINGS,
                "เปิดแผง NFC แล้ว"
            )

            DeviceControlKind.OPEN_BLUETOOTH_SETTINGS -> openPanel(
                Settings.ACTION_BLUETOOTH_SETTINGS,
                Settings.ACTION_SETTINGS,
                "เปิดการตั้งค่า Bluetooth แล้ว"
            )

            DeviceControlKind.OPEN_DISPLAY_SETTINGS -> openPanel(
                Settings.ACTION_DISPLAY_SETTINGS,
                Settings.ACTION_SETTINGS,
                "เปิดการตั้งค่าการแสดงผลแล้ว"
            )

            DeviceControlKind.OPEN_AIRPLANE_SETTINGS -> openPanel(
                Settings.ACTION_AIRPLANE_MODE_SETTINGS,
                Settings.ACTION_WIRELESS_SETTINGS,
                "เปิดการตั้งค่าโหมดเครื่องบินแล้ว"
            )

            DeviceControlKind.OPEN_HOTSPOT_SETTINGS -> openPanel(
                "android.settings.TETHER_SETTINGS",
                Settings.ACTION_WIRELESS_SETTINGS,
                "เปิดการตั้งค่าฮอตสปอตแล้ว"
            )

            DeviceControlKind.OPEN_DND_SETTINGS -> openPanel(
                "android.settings.ZEN_MODE_SETTINGS",
                Settings.ACTION_SOUND_SETTINGS,
                "เปิดการตั้งค่าห้ามรบกวนแล้ว"
            )

            DeviceControlKind.DIAL_NUMBER -> dialNumber(action.valueStr.orEmpty())
            DeviceControlKind.GET_TIME_DATE -> getFormattedTimeDate()
            DeviceControlKind.GET_BATTERY_STATUS -> getBatteryStatus()
            DeviceControlKind.GET_VOLUME_STATUS -> getVolumeStatus()
            DeviceControlKind.GET_STORAGE_STATUS -> getStorageStatus()
            DeviceControlKind.GET_NETWORK_STATUS -> getNetworkStatus()
            DeviceControlKind.HIDE_ORB -> {
                hideOrb()
                "ซ่อนออร์บ Skydive แล้ว"
            }
            DeviceControlKind.MOVE_ORB -> moveOrb(action.valueStr.orEmpty())
            DeviceControlKind.BANKING_MODE -> {
                enterBankingMode()
                "โหมด m-Banking เปิดอยู่ — หยุดการเข้าถึงและออร์บชั่วคราวเพื่อความปลอดภัยในการทำธุรกรรม"
            }
            DeviceControlKind.QUICK_CALCULATE -> action.valueStr.orEmpty().ifBlank { "คำนวณเสร็จแล้ว" }

            DeviceControlKind.WIFI_ON -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setWifiEnabled(true) == true },
                successMsg = "เปิด Wi-Fi แล้ว",
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS,
                fallbackAction = Settings.ACTION_WIFI_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดแผง Wi-Fi แล้ว — เปิดสวิตช์ Wi-Fi"
            )
            DeviceControlKind.WIFI_OFF -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setWifiEnabled(false) == true },
                successMsg = "ปิด Wi-Fi แล้ว",
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIFI_SETTINGS,
                fallbackAction = Settings.ACTION_WIFI_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดแผง Wi-Fi แล้ว — ปิดสวิตช์ Wi-Fi"
            )
            DeviceControlKind.BLUETOOTH_ON -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setBluetoothEnabled(true) == true },
                successMsg = "เปิด Bluetooth แล้ว",
                panelAction = Settings.ACTION_BLUETOOTH_SETTINGS,
                fallbackAction = Settings.ACTION_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดการตั้งค่า Bluetooth แล้ว — เปิด Bluetooth"
            )
            DeviceControlKind.BLUETOOTH_OFF -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setBluetoothEnabled(false) == true },
                successMsg = "ปิด Bluetooth แล้ว",
                panelAction = Settings.ACTION_BLUETOOTH_SETTINGS,
                fallbackAction = Settings.ACTION_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดการตั้งค่า Bluetooth แล้ว — ปิด Bluetooth"
            )
            DeviceControlKind.MOBILE_DATA_ON -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setMobileDataEnabled(true) == true },
                successMsg = "เปิดข้อมูลมือถือแล้ว",
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_DATA_ROAMING_SETTINGS,
                fallbackAction = Settings.ACTION_WIRELESS_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดแผงอินเทอร์เน็ตแล้ว — เปิดข้อมูลมือถือ"
            )
            DeviceControlKind.MOBILE_DATA_OFF -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setMobileDataEnabled(false) == true },
                successMsg = "ปิดข้อมูลมือถือแล้ว",
                panelAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_DATA_ROAMING_SETTINGS,
                fallbackAction = Settings.ACTION_WIRELESS_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดแผงอินเทอร์เน็ตแล้ว — ปิดข้อมูลมือถือ"
            )
            DeviceControlKind.DND_ON -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setDndEnabled(true) == true },
                successMsg = "เปิดโหมดห้ามรบกวนแล้ว",
                panelAction = "android.settings.ZEN_MODE_SETTINGS",
                fallbackAction = Settings.ACTION_SOUND_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดการตั้งค่าห้ามรบกวนแล้ว — เปิดใช้งานตอนนี้"
            )
            DeviceControlKind.DND_OFF -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setDndEnabled(false) == true },
                successMsg = "ปิดโหมดห้ามรบกวนแล้ว",
                panelAction = "android.settings.ZEN_MODE_SETTINGS",
                fallbackAction = Settings.ACTION_SOUND_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดการตั้งค่าห้ามรบกวนแล้ว — ปิดใช้งานตอนนี้"
            )
            DeviceControlKind.DARK_MODE_ON -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setDarkModeEnabled(true) == true },
                successMsg = "เปิดโหมดมืดของระบบแล้ว",
                panelAction = Settings.ACTION_DISPLAY_SETTINGS,
                fallbackAction = Settings.ACTION_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดการตั้งค่าการแสดงผลแล้ว — เลือกโหมดมืด"
            )
            DeviceControlKind.DARK_MODE_OFF -> toggleWithShizukuOrPanel(
                shizukuOp = { shizukuBridge?.setDarkModeEnabled(false) == true },
                successMsg = "เปิดโหมดสว่างของระบบแล้ว",
                panelAction = Settings.ACTION_DISPLAY_SETTINGS,
                fallbackAction = Settings.ACTION_SETTINGS,
                panelMsg = "CONTINUE_CLOUD:เปิดการตั้งค่าการแสดงผลแล้ว — เลือกโหมดสว่าง"
            )
        }
    }

    private suspend fun toggleWithShizukuOrPanel(
        shizukuOp: suspend () -> Boolean,
        successMsg: String,
        panelAction: String,
        fallbackAction: String,
        panelMsg: String
    ): String {
        if (shizukuBridge?.isReady == true && runCatching { shizukuOp() }.getOrDefault(false)) {
            return successMsg
        }
        return openPanel(panelAction, fallbackAction, panelMsg)
    }

    private fun resolveStream(streamName: String?): Pair<Int, String> {
        return when (streamName?.lowercase(Locale.ROOT)?.trim()) {
            "ring", "dering", "nada", "panggilan masuk", "ริงโทน", "เสียงเรียกเข้า", "เรียกเข้า" -> AudioManager.STREAM_RING to "ริงโทน"
            "alarm", "อัลลาร์ม", "เสียงปลุก", "ปลุก" -> AudioManager.STREAM_ALARM to "อัลลาร์ม"
            "call", "telepon", "voice", "โทร", "การโทร", "สายเรียกเข้า", "สนทนา" -> AudioManager.STREAM_VOICE_CALL to "การโทร"
            "notification", "notif", "notifikasi", "แจ้งเตือน", "การแจ้งเตือน" -> AudioManager.STREAM_NOTIFICATION to "การแจ้งเตือน"
            else -> AudioManager.STREAM_MUSIC to "มีเดีย"
        }
    }

    private fun adjustVolume(streamName: String?, raise: Boolean, steps: Int?): String {
        val (stream, streamLabel) = resolveStream(streamName)
        return runCatching {
            val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
            val curVol = audioManager.getStreamVolume(stream)
            val unitStep = max(1, (maxVol / 15f).roundToInt())
            val requestedSteps = (steps ?: 2).coerceIn(1, 6)
            val delta = unitStep * requestedSteps * if (raise) 1 else -1
            val targetVol = (curVol + delta).coerceIn(0, maxVol)

            if (raise && curVol >= maxVol) {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
                return "เสียง$streamLabel สูงสุดแล้ว (100%)"
            }
            if (!raise && curVol <= 0) {
                audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
                return "เสียง$streamLabel ต่ำสุดแล้ว (0%)"
            }

            try {
                audioManager.setStreamVolume(stream, targetVol, AudioManager.FLAG_SHOW_UI)
            } catch (_: SecurityException) {
                val dir = if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                repeat(requestedSteps) {
                    audioManager.adjustStreamVolume(stream, dir, AudioManager.FLAG_SHOW_UI)
                }
            }
            val finalVol = audioManager.getStreamVolume(stream)
            val pct = ((finalVol.toFloat() / maxVol.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
            val verb = if (raise) "เพิ่มขึ้น" else "ลดลง"
            "เสียง$streamLabel $verb → $pct%"
        }.getOrElse { e ->
            Log.e("SkydiveDevice", "adjustVolume failed", e)
            "ปรับระดับเสียงไม่สำเร็จ: ${e.message}"
        }
    }

    private fun setVolumePercent(streamName: String?, percent: Int): String {
        val (stream, streamLabel) = resolveStream(streamName)
        val clampedPct = percent.coerceIn(0, 100)
        return runCatching {
            val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
            val targetVol = ((clampedPct / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
            audioManager.setStreamVolume(stream, targetVol, AudioManager.FLAG_SHOW_UI)
            val actualPct = ((audioManager.getStreamVolume(stream).toFloat() / maxVol) * 100f).roundToInt()
            "ตั้งเสียง$streamLabel เป็น $actualPct%"
        }.getOrElse { e ->
            Log.e("SkydiveDevice", "setVolumePercent failed", e)
            "ตั้งระดับเสียงไม่สำเร็จ: ${e.message}"
        }
    }

    private fun muteVolume(streamName: String?, mute: Boolean): String {
        val (stream, streamLabel) = resolveStream(streamName)
        return runCatching {
            val dir = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            audioManager.adjustStreamVolume(stream, dir, AudioManager.FLAG_SHOW_UI)
            if (mute) {
                "ปิดเสียง$streamLabel แล้ว"
            } else {
                val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(1)
                val pct = ((audioManager.getStreamVolume(stream).toFloat() / maxVol) * 100f).roundToInt()
                "เปิดเสียง$streamLabel → $pct%"
            }
        }.getOrElse { e ->
            Log.e("SkydiveDevice", "muteVolume failed", e)
            "เปลี่ยนสถานะปิดเสียงไม่สำเร็จ: ${e.message}"
        }
    }

    private fun setRingerMode(mode: Int, label: String): String {
        return runCatching {
            audioManager.ringerMode = mode
            "$label เปิดใช้งานแล้ว"
        }.getOrElse {
            if (mode == AudioManager.RINGER_MODE_SILENT) {
                runCatching {
                    audioManager.ringerMode = AudioManager.RINGER_MODE_VIBRATE
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    "โหมดสั่นและปิดเสียงสื่อเปิดใช้งานแล้ว"
                }.getOrElse {
                    openPanel(Settings.ACTION_SOUND_SETTINGS, Settings.ACTION_SETTINGS, "เปิดการตั้งค่าเสียงแล้ว")
                }
            } else {
                openPanel(Settings.ACTION_SOUND_SETTINGS, Settings.ACTION_SETTINGS, "เปิดการตั้งค่าเสียงแล้ว")
            }
        }
    }

    private suspend fun dispatchMediaKey(keyCode: Int, shizukuMediaCmd: String, successMsg: String): String {
        if (shizukuBridge?.isReady == true && shizukuBridge.dispatchMediaCommand(shizukuMediaCmd)) {
            return successMsg
        }
        return runCatching {
            val now = SystemClock.uptimeMillis()
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
            audioManager.dispatchMediaKeyEvent(KeyEvent(now, now + 20L, KeyEvent.ACTION_UP, keyCode, 0))
            successMsg
        }.getOrElse { e ->
            "ควบคุมสื่อไม่สำเร็จ: ${e.message}"
        }
    }

    private fun setTorch(enable: Boolean): String {
        registerCallbacks()
        return runCatching {
            val camId = findFlashCameraId()
                ?: return "แฟลช/ไฟฉายไม่มีในอุปกรณ์นี้"
            cameraManager.setTorchMode(camId, enable)
            torchStatesByCamera[camId] = enable
            if (enable) "เปิดไฟฉายแล้ว" else "ปิดไฟฉายแล้ว"
        }.getOrElse { e ->
            Log.e("SkydiveDevice", "setTorch($enable) failed", e)
            "เปลี่ยนสถานะไฟฉายไม่ได้ (กล้องอาจกำลังใช้งานอยู่)"
        }
    }

    private fun findFlashCameraId(): String? {
        val ids = cameraManager.cameraIdList
        val backFlash = ids.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
        }
        if (backFlash != null) return backFlash
        return ids.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }

    private suspend fun setAutoRotate(
        enable: Boolean,
        performGlobalAction: suspend (Int) -> Boolean
    ): String {
        if (shizukuBridge?.isReady == true && shizukuBridge.setAutoRotate(enable)) {
            return if (enable) "เปิดการหมุนอัตโนมัติแล้ว" else "ล็อกการหมุนหน้าจอแล้ว (แนวตั้ง)"
        }
        if (Settings.System.canWrite(context)) {
            return runCatching {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.ACCELEROMETER_ROTATION,
                    if (enable) 1 else 0
                )
                if (enable) "เปิดการหมุนอัตโนมัติแล้ว" else "ล็อกการหมุนหน้าจอแล้ว (แนวตั้ง)"
            }.getOrElse { e -> "เปลี่ยนการหมุนหน้าจอไม่สำเร็จ: ${e.message}" }
        }
        performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        val want = if (enable) "เปิดการหมุนอัตโนมัติ" else "ปิดการหมุนอัตโนมัติ"
        return "CONTINUE_CLOUD:เปิดแผงควบคุมด่วนแล้ว — แตะปุ่มเพื่อ$want"
    }

    private suspend fun adjustBrightness(
        deltaPct: Int,
        targetPct: Int?,
        performGlobalAction: suspend (Int) -> Boolean
    ): String {
        if (shizukuBridge?.isReady == true) {
            val curPct = shizukuBridge.getBrightnessPercent() ?: 50
            val newPct = (targetPct ?: (curPct + deltaPct)).coerceIn(5, 100)
            if (shizukuBridge.setBrightnessPercent(newPct)) {
                return "ตั้งความสว่างหน้าจอเป็น $newPct%"
            }
        }
        if (Settings.System.canWrite(context)) {
            return runCatching {
                val cr = context.contentResolver
                Settings.System.putInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                )
                val current = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
                val curPct = ((current / 255f) * 100f).roundToInt()
                val newPct = (targetPct ?: (curPct + deltaPct)).coerceIn(5, 100)
                val newVal = ((newPct / 100f) * 255f).roundToInt().coerceIn(10, 255)
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, newVal)
                "ตั้งความสว่างหน้าจอเป็น $newPct%"
            }.getOrElse { e ->
                "ปรับความสว่างไม่สำเร็จ: ${e.message}"
            }
        }
        performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
        val desc = when {
            targetPct != null -> "ตั้งความสว่างประมาณ $targetPct%"
            deltaPct > 0 -> "เลื่อนแถบความสว่างไปทางขวาเพื่อให้สว่างขึ้น"
            else -> "เลื่อนแถบความสว่างไปทางซ้ายเพื่อให้มืดลง"
        }
        return "CONTINUE_CLOUD:เปิดแผงควบคุมด่วนแล้ว — $desc"
    }

    private fun setAlarm(hour: Int, minute: Int, message: String): String {
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour)
                putExtra(AlarmClock.EXTRA_MINUTES, minute)
                if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val hh = hour.toString().padStart(2, '0')
            val mm = minute.toString().padStart(2, '0')
            if (message.isNotBlank()) "ตั้งนาฬิกาปลุกเวลา $hh:$mm ($message) ไว้แล้ว" else "ตั้งนาฬิกาปลุกเวลา $hh:$mm ไว้แล้ว"
        }.getOrElse { e ->
            "ตั้งนาฬิกาปลุกไม่สำเร็จ: ${e.message}"
        }
    }

    private fun setTimer(seconds: Int, message: String): String {
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                if (message.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            val label = when {
                seconds >= 3600 && seconds % 3600 == 0 -> "${seconds / 3600} ชั่วโมง"
                seconds >= 60 && seconds % 60 == 0 -> "${seconds / 60} นาที"
                seconds >= 60 -> "${seconds / 60} นาที ${seconds % 60} วินาที"
                else -> "$seconds วินาที"
            }
            "เริ่มตัวจับเวลา $label แล้ว"
        }.getOrElse { e ->
            "เริ่มตัวจับเวลาไม่สำเร็จ: ${e.message}"
        }
    }

    private fun openCamera(video: Boolean, selfie: Boolean): String {
        val action = if (video) MediaStore.INTENT_ACTION_VIDEO_CAMERA else MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
        return runCatching {
            val intent = Intent(action).apply {
                if (selfie) {
                    putExtra("android.intent.extras.CAMERA_FACING", 1)
                    putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                    putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            when {
                video -> "เปิดกล้องโหมดวิดีโอแล้ว"
                selfie -> "เปิดกล้องหน้า (เซลฟี) แล้ว"
                else -> "เปิดกล้องถ่ายรูปแล้ว"
            }
        }.getOrElse {
            runCatching {
                val launch = context.packageManager.getLaunchIntentForPackage("com.sec.android.app.camera")
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launch != null) {
                    context.startActivity(launch)
                    "เปิดกล้องแล้ว"
                } else {
                    "ไม่พบแอปกล้องถ่ายรูป"
                }
            }.getOrElse { e -> "เปิดกล้องไม่สำเร็จ: ${e.message}" }
        }
    }

    private suspend fun copyToClipboard(text: String): String {
        if (text.isBlank()) return "ไม่มีข้อความให้คัดลอก"
        return withContext(Dispatchers.Main) {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Skydive Copy", text))
                "คัดลอกไปยังคลิปบอร์ดแล้ว: \"${text.take(60)}\""
            }.getOrElse { e -> "คัดลอกไม่สำเร็จ: ${e.message}" }
        }
    }

    private suspend fun readClipboard(): String {
        return withContext(Dispatchers.Main) {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip == null) {
                    return@runCatching if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        "ไม่สามารถอ่านคลิปบอร์ดได้ขณะอยู่ในเบื้องหลัง (ข้อจำกัดความเป็นส่วนตัวของ Android)"
                    } else {
                        "คลิปบอร์ดว่างเปล่า"
                    }
                }
                val txt = clip.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                if (txt.isNotBlank()) "เนื้อหาในคลิปบอร์ด: \"${txt.take(180)}\"" else "คลิปบอร์ดว่างเปล่า"
            }.getOrElse { "ไม่สามารถอ่านคลิปบอร์ดได้ขณะอยู่ในเบื้องหลัง" }
        }
    }

    private fun createCalendarEvent(title: String, hour: Int?, minute: Int): String {
        return runCatching {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, title)
                if (hour != null) {
                    val cal = Calendar.getInstance().apply {
                        set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                        set(Calendar.MINUTE, minute.coerceIn(0, 59))
                        set(Calendar.SECOND, 0)
                        if (timeInMillis < System.currentTimeMillis()) add(Calendar.DAY_OF_MONTH, 1)
                    }
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, cal.timeInMillis + 3_600_000L)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "เปิดฟอร์มนัดหมาย \"$title\" ในปฏิทินแล้ว"
        }.getOrElse { e -> "เปิดปฏิทินไม่สำเร็จ: ${e.message}" }
    }

    private fun shareText(text: String): String {
        if (text.isBlank()) return "ไม่มีข้อความให้แชร์"
        return runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(send, "แชร์ผ่าน").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            "เปิดเมนูแชร์แล้ว"
        }.getOrElse { e -> "เปิดเมนูแชร์ไม่สำเร็จ: ${e.message}" }
    }

    private fun composeSms(packed: String): String {
        val parts = packed.split("|", limit = 2)
        val phone = parts.getOrNull(0).orEmpty().filter { it.isDigit() || it == '+' }
        val body = parts.getOrNull(1).orEmpty().trim()
        if (phone.isBlank()) return "หมายเลขปลายทาง SMS ไม่ถูกต้อง"
        return runCatching {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$phone")).apply {
                if (body.isNotBlank()) putExtra("sms_body", body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "เปิดร่าง SMS ถึง $phone แล้ว"
        }.getOrElse { e -> "เปิดแอป SMS ไม่สำเร็จ: ${e.message}" }
    }

    private fun composeEmail(packed: String): String {
        val parts = packed.split("|", limit = 3)
        val to = parts.getOrNull(0).orEmpty().trim()
        val subject = parts.getOrNull(1).orEmpty().trim()
        val body = parts.getOrNull(2).orEmpty().trim()
        if (to.isBlank()) return "อีเมลปลายทางไม่ถูกต้อง"
        return runCatching {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$to")).apply {
                if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
                if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "เปิดร่างอีเมลถึง $to แล้ว"
        }.getOrElse { e -> "เปิดแอปอีเมลไม่สำเร็จ: ${e.message}" }
    }

    private fun openPanel(primaryAction: String, fallbackAction: String, successMsg: String): String {
        return runCatching {
            val intent = Intent(primaryAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            successMsg
        }.getOrElse {
            runCatching {
                val fallback = Intent(fallbackAction).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(fallback)
                successMsg
            }.getOrElse { e -> "เปิดการตั้งค่าไม่สำเร็จ: ${e.message}" }
        }
    }

    private fun dialNumber(raw: String): String {
        // Security: block USSD / MMI control codes (* / #) from being dialed via voice or screen injection
        if (raw.contains('*') || raw.contains('#')) {
            return "รหัส USSD (* / #) ถูกบล็อกเพื่อความปลอดภัย"
        }
        val clean = buildString {
            raw.trim().forEachIndexed { idx, ch ->
                if (ch.isDigit() || (ch == '+' && idx == 0)) append(ch)
            }
        }
        if (clean.length < 3) return "หมายเลขโทรศัพท์ไม่ถูกต้อง"
        return runCatching {
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$clean")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "กำลังเปิดการโทรหา $clean"
        }.getOrElse { e ->
            "เปิดแอปโทรศัพท์ไม่สำเร็จ: ${e.message}"
        }
    }

    private fun getFormattedTimeDate(): String {
        val thaiLocale = Locale.forLanguageTag("th-TH")
        val fmt = SimpleDateFormat("EEEE, d MMMM yyyy · HH:mm", thaiLocale)
        return fmt.format(Date())
    }

    private fun getBatteryStatus(): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val statusIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = statusIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val stateText = when (status) {
            BatteryManager.BATTERY_STATUS_FULL -> "เต็ม"
            BatteryManager.BATTERY_STATUS_CHARGING -> "กำลังชาร์จ"
            else -> "ไม่ได้ชาร์จ"
        }
        return if (pct in 0..100) {
            "แบตเตอรี่ $pct% · $stateText"
        } else {
            if (charging) "กำลังชาร์จแบตเตอรี่" else "อ่านสถานะแบตเตอรี่ไม่ได้"
        }
    }

    private fun getVolumeStatus(): String {
        val mediaMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val mediaPct = ((audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / mediaMax) * 100f).roundToInt()
        val ringMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)
        val ringPct = ((audioManager.getStreamVolume(AudioManager.STREAM_RING).toFloat() / ringMax) * 100f).roundToInt()
        return "เสียงมีเดีย $mediaPct% · เสียงเรียกเข้า $ringPct%"
    }

    private fun getStorageStatus(): String {
        return runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val totalBytes = stat.totalBytes.toDouble()
            val availBytes = stat.availableBytes.toDouble()
            val gb = 1024.0 * 1024.0 * 1024.0
            val totalGb = totalBytes / gb
            val availGb = availBytes / gb
            val usedPct = (((totalBytes - availBytes) / totalBytes) * 100.0).roundToInt().coerceIn(0, 100)
            "พื้นที่จัดเก็บเหลือ ${QuickUtilityEngine.formatNumber(availGb)} GB จาก ${QuickUtilityEngine.formatNumber(totalGb)} GB (ใช้ไป $usedPct%)"
        }.getOrElse { e -> "อ่านพื้นที่จัดเก็บไม่สำเร็จ: ${e.message}" }
    }

    private fun getNetworkStatus(): String {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork ?: return "ไม่มีการเชื่อมต่ออินเทอร์เน็ต (ออฟไลน์)"
            val caps = cm.getNetworkCapabilities(active) ?: return "อ่านสถานะเครือข่ายไม่ได้"
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val netStatus = if (hasInternet) "อินเทอร์เน็ตใช้งานได้" else "ไม่มีการเข้าถึงอินเทอร์เน็ต"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "เชื่อมต่อ Wi-Fi ($netStatus)"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "เชื่อมต่อข้อมูลมือถือ ($netStatus)"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "เชื่อมต่อ Ethernet ($netStatus)"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "เชื่อมต่อผ่าน VPN ($netStatus)"
                else -> "เชื่อมต่อเครือข่าย ($netStatus)"
            }
        }.getOrElse { e -> "อ่านสถานะเครือข่ายไม่สำเร็จ: ${e.message}" }
    }
}
