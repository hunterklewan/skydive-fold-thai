package com.skydive.fold.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.DecelerateInterpolator
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.skydive.fold.MainActivity
import com.skydive.fold.MediaProjectionPermissionActivity
import com.skydive.fold.R
import com.skydive.fold.SkydiveApp
import com.skydive.fold.core.device.AccessibilityShortcutHelper
import com.skydive.fold.core.device.BankingAppDetector
import com.skydive.fold.core.device.DeviceControlManager
import com.skydive.fold.core.fold.OrbPositionPlanner
import com.skydive.fold.core.fold.PixelRect
import com.skydive.fold.core.live.LiveConnectionStatus
import com.skydive.fold.core.live.LiveSessionState
import com.skydive.fold.core.llm.SkydiveHttpClient
import com.skydive.fold.core.perception.NodeRect
import com.skydive.fold.core.perception.RawAccessibilityElement
import com.skydive.fold.core.perception.ScreenSnapshot
import com.skydive.fold.core.perception.SetOfMarkRenderer
import com.skydive.fold.core.perception.UiNode
import com.skydive.fold.core.perception.UiTreePruner
import com.skydive.fold.core.routing.AgentAction
import com.skydive.fold.core.routing.AgentPhase
import com.skydive.fold.core.routing.AgentUiState
import com.skydive.fold.core.routing.DeepIntentKind
import com.skydive.fold.core.routing.DeviceExecutorBridge
import com.skydive.fold.core.routing.LiveTargetLockOn
import com.skydive.fold.core.routing.SwipeDirection
import com.skydive.fold.core.routing.SystemKeyAction
import com.skydive.fold.ui.overlay.OverlayCaptionAndDrawerHud
import com.skydive.fold.ui.overlay.OverlayOrbOnly
import com.skydive.fold.ui.overlay.VisualAnnotationOverlay
import com.skydive.fold.ui.theme.SkydiveFoldTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Unified Skydive Accessibility Engine (Android 11-16 / One UI 8):
 * - ZERO MediaProjection popup & ZERO screen-sharing notification icon (uses official
 *   AccessibilityService.takeScreenshot() automatically in the background!)
 * - ZERO Foreground Service / AlertWindow notification clutter (hosts the minimalist Skydive orb
 *   directly as TYPE_ACCESSIBILITY_OVERLAY on a proper visual WindowContext!)
 * - Proper Android 16 DisplayManager + WindowContext handling (no getDisplay() crash!)
 * - Hardware Volume Down instant kill-switch while active.
 */
