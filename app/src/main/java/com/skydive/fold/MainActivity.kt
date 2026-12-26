package com.skydive.fold

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import com.skydive.fold.ui.theme.SkydiveIcons
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import com.skydive.fold.core.device.AccessibilityShortcutHelper
import com.skydive.fold.service.SkydiveAccessibilityService
import com.skydive.fold.service.WakeWordForegroundService
import com.skydive.fold.ui.screens.HomeScreen
import com.skydive.fold.ui.screens.MemoryScreen
import com.skydive.fold.ui.screens.PermissionSnapshot
import com.skydive.fold.ui.screens.SettingsScreen
import com.skydive.fold.ui.theme.SkydiveFoldTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val permissionState = mutableStateOf(
        PermissionSnapshot(
            accessibilityGranted = false,
            micGranted = false
        )
    )

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        observeFoldPosture()
        refreshDisplayMetrics()
        refreshPermissions()
        handleDebugTestIntent(intent)
        lifecycleScope.launch {
            SkydiveApp.instance.shizukuBridge.permissionRevision.collect { revision ->
                if (revision > 0L) {
                    refreshPermissions()
                    val cfg = SkydiveApp.instance.configStore.config.value
                    if (cfg.enableWakeWord &&
                        !WakeWordForegroundService.isRunning.value &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        WakeWordForegroundService.start(this@MainActivity)
                    }
                }
            }
        }

        setContent {
            SkydiveFoldTheme {
                SkydiveRootApp(
                    permissions = permissionState.value,
                    onToggleOrb = { toggleOrb() },
                    onOpenAccessibilitySettings = {
                        startActivity(AccessibilityShortcutHelper.buildDirectAccessibilityIntent(this))
                    },
                    onRequestMicPermission = {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onRequestNotifPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onOpenAppInfo = {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleDebugTestIntent(intent)
    }

    private fun handleDebugTestIntent(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        if (intent?.getBooleanExtra("test_live_stop", false) == true) {
            SkydiveApp.instance.liveEngine.stopSession("Debug stop")
            return
        }
        val livePrompt = intent?.getStringExtra("test_live_prompt")?.trim().orEmpty()
        if (livePrompt.isNotBlank()) {
            val engine = SkydiveApp.instance.liveEngine
            if (engine.state.value.isActive) {
                engine.sendUserText(livePrompt)
            } else {
                engine.startSession(enableMic = false, initialTextPrompt = livePrompt)
            }
            return
        }
        val cmd = intent?.getStringExtra("test_command")?.trim().orEmpty()
        if (cmd.isNotBlank()) {
            SkydiveApp.instance.orchestrator.submitCommand(cmd)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshDisplayMetrics()
        refreshPermissions()
        SkydiveApp.instance.shizukuBridge.refreshAndAutoBind()
        SkydiveApp.instance.shizukuBridge.autoGrantOwnPermissionsAsync()
        val cfg = SkydiveApp.instance.configStore.config.value
        if (cfg.enableWakeWord &&
            !WakeWordForegroundService.isRunning.value &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) {
            WakeWordForegroundService.start(this)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshDisplayMetrics()
    }

    private fun observeFoldPosture() {
        lifecycleScope.launch {
            WindowInfoTracker.getOrCreate(this@MainActivity)
                .windowLayoutInfo(this@MainActivity)
                .collect { layoutInfo ->
                    val folding = layoutInfo.displayFeatures
                        .filterIsInstance<FoldingFeature>()
                        .firstOrNull()
                    val isHalfOpened = folding?.state == FoldingFeature.State.HALF_OPENED
                    if (isInMultiWindowMode) {
                        // In split-screen / pop-up mode, NEVER overwrite full physical display bounds!
                        SkydiveApp.instance.foldDisplayManager.updatePostureOnly(isHalfOpened)
                    } else {
                        val bounds = windowManager.maximumWindowMetrics.bounds
                        SkydiveApp.instance.foldDisplayManager.updateMetrics(
                            widthPx = bounds.width(),
                            heightPx = bounds.height(),
                            densityDpi = resources.configuration.densityDpi,
                            isHalfOpened = isHalfOpened
                        )
                    }
                }
        }
    }

    private fun refreshDisplayMetrics() {
        if (isInMultiWindowMode) return
        val bounds = windowManager.maximumWindowMetrics.bounds
        SkydiveApp.instance.foldDisplayManager.updateMetrics(
            widthPx = bounds.width(),
            heightPx = bounds.height(),
            densityDpi = resources.configuration.densityDpi
        )
    }

    private fun refreshPermissions() {
        val accConnected = SkydiveAccessibilityService.isConnected.value
        val micOk = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val hwShortcut = AccessibilityShortcutHelper.isNativeShortcutConfigured(this)

        permissionState.value = PermissionSnapshot(
            accessibilityGranted = accConnected,
            micGranted = micOk,
            notificationsGranted = notifOk,
            hardwareShortcutActive = hwShortcut
        )
    }

    private fun toggleOrb() {
        if (!SkydiveAccessibilityService.isConnected.value) {
            startActivity(AccessibilityShortcutHelper.buildDirectAccessibilityIntent(this))
            return
        }
        SkydiveAccessibilityService.toggleOverlay()
    }
}

@Composable
private fun SkydiveRootApp(
    permissions: PermissionSnapshot,
    onToggleOrb: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotifPermission: () -> Unit,
    onOpenAppInfo: () -> Unit
) {
    val geometry by SkydiveApp.instance.foldDisplayManager.geometry.collectAsState()
    val isExpanded = geometry.isExpandedScreen
    var activeTab by rememberSaveable { mutableIntStateOf(0) }

    val navItems = listOf(
        Triple(0, "ควบคุม", SkydiveIcons.AutoAwesome),
        Triple(1, "ความจำ", SkydiveIcons.Psychology),
        Triple(2, "ตั้งค่า", SkydiveIcons.Tune)
    )

    if (isExpanded) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding()
        ) {
            NavigationRail(
                containerColor = MaterialTheme.colorScheme.surface,
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(vertical = 8.dp)
            ) {
                navItems.forEach { (idx, label, icon) ->
                    NavigationRailItem(
                        selected = activeTab == idx,
                        onClick = { activeTab = idx },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label) }
                    )
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            ) {
                when (activeTab) {
                    0 -> HomeScreen(
                        permissions = permissions,
                        isExpandedScreen = true,
                        onToggleOverlay = onToggleOrb,
                        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                        onRequestMicPermission = onRequestMicPermission,
                        onRequestNotifPermission = onRequestNotifPermission,
                        onOpenAppInfo = onOpenAppInfo,
                        onGoToSettings = { activeTab = 2 }
                    )
                    1 -> MemoryScreen(isExpandedScreen = true)
                    else -> SettingsScreen(isExpandedScreen = true)
                }
            }
        }
    } else {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp
                ) {
                    navItems.forEach { (idx, label, icon) ->
                        NavigationBarItem(
                            selected = activeTab == idx,
                            onClick = { activeTab = idx },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label) }
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (activeTab) {
                    0 -> HomeScreen(
                        permissions = permissions,
                        isExpandedScreen = false,
                        onToggleOverlay = onToggleOrb,
                        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                        onRequestMicPermission = onRequestMicPermission,
                        onRequestNotifPermission = onRequestNotifPermission,
                        onOpenAppInfo = onOpenAppInfo,
                        onGoToSettings = { activeTab = 2 }
                    )
                    1 -> MemoryScreen(isExpandedScreen = false)
                    else -> SettingsScreen(isExpandedScreen = false)
                }
            }
        }
    }
}
