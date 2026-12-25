package com.skydive.fold.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skydive.fold.SkydiveApp
import com.skydive.fold.core.config.AgentMode
import com.skydive.fold.core.shizuku.ShizukuStatus
import com.skydive.fold.service.SkydiveAccessibilityService
import com.skydive.fold.ui.components.MinimalCard
import com.skydive.fold.ui.components.PermissionRow
import com.skydive.fold.ui.components.SectionLabel
import com.skydive.fold.ui.components.SkyMood
import com.skydive.fold.ui.components.SkyStorybookPortraitCard
import com.skydive.fold.ui.components.StatusBadge
import com.skydive.fold.ui.theme.LocalSkydiveColors
import com.skydive.fold.ui.theme.SkydiveColors
import com.skydive.fold.ui.theme.SkydiveIcons

data class PermissionSnapshot(
    val accessibilityGranted: Boolean,
    val micGranted: Boolean,
    val notificationsGranted: Boolean = true,
    val hardwareShortcutActive: Boolean = false
)

@Composable
fun HomeScreen(
    permissions: PermissionSnapshot,
    isExpandedScreen: Boolean,
    onToggleOverlay: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotifPermission: () -> Unit = {},
    onOpenAppInfo: () -> Unit,
    onGoToSettings: () -> Unit
) {
    val ctx = LocalContext.current
    val config by SkydiveApp.instance.configStore.config.collectAsState()
    val uiState by SkydiveApp.instance.orchestrator.uiState.collectAsState()
    val geometry by SkydiveApp.instance.foldDisplayManager.geometry.collectAsState()
    val accessibilityConnected by SkydiveAccessibilityService.isConnected.collectAsState()
    val orbVisible by SkydiveAccessibilityService.isOverlayVisible.collectAsState()
    val liveState by SkydiveApp.instance.liveEngine.state.collectAsState()
    val shizukuStatus by SkydiveApp.instance.shizukuBridge.status.collectAsState()
    val projectionActive by SkydiveApp.instance.mediaProjectionEngine.isActive.collectAsState()

    val effectivePermissions = permissions.copy(accessibilityGranted = accessibilityConnected)
    val homeMood = SkyMood.resolve(uiState.phase, liveState.status, false)
    val brainBadge = buildString {
        if (liveState.isActive && liveState.transport.badge.isNotBlank()) {
            append("Gemini Live · ${liveState.transport.badge}")
        } else if (config.enableLiveWebRtc) {
            append("Gemini Live WebRTC")
        } else {
            append("Gemini Live WS")
        }
        if (projectionActive) append(" · หน้าจอ")
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (isExpandedScreen) 28.dp else 18.dp, vertical = 16.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Text(
                    text = "สกายน้อย",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Text(
                    text = buildString {
                        append("Pure Gemini Live · มัลติทัช 2 นิ้ว")
                        if (shizukuStatus == ShizukuStatus.READY) append(" · Shizuku")
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalSkydiveColors.current.textSecondary
                )
            }
            StatusBadge(
                label = geometry.posture.label,
                color = if (liveState.isActive) SkydiveColors.Sky else if (orbVisible) SkydiveColors.Emerald else MaterialTheme.colorScheme.primary
            )
        }

        SkyStorybookPortraitCard(
            mood = homeMood,
            statusTitle = when {
                liveState.isActive && liveState.aiTranscript.isNotBlank() && liveState.aiTranscript != "พร้อม" -> liveState.aiTranscript
                liveState.isActive -> "สกายน้อย Live กำลังทำงาน — พูดได้เลย หรือแตะ Orb เพื่อแทรก"
                !config.hasGeminiLiveReady -> "ใส่ Gemini API Key ในตั้งค่าเพื่อเริ่มคุย Live"
                else -> homeMood.greetingBubble
            },
            brainLabel = brainBadge
        )

        HeroControlCard(
            orbVisible = orbVisible,
            liveActive = liveState.isActive,
            liveReady = config.hasGeminiLiveReady,
            readyToLaunch = effectivePermissions.accessibilityGranted,
            hardwareShortcutActive = effectivePermissions.hardwareShortcutActive,
            mode = uiState.mode,
            onModeChange = { SkydiveApp.instance.orchestrator.setMode(it) },
            onToggleLive = {
                if (!orbVisible && effectivePermissions.accessibilityGranted) onToggleOverlay()
                SkydiveApp.instance.liveEngine.toggleLiveSession(launcherContext = ctx)
            },
            onToggleOverlay = onToggleOverlay,
            onEnterBankingMode = { SkydiveAccessibilityService.enterBankingMode() },
            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
            onGoToSettings = onGoToSettings
        )

        ReadinessChecklistCard(
            permissions = effectivePermissions,
            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
            onRequestMicPermission = onRequestMicPermission,
            onRequestNotifPermission = onRequestNotifPermission
        )

        QuickExamplesCard(
            onRunCommand = { cmd ->
                if (!orbVisible && effectivePermissions.accessibilityGranted) onToggleOverlay()
                if (liveState.isActive) {
                    SkydiveApp.instance.liveEngine.sendUserText(cmd)
                } else {
                    SkydiveApp.instance.orchestrator.submitCommand(cmd)
                }
            }
        )

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun HeroControlCard(
    orbVisible: Boolean,
    liveActive: Boolean,
    liveReady: Boolean,
    readyToLaunch: Boolean,
    hardwareShortcutActive: Boolean,
    mode: AgentMode,
    onModeChange: (AgentMode) -> Unit,
    onToggleLive: () -> Unit,
    onToggleOverlay: () -> Unit,
    onEnterBankingMode: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onGoToSettings: () -> Unit
) {
    val ext = LocalSkydiveColors.current

    MinimalCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                ) {
                    Icon(SkydiveIcons.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(19.dp))
                }
                Column {
                    Text(
                        text = when {
                            liveActive -> "สกายน้อย Live กำลังทำงาน"
                            orbVisible -> "ออร์บสกายน้อย พร้อมแล้ว"
                            else -> "พร้อมออกตัว"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "แตะ Orb 1 ครั้ง เปิด Live ได้ในทุกแอป",
                        style = MaterialTheme.typography.labelSmall,
                        color = ext.textSecondary
                    )
                }
            }
            StatusBadge(
                label = if (liveActive) "LIVE ON" else if (orbVisible) "ORB ON" else "IDLE",
                color = if (liveActive) SkydiveColors.Sky else if (orbVisible) SkydiveColors.Emerald else ext.textSecondary
            )
        }

        Spacer(modifier = Modifier.height(14.dp))

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(ext.surfaceElevated)
                .padding(4.dp)
        ) {
            ModeSegmentButton("Action", "ควบคุมโดยตรง", SkydiveIcons.TouchApp, mode == AgentMode.ACTION, Modifier.weight(1f)) {
                onModeChange(AgentMode.ACTION)
            }
            ModeSegmentButton("Guidance", "ไฮไลต์แนะนำ", SkydiveIcons.Visibility, mode == AgentMode.GUIDANCE, Modifier.weight(1f)) {
                onModeChange(AgentMode.GUIDANCE)
            }
        }

        if (liveReady && readyToLaunch) {
            Spacer(modifier = Modifier.height(14.dp))
            Button(
                onClick = onToggleLive,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (liveActive) SkydiveColors.Rose else SkydiveColors.Sky,
                    contentColor = if (liveActive) Color.White else Color(0xFF04131A)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                Icon(if (liveActive) SkydiveIcons.Stop else SkydiveIcons.Mic, contentDescription = null, modifier = Modifier.size(19.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (liveActive) "หยุด สกายน้อย Live" else "เริ่ม สกายน้อย Live",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        Button(
            onClick = onToggleOverlay,
            shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (orbVisible) SkydiveColors.Rose else MaterialTheme.colorScheme.primary,
                contentColor = if (orbVisible) Color.White else MaterialTheme.colorScheme.onPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Icon(if (orbVisible) SkydiveIcons.Stop else SkydiveIcons.PlayArrow, contentDescription = null, modifier = Modifier.size(19.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = when {
                    orbVisible -> "ซ่อน ออร์บสกายน้อย"
                    readyToLaunch -> "แสดง ออร์บสกายน้อย"
                    else -> "เปิดใช้การช่วยการเข้าถึงก่อน"
                },
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.5.sp
            )
        }

        if (readyToLaunch) {
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onEnterBankingMode,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                Icon(SkydiveIcons.Security, contentDescription = null, tint = SkydiveColors.Amber, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (hardwareShortcutActive) "โหมด m-Banking (ตั้งปุ่มลัดแล้ว)" else "โหมด m-Banking (หน่วง 1 แตะ)",
                    fontWeight = FontWeight.Medium,
                    fontSize = 13.5.sp,
                    maxLines = 1
                )
            }
        }

        if (!liveReady) {
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(SkydiveColors.Amber.copy(alpha = 0.12f))
                    .clickable(onClick = onGoToSettings)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "วาง Gemini API Key ในตั้งค่าเพื่อเปิดใช้ สกายน้อย Live.",
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("ตั้งค่า", color = SkydiveColors.Amber, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp)
            }
        }
    }
}

@Composable
private fun ModeSegmentButton(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val ext = LocalSkydiveColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) MaterialTheme.colorScheme.surface else Color.Transparent)
            .border(if (selected) 1.dp else 0.dp, if (selected) ext.border else Color.Transparent, RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) MaterialTheme.colorScheme.primary else ext.textSecondary, modifier = Modifier.size(18.dp))
        Column {
            Text(title, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, fontSize = 11.sp, color = ext.textSecondary)
        }
    }
}