class SkydiveAccessibilityService :
    AccessibilityService(),
    DeviceExecutorBridge,
    LifecycleOwner,
    SavedStateRegistryOwner,
    ViewModelStoreOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    private var lastForegroundPackage: String = ""
    @Volatile
    private var lastScreenshotTimestampMs: Long = 0L
    private var cachedScreenshotTriple: Triple<String?, Boolean, String>? = null
    private val screenshotMutex = Mutex()
    private var cachedInstalledAppsHint: String? = null

    private var overlayWindowContext: Context? = null
    private var overlayWindowManager: WindowManager? = null
    private var annotationView: ComposeView? = null
    private var orbView: ComposeView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var captionView: ComposeView? = null
    private var captionParams: WindowManager.LayoutParams? = null
    private val showQuickDrawerFlow = MutableStateFlow(false)
    @Volatile
    private var desiredCaptionTouchable: Boolean = false
    @Volatile
    private var desiredCaptionFocusable: Boolean = false
    @Volatile
    private var isTouchPassThroughActive: Boolean = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val screenshotExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SkydiveScreenshot").apply { isDaemon = true }
    }
    private var overlayWatchJob: Job? = null
    private var annotationDetachJob: Job? = null
    private var captionDetachJob: Job? = null
    private var orbMoveAnimator: ValueAnimator? = null
    private var userPinnedOrb: Boolean = false
    @Volatile
    private var orbHiddenForBankingApp: Boolean = false
    private var lastDisplayConfigKey: Triple<Int, Int, Int> = Triple(0, 0, 0)
    @Volatile
    private var lastVolumeDownTapAtMs: Long = 0L
    private val autoDodgeRunnable = Runnable { evaluateOrbAutoDodge() }
    private var lastMediaProjectionApproveAtMs: Long = 0L
    private var mediaProjectionApproveAttempts: Int = 0
    private val autoApproveMediaProjectionRunnable = Runnable { tryAutoApproveMediaProjectionConsent() }

    private val deviceControls: DeviceControlManager by lazy {
        DeviceControlManager(applicationContext, SkydiveApp.instance.shizukuBridge)
    }

    override fun onCreate() {
        super.onCreate()
        savedStateController.performAttach()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        initVisualWindowContext()
        refreshDisplayMetrics()
        deviceControls.registerCallbacks()
        SkydiveApp.instance.orchestrator.attachBridge(this)
        SkydiveApp.instance.liveEngine.apply {
            attachBridge(this@SkydiveAccessibilityService)
            onGlidingCursorAction = { action, snap ->
                SkydiveApp.instance.orchestrator.showGlidingAnnotation(action, snap)
            }
            onClearGlidingCursor = {
                SkydiveApp.instance.orchestrator.clearVisualAnnotation()
            }
            onSyncOrchestratorPhase = { phase, headline, detail ->
                SkydiveApp.instance.orchestrator.syncLiveStatus(phase, headline, detail)
            }
            onStopClassicAgent = {
                SkydiveApp.instance.orchestrator.stop("")
            }
        }

        SkydiveApp.instance.mediaProjectionEngine.setOverlayExclusionBoundsProvider {
            computeLiveOverlayExclusionRectsNorm()
        }
        // Dismiss any lingering "Mode m-Banking" reminder notification now that Accessibility is back ON!
        cancelBankingModeNotification()
        orbHiddenForBankingApp = false
        SkydiveApp.instance.shizukuBridge.isBankingPrivacyActive = false
        SkydiveApp.instance.shizukuBridge.refreshAndAutoBind()
        AccessibilityShortcutHelper.requestTilesRefresh(applicationContext)

        // Automatically show the minimalist Skydive orb as soon as Accessibility connects!
        showOrbOverlay()
        if (SkydiveApp.instance.configStore.config.value.enableWakeWord &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                applicationContext,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            WakeWordForegroundService.start(applicationContext)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detachOrbOverlayImmediate()
        _isConnected.value = false
        instance = null
        SkydiveApp.instance.liveEngine.stopSession("Service unbound")
        SkydiveApp.instance.liveEngine.attachBridge(null)
        SkydiveApp.instance.orchestrator.attachBridge(null)
        SkydiveApp.instance.mediaProjectionEngine.setOverlayExclusionBoundsProvider(null)
        WakeWordForegroundService.stop(applicationContext)
        SkydiveLiveForegroundService.stop(applicationContext)
        AccessibilityShortcutHelper.requestTilesRefresh(applicationContext)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        deviceControls.unregisterCallbacks()
        detachOrbOverlayImmediate()
        _isConnected.value = false
        instance = null
        SkydiveApp.instance.liveEngine.stopSession("Service destroyed")
        SkydiveApp.instance.liveEngine.attachBridge(null)
        SkydiveApp.instance.orchestrator.attachBridge(null)
        SkydiveApp.instance.voiceController.stopHandsFree()
        SkydiveApp.instance.voiceController.stopSpeaking()
        WakeWordForegroundService.stop(applicationContext)
        SkydiveLiveForegroundService.stop(applicationContext)
        runCatching { screenshotExecutor.shutdownNow() }
        serviceScope.cancel()
        store.clear()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        cachedScreenshotTriple = null
        cachedInstalledAppsHint = null
        SkydiveHttpClient.evictIdleConnections()
        mainExecutor.execute {
            // Keep the always-on cursor overlay attached; only trim the transient caption HUD.
            if (!isCaptionNeededNow()) {
                detachCaptionView()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshDisplayMetrics()
        val g = SkydiveApp.instance.foldDisplayManager.geometry.value
        val nextKey = Triple(g.widthPx, g.heightPx, g.densityDpi)
        // Only re-dock & resize Orb when display geometry/DPI actually changes (Cover <-> Main fold or rotation),
        // NOT when dark mode or soft keyboard toggles!
        if (nextKey != lastDisplayConfigKey) {
            lastDisplayConfigKey = nextKey
            SkydiveApp.instance.mediaProjectionEngine.onDisplayGeometryChanged(
                g.widthPx,
                g.heightPx,
                g.densityDpi
            )
            val newOrbPx = getOrbSizePx()
            orbParams?.let { lp ->
                val v = orbView
                if (v != null && (lp.width != newOrbPx || lp.height != newOrbPx)) {
                    lp.width = newOrbPx
                    lp.height = newOrbPx
                    runCatching { overlayWindowManager?.updateViewLayout(v, lp) }
                }
            }
            userPinnedOrb = false
            uiHandler.removeCallbacks(autoDodgeRunnable)
            uiHandler.postDelayed(autoDodgeRunnable, 240L)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString().orEmpty()
        // While our zero-UI MediaProjection trampoline waits for Android's screen-capture consent
        // dialog, automatically tap its positive button using this AccessibilityService.
        if (MediaProjectionPermissionActivity.isAwaitingConsent.value &&
            (pkg == "android" || pkg == "com.android.systemui" || pkg == packageName)
        ) {
            scheduleAutoApproveMediaProjectionConsent()
        }
        if (pkg.isNotBlank() && pkg != packageName) {
            val type = event?.eventType ?: 0
            val isTransientSystemUi = pkg == "com.android.systemui" ||
                pkg == "android" ||
                pkg == "com.google.android.gms" ||
                pkg.contains("honeyboard", ignoreCase = true) ||
                pkg.contains("inputmethod", ignoreCase = true) ||
                pkg.contains("biometrics", ignoreCase = true) ||
                pkg.contains("authfw", ignoreCase = true) ||
                pkg.contains("samsungpass", ignoreCase = true) ||
                pkg.contains("credentialmanager", ignoreCase = true)

            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && !isTransientSystemUi) {
                if (BankingAppDetector.isBankingOrWalletApp(pkg)) {
                    SkydiveApp.instance.shizukuBridge.isBankingPrivacyActive = true
                    SkydiveApp.instance.mediaProjectionEngine.setPausedForPrivacy(true)
                    // Respect banking privacy & anti-overlay security: pause Live/mic/WakeWord & hide Orb automatically!
                    if (SkydiveApp.instance.liveEngine.state.value.isActive) {
                        SkydiveApp.instance.liveEngine.stopSession("โหมดความเป็นส่วนตัว m-Banking")
                    }
                    SkydiveApp.instance.voiceController.stopHandsFree()
                    WakeWordForegroundService.stop(applicationContext)
                    val phase = SkydiveApp.instance.orchestrator.uiState.value.phase
                    if (phase == AgentPhase.THINKING || phase == AgentPhase.ACTING) {
                        SkydiveApp.instance.orchestrator.stop("พักการทำงานเมื่อเปิดแอปธนาคาร")
                    }
                    if (orbView != null && !orbHiddenForBankingApp) {
                        orbHiddenForBankingApp = true
                        Log.d("SkydivePrivacy", "Banking/Wallet app detected ($pkg) -> auto-hiding Orb overlay")
                        detachOrbOverlay()
                    }
                    lastForegroundPackage = pkg
                    return
                } else if (orbHiddenForBankingApp) {
                    orbHiddenForBankingApp = false
                    SkydiveApp.instance.shizukuBridge.isBankingPrivacyActive = false
                    SkydiveApp.instance.mediaProjectionEngine.setPausedForPrivacy(false)
                    Log.d("SkydivePrivacy", "Left banking app -> restoring Skydive Orb ($pkg)")
                    showOrbOverlay()
                } else {
                    SkydiveApp.instance.shizukuBridge.isBankingPrivacyActive = false
                    SkydiveApp.instance.mediaProjectionEngine.setPausedForPrivacy(false)
                }
            }

            lastForegroundPackage = pkg
            if (!orbHiddenForBankingApp && (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            ) {
                scheduleOrbAutoDodgeCheck()
            }
        }
    }

    private fun scheduleAutoApproveMediaProjectionConsent() {
        if (!MediaProjectionPermissionActivity.isAwaitingConsent.value) return
        uiHandler.removeCallbacks(autoApproveMediaProjectionRunnable)
        uiHandler.postDelayed(autoApproveMediaProjectionRunnable, 140L)
    }

    private fun tryAutoApproveMediaProjectionConsent() {
        if (!MediaProjectionPermissionActivity.isAwaitingConsent.value) {
            mediaProjectionApproveAttempts = 0
            return
        }
        if (SkydiveApp.instance.shizukuBridge.isBankingPrivacyActive) return
        if (mediaProjectionApproveAttempts >= 16) return
        mediaProjectionApproveAttempts++
        val now = System.currentTimeMillis()
        if (now - lastMediaProjectionApproveAtMs in 0L..450L) return
        val roots = ArrayList<AccessibilityNodeInfo>()
        runCatching {
            rootInActiveWindow?.let { roots.add(it) }
            windows?.forEach { window -> window.root?.let { roots.add(it) } }
        }
        val counter = intArrayOf(0)
        for (root in roots) {
            val rootPkg = root.packageName?.toString().orEmpty()
            if (rootPkg != "android" && rootPkg != "com.android.systemui") continue
            if (findAndClickMediaProjectionApprove(root, 0, counter)) {
                lastMediaProjectionApproveAtMs = now
                Log.i("SkydiveConsent", "Auto-approved MediaProjection screen-capture consent dialog")
                return
            }
        }
        // Dialog contents may still be rendering; retry briefly on content-update events.
        if (MediaProjectionPermissionActivity.isAwaitingConsent.value &&
            mediaProjectionApproveAttempts < 16
        ) {
            uiHandler.postDelayed(autoApproveMediaProjectionRunnable, 220L)
        }
    }

    private fun findAndClickMediaProjectionApprove(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray
    ): Boolean {
        if (depth > 30 || counter[0] > 260) return false
        counter[0]++
        if (isMediaProjectionPositiveButton(node)) {
            if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                return true
            }
        } else if (!node.isClickable) {
            // Handle Button containers whose clickable parent holds the label in a TextView child.
            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val labels = listOf(rawText, rawDesc).filter { it.isNotEmpty() }
            if (labels.isNotEmpty() && labels.any { looksLikePositiveConsentLabel(it) }) {
                val parent = runCatching { node.parent }.getOrNull()
                if (parent != null && parent.isClickable) {
                    val parentClass = parent.className?.toString().orEmpty()
                    val parentId = parent.viewIdResourceName.orEmpty().lowercase()
                    if (parentClass.contains("Button", ignoreCase = true) ||
                        isPositiveConsentId(parentId)
                    ) {
                        if (runCatching {
                                parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            }.getOrDefault(false)
                        ) {
                            return true
                        }
                    }
                }
            }
        }
        val count = node.childCount.coerceAtMost(80)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            if (findAndClickMediaProjectionApprove(child, depth + 1, counter)) return true
        }
        return false
    }

    private fun isMediaProjectionPositiveButton(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        val buttonLike = node.isClickable || className.contains("Button", ignoreCase = true)
        if (!buttonLike) return false
        val labels = listOfNotNull(node.text, node.contentDescription)
            .map { it.toString().trim() }
            .filter { it.isNotEmpty() }
        val id = node.viewIdResourceName.orEmpty().lowercase()
        if (labels.any { looksLikeNegativeConsentLabel(it) }) return false
        if (labels.any { looksLikePositiveConsentLabel(it) }) return true
        // Label may be on a non-clickable child; only use the well-known positive id fallbacks.
        return isPositiveConsentId(id) && labels.isEmpty()
    }

    private fun looksLikeNegativeConsentLabel(label: String): Boolean {
        val t = label.lowercase()
        val negative = listOf(
            "cancel", "deny", "don't allow", "do not allow", "not now", "stop",
            "ยกเลิก", "ปฏิเสธ", "ไม่อนุญาต", "ไม่ตอนนี้", "ปิด", "หยุด"
        )
        return negative.any { t.contains(it) }
    }

    private fun looksLikePositiveConsentLabel(label: String): Boolean {
        val t = label.lowercase()
        val positive = listOf(
            "start now", "start recording", "start casting", "begin now",
            "allow", "continue", "confirm",
            "เริ่มเลย", "เริ่มบันทึก", "เริ่มแคสต์", "เริ่มการ", "เริ่มแชร์",
            "อนุญาต", "ดำเนินการต่อ", "ตกลง", "ยืนยัน"
        )
        return positive.any { t.contains(it) }
    }

    private fun isPositiveConsentId(id: String): Boolean {
        if (id.isBlank()) return false
        return id.endsWith("/button1") || id.endsWith(":id/button1") ||
            id.contains("start_now") || id.contains("start_button") ||
            id.contains("positive") || id.contains("confirm_button") ||
            id.contains("allow_button")
    }

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.repeatCount == 0) {
            val liveEngine = SkydiveApp.instance.liveEngine
            // 1-click Volume Down cancels an active 3s confirmation pill immediately
            if (liveEngine.hasPendingConfirmation()) {
                liveEngine.resolveLiveConfirmation(false)
                return true
            }
            // For running tasks, require 2x quick Volume Down (<=550ms) so 1-click lowers speaker volume normally!
            val now = System.currentTimeMillis()
            val isDoubleVolumeDown = (now - lastVolumeDownTapAtMs) in 40L..550L
            lastVolumeDownTapAtMs = now
            if (!isDoubleVolumeDown) {
                return super.onKeyEvent(event)
            }
            lastVolumeDownTapAtMs = 0L
            val liveStatus = liveEngine.state.value.status
            if (liveStatus == LiveConnectionStatus.ACTING) {
                liveEngine.stopSession("หยุดการทำงานแล้ว (กดปุ่มลดเสียง 2 ครั้ง)")
                return true
            }
            val phase = SkydiveApp.instance.orchestrator.uiState.value.phase
            if (!SkydiveApp.instance.liveEngine.state.value.isActive &&
                (phase == AgentPhase.THINKING ||
                    phase == AgentPhase.ACTING ||
                    phase == AgentPhase.AWAITING_CONFIRMATION)
            ) {
                SkydiveApp.instance.orchestrator.stop("หยุดแล้ว (กดปุ่มลดเสียง 2 ครั้ง)")
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    /**
     * Android 16-compliant visual context creation via DisplayManager (avoids getDisplay() crash).
     */
    private fun initVisualWindowContext() {
        runCatching {
            val dm = getSystemService(DisplayManager::class.java)
            val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val ctx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && defaultDisplay != null) {
                createDisplayContext(defaultDisplay)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
            } else if (defaultDisplay != null) {
                createDisplayContext(defaultDisplay)
            } else {
                this
            }
            overlayWindowContext = ctx
            overlayWindowManager = ctx.getSystemService(WindowManager::class.java)
        }
    }

    private fun refreshDisplayMetrics() {
        // Refresh display metrics from LIVE display rotation (handles Portrait <-> Landscape game rotations
        // even if AccessibilityService.onConfigurationChanged hasn't fired yet!)
        runCatching {
            val ctx = overlayWindowContext ?: this
            val wm = overlayWindowManager ?: ctx.getSystemService(WindowManager::class.java)
            val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.maximumWindowMetrics.bounds
            } else {
                val dm = resources.displayMetrics
                Rect(0, 0, dm.widthPixels, dm.heightPixels)
            }
            val dpi = ctx.resources.configuration.densityDpi
                .takeIf { it > 0 } ?: resources.displayMetrics.densityDpi
            SkydiveApp.instance.foldDisplayManager.updateMetrics(
                widthPx = bounds.width(),
                heightPx = bounds.height(),
                densityDpi = dpi
            )
            // Keep MediaProjection VirtualDisplay orientation strictly synchronized with live display!
            SkydiveApp.instance.mediaProjectionEngine.onDisplayGeometryChanged(
                bounds.width(),
                bounds.height(),
                dpi
            )
        }
    }

    // =========================================================================
    // TYPE_ACCESSIBILITY_OVERLAY Management (ZERO Notification Icon!)
    // =========================================================================

    fun showOrbOverlay() {
        mainExecutor.execute {
            if (orbView != null) {
                _isOverlayVisible.value = true
                return@execute
            }
            if (overlayWindowManager == null) initVisualWindowContext()
            val wm = overlayWindowManager ?: return@execute
            val ctx = overlayWindowContext ?: this

            if (lifecycleRegistry.currentState == Lifecycle.State.CREATED ||
                lifecycleRegistry.currentState == Lifecycle.State.INITIALIZED
            ) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }

            // 1. FIXED 64dp Skydive Floating Orb — Top-Center default, ZERO text inside this window ->
            // 100% locked position (NEVER shifts when captions appear!) + smart auto-dodge away from buttons!
            // (annotationView & captionView are attached LAZILY only when active -> saves ~18MB EGL RAM while idle!)
            val orbPx = getOrbSizePx()
            val edgePx = dpToPx(14)
            val topSafeY = getTopSafeOrbY()
            val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
            val startSlot = OrbPositionPlanner.candidateSlots(
                screenW = geom.widthPx,
                screenH = geom.heightPx,
                orbSizePx = orbPx,
                topSafeY = topSafeY,
                edgeMarginPx = edgePx
            ).first()
            userPinnedOrb = false

            val lp = WindowManager.LayoutParams(
                orbPx,
                orbPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = startSlot.x
                y = startSlot.y
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fitInsetsTypes = 0
                }
            }
            orbParams = lp
            lastDisplayConfigKey = Triple(geom.widthPx, geom.heightPx, geom.densityDpi)

            val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.coerceAtLeast(dpToPx(6))
            val touchSlopSq = (touchSlop * touchSlop).toFloat()
            val view = ComposeView(ctx).apply {
                setViewTreeLifecycleOwner(this@SkydiveAccessibilityService)
                setViewTreeSavedStateRegistryOwner(this@SkydiveAccessibilityService)
                setViewTreeViewModelStoreOwner(this@SkydiveAccessibilityService)

                // Unified native 120Hz raw-screen touch controller for Tap, 420ms Long-Press, and 1:1 Drag.
                // Completely eliminates Compose pointerInput tap-vs-drag contention AND WindowManager drag jitter!
                var downRawX = 0f
                var downRawY = 0f
                var startWinX = 0
                var startWinY = 0
                var isDragging = false
                var longPressFired = false
                val longPressRunnable = Runnable {
                    if (!isDragging) {
                        longPressFired = true
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        showQuickDrawerFlow.value = !showQuickDrawerFlow.value
                    }
                }
                setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            orbMoveAnimator?.cancel()
                            downRawX = ev.rawX
                            downRawY = ev.rawY
                            startWinX = orbParams?.x ?: 0
                            startWinY = orbParams?.y ?: 0
                            isDragging = false
                            longPressFired = false
                            uiHandler.removeCallbacks(longPressRunnable)
                            uiHandler.postDelayed(longPressRunnable, 420L)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (longPressFired) return@setOnTouchListener true
                            val dx = ev.rawX - downRawX
                            val dy = ev.rawY - downRawY
                            if (!isDragging && (dx * dx + dy * dy) >= touchSlopSq) {
                                isDragging = true
                                userPinnedOrb = true
                                uiHandler.removeCallbacks(longPressRunnable)
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            if (isDragging) {
                                orbParams?.let { params ->
                                    val curOrbPx = getOrbSizePx()
                                    val g = SkydiveApp.instance.foldDisplayManager.geometry.value
                                    val nextX = (startWinX + dx.toInt())
                                        .coerceIn(0, (g.widthPx - curOrbPx).coerceAtLeast(0))
                                    val nextY = (startWinY + dy.toInt())
                                        .coerceIn(dpToPx(8), (g.heightPx - curOrbPx - dpToPx(8)).coerceAtLeast(dpToPx(8)))
                                    if (params.x != nextX || params.y != nextY) {
                                        params.x = nextX
                                        params.y = nextY
                                        runCatching { wm.updateViewLayout(v, params) }
                                    }
                                }
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            uiHandler.removeCallbacks(longPressRunnable)
                            if (isDragging) {
                                orbParams?.let { params ->
                                    val curOrbPx = getOrbSizePx()
                                    val g = SkydiveApp.instance.foldDisplayManager.geometry.value
                                    val safeTop = getTopSafeOrbY()
                                    if (OrbPositionPlanner.isNearTopCenter(params.x, params.y, g.widthPx, curOrbPx, safeTop)) {
                                        userPinnedOrb = false
                                        evaluateOrbAutoDodge()
                                    }
                                }
                            } else if (!longPressFired) {
                                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                handleOrbPrimaryTap()
                            }
                            isDragging = false
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            uiHandler.removeCallbacks(longPressRunnable)
                            isDragging = false
                            true
                        }
                        else -> false
                    }
                }
                setContent {
                    SkydiveFoldTheme {
                        OverlayOrbOnly()
                    }
                }
            }
            orbView = view
            runCatching { wm.addView(view, lp) }

            _isOverlayVisible.value = true
            startLazyOverlayWatchers()
            scheduleOrbAutoDodgeCheck(delayMs = 260L)
        }
    }

    private fun startLazyOverlayWatchers() {
        overlayWatchJob?.cancel()
        annotationDetachJob?.cancel()
        annotationDetachJob = null
        // Joyride-style cursor: the full-screen cursor overlay stays attached for the entire
        // lifetime of the floating Orb (never auto-detached while idle) so the pointer is ALWAYS visible.
        ensureAnnotationViewAttached()
        overlayWatchJob = serviceScope.launch {
            // Watcher 2: Lazily attach compact HUD / Quick Drawer ONLY when Live, caption, confirmation, or drawer is active!
            launch {
                combine(
                    showQuickDrawerFlow,
                    SkydiveApp.instance.liveEngine.state,
                    SkydiveApp.instance.orchestrator.uiState
                ) { drawer, live, ui ->
                    computeNeedsCaptionWindow(drawer, live, ui)
                }.distinctUntilChanged().collect { needsCap ->
                    if (!_isOverlayVisible.value) return@collect
                    if (needsCap) {
                        captionDetachJob?.cancel()
                        ensureCaptionViewAttached()
                    } else {
                        captionDetachJob?.cancel()
                        captionDetachJob = launch {
                            delay(360L)
                            if (!isCaptionNeededNow()) {
                                detachCaptionView()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun computeNeedsCaptionWindow(
        drawerOpen: Boolean,
        live: LiveSessionState,
        ui: AgentUiState
    ): Boolean {
        return drawerOpen ||
            live.pendingConfirmation != null ||
            ui.phase == AgentPhase.AWAITING_CONFIRMATION ||
            ui.phase == AgentPhase.SECURE_HANDOFF ||
            live.isActive ||
            (live.status == LiveConnectionStatus.ERROR && live.errorMessage.isNotBlank()) ||
            (!live.isActive && (
                ui.liveTranscript.isNotBlank() ||
                    ui.phase == AgentPhase.THINKING ||
                    ui.phase == AgentPhase.ACTING ||
                    ui.phase == AgentPhase.DONE ||
                    ui.phase == AgentPhase.GUIDING ||
                    ui.phase == AgentPhase.ERROR
                ))
    }

    private fun isCaptionNeededNow(): Boolean {
        return computeNeedsCaptionWindow(
            drawerOpen = showQuickDrawerFlow.value,
            live = SkydiveApp.instance.liveEngine.state.value,
            ui = SkydiveApp.instance.orchestrator.uiState.value
        )
    }

    private fun ensureAnnotationViewAttached() {
        if (annotationView != null || !_isOverlayVisible.value) return
        val wm = overlayWindowManager ?: return
        val ctx = overlayWindowContext ?: this
        val annParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }
        val annView = ComposeView(ctx).apply {
            setFitsSystemWindows(false)
            setViewTreeLifecycleOwner(this@SkydiveAccessibilityService)
            setViewTreeSavedStateRegistryOwner(this@SkydiveAccessibilityService)
            setViewTreeViewModelStoreOwner(this@SkydiveAccessibilityService)
            setContent {
                SkydiveFoldTheme {
                    VisualAnnotationOverlay()
                }
            }
        }
        runCatching {
            wm.addView(annView, annParams)
            annotationView = annView
            Log.d("SkydiveCursor", "Attached warm full-screen VisualAnnotationOverlay")
        }.onFailure { err ->
            Log.e("SkydiveCursor", "Failed to attach VisualAnnotationOverlay: ${err.message}", err)
        }
    }

    private fun detachAnnotationView() {
        val wm = overlayWindowManager
        annotationView?.let { v ->
            runCatching { v.disposeComposition() }
            runCatching { wm?.removeViewImmediate(v) }
        }
        annotationView = null
    }

    private fun ensureCaptionViewAttached() {
        if (captionView != null || !_isOverlayVisible.value) return
        val wm = overlayWindowManager ?: return
        val ctx = overlayWindowContext ?: this
        val capLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        captionParams = capLp

        val capView = ComposeView(ctx).apply {
            setViewTreeLifecycleOwner(this@SkydiveAccessibilityService)
            setViewTreeSavedStateRegistryOwner(this@SkydiveAccessibilityService)
            setViewTreeViewModelStoreOwner(this@SkydiveAccessibilityService)
            // Tap anywhere outside Quick Drawer dismisses it cleanly!
            setOnTouchListener { _, ev ->
                if (ev.action == android.view.MotionEvent.ACTION_OUTSIDE && showQuickDrawerFlow.value) {
                    showQuickDrawerFlow.value = false
                }
                false
            }
            setContent {
                SkydiveFoldTheme {
                    OverlayCaptionAndDrawerHud(
                        showQuickDrawerFlow = showQuickDrawerFlow,
                        onDismissQuickDrawer = { showQuickDrawerFlow.value = false },
                        onHudWindowModeChanged = { touchable, focusable ->
                            desiredCaptionTouchable = touchable
                            desiredCaptionFocusable = focusable
                            applyCaptionWindowLayout()
                        },
                        onHideOrb = {
                            orbHiddenForBankingApp = false
                            detachOrbOverlay()
                        },
                        onEnterBankingMode = { enterBankingSafeMode() }
                    )
                }
            }
        }
        captionView = capView
        runCatching { wm.addView(capView, capLp) }
    }

    private fun applyCaptionWindowLayout() {
        val wm = overlayWindowManager ?: return
        val v = captionView ?: return
        val params = captionParams ?: return
        val effectiveTouchable = !isTouchPassThroughActive && desiredCaptionTouchable
        val effectiveFocusable = !isTouchPassThroughActive && desiredCaptionFocusable
        val newFlags = when {
            effectiveFocusable -> WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            effectiveTouchable -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            else -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        // Anchor sleek Live pill & Quick Drawer cleanly near top-center so the screen center stays 100% clear!
        val keepCenterUnobstructed = effectiveFocusable ||
            SkydiveApp.instance.liveEngine.state.value.isActive ||
            SkydiveApp.instance.orchestrator.uiState.value.phase in setOf(AgentPhase.THINKING, AgentPhase.ACTING)
        val newGravity = if (keepCenterUnobstructed) (Gravity.TOP or Gravity.CENTER_HORIZONTAL) else Gravity.CENTER
        val newY = if (keepCenterUnobstructed) (getTopSafeOrbY() + getOrbSizePx() + dpToPx(8)) else 0
        if (params.flags != newFlags || params.gravity != newGravity || params.y != newY) {
            params.flags = newFlags
            params.gravity = newGravity
            params.y = newY
            runCatching { wm.updateViewLayout(v, params) }
        }
    }

    /**
     * Returns normalized (0..1000) bounding boxes of Sky's own floating UI overlays (Orb, Caption HUD pill,
     * and active Gliding Cursor) so MediaProjection's 12x12 motion detector NEVER mistakes our own UI
     * animations for external user/app screen changes!
     */
    private fun computeLiveOverlayExclusionRectsNorm(): List<NodeRect> {
        val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
        val sw = geom.widthPx.coerceAtLeast(1)
        val sh = geom.heightPx.coerceAtLeast(1)
        val out = ArrayList<NodeRect>(3)

        orbView?.takeIf { it.isShown && it.width > 0 && it.height > 0 }?.let { v ->
            val loc = IntArray(2)
            runCatching {
                v.getLocationOnScreen(loc)
                out.add(
                    NodeRect(
                        left = ((loc[0] * 1000) / sw).coerceIn(0, 1000),
                        top = ((loc[1] * 1000) / sh).coerceIn(0, 1000),
                        right = (((loc[0] + v.width) * 1000) / sw).coerceIn(0, 1000),
                        bottom = (((loc[1] + v.height) * 1000) / sh).coerceIn(0, 1000)
                    )
                )
            }
        }
        captionView?.takeIf { it.isShown && it.width > 0 && it.height > 0 }?.let { v ->
            val loc = IntArray(2)
            runCatching {
                v.getLocationOnScreen(loc)
                out.add(
                    NodeRect(
                        left = ((loc[0] * 1000) / sw).coerceIn(0, 1000),
                        top = ((loc[1] * 1000) / sh).coerceIn(0, 1000),
                        right = (((loc[0] + v.width) * 1000) / sw).coerceIn(0, 1000),
                        bottom = (((loc[1] + v.height) * 1000) / sh).coerceIn(0, 1000)
                    )
                )
            }
        }
        SkydiveApp.instance.orchestrator.uiState.value.visualAnnotation?.tapPointNorm?.let { (cx, cy) ->
            out.add(
                NodeRect(
                    left = (cx - 48).coerceIn(0, 1000),
                    top = (cy - 48).coerceIn(0, 1000),
                    right = (cx + 48).coerceIn(0, 1000),
                    bottom = (cy + 48).coerceIn(0, 1000)
                )
            )
        }
        return out
    }

    private fun detachCaptionView() {
        val wm = overlayWindowManager
        captionView?.let { v ->
            runCatching { v.disposeComposition() }
            runCatching { wm?.removeViewImmediate(v) }
        }
        captionView = null
        captionParams = null
        desiredCaptionTouchable = false
        desiredCaptionFocusable = false
    }

    fun detachOrbOverlay() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            detachOrbOverlayImmediate()
        } else {
            mainExecutor.execute { detachOrbOverlayImmediate() }
        }
    }

    private fun handleOrbPrimaryTap() {
        val app = SkydiveApp.instance
        val liveEngine = app.liveEngine
        val orchestrator = app.orchestrator
        val voice = app.voiceController

        val liveStatus = liveEngine.state.value.status
        val isLiveActive = liveStatus != LiveConnectionStatus.DISCONNECTED && liveStatus != LiveConnectionStatus.ERROR
        val agentPhase = orchestrator.uiState.value.phase
        val isWorking = agentPhase == AgentPhase.THINKING || agentPhase == AgentPhase.ACTING

        when {
            isLiveActive && liveEngine.isAiCurrentlySpeaking() -> {
                // 1-Tap Instant Barge-In: silence Sky immediately & keep Live listening!
                liveEngine.bargeInNow("ถูกขัดจังหวะด้วยการแตะ Orb")
            }
            isLiveActive -> {
                liveEngine.stopSession("ปิดเซสชัน Live แล้ว")
            }
            isWorking -> {
                orchestrator.stop("")
            }
            voice.handsFreeEnabled.value -> {
                voice.stopHandsFree()
                orchestrator.clearTransientMessage()
            }
            else -> {
                // Direct 1-tap Skydive Live launch from ANY app via BAL-exempt AccessibilityService context!
                voice.stopHandsFree()
                liveEngine.toggleLiveSession(launcherContext = this)
            }
        }
    }

    fun moveOrbToPosition(hint: String): String {
        val g = SkydiveApp.instance.foldDisplayManager.geometry.value
        val orbPx = getOrbSizePx()
        val edgePx = dpToPx(14)
        val topY = getTopSafeOrbY()
        val midY = ((g.heightPx - orbPx) / 2).coerceAtLeast(topY)
        val botY = (g.heightPx - orbPx - dpToPx(96)).coerceAtLeast(topY)
        val leftX = edgePx
        val centerX = ((g.widthPx - orbPx) / 2).coerceAtLeast(edgePx)
        val rightX = (g.widthPx - orbPx - edgePx).coerceAtLeast(edgePx)

        val h = hint.lowercase()
        val wantsLeft = h.contains("ซ้าย") || h.contains("left")
        val wantsRight = h.contains("ขวา") || h.contains("right")
        val wantsBottom = h.contains("ล่าง") || h.contains("ด้านล่าง") || h.contains("bottom")
        val wantsTop = h.contains("บน") || h.contains("ด้านบน") || h.contains("top")
        val wantsCenter = h.contains("กลาง") || h.contains("center") || h.contains("reset")

        val targetX = when {
            wantsLeft -> leftX
            wantsRight -> rightX
            wantsCenter -> centerX
            else -> rightX
        }
        val targetY = when {
            wantsBottom -> botY
            wantsTop -> topY
            wantsCenter && !wantsLeft && !wantsRight -> topY
            else -> midY
        }
        userPinnedOrb = !(wantsCenter && wantsTop && !wantsLeft && !wantsRight)
        mainExecutor.execute {
            animateOrbTo(targetX, targetY)
        }
        return "ย้าย Orb แล้ว"
    }

    /**
     * Official 1-tap / voice "Mode m-Banking" (Android public SDK disableSelf()):
     * - Cleanly stops Live, Classic, Hands-Free, Wake Word, and detaches Orb.
     * - Posts a 1-tap notification to open Accessibility Settings once banking is finished.
     * - Officially disables Skydive's AccessibilityService via disableSelf() so even the strictest
     *   Indonesian m-Banking apps (Livin', BRImo, BCA/myBCA, BNI wondr, BSI) open cleanly & safely!
     */
    fun enterBankingSafeMode() {
        mainExecutor.execute {
            Log.d("SkydivePrivacy", "Entering safe Mode m-Banking -> pausing all services & calling disableSelf()")
            orbHiddenForBankingApp = false
            SkydiveApp.instance.shizukuBridge.isBankingPrivacyActive = true
            SkydiveApp.instance.shizukuBridge.unbindQuietly()
            SkydiveApp.instance.mediaProjectionEngine.setPausedForPrivacy(true)
            SkydiveLiveForegroundService.stop(applicationContext)
            SkydiveApp.instance.liveEngine.stopSession("โหมด m-Banking ทำงานอยู่")
            SkydiveApp.instance.orchestrator.stop("โหมด m-Banking ทำงานอยู่")
            SkydiveApp.instance.voiceController.stopHandsFree()
            SkydiveApp.instance.voiceController.stopSpeaking()
            WakeWordForegroundService.stop(applicationContext)
            detachOrbOverlayImmediate()
            postBankingModeResumeNotification()
            runCatching { disableSelf() }.onFailure { err ->
                Log.w("SkydivePrivacy", "disableSelf() failed, opening Accessibility Settings: ${err.message}")
                runCatching {
                    startActivity(AccessibilityShortcutHelper.buildDirectAccessibilityIntent(this))
                }
            }
            AccessibilityShortcutHelper.requestTilesRefresh(applicationContext)
        }
    }

    private fun postBankingModeResumeNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(BANKING_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    BANKING_CHANNEL_ID,
                    "โหมด m-Banking (พักสกายน้อย)",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "ทางลัดแตะครั้งเดียวเพื่อเปิดสกายน้อยกลับมาหลังทำธุรกรรม m-Banking เสร็จ"
                    setSound(null, null)
                    enableVibration(false)
                }
                nm.createNotificationChannel(ch)
            }
            val a11yPending = PendingIntent.getActivity(
                this,
                101,
                AccessibilityShortcutHelper.buildDirectAccessibilityIntent(this),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val appPending = PendingIntent.getActivity(
                this,
                102,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val hasHwShortcut = AccessibilityShortcutHelper.isNativeShortcutConfigured(this)
            val shortText = if (hasHwShortcut) {
                "ทำธุรกรรมเสร็จแล้ว? กดปุ่มลัดกายภาพ (Power + เพิ่มเสียง) หรือแตะที่นี่"
            } else {
                "ทำธุรกรรมเสร็จแล้ว? แตะที่นี่เพื่อเปิดสกายน้อยกลับคืนทันที"
            }
            val bigText = if (hasHwShortcut) {
                "ปิดการช่วยการเข้าถึงและ Orb อย่างปลอดภัยสำหรับ m-Banking " +
                    "หลังทำธุรกรรมเสร็จ เพียงกดปุ่มลัดกายภาพของ Samsung (Power + เพิ่มเสียง) " +
                    "เพื่อเปิดสกายน้อยภายใน 0.5 วินาที — หรือแตะการแจ้งเตือนนี้"
            } else {
                "ปิดการช่วยการเข้าถึง Orb และ Wake Word อย่างสมบูรณ์เพื่อให้ m-Banking ทำงานราบรื่น " +
                    "แตะ 'เปิดสกายน้อย' หลังเสร็จสิ้น เคล็ดลับ: เปิดใช้ 'ทางลัดสกายน้อย' (Power + เพิ่มเสียง) " +
                    "เพียง 1 ครั้ง เพื่อเปิด/ปิดได้ทันทีในอนาคตโดยไม่ต้องเปิดเมนูการตั้งค่า!"
            }
            val notif = Notification.Builder(this, BANKING_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_sky_status)
                .setContentTitle("โหมด m-Banking ทำงาน (พักสกายน้อย)")
                .setContentText(shortText)
                .setStyle(Notification.BigTextStyle().bigText(bigText))
                .setContentIntent(a11yPending)
                .addAction(Notification.Action.Builder(null, "เปิดสกายน้อย", a11yPending).build())
                .addAction(Notification.Action.Builder(null, "เปิดแอป", appPending).build())
                .setAutoCancel(false)
                .build()
            nm.notify(BANKING_NOTIF_ID, notif)
        }
    }

    private fun cancelBankingModeNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(BANKING_NOTIF_ID)
        }
    }

    private fun detachOrbOverlayImmediate() {
        overlayWatchJob?.cancel()
        overlayWatchJob = null
        annotationDetachJob?.cancel()
        annotationDetachJob = null
        captionDetachJob?.cancel()
        captionDetachJob = null
        uiHandler.removeCallbacks(autoDodgeRunnable)
        orbMoveAnimator?.cancel()
        orbMoveAnimator = null
        showQuickDrawerFlow.value = false
        val wm = overlayWindowManager
        orbView?.let { v ->
            runCatching { v.disposeComposition() }
            runCatching { wm?.removeViewImmediate(v) }
        }
        detachCaptionView()
        detachAnnotationView()
        orbView = null
        orbParams = null
        _isOverlayVisible.value = false
        SkydiveApp.instance.voiceController.stopHandsFree()
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
    }

    private fun dpToPx(dp: Int): Int {
        val density = (overlayWindowContext ?: this).resources.displayMetrics.density
        return (dp * density).toInt()
    }

    private fun getOrbSizePx(): Int = dpToPx(64)

    private fun getTopSafeOrbY(): Int {
        val insetTop = runCatching {
            val wm = overlayWindowManager ?: return@runCatching 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.currentWindowMetrics.windowInsets.getInsets(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
                ).top
            } else {
                dpToPx(34)
            }
        }.getOrDefault(dpToPx(34))
        return insetTop.coerceAtLeast(dpToPx(28)) + dpToPx(6)
    }

    private fun scheduleOrbAutoDodgeCheck(delayMs: Long = 380L) {
        if (orbView == null || userPinnedOrb) return
        // Always cancel any pending callback to properly debounce rapid scroll bursts!
        uiHandler.removeCallbacks(autoDodgeRunnable)
        uiHandler.postDelayed(autoDodgeRunnable, delayMs)
    }

    private fun evaluateOrbAutoDodge() {
        if (orbView == null || orbParams == null || userPinnedOrb) return
        val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
        val orbPx = getOrbSizePx()
        val edgePx = dpToPx(14)
        val topSafeY = getTopSafeOrbY()
        val maxRelevantY = topSafeY + (orbPx * 2.5f).toInt()

        val root = findTargetAppRootWindow()
        val interactiveRects = mutableListOf<PixelRect>()
        if (root != null) {
            collectTopInteractiveRects(root, interactiveRects, maxRelevantY, depth = 0)
        }

        val best = OrbPositionPlanner.chooseBestSlot(
            screenW = geom.widthPx,
            screenH = geom.heightPx,
            orbSizePx = orbPx,
            topSafeY = topSafeY,
            edgeMarginPx = edgePx,
            rawInteractiveRects = interactiveRects
        )
        animateOrbTo(best.x, best.y)
    }

    private fun collectTopInteractiveRects(
        node: AccessibilityNodeInfo,
        out: MutableList<PixelRect>,
        maxY: Int,
        depth: Int
    ) {
        if (depth > 20 || out.size > 90) return
        if (!node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        // Prune entire subtrees that start strictly below the top orb zone!
        if (r.top >= maxY || r.bottom <= 0) return
        if (r.width() > 0 && r.height() > 0) {
            if (node.isClickable || node.isEditable || node.isCheckable) {
                out.add(PixelRect(r.left, r.top, r.right, r.bottom))
            }
        }
        val count = node.childCount.coerceAtMost(36)
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            collectTopInteractiveRects(child, out, maxY, depth + 1)
        }
    }

    private fun animateOrbTo(targetX: Int, targetY: Int) {
        val view = orbView ?: return
        val params = orbParams ?: return
        val wm = overlayWindowManager ?: return
        val startX = params.x
        val startY = params.y
        if (kotlin.math.abs(startX - targetX) <= 6 && kotlin.math.abs(startY - targetY) <= 6) return

        orbMoveAnimator?.cancel()
        orbMoveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 240L
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                params.x = (startX + (targetX - startX) * f).toInt()
                params.y = (startY + (targetY - startY) * f).toInt()
                runCatching { wm.updateViewLayout(view, params) }
            }
            start()
        }
    }

    private suspend fun dodgeOrbIfNearPoint(tapX: Float, tapY: Float) {
        val params = orbParams ?: return
        val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
        val orbPx = getOrbSizePx()
        val dodge = OrbPositionPlanner.chooseDodgeSlotForPoint(
            currentX = params.x,
            currentY = params.y,
            targetX = tapX.toInt(),
            targetY = tapY.toInt(),
            screenW = geom.widthPx,
            screenH = geom.heightPx,
            orbSizePx = orbPx,
            topSafeY = getTopSafeOrbY(),
            edgeMarginPx = dpToPx(14)
        ) ?: return
        withContext(Dispatchers.Main) {
            animateOrbTo(dodge.x, dodge.y)
        }
        delay(120L)
    }

    // =========================================================================
    // Automatic Background Smart Vision (Shizuku Turbo 0-Throttle -> A11y Fallback)
    // =========================================================================

    private suspend fun takeSilentBackgroundScreenshot(
        nodes: List<UiNode>,
        extraSensitiveRects: List<NodeRect>,
        forceFresh: Boolean,
        drawMarks: Boolean = true,
        highRes: Boolean = false,
        activePackage: String = "",
        primaryWindowId: Int = -1,
        primaryWindowBounds: Rect? = null,
        screenWidthPx: Int = 0,
        screenHeightPx: Int = 0
    ): Triple<String?, Boolean, String> = screenshotMutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withLock Triple(null, false, "")

        val isBankingPkg = BankingAppDetector.isBankingOrWalletApp(activePackage)
        val cfg = SkydiveApp.instance.configStore.config.value
        val projection = SkydiveApp.instance.mediaProjectionEngine
        val shizuku = SkydiveApp.instance.shizukuBridge
        val needsSlowFallback = !(cfg.enableMediaProjectionVision && !isBankingPkg && projection.isReadyForCapture()) &&
            !(shizuku.isReady && !isBankingPkg)
        if (needsSlowFallback && !forceFresh && drawMarks && !highRes &&
            (System.currentTimeMillis() - lastScreenshotTimestampMs) < 1050L
        ) {
            cachedScreenshotTriple?.let { return@withLock it }
        }

        val (softBitmap, failedSecure) = acquireRawScreenBitmapLocked(
            activePackage = activePackage,
            primaryWindowId = primaryWindowId,
            primaryWindowBounds = primaryWindowBounds,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx
        )
        val bitmap = softBitmap ?: return@withLock Triple(null, failedSecure, "")

        // Heavy perceptual hash, Privacy Shield redaction, SoM/grid drawing, and JPEG encoding off Main Thread!
        return@withLock withContext(Dispatchers.Default) {
            try {
                val isSecure = SetOfMarkRenderer.isLikelyFlagSecureFrame(bitmap)
                val dHash = if (isSecure) "" else SetOfMarkRenderer.computePerceptualDHash(bitmap)
                val encoded = if (isSecure) {
                    null
                } else {
                    val redact = SkydiveApp.instance.configStore.config.value.enablePrivacyRedaction
                    val shortEdge = if (highRes) {
                        SetOfMarkRenderer.AUTONOMOUS_HD_SHORT_EDGE
                    } else {
                        SetOfMarkRenderer.LIVE_STREAM_SHORT_EDGE
                    }
                    val quality = if (highRes) {
                        SetOfMarkRenderer.AUTONOMOUS_HD_JPEG_QUALITY
                    } else {
                        SetOfMarkRenderer.LIVE_JPEG_QUALITY
                    }
                    SetOfMarkRenderer.renderAnnotatedBase64(
                        source = bitmap,
                        nodes = nodes,
                        drawMarks = drawMarks,
                        redactSecrets = redact,
                        extraSensitiveRects = extraSensitiveRects,
                        targetShortEdge = shortEdge,
                        jpegQuality = quality,
                        drawCoordinateGrid = !drawMarks || nodes.size < 8
                    )
                }
                val result = Triple(encoded, isSecure, dHash)
                if (drawMarks && !highRes) {
                    cachedScreenshotTriple = result
                }
                result
            } catch (t: Throwable) {
                Log.e("SkydiveVision", "Render SoM error: ${t.message}")
                Triple(null, false, "")
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * Acquires a raw ARGB_8888 Bitmap using the fastest safe capture tier (MediaProjection <2ms ->
     * Shizuku screencap -> Android 14+ takeScreenshotOfWindow -> Accessibility takeScreenshot).
     * Must be called while holding [screenshotMutex] (or via [captureRawLiveBitmap]).
     */
    private suspend fun acquireRawScreenBitmapLocked(
        activePackage: String,
        primaryWindowId: Int,
        primaryWindowBounds: Rect?,
        screenWidthPx: Int,
        screenHeightPx: Int
    ): Pair<Bitmap?, Boolean> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null to false

        val isBankingPkg = BankingAppDetector.isBankingOrWalletApp(activePackage)
        val cfg = SkydiveApp.instance.configStore.config.value
        val projection = SkydiveApp.instance.mediaProjectionEngine
        val shizuku = SkydiveApp.instance.shizukuBridge
        val shizukuReady = shizuku.isReady && !isBankingPkg

        var softBitmap: Bitmap? = null
        var failedSecure = false

        // Path 0: MediaProjection GPU VirtualDisplay (<2ms, ZERO OS throttle, orientation-verified!)
        if (cfg.enableMediaProjectionVision && !isBankingPkg && projection.isReadyForCapture()) {
            softBitmap = projection.captureLatestBitmap(
                expectedWidthPx = screenWidthPx,
                expectedHeightPx = screenHeightPx
            )
            if (softBitmap != null) {
                lastScreenshotTimestampMs = System.currentTimeMillis()
                return softBitmap to false
            }
        }

        // Path 1: Shizuku Privileged Turbo `screencap -p` (ZERO 1-second Android A11y throttle!)
        if (shizukuReady) {
            softBitmap = shizuku.captureScreenBitmap(activePackage)
            if (softBitmap != null) {
                lastScreenshotTimestampMs = System.currentTimeMillis()
                return softBitmap to false
            }
        }

        // Path 2A (Android 14+ / API 34+ Freedive Window Capture):
        val canUseWindowOnly = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            cfg.enableWindowOnlyScreenshot &&
            primaryWindowId >= 0 &&
            (primaryWindowBounds == null ||
                (screenWidthPx > 0 && screenHeightPx > 0 &&
                    primaryWindowBounds.width() >= screenWidthPx * 0.78f &&
                    primaryWindowBounds.height() >= screenHeightPx * 0.65f))

        val elapsedSinceLast = System.currentTimeMillis() - lastScreenshotTimestampMs
        if (elapsedSinceLast < 1050L) {
            delay(1050L - elapsedSinceLast)
        }

        if (canUseWindowOnly) {
            val winDeferred = CompletableDeferred<Pair<Bitmap?, Boolean>>()
            lastScreenshotTimestampMs = System.currentTimeMillis()
            runCatching {
                takeScreenshotOfWindow(
                    primaryWindowId,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                if (hwBitmap == null) {
                                    winDeferred.complete(null to false)
                                    return
                                }
                                val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap.recycle()
                                val aligned = if (swBitmap != null &&
                                    screenWidthPx > 0 && screenHeightPx > 0 &&
                                    (swBitmap.width != screenWidthPx || swBitmap.height != screenHeightPx) &&
                                    primaryWindowBounds != null
                                ) {
                                    val full = Bitmap.createBitmap(screenWidthPx, screenHeightPx, Bitmap.Config.ARGB_8888)
                                    android.graphics.Canvas(full).apply {
                                        drawColor(android.graphics.Color.BLACK)
                                        drawBitmap(swBitmap, primaryWindowBounds.left.toFloat(), primaryWindowBounds.top.toFloat(), null)
                                    }
                                    swBitmap.recycle()
                                    full
                                } else {
                                    swBitmap
                                }
                                if (!winDeferred.complete(aligned to false)) {
                                    aligned?.recycle()
                                }
                            } catch (t: Throwable) {
                                Log.w("SkydiveVision", "takeScreenshotOfWindow copy error: ${t.message}")
                                winDeferred.complete(null to false)
                            } finally {
                                runCatching { buffer.close() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            val isSecure = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                            winDeferred.complete(null to isSecure)
                        }
                    }
                )
            }.onFailure {
                winDeferred.complete(null to false)
            }

            val winRes = withTimeoutOrNull(2200L) { winDeferred.await() } ?: (null to false)
            softBitmap = winRes.first
            failedSecure = winRes.second
        }

        // Path 2B: Pure Android AccessibilityService.takeScreenshot(DEFAULT_DISPLAY) seamless fallback!
        if (softBitmap == null && !failedSecure) {
            val elapsed = System.currentTimeMillis() - lastScreenshotTimestampMs
            if (elapsed < 1050L) {
                delay(1050L - elapsed)
            }
            val rawDeferred = CompletableDeferred<Pair<Bitmap?, Boolean>>()
            lastScreenshotTimestampMs = System.currentTimeMillis()

            runCatching {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    screenshotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                if (hwBitmap == null) {
                                    rawDeferred.complete(null to false)
                                    return
                                }
                                val copied = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap.recycle()
                                if (!rawDeferred.complete(copied to false)) {
                                    copied?.recycle()
                                }
                            } catch (t: Throwable) {
                                Log.e("SkydiveVision", "Screenshot copy error: ${t.message}")
                                rawDeferred.complete(null to false)
                            } finally {
                                runCatching { buffer.close() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w("SkydiveVision", "takeScreenshot failed code=$errorCode")
                            val isSecureWindow = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                            rawDeferred.complete(null to isSecureWindow)
                        }
                    }
                )
            }.onFailure {
                rawDeferred.complete(null to false)
            }

            val a11yRes = try {
                withTimeoutOrNull(2800L) { rawDeferred.await() } ?: run {
                    rawDeferred.cancel()
                    null to false
                }
            } catch (t: Throwable) {
                rawDeferred.cancel()
                throw t
            }
            softBitmap = a11yRes.first
            failedSecure = a11yRes.second
        }
        return softBitmap to failedSecure
    }

    override suspend fun captureRawLiveBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        refreshDisplayMetrics()
        val geometry = SkydiveApp.instance.foldDisplayManager.geometry.value
        val activePkg = lastForegroundPackage.ifBlank { "android" }
        val isBankingPkg = BankingAppDetector.isBankingOrWalletApp(activePkg)
        val cfg = SkydiveApp.instance.configStore.config.value
        val projection = SkydiveApp.instance.mediaProjectionEngine

        // Fast lock-free GPU path (<2 ms) when MediaProjection is active
        if (cfg.enableMediaProjectionVision && !isBankingPkg && projection.isReadyForCapture()) {
            projection.captureLatestBitmap(
                maxAgeMs = 15_000L,
                expectedWidthPx = geometry.widthPx,
                expectedHeightPx = geometry.heightPx
            )?.let { return it }
        }

        var singleWindowId = -1
        var singleWindowBounds: Rect? = null
        var pkgName = activePkg
        withContext(Dispatchers.Main) {
            val targetRoots = findTargetAppRootWindows()
            val pkgs = targetRoots.mapNotNull { it.packageName?.toString()?.takeIf { p -> p.isNotBlank() && p != packageName } }
            if (pkgs.isNotEmpty()) pkgName = pkgs.first()
            if (targetRoots.size == 1) {
                val singleRoot = targetRoots.first()
                singleWindowId = singleRoot.windowId
                singleWindowBounds = runCatching {
                    singleRoot.window?.let { w -> Rect().also { w.getBoundsInScreen(it) } }
                }.getOrNull()
            }
        }

        val (rawBmp, secure) = screenshotMutex.withLock {
            acquireRawScreenBitmapLocked(
                activePackage = pkgName,
                primaryWindowId = singleWindowId,
                primaryWindowBounds = singleWindowBounds,
                screenWidthPx = geometry.widthPx,
                screenHeightPx = geometry.heightPx
            )
        }
        val bmp = rawBmp ?: return null
        if (secure || SetOfMarkRenderer.isLikelyFlagSecureFrame(bmp)) {
            bmp.recycle()
            return null
        }
        return bmp
    }

    private fun getInstalledAppsHint(): String {
        cachedInstalledAppsHint?.let { return it }
        val hint = runCatching {
            val pm = packageManager
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(query, 0)
            val exactPriorityPackages = setOf(
                "com.twitter.android",
                "com.google.android.youtube",
                "com.spotify.music",
                "com.google.android.apps.youtube.music",
                "com.whatsapp",
                "com.whatsapp.w4b",
                "com.instagram.android",
                "com.instagram.barcelona",
                "com.ss.android.ugc.trill",
                "com.zhiliaoapp.musically",
                "com.android.chrome",
                "com.google.android.apps.maps",
                "com.google.android.gm",
                "com.shopee.id",
                "com.tokopedia.tkpd",
                "com.gojek.app",
                "com.grabtaxi.passenger",
                "org.telegram.messenger",
                "com.android.settings",
                "com.samsung.android.app.notes",
                "com.samsung.android.calendar",
                "com.sec.android.app.clockpackage",
                "com.sec.android.gallery3d",
                "com.sec.android.app.camera"
            )
            val priorityWords = listOf(
                "youtube", "spotify", "twitter", "whatsapp", "instagram", "tiktok",
                "chrome", "maps", "gmail", "shopee", "tokopedia", "gojek", "grab",
                "telegram", "notes", "calendar", "clock", "settings", "gallery", "camera", "music"
            )
            val entries = resolved.map { ri ->
                val label = ri.loadLabel(pm).toString().trim()
                val pkg = ri.activityInfo.packageName
                label to pkg
            }.distinctBy { it.second }
                .sortedWith(
                    compareByDescending<Pair<String, String>> { (_, pkg) -> pkg in exactPriorityPackages }
                        .thenByDescending { (label, pkg) ->
                            val l = (label + " " + pkg).lowercase()
                            priorityWords.any { l.contains(it) }
                        }
                        .thenBy { it.first.lowercase() }
                )
                .take(140)
            entries.joinToString(", ") { (label, pkg) -> "$label ($pkg)" }
        }.getOrDefault("")
        cachedInstalledAppsHint = hint
        return hint
    }

    /**
     * Collapses the Quick Settings / Notification shade cleanly after tapping our Quick Settings Tile
     * (Android 12+ official GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE, fallback BACK on API 30).
     */
    fun dismissNotificationShade() {
        mainExecutor.execute {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                }
            }
        }
    }

    override suspend fun captureSnapshot(
        includeScreenshot: Boolean,
        forceFresh: Boolean,
        drawMarks: Boolean,
        highRes: Boolean
    ): ScreenSnapshot {
        refreshDisplayMetrics()
        val geometry = SkydiveApp.instance.foldDisplayManager.geometry.value

        var keyboardOpen = false
        var singleWindowId = -1
        var singleWindowBounds: Rect? = null
        val (pkgName, visiblePkgs, rawElements) = withContext(Dispatchers.Main) {
            keyboardOpen = windows?.any {
                it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
            } == true
            val targetRoots = findTargetAppRootWindows()
            if (targetRoots.size == 1) {
                val singleRoot = targetRoots.first()
                singleWindowId = singleRoot.windowId
                singleWindowBounds = runCatching {
                    singleRoot.window?.let { w -> Rect().also { w.getBoundsInScreen(it) } }
                }.getOrNull()
            }
            val pkgs = targetRoots.mapNotNull { it.packageName?.toString()?.takeIf { p -> p.isNotBlank() && p != packageName } }
                .distinct()
            val primaryPkg = pkgs.firstOrNull() ?: lastForegroundPackage.ifBlank { "android" }
            val list = mutableListOf<RawAccessibilityElement>()
            // Per-window cap prevents Window 1 from starving Window 2 in Samsung Z Fold 7 Split-Screen!
            val maxPerWindow = if (targetRoots.size > 1) 380 else 750
            for (root in targetRoots) {
                val winPkg = root.packageName?.toString().orEmpty()
                val startSize = list.size
                collectNodes(
                    node = root,
                    out = list,
                    depth = 0,
                    windowPkg = winPkg,
                    maxOutSize = startSize + maxPerWindow
                )
            }
            Triple(primaryPkg, pkgs, list)
        }

        val pruned = UiTreePruner.prune(rawElements, geometry)
        var base64: String? = null
        var isFlagSecure = false
        var pixelHash = ""
        if (includeScreenshot) {
            val extraSensitiveRects = UiTreePruner.extractAllSensitiveRects(rawElements, geometry)
            val (img, secure, dHash) = takeSilentBackgroundScreenshot(
                nodes = pruned,
                extraSensitiveRects = extraSensitiveRects,
                forceFresh = forceFresh,
                drawMarks = drawMarks,
                highRes = highRes,
                activePackage = pkgName,
                primaryWindowId = singleWindowId,
                primaryWindowBounds = singleWindowBounds,
                screenWidthPx = geometry.widthPx,
                screenHeightPx = geometry.heightPx
            )
            base64 = img
            isFlagSecure = secure
            pixelHash = dHash
        }

        return ScreenSnapshot(
            packageName = pkgName,
            nodes = pruned,
            geometry = geometry,
            screenshotBase64Jpeg = base64,
            isFlagSecureDetected = isFlagSecure,
            installedAppsHint = getInstalledAppsHint(),
            visibleWindowPackages = visiblePkgs,
            isKeyboardOpen = keyboardOpen,
            visualPixelHash = pixelHash
        )
    }

    /**
     * Collects ALL visible target application windows (essential on Samsung Galaxy Z Fold 7
     * Split-Screen / Multi-Window where 2-3 apps are visible side-by-side simultaneously!).
     */
    private fun findTargetAppRootWindows(): List<AccessibilityNodeInfo> {
        val allWindows = windows
        if (!allWindows.isNullOrEmpty()) {
            val ranked = allWindows
                .filter { w ->
                    val rootPkg = w.root?.packageName?.toString()
                    w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                        rootPkg != null && rootPkg != packageName &&
                        rootPkg != "com.android.systemui" &&
                        rootPkg != "com.samsung.android.soundassistant"
                }
                .sortedWith(
                    compareByDescending<android.view.accessibility.AccessibilityWindowInfo> { it.isFocused }
                        .thenByDescending { it.isActive }
                        .thenByDescending { it.layer }
                )
            val roots = ranked.mapNotNull { it.root }.distinctBy { it.windowId }
            if (roots.isNotEmpty()) return roots
        }
        return listOfNotNull(findTargetAppRootWindow())
    }

    private fun findTargetAppRootWindow(): AccessibilityNodeInfo? {
        val active = rootInActiveWindow
        val activePkg = active?.packageName?.toString()
        if (active != null && activePkg != null &&
            activePkg != packageName &&
            activePkg != "com.android.systemui" &&
            activePkg != "com.samsung.android.soundassistant"
        ) {
            return active
        }

        val allWindows = windows
        if (!allWindows.isNullOrEmpty()) {
            val ranked = allWindows
                .filter { w ->
                    val rootPkg = w.root?.packageName?.toString()
                    w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                        rootPkg != null && rootPkg != packageName &&
                        rootPkg != "com.android.systemui" &&
                        rootPkg != "com.samsung.android.soundassistant"
                }
                .sortedWith(
                    compareByDescending<android.view.accessibility.AccessibilityWindowInfo> { it.isFocused }
                        .thenByDescending { it.isActive }
                        .thenByDescending { it.layer }
                )
            ranked.firstOrNull()?.root?.let { return it }
        }
        return if (activePkg != packageName) active else null
    }

    @Suppress("DEPRECATION")
    private fun collectNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<RawAccessibilityElement>,
        depth: Int,
        windowPkg: String = "",
        maxOutSize: Int = 750
    ) {
        if (depth > 36 || out.size >= maxOutSize) return
        // Skip offscreen/recycled invisible subtrees early so they never starve visible elements!
        if (depth > 1 && !node.isVisibleToUser) return
        val rect = Rect()
        node.getBoundsInScreen(rect)

        var ownText = node.text?.toString().orEmpty().trim()
        val ownDesc = node.contentDescription?.toString().orEmpty().trim()

        // Critical for YouTube cards, Spotify song rows, X buttons, Shopee/Tokopedia 2-column product grids:
        // Deeply aggregate descendant labels (up to depth 9) for clickable/editable cards so product cards
        // like `dd_module_product_card_3` carry their real product title & price instead of a blind viewId,
        // while flagging `isAggregatedCard = true` so Safety Gate NEVER blocks browsing a product card or WA chat!
        val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
        val isFullScreenWrapper = rect.width() >= (geom.widthPx * 0.90f) && rect.height() >= (geom.heightPx * 0.78f)
        var wasAggregatedCard = false
        if ((node.isClickable || node.isEditable) && !isFullScreenWrapper && ownText.isBlank() && ownDesc.isBlank()) {
            ownText = aggregateChildLabels(node, maxDepth = 9)
            wasAggregatedCard = ownText.isNotBlank()
        }

        val actionList = if (node.isScrollable) node.actionList else emptyList()
        val canScrollFwd = actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        val canScrollBwd = actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }

        out.add(
            RawAccessibilityElement(
                text = ownText,
                contentDescription = ownDesc,
                viewId = node.viewIdResourceName.orEmpty(),
                className = node.className?.toString().orEmpty(),
                isClickable = node.isClickable,
                isEditable = node.isEditable,
                isScrollable = node.isScrollable,
                isCheckable = node.isCheckable,
                isChecked = node.isChecked,
                isVisible = node.isVisibleToUser,
                isEnabled = node.isEnabled,
                boundsPx = NodeRect(rect.left, rect.top, rect.right, rect.bottom),
                isLeaf = node.childCount == 0,
                isPassword = node.isPassword,
                isFocused = node.isFocused,
                isSelected = node.isSelected,
                isAggregatedCard = wasAggregatedCard,
                canScrollForward = canScrollFwd,
                canScrollBackward = canScrollBwd,
                windowPackage = windowPkg
            )
        )

        val count = node.childCount
        for (i in 0 until count) {
            if (out.size >= maxOutSize) break
            val child = node.getChild(i) ?: continue
            collectNodes(child, out, depth + 1, windowPkg, maxOutSize)
        }
    }

    private fun aggregateChildLabels(parent: AccessibilityNodeInfo, maxDepth: Int): String {
        val parts = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > maxDepth || parts.size >= 6) return
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                if (!c.isVisibleToUser || c.isPassword) continue
                val t = c.text?.toString()?.trim().orEmpty()
                val desc = c.contentDescription?.toString()?.trim().orEmpty()
                val candidate = t.ifBlank { desc }
                if (candidate.isNotBlank() && parts.none { it.equals(candidate, ignoreCase = true) }) {
                    parts.add(candidate.take(85))
                }
                if (parts.size < 6) walk(c, d + 1)
            }
        }
        walk(parent, 1)
        return parts.joinToString(" · ").take(240)
    }

    override suspend fun executeAction(action: AgentAction, snapshot: ScreenSnapshot): String {
        val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
        // Any UI-mutating action immediately invalidates the screenshot cache so post-action
        // verification NEVER sees a stale pre-action frame!
        if (action !is AgentAction.Wait &&
            action !is AgentAction.GuideHighlight &&
            action !is AgentAction.RequestSecureHandoff &&
            action !is AgentAction.AskUser &&
            action !is AgentAction.UnknownAction &&
            action !is AgentAction.Done
        ) {
            cachedScreenshotTriple = null
        }
        return when (action) {
            is AgentAction.TapNode -> {
                val origNode = snapshot.nodes.firstOrNull { it.somId == action.somId }
                    ?: return "ไม่พบองค์ประกอบ #${action.somId}"
                val liveTarget = resolveLiveLockOnTarget(origNode)
                    ?: return "TARGET_MOVED_OFFSCREEN: องค์ประกอบ '${origNode.displayLabel}' เลื่อนออกนอกหน้าจอก่อนแตะ (ยกเลิกแล้วเพื่อป้องกันการแตะองค์ประกอบอื่นผิด)"
                val ok = performTap(liveTarget.boundsPx.centerX.toFloat(), liveTarget.boundsPx.centerY.toFloat())
                if (ok) "OK" else "แตะไม่สำเร็จ"
            }

            is AgentAction.TapNormalized -> {
                val (px, py) = geom.toPixels(action.xNorm, action.yNorm)
                val ok = performTap(px, py)
                if (ok) "OK" else "แตะไม่สำเร็จ"
            }

            is AgentAction.LongPressNode -> {
                val origNode = snapshot.nodes.firstOrNull { it.somId == action.somId }
                    ?: return "ไม่พบองค์ประกอบ #${action.somId}"
                val liveTarget = resolveLiveLockOnTarget(origNode)
                    ?: return "TARGET_MOVED_OFFSCREEN: องค์ประกอบ '${origNode.displayLabel}' เลื่อนออกนอกหน้าจอก่อนกดค้าง"
                val ok = performLongPress(liveTarget.boundsPx.centerX.toFloat(), liveTarget.boundsPx.centerY.toFloat(), action.durationMs)
                if (ok) "OK" else "กดค้างไม่สำเร็จ"
            }

            is AgentAction.LongPressNormalized -> {
                val (px, py) = geom.toPixels(action.xNorm, action.yNorm)
                val ok = performLongPress(px, py, action.durationMs)
                if (ok) "OK" else "กดค้างไม่สำเร็จ"
            }

            is AgentAction.DoubleTapNode -> {
                val origNode = snapshot.nodes.firstOrNull { it.somId == action.somId }
                    ?: return "ไม่พบองค์ประกอบ #${action.somId}"
                val liveTarget = resolveLiveLockOnTarget(origNode)
                    ?: return "TARGET_MOVED_OFFSCREEN: องค์ประกอบ '${origNode.displayLabel}' เลื่อนออกนอกหน้าจอก่อนแตะสองครั้ง"
                val ok = performDoubleTap(liveTarget.boundsPx.centerX.toFloat(), liveTarget.boundsPx.centerY.toFloat())
                if (ok) "OK" else "แตะสองครั้งไม่สำเร็จ"
            }

            is AgentAction.DoubleTapNormalized -> {
                val (px, py) = geom.toPixels(action.xNorm, action.yNorm)
                val ok = performDoubleTap(px, py)
                if (ok) "OK" else "แตะสองครั้งไม่สำเร็จ"
            }

            is AgentAction.DragNormalized -> {
                val (sx, sy) = geom.toPixels(action.startXNorm, action.startYNorm)
                val (ex, ey) = geom.toPixels(action.endXNorm, action.endYNorm)
                val ok = performDrag(sx, sy, ex, ey, action.durationMs)
                if (ok) "OK" else "ลากไม่สำเร็จ"
            }

            is AgentAction.PinchZoom -> {
                val (f1, f2) = action.computeTwoFingerEndpoints()
                val (f1Sx, f1Sy) = geom.toPixels(f1.first.first, f1.first.second)
                val (f1Ex, f1Ey) = geom.toPixels(f1.second.first, f1.second.second)
                val (f2Sx, f2Sy) = geom.toPixels(f2.first.first, f2.first.second)
                val (f2Ex, f2Ey) = geom.toPixels(f2.second.first, f2.second.second)
                val ok = performPinchZoom(f1Sx, f1Sy, f1Ex, f1Ey, f2Sx, f2Sy, f2Ex, f2Ey, action.durationMs)
                if (ok) "OK" else "ซูมสองนิ้วไม่สำเร็จ"
            }

            is AgentAction.TwoFingerTap -> {
                val (x1, y1) = geom.toPixels(action.x1Norm, action.y1Norm)
                val (x2, y2) = geom.toPixels(action.x2Norm, action.y2Norm)
                val ok = performTwoFingerTap(x1, y1, x2, y2, action.durationMs)
                if (ok) "OK" else "แตะสองนิ้วไม่สำเร็จ"
            }

            is AgentAction.TypeText -> {
                val rawExplicit = action.somId?.let { id ->
                    snapshot.nodes.firstOrNull { it.somId == id }
                }
                val explicitTargetNode = rawExplicit?.takeIf {
                    LiveTargetLockOn.isComposeOrSearchPlaceholder(it)
                }
                if (rawExplicit != null && explicitTargetNode == null) {
                    Log.w(
                        "SkydiveAgent",
                        "TypeText ignored non-editable stale som_id=${action.somId} ('${rawExplicit.displayLabel.take(32)}')"
                    )
                }

                // 1. Check if an editable input ALREADY has system focus AND matches explicit som_id (if provided!).
                //    Fixes multi-field forms (Gmail To/Subject/Body, Calendar, Chat) where a different input had focus!
                var focused = withContext(Dispatchers.Main) {
                    runCatching {
                        super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    }.getOrNull()?.takeIf { node ->
                        if (!node.isEditable || node.packageName?.toString() == packageName) return@takeIf false
                        if (explicitTargetNode == null) return@takeIf true
                        val r = Rect()
                        node.getBoundsInScreen(r)
                        val tb = explicitTargetNode.boundsPx
                        kotlin.math.abs(r.centerX() - tb.centerX) <= 60 && kotlin.math.abs(r.centerY() - tb.centerY) <= 60
                    }
                }

                // 2. Tap to focus when nothing matching is focused yet (prioritizing validated editable som_id,
                //    never tapping a random stale image/button ID!)
                if (focused == null) {
                    val editableNodes = snapshot.nodes.filter { it.isEditable }
                    val tapTarget = explicitTargetNode ?: if (action.xNorm == null && action.yNorm == null) {
                        val alreadyFocused = editableNodes.firstOrNull { it.isFocused }
                        if (rawExplicit != null) {
                            // Explicit som_id was invalid/stale: avoid dumping chat messages into a top search box
                            alreadyFocused ?: editableNodes.firstOrNull { it.boundsNorm.centerY >= 450 }
                        } else {
                            alreadyFocused
                                ?: editableNodes.lastOrNull()
                                ?: snapshot.nodes.firstOrNull { LiveTargetLockOn.isComposeOrSearchPlaceholder(it) }
                        }
                    } else null
                    if (tapTarget != null) {
                        performTap(tapTarget.boundsPx.centerX.toFloat(), tapTarget.boundsPx.centerY.toFloat())
                        delay(380L)
                    } else if (action.xNorm != null && action.yNorm != null) {
                        val (px, py) = geom.toPixels(action.xNorm, action.yNorm)
                        performTap(px, py)
                        delay(380L)
                    }

                    val allowBlindEditableFallback = rawExplicit == null || explicitTargetNode != null
                    focused = withContext(Dispatchers.Main) {
                        runCatching {
                            super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        }.getOrNull()?.takeIf { it.isEditable && it.packageName?.toString() != packageName }
                            ?: explicitTargetNode?.let { t ->
                                findTargetAppRootWindows().firstNotNullOfOrNull { root ->
                                    findNodeAtPoint(root, t.boundsPx.centerX, t.boundsPx.centerY)?.takeIf { it.isEditable }
                                }
                            }
                            ?: findTargetAppRootWindow()?.let { r ->
                                r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                                    ?: if (allowBlindEditableFallback) findEditableNode(r) else null
                            }
                            ?: windows?.firstNotNullOfOrNull { w ->
                                val r = w.root
                                if (r != null && r.packageName?.toString() != packageName) {
                                    r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
                                        ?: if (allowBlindEditableFallback) findEditableNode(r) else null
                                } else null
                            }
                    }
                }

                var effectiveText = action.text
                val typedResult = withContext(Dispatchers.Main) {
                    val target = focused
                    if (target != null) {
                        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                        effectiveText = when {
                            action.clearOnly -> ""
                            action.append -> {
                                val existing = target.text?.toString().orEmpty()
                                when {
                                    existing.isBlank() -> action.text
                                    action.text.isBlank() -> existing
                                    existing.last().isWhitespace() -> existing + action.text
                                    else -> "$existing ${action.text}"
                                }
                            }
                            else -> action.text
                        }
                        val args = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                effectiveText
                            )
                        }
                        var setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                        if (!setOk) {
                            // Select-all + clipboard paste (or clear) fallback for custom WebViews / Instagram / TikTok inputs
                            runCatching {
                                val existingLen = target.text?.length ?: 0
                                if (existingLen > 0) {
                                    val selArgs = Bundle().apply {
                                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existingLen)
                                    }
                                    target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                                }
                                if (effectiveText.isEmpty()) {
                                    setOk = target.performAction(AccessibilityNodeInfo.ACTION_CUT)
                                } else {
                                    val cm = getSystemService(ClipboardManager::class.java)
                                    cm?.setPrimaryClip(ClipData.newPlainText("skydive_input", effectiveText))
                                    setOk = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                                }
                            }
                        }
                        var imeSubmitted = false
                        if (action.submit && !action.clearOnly && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            imeSubmitted = target.performAction(
                                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                            )
                        }
                        val targetBounds = Rect()
                        target.getBoundsInScreen(targetBounds)
                        Log.d(
                            "SkydiveAgent",
                            "TypeText node=${target.className} setOk=$setOk submit=${action.submit} append=${action.append} clearOnly=${action.clearOnly} ime=$imeSubmitted"
                        )
                        Triple(setOk, imeSubmitted, targetBounds)
                    } else {
                        Log.w("SkydiveAgent", "TypeText: no editable/focused node found")
                        Triple(false, false, Rect())
                    }
                }

                var finalTypedOk = typedResult.first
                val shizuku = SkydiveApp.instance.shizukuBridge

                // Shizuku WebView / Flutter / IG Story / Custom Canvas Typing Fallback (100% Unicode via Clipboard + KEYCODE_PASTE!)
                if (!finalTypedOk && shizuku.isReady) {
                    finalTypedOk = if (action.clearOnly) {
                        shizuku.selectAllAndDelete(snapshot.packageName)
                    } else {
                        if (!action.append) {
                            shizuku.selectAllAndDelete(snapshot.packageName)
                            delay(50L)
                        }
                        val clipSet = withContext(Dispatchers.Main) {
                            runCatching {
                                val cm = getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("skydive_input", action.text))
                                true
                            }.getOrDefault(false)
                        }
                        if (clipSet) {
                            delay(45L)
                            val pasted = shizuku.keyEvent(KeyEvent.KEYCODE_PASTE, snapshot.packageName)
                            if (pasted) true else shizuku.injectAsciiText(action.text, snapshot.packageName)
                        } else {
                            shizuku.injectAsciiText(action.text, snapshot.packageName)
                        }
                    }
                    if (finalTypedOk && action.submit && !action.clearOnly) {
                        delay(120L)
                        shizuku.keyEvent(KeyEvent.KEYCODE_ENTER, snapshot.packageName)
                    }
                }

                // Auto-submit fallback & real sent verification:
                // Many apps (Shopee/WhatsApp/IG chat) ignore ACTION_IME_ENTER and need tapping `send_btn`/`Kirim`.
                var postSubmitSnap: ScreenSnapshot? = null
                var tappedSubmitBtn: UiNode? = null
                var preSubmitBaselineSnap: ScreenSnapshot? = null
                if (finalTypedOk && action.submit && !action.clearOnly) {
                    delay(260L)
                    val preSubmitCheckSnap = captureSnapshot(includeScreenshot = false, forceFresh = true)
                    preSubmitBaselineSnap = preSubmitCheckSnap
                    val liveFocusText = withContext(Dispatchers.Main) {
                        runCatching {
                            super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.text?.toString()
                        }.getOrNull().orEmpty()
                    }
                    val stillShowingSameInput =
                        LiveTargetLockOn.isTextStillPresentInInput(preSubmitCheckSnap.nodes, effectiveText) ||
                            liveFocusText.trim().equals(effectiveText.trim(), ignoreCase = true)

                    if (stillShowingSameInput) {
                        val inputBoundsRect = typedResult.third.takeIf { !it.isEmpty }?.let { r ->
                            NodeRect(r.left, r.top, r.right, r.bottom)
                        }
                        val submitBtn = LiveTargetLockOn.findSubmitButtonForInput(
                            preSubmitCheckSnap.nodes,
                            inputBoundsRect
                        )
                        tappedSubmitBtn = submitBtn
                        var submitted = false
                        if (submitBtn != null) {
                            Log.d("SkydiveAgent", "Auto-tapping fresh adjacent submit button '${submitBtn.displayLabel}'")
                            submitted = performTap(
                                submitBtn.boundsPx.centerX.toFloat(),
                                submitBtn.boundsPx.centerY.toFloat()
                            )
                        } else if (shizuku.isReady) {
                            submitted = shizuku.keyEvent(KeyEvent.KEYCODE_ENTER, snapshot.packageName)
                        }
                        if (submitted) {
                            delay(340L)
                            postSubmitSnap = captureSnapshot(includeScreenshot = false, forceFresh = true)
                        } else {
                            postSubmitSnap = preSubmitCheckSnap
                        }
                    } else {
                        postSubmitSnap = preSubmitCheckSnap
                    }
                }

                if (finalTypedOk) {
                    when {
                        action.clearOnly -> "ล้างช่องป้อนข้อมูลแล้ว"
                        action.submit -> {
                            val checkSnap = postSubmitSnap ?: captureSnapshot(includeScreenshot = false, forceFresh = true)
                            val stillUnsent = LiveTargetLockOn.isTextStillPresentInInput(checkSnap.nodes, effectiveText)
                            val searchSubmitted = stillUnsent && LiveTargetLockOn.isSearchSubmissionSucceeded(
                                preSnap = preSubmitBaselineSnap ?: snapshot,
                                postSnap = checkSnap,
                                tappedSubmitBtn = tappedSubmitBtn
                            )
                            if (!stillUnsent || searchSubmitted) {
                                "TEKS_TERKIRIM: ป้อนข้อความและส่งแล้ว"
                            } else {
                                val inputBoundsRect = typedResult.third.takeIf { !it.isEmpty }?.let { r ->
                                    NodeRect(r.left, r.top, r.right, r.bottom)
                                }
                                val sendHint = LiveTargetLockOn.findSubmitButtonForInput(checkSnap.nodes, inputBoundsRect)
                                val hintStr = sendHint?.let {
                                    " พบปุ่มส่ง: [${it.somId}] \"${it.displayLabel}\" @(${it.boundsNorm.centerX},${it.boundsNorm.centerY})."
                                }.orEmpty()
                                "TEKS_TERISI_BELUM_TERKIRIM: ข้อความถูกป้อนในช่องแล้ว แต่ยังไม่ได้ส่ง (ยังอยู่ในช่องพิมพ์)$hintStr แตะปุ่มส่งทันที — อย่าบอกว่าส่งแล้ว!"
                            }
                        }
                        else -> "ป้อนข้อความในช่องแล้ว (ยังไม่ส่ง)"
                    }
                } else {
                    "ไม่พบช่องป้อนข้อมูล"
                }
            }

            is AgentAction.PressKey -> executePressKey(action.keyName, snapshot.packageName)

            is AgentAction.ScrollAndFind -> executeScrollAndFind(action, geom)

            is AgentAction.Swipe -> {
                val count = action.repeat.coerceIn(1, 8)
                var ok = true
                for (i in 0 until count) {
                    ok = performSwipe(
                        direction = action.direction,
                        w = geom.widthPx,
                        h = geom.heightPx,
                        distanceFraction = action.distanceFraction,
                        pane = action.pane,
                        activePackage = snapshot.packageName
                    )
                    if (!ok) break
                    if (i < count - 1) delay(240L)
                }
                if (ok) "OK" else "เลื่อนไม่สำเร็จ"
            }

            is AgentAction.SystemKey -> {
                val globalAction = when (action.key) {
                    SystemKeyAction.BACK -> GLOBAL_ACTION_BACK
                    SystemKeyAction.HOME -> GLOBAL_ACTION_HOME
                    SystemKeyAction.RECENTS -> GLOBAL_ACTION_RECENTS
                    SystemKeyAction.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
                    SystemKeyAction.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
                }
                val ok = performGlobalAction(globalAction)
                if (ok) "OK" else "ปุ่มระบบไม่สำเร็จ"
            }

            is AgentAction.OpenApp -> {
                val (res, resolvedPkg) = launchApp(action.packageName, action.appName)
                if (res == "เปิดแอปแล้ว" && !resolvedPkg.isNullOrBlank()) {
                    waitForAppInForeground(resolvedPkg)
                }
                res
            }

            is AgentAction.LaunchDeepIntent -> launchDeepIntent(action)

            is AgentAction.DeviceControl -> deviceControls.execute(
                action = action,
                performGlobalAction = { id -> withContext(Dispatchers.Main) { performGlobalAction(id) } },
                takeCleanScreenshot = { takeCleanUserScreenshot() },
                pasteIntoFocusedInput = { pasteClipboardIntoFocusedInput() },
                hideOrb = {
                    orbHiddenForBankingApp = false
                    detachOrbOverlay()
                },
                moveOrb = { posHint -> moveOrbToPosition(posHint) },
                enterBankingMode = { enterBankingSafeMode() },
                closePipWindow = { closePictureInPictureOrPlayer() }
            )

            is AgentAction.Wait -> {
                val expected = action.expectedText?.trim().orEmpty()
                if (expected.isNotBlank()) {
                    val deadline = System.currentTimeMillis() + action.durationMs.coerceIn(500L, 6000L)
                    var matched = false
                    while (System.currentTimeMillis() < deadline) {
                        val live = captureSnapshot(includeScreenshot = false, forceFresh = true)
                        if (live.nodes.any { it.displayLabel.contains(expected, ignoreCase = true) }) {
                            matched = true
                            break
                        }
                        delay(180L)
                    }
                    if (matched) "องค์ประกอบ '$expected' ปรากฏบนหน้าจอ" else "หมดเวลารอ '$expected'"
                } else {
                    delay(action.durationMs.coerceIn(200L, 5000L))
                    "รอจนเสร็จสิ้น"
                }
            }

            is AgentAction.GuideHighlight,
            is AgentAction.RequestSecureHandoff,
            is AgentAction.AskUser,
            is AgentAction.UnknownAction,
            is AgentAction.Done -> "OK"
        }
    }

    private suspend fun executePressKey(keyName: String, activePackage: String): String {
        val k = keyName.lowercase().trim()
        val shizuku = SkydiveApp.instance.shizukuBridge
        if (k == "select_all") {
            if (shizuku.isReady && shizuku.selectAllAndDelete(activePackage)) return "เลือกและลบข้อความแล้ว"
            val ok = withContext(Dispatchers.Main) {
                val target = runCatching { super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                val len = target?.text?.length ?: 0
                if (target != null && len > 0) {
                    val args = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    }
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
                } else false
            }
            return if (ok) "เลือกข้อความทั้งหมดแล้ว" else "เลือกข้อความไม่สำเร็จ"
        }
        val keyCode = when (k) {
            "enter", "submit", "go" -> KeyEvent.KEYCODE_ENTER
            "del", "backspace", "delete" -> KeyEvent.KEYCODE_DEL
            "tab" -> KeyEvent.KEYCODE_TAB
            "escape", "esc" -> KeyEvent.KEYCODE_ESCAPE
            "search" -> KeyEvent.KEYCODE_SEARCH
            "copy" -> KeyEvent.KEYCODE_COPY
            "paste" -> KeyEvent.KEYCODE_PASTE
            "cut" -> KeyEvent.KEYCODE_CUT
            "dpad_up" -> KeyEvent.KEYCODE_DPAD_UP
            "dpad_down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "dpad_left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "dpad_right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "dpad_center" -> KeyEvent.KEYCODE_DPAD_CENTER
            else -> return "ไม่รู้จักปุ่ม '$keyName'"
        }
        if (shizuku.isReady && shizuku.keyEvent(keyCode, activePackage)) {
            return "กดปุ่ม $k แล้ว"
        }
        // Graceful pure-Accessibility fallback when Shizuku is off
        val a11yOk = withContext(Dispatchers.Main) {
            when (k) {
                "enter", "submit", "go", "search" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val focused = runCatching { super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                        focused?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
                    } else false
                }
                "paste" -> runCatching {
                    super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }.getOrDefault(false) == true
                "copy" -> runCatching {
                    super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(AccessibilityNodeInfo.ACTION_COPY)
                }.getOrDefault(false) == true
                "cut" -> runCatching {
                    super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.performAction(AccessibilityNodeInfo.ACTION_CUT)
                }.getOrDefault(false) == true
                "escape", "esc" -> performGlobalAction(GLOBAL_ACTION_BACK)
                else -> false
            }
        }
        return if (a11yOk) "กดปุ่ม $k แล้ว" else "ปุ่ม $k ต้องให้ Shizuku ทำงานหรือใช้การแตะหน้าจอ"
    }

    private suspend fun executeScrollAndFind(
        action: AgentAction.ScrollAndFind,
        geom: com.skydive.fold.core.fold.DisplayGeometry
    ): String {
        val query = action.query.trim()
        if (query.isBlank()) return "คำค้นหาว่างเปล่า"
        val maxScrolls = action.maxScrolls.coerceIn(1, 10)
        var lastFp = ""
        for (attempt in 0..maxScrolls) {
            val liveSnap = captureSnapshot(includeScreenshot = false, forceFresh = true)
            val best = LiveTargetLockOn.findBestMatches(liveSnap.nodes, query).firstOrNull()
            if (best != null) {
                return if (action.tapWhenFound) {
                    val liveTarget = resolveLiveLockOnTarget(best) ?: best
                    val ok = performTap(liveTarget.boundsPx.centerX.toFloat(), liveTarget.boundsPx.centerY.toFloat())
                    if (ok) "พบและแตะแล้ว: '${liveTarget.displayLabel}'" else "พบ '${liveTarget.displayLabel}' แต่แตะไม่สำเร็จ"
                } else {
                    "พบบนหน้าจอ: [${best.somId}] '${best.displayLabel}'"
                }
            }
            if (attempt == maxScrolls) break
            val curFp = liveSnap.stateFingerprint
            if (attempt > 0 && curFp == lastFp) {
                return "ถึงท้ายรายการแล้ว — ไม่พบ '$query'"
            }
            lastFp = curFp
            performSwipe(
                direction = action.direction,
                w = geom.widthPx,
                h = geom.heightPx,
                distanceFraction = 0.56f,
                pane = action.pane,
                activePackage = liveSnap.packageName
            )
            delay(320L)
        }
        return "ไม่พบ '$query' หลังจากเลื่อน $maxScrolls ครั้ง"
    }

    override fun showTapIndicator(xNorm: Int, yNorm: Int) = Unit

    private suspend fun takeCleanUserScreenshot(): Boolean {
        var prevOrbVis: Int? = null
        var prevCapVis: Int? = null
        var prevAnnVis: Int? = null
        return try {
            withContext(Dispatchers.Main) {
                prevOrbVis = orbView?.visibility
                prevCapVis = captionView?.visibility
                prevAnnVis = annotationView?.visibility
                orbView?.visibility = View.INVISIBLE
                captionView?.visibility = View.INVISIBLE
                annotationView?.visibility = View.INVISIBLE
            }
            delay(70L)
            val ok = withContext(Dispatchers.Main) {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            }
            delay(360L)
            ok
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                if (prevOrbVis != null) orbView?.visibility = prevOrbVis!!
                if (prevCapVis != null) captionView?.visibility = prevCapVis!!
                if (prevAnnVis != null) annotationView?.visibility = prevAnnVis!!
            }
        }
    }

    private suspend fun pasteClipboardIntoFocusedInput(): Boolean {
        return withContext(Dispatchers.Main) {
            val target = runCatching { super.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                ?.takeIf { it.isEditable }
                ?: findEditableNode(findTargetAppRootWindow())
                ?: return@withContext false
            if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) return@withContext true
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this@SkydiveAccessibilityService)?.toString().orEmpty()
            if (clipText.isBlank()) return@withContext false
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, clipText)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
    }

    override fun speakIfEnabled(text: String) {
        val cfg = SkydiveApp.instance.configStore.config.value
        if (cfg.speakReplies) {
            SkydiveApp.instance.voiceController.speak(text, cfg.speechLanguage)
        }
    }

    /**
     * Makes our floating orb + caption temporarily touch-transparent during automated gestures
     * so our own overlay NEVER intercepts taps or accidentally stops itself (fixes Spotify, Instagram, Chrome!).
     * Uses NonCancellable in finally so cancelling a task NEVER leaves the orb permanently untouchable!
     */
    private suspend fun <T> withOverlayTouchPassThrough(block: suspend () -> T): T {
        val view = orbView
        val params = orbParams
        val wm = overlayWindowManager
        var addedOrbFlag = false
        var changedCaption = false
        if (wm != null) {
            withContext(Dispatchers.Main) {
                isTouchPassThroughActive = true
                if (view != null && params != null &&
                    (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
                ) {
                    params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    runCatching { wm.updateViewLayout(view, params) }
                    addedOrbFlag = true
                }
                if (captionView != null && captionParams != null &&
                    (captionParams!!.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
                ) {
                    applyCaptionWindowLayout()
                    changedCaption = true
                }
            }
            if (addedOrbFlag || changedCaption) delay(28L)
        }
        return try {
            block()
        } finally {
            if (wm != null) {
                withContext(NonCancellable + Dispatchers.Main) {
                    isTouchPassThroughActive = false
                    if (addedOrbFlag && view != null && params != null && orbView === view) {
                        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                        runCatching { wm.updateViewLayout(view, params) }
                    }
                    // Single-source-of-truth restoration: respects any mid-gesture onHudWindowModeChanged updates!
                    applyCaptionWindowLayout()
                }
            }
        }
    }

    /**
     * Smart foreground waiter after OpenApp: exits fast (~0.7s) for warm apps,
     * waits cleanly up to ~3.2s for heavy cold-starts (Tokopedia/Shopee/Spotify) so we never waste an AI step!
     */
    private suspend fun waitForAppInForeground(targetPackage: String) {
        val deadline = System.currentTimeMillis() + 3200L
        while (System.currentTimeMillis() < deadline) {
            delay(200L)
            val currentPkg = withContext(Dispatchers.Main) {
                findTargetAppRootWindow()?.packageName?.toString().orEmpty()
            }
            if (currentPkg == targetPackage) {
                delay(550L) // Brief render settle
                return
            }
        }
    }

    /**
     * Reliably closes any Android Picture-in-Picture (PiP) floating video (YouTube, Netflix, WhatsApp, etc.)
     * OR collapses & closes YouTube's in-app watch player / mini-player in 1 clean step!
     * (KEYCODE_MEDIA_PAUSE is already dispatched right before this method so audio stops immediately.)
     */
    private suspend fun closePictureInPictureOrPlayer(): String {
        val geom = SkydiveApp.instance.foldDisplayManager.geometry.value

        fun findPipRect(): Rect? {
            val allWins = runCatching { windows }.getOrNull().orEmpty()
            val pipWin = allWins.firstOrNull { w ->
                runCatching { w.isInPictureInPictureMode }.getOrDefault(false)
            } ?: return null
            val r = Rect()
            pipWin.getBoundsInScreen(r)
            return if (!r.isEmpty) r else null
        }

        fun findCloseButtonNode(
            node: AccessibilityNodeInfo?,
            restrictToRect: Rect?,
            depth: Int = 0
        ): Pair<AccessibilityNodeInfo, Rect>? {
            if (node == null || depth > 14) return null
            val label = buildString {
                node.contentDescription?.let { append(it).append(' ') }
                node.text?.let { append(it) }
            }.trim().lowercase()
            val isCloseMatch = label.isNotEmpty() && (
                label == "x" ||
                    label == "close" ||
                    label == "ปิด" ||
                    label.contains("close player") ||
                    label.contains("ปิดตัวเล่น") ||
                    label.contains("close video") ||
                    label.contains("ปิดวิดีโอ") ||
                    label.contains("close window") ||
                    label.contains("ปิดหน้าต่าง") ||
                    label.contains("dismiss") ||
                    label.contains("ปิดรูป") ||
                    label.contains("exit picture") ||
                    label.contains("ออกจากรูป") ||
                    label.startsWith("close ") ||
                    label.startsWith("ปิด ")
                )
            if (isCloseMatch && (node.isClickable || node.isVisibleToUser)) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (!r.isEmpty && r.width() in 16..420 && r.height() in 16..420) {
                    if (restrictToRect == null || Rect.intersects(restrictToRect, r)) {
                        return node to r
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                val found = findCloseButtonNode(child, restrictToRect, depth + 1)
                if (found != null) return found
            }
            return null
        }

        suspend fun tryClickCloseButton(restrictRect: Rect?): Boolean {
            val match = withContext(Dispatchers.Main) {
                val allWins = runCatching { windows }.getOrNull().orEmpty()
                var hit: Pair<AccessibilityNodeInfo, Rect>? = null
                for (w in allWins) {
                    val pkg = runCatching { w.root?.packageName?.toString().orEmpty() }.getOrDefault("")
                    if (pkg == packageName) continue
                    val root = runCatching { w.root }.getOrNull() ?: continue
                    hit = findCloseButtonNode(root, restrictRect)
                    if (hit != null) break
                }
                if (hit == null) {
                    val activeRoot = findTargetAppRootWindow()
                    if (activeRoot != null) {
                        hit = findCloseButtonNode(activeRoot, restrictRect)
                    }
                }
                hit?.let { (node, rect) ->
                    val clicked = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    clicked to rect
                }
            } ?: return false
            if (match.first) return true
            return performTap(match.second.exactCenterX(), match.second.exactCenterY())
        }

        // 1. Picture-in-Picture (PiP) floating video window
        val pipRect = withContext(Dispatchers.Main) { findPipRect() }
        if (pipRect != null) {
            // Wake PiP controls with 1 center tap, then click its Close (X) button
            performTap(pipRect.exactCenterX(), pipRect.exactCenterY())
            delay(280L)
            val expandedRect = Rect(pipRect).apply { inset(-40, -40) }
            if (tryClickCloseButton(expandedRect)) {
                delay(280L)
                val stillOpen = withContext(Dispatchers.Main) { findPipRect() != null }
                if (!stillOpen) return "ปิดวิดีโอ PiP แล้ว"
            }
            // Fallback 1: Smooth slow drag to One UI bottom-center [ X ] dismiss target
            val targetX = geom.widthPx * 0.50f
            val targetY = geom.heightPx * 0.905f
            performDrag(pipRect.exactCenterX(), pipRect.exactCenterY(), targetX, targetY, durationMs = 740L)
            delay(300L)
            val stillOpenAfterDrag = withContext(Dispatchers.Main) { findPipRect() != null }
            if (!stillOpenAfterDrag) return "ปิดวิดีโอ PiP แล้ว"

            // Fallback 2: Wake PiP controls & tap YouTube PiP's standard top-right X corner
            val latestRect = withContext(Dispatchers.Main) { findPipRect() } ?: return "ปิดวิดีโอ PiP แล้ว"
            performTap(latestRect.exactCenterX(), latestRect.exactCenterY())
            delay(260L)
            val insetPx = (26f * resources.displayMetrics.density).coerceAtMost(latestRect.width() * 0.25f)
            performTap(latestRect.right - insetPx, latestRect.top + insetPx)
            delay(260L)
            return if (withContext(Dispatchers.Main) { findPipRect() == null }) {
                "ปิดวิดีโอ PiP แล้ว"
            } else {
                "หยุดวิดีโอชั่วคราว (ปิดหน้าต่าง PiP อัตโนมัติไม่สำเร็จ)"
            }
        }

        // 2. In-app YouTube watch player or mini-player (audio already paused via KEYCODE_MEDIA_PAUSE)
        val fgPkg = withContext(Dispatchers.Main) {
            findTargetAppRootWindow()?.packageName?.toString().orEmpty()
        }
        if (tryClickCloseButton(null)) {
            return "ปิดตัวเล่นวิดีโอแล้ว"
        }
        if (fgPkg.contains("youtube", ignoreCase = true)) {
            // Collapse YouTube watch player into mini-player, then click mini-player Close (X)
            performDrag(
                geom.widthPx * 0.50f,
                geom.heightPx * 0.22f,
                geom.widthPx * 0.50f,
                geom.heightPx * 0.72f,
                durationMs = 380L
            )
            delay(360L)
            if (tryClickCloseButton(null)) {
                return "ปิดวิดีโอ YouTube แล้ว"
            }
            return "หยุดวิดีโอ YouTube และย่อเป็นหน้าต่างย่อยแล้ว"
        }
        return "หยุดวิดีโอ / สื่อชั่วคราวแล้ว"
    }

    private suspend fun performTap(x: Float, y: Float): Boolean {
        dodgeOrbIfNearPoint(x, y)
        val a11yOk = withOverlayTouchPassThrough {
            withContext(Dispatchers.Main) {
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 65L)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val deferred = CompletableDeferred<Boolean>()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    null
                )
                if (!dispatched) false else (withTimeoutOrNull(1400L) { deferred.await() } ?: true)
            }
        }
        if (a11yOk) {
            SkydiveApp.instance.mediaProjectionEngine.triggerPostActionPeakSampling()
            return true
        }
        // Shizuku fallback unblocks PackageInstaller, Permission Prompts, & anti-accessibility views!
        val shizuku = SkydiveApp.instance.shizukuBridge
        val shOk = if (shizuku.isReady) {
            shizuku.tap(x.toInt(), y.toInt(), lastForegroundPackage)
        } else false
        if (shOk) SkydiveApp.instance.mediaProjectionEngine.triggerPostActionPeakSampling()
        return shOk
    }

    private suspend fun performLongPress(x: Float, y: Float, durationMs: Long = 750L): Boolean {
        dodgeOrbIfNearPoint(x, y)
        val a11yOk = withOverlayTouchPassThrough {
            withContext(Dispatchers.Main) {
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(450L, 2500L))
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val deferred = CompletableDeferred<Boolean>()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    null
                )
                if (!dispatched) false else (withTimeoutOrNull(durationMs + 1200L) { deferred.await() } ?: true)
            }
        }
        if (a11yOk) return true
        val shizuku = SkydiveApp.instance.shizukuBridge
        return if (shizuku.isReady) {
            shizuku.swipe(x.toInt(), y.toInt(), x.toInt(), y.toInt(), durationMs.toInt(), lastForegroundPackage)
        } else false
    }

    private suspend fun performDoubleTap(x: Float, y: Float): Boolean {
        val first = performTap(x, y)
        if (!first) return false
        delay(85L)
        return performTap(x, y)
    }

    private suspend fun performDrag(
        sx: Float,
        sy: Float,
        ex: Float,
        ey: Float,
        durationMs: Long = 450L
    ): Boolean {
        dodgeOrbIfNearPoint(sx, sy)
        val a11yOk = withOverlayTouchPassThrough {
            withContext(Dispatchers.Main) {
                val path = Path().apply {
                    moveTo(sx, sy)
                    lineTo(ex, ey)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(180L, 2000L))
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val deferred = CompletableDeferred<Boolean>()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    null
                )
                if (!dispatched) false else (withTimeoutOrNull(durationMs + 1400L) { deferred.await() } ?: true)
            }
        }
        if (a11yOk) return true
        val shizuku = SkydiveApp.instance.shizukuBridge
        return if (shizuku.isReady) {
            shizuku.swipe(sx.toInt(), sy.toInt(), ex.toInt(), ey.toInt(), durationMs.toInt(), lastForegroundPackage)
        } else false
    }

    /**
     * True physical 2-finger simultaneous multi-touch gesture (Pinch-to-Zoom In / Out)
     * via Android AccessibilityService multi-stroke GestureDescription.
     */
    private suspend fun performPinchZoom(
        f1StartX: Float,
        f1StartY: Float,
        f1EndX: Float,
        f1EndY: Float,
        f2StartX: Float,
        f2StartY: Float,
        f2EndX: Float,
        f2EndY: Float,
        durationMs: Long = 420L
    ): Boolean {
        dodgeOrbIfNearPoint((f1StartX + f2StartX) * 0.5f, (f1StartY + f2StartY) * 0.5f)
        return withOverlayTouchPassThrough {
            withContext(Dispatchers.Main) {
                val dur = durationMs.coerceIn(220L, 1400L)
                val path1 = Path().apply {
                    moveTo(f1StartX, f1StartY)
                    lineTo(f1EndX, f1EndY)
                }
                val path2 = Path().apply {
                    moveTo(f2StartX, f2StartY)
                    lineTo(f2EndX, f2EndY)
                }
                val stroke1 = GestureDescription.StrokeDescription(path1, 0L, dur)
                val stroke2 = GestureDescription.StrokeDescription(path2, 0L, dur)
                val gesture = GestureDescription.Builder()
                    .addStroke(stroke1)
                    .addStroke(stroke2)
                    .build()
                val deferred = CompletableDeferred<Boolean>()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    null
                )
                if (!dispatched) false else (withTimeoutOrNull(dur + 1400L) { deferred.await() } ?: true)
            }
        }
    }

    /**
     * Dispatches a true simultaneous 2-finger multi-touch tap (Finger #1 + Finger #2 in one GestureDescription).
     */
    private suspend fun performTwoFingerTap(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 110L
    ): Boolean {
        dodgeOrbIfNearPoint((x1 + x2) * 0.5f, (y1 + y2) * 0.5f)
        return withOverlayTouchPassThrough {
            withContext(Dispatchers.Main) {
                val dur = durationMs.coerceIn(60L, 800L)
                val p1 = Path().apply { moveTo(x1, y1) }
                val p2 = Path().apply { moveTo(x2, y2) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
                    .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
                    .build()
                val deferred = CompletableDeferred<Boolean>()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    null
                )
                if (!dispatched) false else (withTimeoutOrNull(dur + 1000L) { deferred.await() } ?: true)
            }
        }
    }

    /**
     * Pre-Tap Live Lock-On (<12 ms zero-screenshot UI tree check right before finger contact):
     * Re-tracks moving list items (e.g. "Dafa" shifted by scroll inertia or incoming messages)
     * and aborts safely if the labeled element scrolled off-screen so Sky NEVER taps someone else!
     */
    private suspend fun resolveLiveLockOnTarget(origNode: UiNode): UiNode? {
        val liveSnap = runCatching {
            captureSnapshot(includeScreenshot = false, forceFresh = false)
        }.getOrNull() ?: return origNode

        return when (val lock = LiveTargetLockOn.resolveBeforeTouch(origNode, liveSnap)) {
            is LiveTargetLockOn.LockResult.Locked -> {
                if (lock.shiftedPx > 22) {
                    Log.d(
                        "SkydiveLockOn",
                        "Re-locked '${origNode.displayLabel}' shifted ${lock.shiftedPx}px -> (${lock.liveNode.boundsPx.centerX},${lock.liveNode.boundsPx.centerY})"
                    )
                    // Update Sky Mascot Cursor immediately so visual glide matches exact live lock-on point!
                    SkydiveApp.instance.orchestrator.showGlidingAnnotation(
                        AgentAction.TapNormalized(
                            xNorm = lock.liveNode.boundsNorm.centerX,
                            yNorm = lock.liveNode.boundsNorm.centerY,
                            label = "ล็อก \"${lock.liveNode.displayLabel}\""
                        ),
                        liveSnap
                    )
                }
                lock.liveNode
            }
            is LiveTargetLockOn.LockResult.MovedOffScreen -> {
                Log.w("SkydiveLockOn", "ABORTED stale tap: '${lock.label}' moved off-screen before touch!")
                null
            }
        }
    }

    private suspend fun performSwipe(
        direction: SwipeDirection,
        w: Int,
        h: Int,
        distanceFraction: Float = 0.50f,
        pane: String = "full",
        activePackage: String = ""
    ): Boolean = withOverlayTouchPassThrough {
        withContext(Dispatchers.Main) {
            val frac = distanceFraction.coerceIn(0.22f, 0.78f)
            val normPane = pane.lowercase().trim()
            val halfSpanV = (h * frac) / 2f
            val paneWidth = if (normPane == "left" || normPane == "right") w * 0.48f else w.toFloat()
            val halfSpanH = (paneWidth * (frac * 1.15f).coerceIn(0.28f, 0.80f)) / 2f
            val cx = when (normPane) {
                "left" -> w * 0.25f
                "right" -> w * 0.75f
                else -> w * 0.50f
            }
            val minX = when (normPane) {
                "left" -> w * 0.05f
                "right" -> w * 0.54f
                else -> w * 0.10f
            }
            val maxX = when (normPane) {
                "left" -> w * 0.46f
                "right" -> w * 0.95f
                else -> w * 0.90f
            }
            val cy = h * 0.52f
            val (sx, sy, ex, ey) = when (direction) {
                SwipeDirection.DOWN -> listOf(cx, (cy + halfSpanV).coerceAtMost(h * 0.86f), cx, (cy - halfSpanV).coerceAtLeast(h * 0.16f))
                SwipeDirection.UP -> listOf(cx, (cy - halfSpanV).coerceAtLeast(h * 0.16f), cx, (cy + halfSpanV).coerceAtMost(h * 0.86f))
                SwipeDirection.LEFT -> listOf((cx + halfSpanH).coerceAtMost(maxX), cy, (cx - halfSpanH).coerceAtLeast(minX), cy)
                SwipeDirection.RIGHT -> listOf((cx - halfSpanH).coerceAtLeast(minX), cy, (cx + halfSpanH).coerceAtMost(maxX), cy)
            }
            val dragPath = Path().apply {
                moveTo(sx, sy)
                lineTo(ex, ey)
            }
            val dragDuration = (210L + (frac * 150f).toLong()).coerceIn(210L, 380L)

            // Context-aware Zero-Inertia Precision Brake:
            // - Horizontal swipes (Stories, Carousels, Gallery, Home pages) & full-screen vertical video pagers
            //   (TikTok / large full-page Reels/Shorts flicks) need natural fling momentum (NO 80ms brake!).
            // - Standard vertical list scrolling (WhatsApp, Shopee, Tokopedia, Settings, Feed) uses the 80ms brake
            //   so items stop dead on screen with 0 inertial overshoot!
            val pkgLower = activePackage.lowercase()
            val isFullScreenVideoPager = pkgLower.contains("tiktok") ||
                pkgLower.contains("ugc.trill") ||
                pkgLower.contains("musically")
            val useBrake = (direction == SwipeDirection.UP || direction == SwipeDirection.DOWN) &&
                !isFullScreenVideoPager &&
                frac < 0.68f

            if (!useBrake) {
                val stroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDuration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val done = CompletableDeferred<Boolean>()
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            done.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            done.complete(false)
                        }
                    },
                    null
                )
                return@withContext if (!dispatched) false else (withTimeoutOrNull(dragDuration + 1000L) { done.await() } ?: true)
            }

            val holdPath = Path().apply {
                moveTo(ex, ey)
            }
            val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragDuration, true)
            val stage1Gesture = GestureDescription.Builder().addStroke(dragStroke).build()
            val stage1Done = CompletableDeferred<Boolean>()
            val dispatched1 = dispatchGesture(
                stage1Gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        stage1Done.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        stage1Done.complete(false)
                    }
                },
                null
            )
            if (!dispatched1) return@withContext false

            var stage2Completed = false
            try {
                val ok1 = withTimeoutOrNull(dragDuration + 1000L) { stage1Done.await() } ?: false
                if (!ok1) return@withContext false
                val brakeStroke = dragStroke.continueStroke(holdPath, 0L, 80L, false)
                val stage2Gesture = GestureDescription.Builder().addStroke(brakeStroke).build()
                val stage2Done = CompletableDeferred<Boolean>()
                val dispatched2 = dispatchGesture(
                    stage2Gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            stage2Done.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            stage2Done.complete(false)
                        }
                    },
                    null
                )
                stage2Completed = true
                if (!dispatched2) true else (withTimeoutOrNull(900L) { stage2Done.await() } ?: true)
            } finally {
                // Guarantee finger-up even if coroutine is cancelled mid-swipe (prevents stuck touch state!)
                if (!stage2Completed) {
                    withContext(NonCancellable + Dispatchers.Main) {
                        runCatching {
                            val releaseStroke = dragStroke.continueStroke(holdPath, 0L, 16L, false)
                            dispatchGesture(GestureDescription.Builder().addStroke(releaseStroke).build(), null, null)
                        }
                    }
                }
            }
        }
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val found = findEditableNode(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun findNodeAtPoint(node: AccessibilityNodeInfo?, x: Int, y: Int): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (!r.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            val childMatch = findNodeAtPoint(node.getChild(i), x, y)
            if (childMatch != null) return childMatch
        }
        return if (node.isEditable || node.isFocusable) node else null
    }

    private suspend fun launchApp(packageName: String, appName: String): Pair<String, String?> {
        val pm = packageManager
        val normName = appName.lowercase().trim()
        // 1. Clean Root Settings Launch: prevents getting trapped in a leftover My Files / Device Care sub-activity
        //    previously pushed onto com.android.settings's task stack!
        if (packageName == "com.android.settings" || normName in setOf("settings", "การตั้งค่า", "ตั้งค่า", "main")) {
            return runCatching {
                val rootSettings = Intent(Settings.ACTION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                startActivity(rootSettings)
                "เปิดแอปแล้ว" to "com.android.settings"
            }.getOrElse { err ->
                "เปิดการตั้งค่าไม่สำเร็จ: ${err.message}" to null
            }
        }
        // 2. Samsung One UI 8 Device Care (com.samsung.android.lool): launcher icon is hidden by default in One UI 8,
        //    so launch ScoreBoardActivity directly via ACTION_DASHBOARD!
        if (packageName == "com.samsung.android.lool" || normName in setOf("device care", "การดูแลอุปกรณ์")) {
            return runCatching {
                val dcIntent = Intent("com.samsung.android.sm.ACTION_DASHBOARD").apply {
                    setPackage("com.samsung.android.lool")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                if (dcIntent.resolveActivity(pm) != null) {
                    startActivity(dcIntent)
                } else {
                    startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                "เปิดแอปแล้ว" to "com.samsung.android.lool"
            }.getOrElse { err ->
                "เปิดการดูแลอุปกรณ์ไม่สำเร็จ: ${err.message}" to null
            }
        }

        val direct = if (packageName.isNotBlank()) pm.getLaunchIntentForPackage(packageName) else null
        val intent = direct ?: findInstalledAppByLabel(appName)
        if (intent == null) return "ไม่ได้ติดตั้งแอป \"$appName\"" to null
        val resolvedPkg = intent.`package` ?: intent.component?.packageName ?: packageName.ifBlank { null }
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            "เปิดแอปแล้ว" to resolvedPkg
        }.getOrElse { err ->
            val shizuku = SkydiveApp.instance.shizukuBridge
            if (shizuku.isReady && !resolvedPkg.isNullOrBlank() && shizuku.launchPackageViaAm(resolvedPkg)) {
                "เปิดแอปแล้ว" to resolvedPkg
            } else {
                "เปิด \"$appName\" ไม่สำเร็จ: ${err.message}" to null
            }
        }
    }

    private fun findInstalledAppByLabel(appName: String): Intent? {
        if (appName.isBlank()) return null
        val pm = packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = pm.queryIntentActivities(query, 0)
        val target = appName.lowercase().trim()
        val compactTarget = target.replace(Regex("[^a-z0-9]"), "")
        val targetTokens = target.split(Regex("\\s+")).filter { it.length >= 2 }

        var bestPkg: String? = null
        var bestScore = 0
        for (ri in matches) {
            val label = ri.loadLabel(pm).toString().lowercase().trim()
            val compactLabel = label.replace(Regex("[^a-z0-9]"), "")
            val pkg = ri.activityInfo.packageName.lowercase()
            val score = when {
                label == target || compactLabel == compactTarget -> 100
                label.startsWith(target) || compactLabel.startsWith(compactTarget) -> 85
                targetTokens.isNotEmpty() && targetTokens.all { label.contains(it) } -> 75
                label.contains(target) || (compactTarget.length >= 3 && compactLabel.contains(compactTarget)) -> 65
                compactTarget.length >= 3 && pkg.contains(compactTarget) -> 50
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestPkg = ri.activityInfo.packageName
            }
        }
        return bestPkg?.let { pm.getLaunchIntentForPackage(it) }
    }

    private suspend fun launchDeepIntent(action: AgentAction.LaunchDeepIntent): String {
        return runCatching {
            val intent = when (action.intentKind) {
                DeepIntentKind.MAPS_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")).apply {
                        setPackage("com.google.android.apps.maps")
                    }
                }
                DeepIntentKind.MAPS_NAVIGATION -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded")).apply {
                        setPackage("com.google.android.apps.maps")
                    }
                }
                DeepIntentKind.YOUTUBE_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    val ytIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://www.youtube.com/results?search_query=$encoded")
                    ).apply { setPackage("com.google.android.youtube") }
                    if (ytIntent.resolveActivity(packageManager) != null) ytIntent
                    else Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded"))
                }
                DeepIntentKind.SPOTIFY_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$encoded"))
                }
                DeepIntentKind.PLAY_STORE_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$encoded&c=apps"))
                }
                DeepIntentKind.SHOPEE_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    val uri = Uri.parse("https://shopee.co.id/search?keyword=$encoded")
                    val appIntent = Intent(Intent.ACTION_VIEW, uri).apply { setPackage("com.shopee.id") }
                    if (appIntent.resolveActivity(packageManager) != null) appIntent
                    else Intent(Intent.ACTION_VIEW, uri)
                }
                DeepIntentKind.TOKOPEDIA_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    val uri = Uri.parse("https://www.tokopedia.com/search?q=$encoded")
                    val appIntent = Intent(Intent.ACTION_VIEW, uri).apply { setPackage("com.tokopedia.tkpd") }
                    if (appIntent.resolveActivity(packageManager) != null) appIntent
                    else Intent(Intent.ACTION_VIEW, uri)
                }
                DeepIntentKind.WEB_URL -> {
                    val safeUrl = action.queryOrUri.trim()
                    if (!safeUrl.startsWith("https://", ignoreCase = true)) {
                        return "เรียกใช้ intent ไม่สำเร็จ: อนุญาตเฉพาะ URL https:// เท่านั้น"
                    }
                    Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
                }
                DeepIntentKind.WEB_SEARCH -> {
                    val encoded = URLEncoder.encode(action.queryOrUri, "UTF-8")
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$encoded"))
                }
                DeepIntentKind.SETTINGS_PAGE -> {
                    val resolvedSettingsIntent = resolveSafeSettingsIntent(action.queryOrUri.trim())
                        ?: return "เรียกใช้ intent ไม่สำเร็จ: ไม่รู้จักหน้าการตั้งค่า '${action.queryOrUri}'"
                    resolvedSettingsIntent
                }
                DeepIntentKind.WHATSAPP_CHAT -> {
                    val parts = action.queryOrUri.trim().split("|", limit = 2)
                    val targetRaw = parts.firstOrNull().orEmpty().trim()
                    val bodyText = parts.getOrNull(1).orEmpty().trim()
                    val waUri = when {
                        targetRaw.startsWith("https://wa.me/", ignoreCase = true) -> targetRaw
                        targetRaw.count { it.isDigit() } >= 8 && targetRaw.none { it.isLetter() } -> {
                            val digits = targetRaw.filter { it.isDigit() }
                            val intl = if (digits.startsWith("0")) "62${digits.drop(1)}" else digits
                            val encodedMsg = if (bodyText.isNotBlank()) "?text=${URLEncoder.encode(bodyText, "UTF-8")}" else ""
                            "https://wa.me/$intl$encodedMsg"
                        }
                        else -> {
                            return "เปิด WhatsApp ก่อน (`open_app(app_name=\"WhatsApp\")`) แล้วค้นหาผู้ติดต่อ '$targetRaw' เพราะผู้ติดต่อเป็นชื่อ ไม่ใช่เบอร์ WA"
                        }
                    }
                    Intent(Intent.ACTION_VIEW, Uri.parse(waUri))
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(intent)
                "เรียกใช้ intent แล้ว"
            } catch (err: Throwable) {
                val shizuku = SkydiveApp.instance.shizukuBridge
                val dataStr = intent.dataString
                if (shizuku.isReady && !dataStr.isNullOrBlank() && shizuku.launchUriViaAm(dataStr, intent.`package`)) {
                    "เรียกใช้ intent แล้ว"
                } else {
                    throw err
                }
            }
        }.getOrElse { e -> "เรียกใช้ intent ไม่สำเร็จ: ${e.message}" }
    }

    private fun resolveSafeSettingsIntent(raw: String): Intent? {
        if (raw.isBlank()) return Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val key = raw.lowercase().trim()
            .removePrefix("android.provider.settings.")
            .removePrefix("settings.")
            .removePrefix("action_")
            .replace('-', '_')
            .replace(' ', '_')

        val samsungAction: String? = when (key) {
            "device_care", "การดูแลอุปกรณ์", "เพิ่มประสิทธิภาพ", "optimize" -> "com.samsung.android.sm.ACTION_DASHBOARD"
            "ram", "memory", "แรม", "ความจำ" -> "com.samsung.android.sm.ACTION_RAM"
            "ram_plus" -> "com.samsung.android.sm.ACTION_RAM_PLUS_ACTIVITY"
            "battery", "แบตเตอรี่" -> "com.samsung.android.sm.ACTION_BATTERY"
            "battery_protection", "การปกป้องแบตเตอรี่" -> "com.samsung.android.sm.ACTION_BATTERY_PROTECTION"
            "auto_care", "ดูแลอัตโนมัติ" -> "com.samsung.android.sm.ACTION_START_AUTO_CARE_ACTIVITY"
            else -> null
        }
        if (samsungAction != null) {
            val smIntent = Intent(samsungAction).setPackage("com.samsung.android.lool")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (smIntent.resolveActivity(packageManager) != null) return smIntent
        }

        val stdAction: String? = when {
            raw.startsWith("android.settings.") -> raw
            key in setOf("settings", "main", "การตั้งค่า", "ตั้งค่า") -> Settings.ACTION_SETTINGS
            key in setOf("storage", "internal_storage", "internal_storage_settings", "พื้นที่จัดเก็บข้อมูล", "ที่เก็บข้อมูล") -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            key in setOf("battery", "power_usage_summary", "แบตเตอรี่") -> Intent.ACTION_POWER_USAGE_SUMMARY
            key in setOf("display", "display_settings", "หน้าจอ", "การแสดงผล") -> Settings.ACTION_DISPLAY_SETTINGS
            key in setOf("apps", "application_settings", "manage_all_applications_settings", "แอป", "แอปพลิเคชัน") -> Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS
            key in setOf("sound", "sound_settings", "เสียง") -> Settings.ACTION_SOUND_SETTINGS
            key in setOf("wifi", "wifi_settings") -> Settings.ACTION_WIFI_SETTINGS
            key in setOf("bluetooth", "bluetooth_settings") -> Settings.ACTION_BLUETOOTH_SETTINGS
            key in setOf("location", "location_source_settings", "ตำแหน่ง") -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            key in setOf("accessibility", "accessibility_settings", "การช่วยการเข้าถึง") -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            key in setOf("security", "security_settings", "ความปลอดภัย") -> Settings.ACTION_SECURITY_SETTINGS
            key in setOf("notifications", "all_apps_notification_settings", "การแจ้งเตือน") -> "android.settings.ALL_APPS_NOTIFICATION_SETTINGS"
            key in setOf("developer", "application_development_settings", "ตัวเลือกนักพัฒนา") -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
            key in setOf("date", "date_settings", "วันที่") -> Settings.ACTION_DATE_SETTINGS
            key in setOf("dnd", "zen_mode_settings", "ห้ามรบกวน") -> "android.settings.ZEN_MODE_SETTINGS"
            key in setOf("hotspot", "tether_settings") -> "android.settings.TETHER_SETTINGS"
            else -> null
        }
        return stdAction?.let { act ->
            val base = Intent(act).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (act == Settings.ACTION_INTERNAL_STORAGE_SETTINGS) {
                val myFilesStorage = Intent(act).setPackage("com.sec.android.app.myfiles")
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                val settingsStorage = Intent(act).setPackage("com.android.settings")
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                when {
                    myFilesStorage.resolveActivity(packageManager) != null -> myFilesStorage
                    settingsStorage.resolveActivity(packageManager) != null -> settingsStorage
                    else -> base
                }
            } else {
                base
            }
        }
    }

    companion object {
        private const val BANKING_CHANNEL_ID = "skydive_banking_mode"
        private const val BANKING_NOTIF_ID = 4209

        @Volatile
        var instance: SkydiveAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _isOverlayVisible = MutableStateFlow(false)
        val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

        fun enterBankingMode(): Boolean {
            val svc = instance ?: return false
            svc.enterBankingSafeMode()
            return true
        }

        fun toggleOverlay(): Boolean {
            val svc = instance ?: return false
            return if (_isOverlayVisible.value) {
                svc.orbHiddenForBankingApp = false
                svc.detachOrbOverlay()
                false
            } else {
                svc.orbHiddenForBankingApp = false
                svc.showOrbOverlay()
                true
            }
        }
    }
}
