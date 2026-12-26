package com.skydive.fold.core.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.KeyEvent
import com.skydive.fold.BuildConfig
import com.skydive.fold.core.config.AgentConfigStore
import com.skydive.fold.core.device.BankingAppDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream

enum class ShizukuStatus(val label: String) {
    DISABLED("ปิดใช้งาน"),
    NOT_INSTALLED("ยังไม่ได้ติดตั้ง"),
    STOPPED("Shizuku ยังไม่ทำงาน"),
    PERMISSION_REQUIRED("ต้องอนุญาต Shizuku"),
    CONNECTING("กำลังเชื่อมต่อ..."),
    READY("ทำงาน (โหมด Turbo)")
}

/**
 * Optional, zero-root Shizuku Privileged Accelerator for Skydive Fold 3.0.
 *
 * When Shizuku is running & authorized:
 * - Zero-throttle `screencap -p` via ParcelFileDescriptor pipe (~90-180ms vs Android's 1050ms A11y cap!)
 * - WebView / Game / PackageInstaller touch & keyevent fallback (Unicode paste via KEYCODE_PASTE!)
 * - Direct 1-step OS hardware controls (Brightness, Auto-Rotate, Wi-Fi, Bluetooth, Mobile Data, DND, Dark Mode)
 *
 * Safety & Fallback Guarantee:
 * - 100% optional: if Shizuku is absent, stopped, or revoked, every call safely returns null/false
 *   and Skydive seamlessly runs on pure AccessibilityService.
 * - Strict Banking Privacy Exclusion: refuses screen capture & input injection whenever a banking/wallet
 *   app is in foreground or Mode m-Banking is active!
 */
