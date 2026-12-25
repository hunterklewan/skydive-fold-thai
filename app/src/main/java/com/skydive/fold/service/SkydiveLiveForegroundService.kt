package com.skydive.fold.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.skydive.fold.R
import com.skydive.fold.SkydiveApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Android 14–16 (API 34–36) Unified Live Foreground Service (`mediaProjection|microphone`).
 *
 * Guarantees that starting สกายน้อย Live directly from the Floating Orb on ANY screen
 * (Home, YouTube, WhatsApp, Games) ALWAYS holds an active FOREGROUND_SERVICE_MICROPHONE
 * (plus optional FOREGROUND_SERVICE_MEDIA_PROJECTION when screen sharing is granted)
 * so Android 16 NEVER silences or blocks background microphone capture!
 */
class SkydiveLiveForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                SkydiveApp.instance.mediaProjectionEngine.stopProjection()
                _isRunning.value = false
                _hasMicCapability.value = false
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_STOP_PROJECTION_ONLY -> {
                SkydiveApp.instance.mediaProjectionEngine.stopProjection()
                if (SkydiveApp.instance.liveEngine.state.value.isActive) {
                    // Downgrade cleanly to mic-only FGS while Live stays active
                    startMicForegroundInternal()
                } else {
                    _isRunning.value = false
                    _hasMicCapability.value = false
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_START_MIC_ONLY -> {
                startMicForegroundInternal()
                return START_NOT_STICKY
            }

            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val includeMic = intent.getBooleanExtra(EXTRA_INCLUDE_MIC, true)

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.w(TAG, "Projection start missing grant -> falling back to mic-only FGS")
                    if (includeMic) startMicForegroundInternal() else stopCatching()
                    return START_NOT_STICKY
                }

                ensureNotificationChannel()
                val micOk = includeMic && hasRecordAudioPermission()
                val notification = buildNotification(withProjection = true, withMic = micOk)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        if (micOk) {
                            fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        }
                        startForeground(NOTIF_ID, notification, fgsType)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                    } else {
                        startForeground(NOTIF_ID, notification)
                    }

                    val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val projection = mgr.getMediaProjection(resultCode, resultData)
                    if (projection == null) {
                        Log.e(TAG, "getMediaProjection returned null")
                        if (micOk) {
                            startMicForegroundInternal()
                        } else {
                            stopCatching()
                        }
                        return START_NOT_STICKY
                    }

                    val wm = getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
                    val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        wm?.currentWindowMetrics?.bounds
                    } else null
                    val geom = SkydiveApp.instance.foldDisplayManager.geometry.value
                    val dm = resources.displayMetrics
                    val w = bounds?.width()?.takeIf { it > 0 } ?: if (geom.widthPx > 0) geom.widthPx else dm.widthPixels
                    val h = bounds?.height()?.takeIf { it > 0 } ?: if (geom.heightPx > 0) geom.heightPx else dm.heightPixels
                    SkydiveApp.instance.mediaProjectionEngine.attachMediaProjection(
                        projection = projection,
                        screenWidthPx = w,
                        screenHeightPx = h,
                        densityDpi = dm.densityDpi
                    )
                    _isRunning.value = true
                    _hasMicCapability.value = micOk
                    Log.i(TAG, "SkydiveLiveForegroundService ACTIVE (projection=true, mic=$micOk)")
                } catch (t: Throwable) {
                    Log.e(TAG, "Failed to start projection+mic FGS: ${t.message}", t)
                    if (micOk) {
                        runCatching { startMicForegroundInternal() }.onFailure { stopCatching() }
                    } else {
                        stopCatching()
                    }
                }
                return START_NOT_STICKY
            }

            else -> {
                startMicForegroundInternal()
                return START_NOT_STICKY
            }
        }
    }

    private fun startMicForegroundInternal() {
        if (!hasRecordAudioPermission()) {
            Log.w(TAG, "RECORD_AUDIO not granted; cannot start mic FGS")
            stopCatching()
            return
        }
        ensureNotificationChannel()
        val withProj = SkydiveApp.instance.mediaProjectionEngine.isActive.value
        val notification = buildNotification(withProjection = withProj, withMic = true)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (withProj) {
                    fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIF_ID, notification, fgsType)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            _isRunning.value = true
            _hasMicCapability.value = true
            Log.i(TAG, "SkydiveLiveForegroundService ACTIVE (projection=$withProj, mic=true)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start mic FGS: ${t.message}", t)
            stopCatching()
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        _isRunning.value = false
        _hasMicCapability.value = false
        SkydiveApp.instance.mediaProjectionEngine.stopProjection()
        super.onDestroy()
    }

    private fun stopCatching() {
        _isRunning.value = false
        _hasMicCapability.value = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "สกายน้อย Live (เสียงและหน้าจอ)",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "ดูแลไมโครโฟนและการมองเห็นหน้าจอให้ทำงานอยู่ตลอดในทุกแอประหว่างเซสชัน Live"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(withProjection: Boolean, withMic: Boolean): Notification {
        val stopIntent = Intent(this, SkydiveLiveForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            510,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = when {
            withProjection && withMic -> "สกายน้อย Live ทำงาน (เสียง + หน้าจอ)"
            withProjection -> "ดวงตาสกายน้อย แบบเรียลไทม์ทำงาน"
            else -> "สกายน้อย Live ทำงาน (ไมโครโฟน)"
        }
        val subtitle = "คุยได้ทันทีทุกเมื่อ · หยุดอัตโนมัติในแอปธนาคาร (m-Banking)"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sky_status)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .addAction(0, "ปิด", stopPi)
            .build()
    }

    companion object {
        private const val TAG = "SkydiveLiveFgs"
        private const val CHANNEL_ID = "skydive_live_session"
        private const val NOTIF_ID = 4218

        const val ACTION_START_PROJECTION = "com.skydive.fold.action.START_PROJECTION"
        const val ACTION_START_MIC_ONLY = "com.skydive.fold.action.START_MIC_ONLY"
        const val ACTION_STOP_PROJECTION_ONLY = "com.skydive.fold.action.STOP_PROJECTION_ONLY"
        const val ACTION_STOP = "com.skydive.fold.action.STOP_LIVE_FGS"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_INCLUDE_MIC = "extra_include_mic"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _hasMicCapability = MutableStateFlow(false)
        val hasMicCapability: StateFlow<Boolean> = _hasMicCapability.asStateFlow()

        fun startWithGrant(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            includeMic: Boolean = true
        ): Boolean {
            val intent = Intent(context, SkydiveLiveForegroundService::class.java).apply {
                action = ACTION_START_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
                putExtra(EXTRA_INCLUDE_MIC, includeMic)
            }
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            }.onFailure { e ->
                Log.w(TAG, "startWithGrant failed: ${e.message}")
            }.getOrDefault(false)
        }

        fun startMicOnly(context: Context): Boolean {
            val intent = Intent(context, SkydiveLiveForegroundService::class.java).apply {
                action = ACTION_START_MIC_ONLY
            }
            return runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            }.onFailure { e ->
                Log.w(TAG, "startMicOnly failed (likely Android 14-16 background FGS restriction): ${e.message}")
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            if (!_isRunning.value && !SkydiveApp.instance.mediaProjectionEngine.isActive.value) return
            val intent = Intent(context, SkydiveLiveForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun stopProjectionOnly(context: Context) {
            val intent = Intent(context, SkydiveLiveForegroundService::class.java).apply {
                action = ACTION_STOP_PROJECTION_ONLY
            }
            runCatching { context.startService(intent) }
        }
    }
}