@Composable
private fun ReadinessChecklistCard(
    permissions: PermissionSnapshot,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onRequestNotifPermission: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel("ความพร้อมของอุปกรณ์")
        MinimalCard {
            PermissionRow(
                icon = SkydiveIcons.AccessibilityNew,
                title = "บริการการช่วยการเข้าถึง",
                subtitle = "ควบคุม 1 นิ้ว & มัลติทัช 2 นิ้ว + Floating Orb",
                granted = permissions.accessibilityGranted,
                onClick = onOpenAccessibilitySettings
            )
            PermissionRow(
                icon = SkydiveIcons.Mic,
                title = "สิทธิ์ไมโครโฟน",
                subtitle = "เสียงสองทาง Gemini Live จาก Orb ได้ในทุกแอป",
                granted = permissions.micGranted,
                onClick = onRequestMicPermission
            )
            if (!permissions.notificationsGranted) {
                PermissionRow(
                    icon = SkydiveIcons.Info,
                    title = "สิทธิ์การแจ้งเตือน",
                    subtitle = "เพื่อให้บริการ Live & โหมด m-Banking เสถียรบน Android 16",
                    granted = false,
                    onClick = onRequestNotifPermission
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickExamplesCard(onRunCommand: (String) -> Unit) {
    val ext = LocalSkydiveColors.current
    val samples = listOf(
        "เพิ่มเสียง",
        "เปิดไฟฉาย",
        "ตรวจพื้นที่จัดเก็บ",
        "คำนวณ 150,000 คูณ 15",
        "ค้นหาร้านกาแฟใกล้สุดใน Maps"
    )
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionLabel("ลองเร็ว ๆ (Layer 0 · Rp 0)")
        MinimalCard {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                samples.forEach { sample ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(ext.surfaceElevated)
                            .border(1.dp, ext.border, RoundedCornerShape(12.dp))
                            .clickable { onRunCommand(sample) }
                            .padding(horizontal = 12.dp, vertical = 9.dp)
                    ) {
                        Text(sample, fontSize = 12.5.sp, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}