class ShizukuBridge(
    private val context: Context,
    private val configStore: AgentConfigStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(ShizukuStatus.STOPPED)
    val status: StateFlow<ShizukuStatus> = _status.asStateFlow()

    private val _permissionRevision = MutableStateFlow(0L)
    val permissionRevision: StateFlow<Long> = _permissionRevision.asStateFlow()

    @Volatile
    private var autoGrantInFlight: Boolean = false

    @Volatile
    private var lastAutoGrantAtMs: Long = 0L

    @Volatile
    private var shellService: ISkydiveShellService? = null

    @Volatile
    private var isBinding: Boolean = false

    @Volatile
    private var listenersRegistered: Boolean = false

    @Volatile
    var isBankingPrivacyActive: Boolean = false

    val isReady: Boolean
        get() = configStore.config.value.enableShizukuBackend &&
            _status.value == ShizukuStatus.READY &&
            shellService?.asBinder()?.isBinderAlive == true

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, SkydiveShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .tag("SkydiveShellUserService")
            .version(BuildConfig.VERSION_CODE)
            .debuggable(BuildConfig.DEBUG)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            isBinding = false
            if (service != null && service.pingBinder()) {
                shellService = ISkydiveShellService.Stub.asInterface(service)
                _status.value = ShizukuStatus.READY
                Log.i(TAG, "Shizuku UserService READY (Turbo OS Accelerator connected!)")
                autoGrantOwnPermissionsAsync()
            } else {
                shellService = null
                refreshStatus()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBinding = false
            shellService = null
            Log.w(TAG, "Shizuku UserService disconnected")
            refreshStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.d(TAG, "Shizuku binder received")
        refreshAndAutoBind()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder dead")
        isBinding = false
        shellService = null
        refreshStatus()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_PERM_REQ_CODE) {
            Log.i(TAG, "Shizuku permission result: granted=${grantResult == PackageManager.PERMISSION_GRANTED}")
            refreshAndAutoBind()
        }
    }

    fun init() {
        if (listenersRegistered) return
        listenersRegistered = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }.onFailure {
            Log.w(TAG, "Shizuku listener init skipped: ${it.message}")
        }
        refreshAndAutoBind()
    }

    fun isShizukuInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun refreshStatus(): ShizukuStatus {
        val cfg = configStore.config.value
        if (!cfg.enableShizukuBackend) {
            _status.value = ShizukuStatus.DISABLED
            return ShizukuStatus.DISABLED
        }
        if (!isShizukuInstalled()) {
            _status.value = ShizukuStatus.NOT_INSTALLED
            return ShizukuStatus.NOT_INSTALLED
        }
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            shellService = null
            _status.value = ShizukuStatus.STOPPED
            return ShizukuStatus.STOPPED
        }
        if (shellService?.asBinder()?.isBinderAlive == true) {
            _status.value = ShizukuStatus.READY
            return ShizukuStatus.READY
        }
        val granted = runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val next = when {
            !granted -> ShizukuStatus.PERMISSION_REQUIRED
            isBinding -> ShizukuStatus.CONNECTING
            else -> ShizukuStatus.CONNECTING
        }
        _status.value = next
        return next
    }

    fun refreshAndAutoBind() {
        val st = refreshStatus()
        if (st == ShizukuStatus.DISABLED) {
            unbindQuietly()
            return
        }
        if (st == ShizukuStatus.CONNECTING && !isBinding && shellService?.asBinder()?.isBinderAlive != true) {
            bindServiceInternal()
        }
    }

    /**
     * Uses the privileged shell UserService to grant every runtime/special permission this app
     * declares and to enable its own AccessibilityService. Runs once per successful binding;
     * idempotent if a later permission was revoked and the service reconnects.
     */
    fun autoGrantOwnPermissionsAsync() {
        if (autoGrantInFlight) return
        if (!configStore.config.value.enableShizukuBackend) return
        val svc = shellService ?: return
        if (!svc.asBinder().isBinderAlive) return
        val now = System.currentTimeMillis()
        if (now - lastAutoGrantAtMs in 0L..2_500L) return
        autoGrantInFlight = true
        lastAutoGrantAtMs = now
        scope.launch {
            try {
                val result = runCatching {
                    withTimeoutOrNull(12_000L) { svc.grantAllOwnPermissions() }
                }.onFailure { handleRemoteFailure(it) }.getOrNull()
                Log.i(TAG, "Shizuku auto-grant own permissions: ${result ?: "no-reply"}")
                if (result != null && result != "no-reply") {
                    _permissionRevision.value += 1L
                }
            } finally {
                autoGrantInFlight = false
            }
        }
    }

    fun requestPermission(): Boolean {
        val st = refreshStatus()
        if (st == ShizukuStatus.NOT_INSTALLED || st == ShizukuStatus.STOPPED || st == ShizukuStatus.DISABLED) {
            return false
        }
        return runCatching {
            if (Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindServiceInternal()
                true
            } else {
                Shizuku.requestPermission(SHIZUKU_PERM_REQ_CODE)
                true
            }
        }.onFailure { e ->
            Log.w(TAG, "requestPermission failed: ${e.message}")
        }.getOrDefault(false)
    }

    fun openShizukuApp(ctx: Context): Boolean {
        return runCatching {
            val intent = ctx.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ?: return false
            ctx.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun bindServiceInternal() {
        if (isBinding) return
        if (!configStore.config.value.enableShizukuBackend) return
        isBinding = true
        _status.value = ShizukuStatus.CONNECTING
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { e ->
            isBinding = false
            Log.w(TAG, "bindUserService failed: ${e.message}")
            refreshStatus()
        }
    }

    fun unbindQuietly() {
        isBinding = false
        val hadSvc = shellService != null
        shellService = null
        if (hadSvc) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, serviceConnection, true) }
        }
    }

    private fun activeServiceOrNull(activePackage: String = ""): ISkydiveShellService? {
        if (!configStore.config.value.enableShizukuBackend) return null
        if (isBankingPrivacyActive) return null
        if (activePackage.isNotBlank() && BankingAppDetector.isBankingOrWalletApp(activePackage)) {
            Log.w(TAG, "Shizuku privacy exclusion: refused privileged op on banking app $activePackage")
            return null
        }
        val svc = shellService
        if (svc != null && svc.asBinder().isBinderAlive) return svc
        if (svc != null) {
            shellService = null
            scope.launch { refreshAndAutoBind() }
        }
        return null
    }

    // =========================================================================
    // Zero-Throttle Screen Capture (bypasses Android 1050ms A11y screenshot cap!)
    // =========================================================================

    suspend fun captureScreenBitmap(activePackage: String = ""): Bitmap? = withContext(Dispatchers.IO) {
        val svc = activeServiceOrNull(activePackage) ?: return@withContext null
        withTimeoutOrNull(1_800L) {
            runCatching {
                val readFd: ParcelFileDescriptor = svc.captureScreenPngPipe() ?: return@runCatching null
                val pngBytes = ParcelFileDescriptor.AutoCloseInputStream(readFd).use { inp ->
                    val baos = ByteArrayOutputStream(256 * 1024)
                    val buf = ByteArray(65_536)
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        baos.write(buf, 0, n)
                    }
                    baos.toByteArray()
                }
                if (pngBytes.size < 128) return@runCatching null
                BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
            }.onFailure { e ->
                Log.w(TAG, "Shizuku screencap failed (falling back to A11y): ${e.message}")
                handleRemoteFailure(e)
            }.getOrNull()
        }
    }

    // =========================================================================
    // Privileged Input Injection (WebView / Game / PackageInstaller fallback!)
    // =========================================================================

    suspend fun tap(x: Int, y: Int, activePackage: String = ""): Boolean = withContext(Dispatchers.IO) {
        val svc = activeServiceOrNull(activePackage) ?: return@withContext false
        withTimeoutOrNull(1_600L) {
            runCatching { svc.injectTap(x, y) }
                .onFailure { handleRemoteFailure(it) }
                .getOrDefault(false)
        } ?: false
    }

    suspend fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
        activePackage: String = ""
    ): Boolean = withContext(Dispatchers.IO) {
        val svc = activeServiceOrNull(activePackage) ?: return@withContext false
        withTimeoutOrNull((durationMs + 1_600L).coerceAtMost(5_000L)) {
            runCatching { svc.injectSwipe(x1, y1, x2, y2, durationMs) }
                .onFailure { handleRemoteFailure(it) }
                .getOrDefault(false)
        } ?: false
    }

    suspend fun keyEvent(keyCode: Int, activePackage: String = ""): Boolean = withContext(Dispatchers.IO) {
        val svc = activeServiceOrNull(activePackage) ?: return@withContext false
        withTimeoutOrNull(1_500L) {
            runCatching { svc.injectKeyEvent(keyCode) }
                .onFailure { handleRemoteFailure(it) }
                .getOrDefault(false)
        } ?: false
    }

    suspend fun selectAllAndDelete(activePackage: String = ""): Boolean = withContext(Dispatchers.IO) {
        val svc = activeServiceOrNull(activePackage) ?: return@withContext false
        withTimeoutOrNull(2_200L) {
            runCatching {
                // Android 13-16: CTRL_LEFT (113) + A (29), then DEL (67)
                val selOk = svc.injectKeyCombination(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_A)
                delay(60L)
                val delOk = svc.injectKeyEvent(KeyEvent.KEYCODE_DEL)
                selOk || delOk
            }.onFailure { handleRemoteFailure(it) }.getOrDefault(false)
        } ?: false
    }

    suspend fun injectAsciiText(text: String, activePackage: String = ""): Boolean = withContext(Dispatchers.IO) {
        val svc = activeServiceOrNull(activePackage) ?: return@withContext false
        withTimeoutOrNull(2_000L) {
            runCatching { svc.injectAsciiText(text) }
                .onFailure { handleRemoteFailure(it) }
                .getOrDefault(false)
        } ?: false
    }

    // =========================================================================
    // Direct 1-Step Privileged System Controls (zero Settings-panel hops!)
    // =========================================================================

    suspend fun setBrightnessPercent(percent: Int): Boolean {
        val level = ((percent.coerceIn(1, 100) / 100f) * 255f).toInt().coerceIn(4, 255)
        val r1 = runAllowed(arrayOf("settings", "put", "system", "screen_brightness_mode", "0"))
        val r2 = runAllowed(arrayOf("settings", "put", "system", "screen_brightness", level.toString()))
        return r1 != null && !r1.startsWith("ERR:") && r2 != null && !r2.startsWith("ERR:")
    }

    suspend fun getBrightnessPercent(): Int? {
        val raw = runAllowed(arrayOf("settings", "get", "system", "screen_brightness")) ?: return null
        val v = raw.trim().toIntOrNull() ?: return null
        return ((v / 255f) * 100f).toInt().coerceIn(0, 100)
    }

    suspend fun setAutoRotate(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("settings", "put", "system", "accelerometer_rotation", if (enabled) "1" else "0"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun setWifiEnabled(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("cmd", "wifi", "set-wifi-enabled", if (enabled) "enabled" else "disabled"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun setBluetoothEnabled(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("cmd", "bluetooth_manager", if (enabled) "enable" else "disable"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun setMobileDataEnabled(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("svc", "data", if (enabled) "enable" else "disable"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun setAirplaneMode(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("cmd", "connectivity", "airplane-mode", if (enabled) "enable" else "disable"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun setDndEnabled(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("cmd", "notification", "set_dnd", if (enabled) "on" else "off"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun setDarkModeEnabled(enabled: Boolean): Boolean {
        val r = runAllowed(arrayOf("cmd", "uimode", "night", if (enabled) "yes" else "no"))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun dispatchMediaCommand(action: String): Boolean {
        // action: play-pause | next | previous
        val r = runAllowed(arrayOf("cmd", "media_session", "dispatch", action))
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun launchPackageViaAm(packageName: String): Boolean {
        val clean = packageName.trim()
        if (clean.isBlank() || !Regex("^[a-zA-Z0-9._]+$").matches(clean)) return false
        val r = runAllowed(
            arrayOf("am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", clean)
        )
        return r != null && !r.startsWith("ERR:")
    }

    suspend fun launchUriViaAm(uri: String, packageName: String? = null): Boolean {
        val cleanUri = uri.trim()
        if (cleanUri.isBlank()) return false
        val args = buildList {
            add("am"); add("start"); add("-a"); add("android.intent.action.VIEW"); add("-d"); add(cleanUri)
            if (!packageName.isNullOrBlank() && Regex("^[a-zA-Z0-9._]+$").matches(packageName)) {
                add("-p"); add(packageName)
            }
        }.toTypedArray()
        val r = runAllowed(args)
        return r != null && !r.startsWith("ERR:")
    }

    private suspend fun runAllowed(args: Array<String>, timeoutMs: Int = 2_000): String? =
        withContext(Dispatchers.IO) {
            val svc = activeServiceOrNull() ?: return@withContext null
            withTimeoutOrNull(timeoutMs.toLong() + 400L) {
                runCatching { svc.runAllowedCommand(args, timeoutMs) }
                    .onFailure { handleRemoteFailure(it) }
                    .getOrNull()
            }
        }

    private fun handleRemoteFailure(e: Throwable) {
        Log.w(TAG, "Shizuku IPC error: ${e.message}")
        if (e is android.os.DeadObjectException || e is android.os.RemoteException) {
            shellService = null
            scope.launch { refreshAndAutoBind() }
        }
    }

    companion object {
        private const val TAG = "SkydiveShizuku"
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PERM_REQ_CODE = 3107
    }
}
