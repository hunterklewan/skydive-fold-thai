package com.skydive.fold.ui.screens

import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skydive.fold.MediaProjectionPermissionActivity
import com.skydive.fold.SkydiveApp
import com.skydive.fold.core.config.AgentConfig
import com.skydive.fold.core.config.ThemePreference
import com.skydive.fold.core.llm.GeminiClient
import com.skydive.fold.core.shizuku.ShizukuStatus
import com.skydive.fold.service.SkydiveLiveForegroundService
import com.skydive.fold.service.WakeWordForegroundService
import com.skydive.fold.ui.components.MinimalCard
import com.skydive.fold.ui.components.SectionLabel
import com.skydive.fold.ui.theme.LocalSkydiveColors
import com.skydive.fold.ui.theme.SkydiveColors
import com.skydive.fold.ui.theme.SkydiveIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch


private data class GeminiVoiceOption(
    val id: String,
    val title: String,
    val detail: String
)

private val GeminiVoiceOptions = listOf(
    GeminiVoiceOption("Aoede", "Aoede", "เสียงผู้หญิง อบอุ่น นุ่มนวล เป็นธรรมชาติ"),
    GeminiVoiceOption("Puck", "Puck", "เสียงผู้ชาย สดใส กระฉับกระเฉง มีชีวิตชีวา"),
    GeminiVoiceOption("Kore", "Kore", "เสียงผู้หญิง มั่นคง ชัดเจน กระชับ"),
    GeminiVoiceOption("Fenrir", "Fenrir", "เสียงผู้ชาย คึกคัก เข้มข้น มีพลัง"),
    GeminiVoiceOption("Charon", "Charon", "เสียงผู้ชาย ทุ้มลึก น่าเชื่อถือ"),
    GeminiVoiceOption("Leda", "Leda", "เสียงผู้หญิง อ่อนเยาว์ สดใส อ่อนหวาน"),
    GeminiVoiceOption("Orus", "Orus", "เสียงผู้ชาย หนักแน่น มั่นใจ"),
    GeminiVoiceOption("Zephyr", "Zephyr", "เสียงผู้หญิง ร่าเริง สว่างใส")
)

/**
 * Skydive Fold 4.0 — Ultra-Clean Single-Engine Settings Screen (Google Gemini Live + Layer 0 Local).
 */
@Composable
fun SettingsScreen(isExpandedScreen: Boolean) {
    val store = SkydiveApp.instance.configStore
    val config by store.config.collectAsState()
    val shizukuBridge = SkydiveApp.instance.shizukuBridge
    val shizukuStatus by shizukuBridge.status.collectAsState()
    val projectionEngine = SkydiveApp.instance.mediaProjectionEngine
    val projectionActive by projectionEngine.isActive.collectAsState()
    val wakeRunning by WakeWordForegroundService.isRunning.collectAsState()
    val ext = LocalSkydiveColors.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    var showKey by remember { mutableStateOf(false) }
    var testMsg by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf<Boolean?>(null) }
    val voicePreview = SkydiveApp.instance.voicePreview
    val previewState by voicePreview.state.collectAsState()
    DisposableEffect(Unit) {
        onDispose { voicePreview.stop() }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = if (isExpandedScreen) 28.dp else 18.dp, vertical = 16.dp)
    ) {
        Column {
            Text(
                text = "ตั้งค่าสกายน้อย",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Text(
                text = "เอนจินเดียว Google Gemini Live · Gemini 4 Live (WebSocket ฟรี 65K TPM)",
                style = MaterialTheme.typography.bodyMedium,
                color = ext.textSecondary
            )
            Text(
                text = "คลาสสิก: Gemini 3.5 Flash Lite → 3.1 Flash Lite สำรอง",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary
            )
        }

        // 1. GOOGLE GEMINI LIVE (SINGLE ENGINE)
        SectionLabel("Google Gemini Live (เอนจินเดียว)")
        MinimalCard {
            var draftKey by remember(config.geminiApiKey) { mutableStateOf(config.geminiApiKey) }
            LaunchedEffect(draftKey) {
                if (draftKey == config.geminiApiKey) return@LaunchedEffect
                delay(280L)
                store.update { it.copy(geminiApiKey = draftKey.trim()) }
            }

            OutlinedTextField(
                value = draftKey,
                onValueChange = { draftKey = it },
                label = { Text("Google Gemini API Key") },
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(
                            imageVector = if (showKey) SkydiveIcons.VisibilityOff else SkydiveIcons.Visibility,
                            contentDescription = "แสดง API Key"
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    val key = draftKey.trim().ifBlank { config.geminiApiKey.trim() }
                    if (key.isBlank()) {
                        testOk = false
                        testMsg = "Gemini API Key ยังว่างอยู่"
                        return@OutlinedButton
                    }
                    testOk = null
                    testMsg = "กำลังทดสอบการเชื่อมต่อ Google Gemini..."
                    scope.launch {
                        val (ok, msg) = GeminiClient(
                            baseUrl = AgentConfig.GEMINI_BASE_URL,
                            apiKey = key,
                            modelId = config.activeClassicModelId
                        ).testConnection()
                        testOk = ok
                        testMsg = msg
                    }
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("ทดสอบการเชื่อมต่อ Gemini")
            }

            testMsg?.let { msg ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = msg,
                    fontSize = 12.sp,
                    color = when (testOk) {
                        true -> SkydiveColors.Emerald
                        false -> SkydiveColors.Rose
                        null -> ext.textSecondary
                    }
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            SettingToggleRow(
                title = "โหมด WebRTC (ตัวเลือกเสริม)",
                subtitle = "ปิดไว้ = ใช้ Gemini 4 Live ผ่าน WebSocket เป็นหลัก (ฟรี 65K TPM, ล็อกเสียงไทย th-TH) — เปิดเฉพาะถ้าต้องการลอง WebRTC gemini-live-1 ซึ่งโควต้าฟรีแค่ ~20 ครั้ง/วัน",
                checked = config.enableLiveWebRtc,
                onCheckedChange = { v -> store.update { it.copy(enableLiveWebRtc = v) } }
            )

            Spacer(modifier = Modifier.height(12.dp))
            Text("เสียงผู้ช่วยสกายน้อย (Gemini Live)", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            val currentVoice = GeminiVoiceOptions.firstOrNull { it.id == config.geminiLiveVoice }
                ?: GeminiVoiceOptions.first()
            Text(
                text = "${currentVoice.id} · ${currentVoice.detail}",
                style = MaterialTheme.typography.bodySmall,
                color = ext.textSecondary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ext.surfaceElevated)
                    .padding(4.dp)
            ) {
                GeminiVoiceOptions.chunked(4).forEach { rowVoices ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        rowVoices.forEach { voice ->
                            BoxChip(
                                label = voice.title,
                                selected = config.geminiLiveVoice == voice.id,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    voicePreview.stop()
                                    store.update { it.copy(geminiLiveVoice = voice.id) }
                                }
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = {
                        if (previewState.isBusy || previewState.isPlaying) {
                            voicePreview.stop()
                        } else {
                            voicePreview.preview(config.geminiApiKey, config.geminiLiveVoice)
                        }
                    }
                ) {
                    Text(
                        text = if (previewState.isBusy || previewState.isPlaying) "หยุดทดสอบ" else "ทดสอบเสียง ${currentVoice.id}",
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (previewState.status.isNotBlank()) {
                    Text(
                        text = previewState.status,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (previewState.isError) SkydiveColors.Rose else ext.textSecondary,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // 2. PENGLIHATAN, KURSOR 2-JARI & PRIVASI
        SectionLabel("การมองเห็น เคอร์เซอร์ 2 นิ้ว & ความเป็นส่วนตัว")
        MinimalCard {
            SettingToggleRow(
                title = "การมองหน้าจอเรียลไทม์ (MediaProjection)",
                subtitle = if (projectionActive) "ทำงาน · สตรีมภาพเรียลไทม์ไม่หน่วง"
                else "ขออนุญาต 1 ครั้งตอน Live เพื่อดูหน้าจอ & เกมแบบเรียลไทม์",
                checked = config.enableMediaProjectionVision,
                onCheckedChange = { v ->
                    store.update { it.copy(enableMediaProjectionVision = v) }
                    if (!v && projectionActive) {
                        SkydiveLiveForegroundService.stopProjectionOnly(ctx)
                    } else if (v) {
                        projectionEngine.sessionDeclinedByUser = false
                    }
                }
            )
            if (config.enableMediaProjectionVision) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        if (projectionActive) {
                            SkydiveLiveForegroundService.stopProjectionOnly(ctx)
                        } else {
                            projectionEngine.sessionDeclinedByUser = false
                            ctx.startActivity(
                                MediaProjectionPermissionActivity.createIntent(
                                    context = ctx,
                                    startLiveAfter = false
                                )
                            )
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (projectionActive) "ปิดการมองเรียลไทม์" else "เปิดการมองเรียลไทม์ตอนนี้", fontSize = 12.5.sp)
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "แคปหน้าต่างล้วน Android 14+",
                subtitle = "ใช้ takeScreenshotOfWindow เพื่อไม่ให้ Orb ติดไปในภาพตอน MediaProjection ปิด",
                checked = config.enableWindowOnlyScreenshot,
                onCheckedChange = { v -> store.update { it.copy(enableWindowOnlyScreenshot = v) } }
            )

            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "เคอร์เซอร์ 3D ลื่นไหล & มัลติทัช 2 นิ้ว",
                subtitle = "แอนิเมชันเคอร์เซอร์ไถล (1 นิ้ว + ซูม/แตะ 2 นิ้วพร้อมกัน)",
                checked = config.enableGlidingCursor,
                onCheckedChange = { v -> store.update { it.copy(enableGlidingCursor = v) } }
            )

            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "ลดเสียงวิดีโออัตโนมัติตอน Live",
                subtitle = "ลดเสียงสื่อชั่วคราวโดยไม่หยุดวิดีโอ เพื่อให้ไมค์ชัดเจน",
                checked = config.autoDuckMediaDuringLive,
                onCheckedChange = { v -> store.update { it.copy(autoDuckMediaDuringLive = v) } }
            )

            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "Privacy Shield & การยืนยันรายการอ่อนไหว",
                subtitle = "เซ็นเซอร์ OTP/รหัสผ่านอัตโนมัติ & ขอยืนยันก่อนจ่าย/โอน/ลบ",
                checked = config.confirmSensitiveActions,
                onCheckedChange = { v -> store.update { it.copy(confirmSensitiveActions = v, enablePrivacyRedaction = v) } }
            )
        }

        // 3. LAYER 0, SHIZUKU & WAKE WORD (OPSIONAL)
        SectionLabel("ยูทิลิตี้ในเครื่อง & ตัวเร่ง (ไม่บังคับ)")
        MinimalCard {
            SettingToggleRow(
                title = "Layer 0: Fast-Path ในเครื่อง (Rp 0)",
                subtitle = "เสียง ไฟฉาย นาฬิกาปลุก จับเวลา เครื่องคิดเลข & เปิดแอปทันที (<0.2 วิ)",
                checked = config.enableFastPath,
                onCheckedChange = { v -> store.update { it.copy(enableFastPath = v) } }
            )

            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "โหมด Turbo Shizuku (${shizukuStatus.label})",
                subtitle = "ตัวเร่งระบบเสริมโดยไม่ต้องรูท (สลับไปใช้ Accessibility อัตโนมัติหากปิด)",
                checked = config.enableShizukuBackend,
                onCheckedChange = { v ->
                    store.update { it.copy(enableShizukuBackend = v) }
                    if (v) {
                        when (shizukuBridge.refreshStatus()) {
                            ShizukuStatus.PERMISSION_REQUIRED -> {
                                if (!shizukuBridge.requestPermission()) shizukuBridge.openShizukuApp(ctx)
                            }
                            ShizukuStatus.STOPPED, ShizukuStatus.NOT_INSTALLED -> shizukuBridge.openShizukuApp(ctx)
                            else -> {
                                shizukuBridge.refreshAndAutoBind()
                                shizukuBridge.autoGrantOwnPermissionsAsync()
                            }
                        }
                    } else {
                        shizukuBridge.unbindQuietly()
                        shizukuBridge.refreshStatus()
                    }
                }
            )
            if (config.enableShizukuBackend) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        when (shizukuBridge.refreshStatus()) {
                            ShizukuStatus.PERMISSION_REQUIRED -> {
                                if (!shizukuBridge.requestPermission()) shizukuBridge.openShizukuApp(ctx)
                            }
                            ShizukuStatus.STOPPED, ShizukuStatus.NOT_INSTALLED -> shizukuBridge.openShizukuApp(ctx)
                            else -> {
                                shizukuBridge.refreshAndAutoBind()
                                shizukuBridge.autoGrantOwnPermissionsAsync()
                            }
                        }
                    },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("ตรวจสอบ / ขออนุญาต Shizuku (อนุญาตทุกอย่างอัตโนมัติ)", fontSize = 12.5.sp)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { shizukuBridge.openShizukuApp(ctx) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("เปิดแอป Shizuku", fontSize = 12.5.sp)
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "เมื่อได้สิทธิ์ Shizuku แล้ว สกายน้อยจะอนุญาตไมโครโฟน/การแจ้งเตือน/เขียนค่าตั้งค่า/แบตเตอรี่ และเปิด Accessibility Service ให้เองอัตโนมัติ (คงบริการอื่นที่เปิดอยู่ไว้ครบ) ส่วนหน้าจอแชร์จะกดปุ่มยินยอมของระบบให้เองเมื่อเปิด Live\nวิธีเปิดครั้งแรก: ต้องเปิดบริการ Shizuku ก่อน (ผ่าน Wireless Debugging หรือ ADB) แล้วกด \"ตรวจสอบ / ขออนุญาต Shizuku\" และกดอนุญาตในหน้าต่างของ Shizuku ครั้งเดียว",
                    fontSize = 11.sp,
                    color = LocalSkydiveColors.current.textSecondary
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            SettingToggleRow(
                title = "Wake Word ออฟไลน์ \"Halo Sky\"",
                subtitle = "พูด \"Halo Sky\" / \"อาโล สกาย\" / \"Hey Sky\" ได้ทุกเมื่อ — ไม่รบกวนเครื่องเล่นวิดีโอ",
                checked = config.enableWakeWord,
                onCheckedChange = { enabled ->
                    store.update { it.copy(enableWakeWord = enabled) }
                    if (enabled) {
                        val ok = WakeWordForegroundService.start(ctx)
                        Toast.makeText(
                            ctx,
                            if (ok) "เริ่มโหมดรอฟัง \"Halo Sky\" แล้ว (เปิดหน้าจอค้างไว้)" else "เริ่มไม่ได้: ต้องอนุญาตไมโครโฟนก่อน",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        WakeWordForegroundService.stop(ctx)
                    }
                }
            )

            if (config.enableWakeWord) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = when {
                        wakeRunning -> "สถานะ: ไมค์ออฟไลน์กำลังฟังอยู่ — พูด \"Halo Sky\" หรือ \"อาโล สกาย\""
                        else -> "สถานะ: ยังไม่ทำงาน — แตะสวิตช์ปิด/เปิดใหม่ หรืออนุญาตไมโครโฟน แล้วเปิดแอปค้างไว้"
                    },
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (wakeRunning) SkydiveColors.Emerald else SkydiveColors.Amber
                )
                Spacer(modifier = Modifier.height(12.dp))
                SettingToggleRow(
                    title = "ขออัดหน้าจอเมื่อพูด \"Halo Sky\"",
                    subtitle = "ประสิทธิภาพสูงสุด <2 ms 800px ผ่าน MediaProjection (ปิดเพื่อใช้แบบไม่แตะหน้าจอ 100%)",
                    checked = config.requireProjectionOnWakeWord,
                    onCheckedChange = { enabled ->
                        store.update { it.copy(requireProjectionOnWakeWord = enabled) }
                    }
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = {
                    val intent = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { ctx.startActivity(intent) }.onFailure {
                        ctx.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("ตั้งเป็นผู้ช่วยดิจิทัลเริ่มต้น (แบต 0%)", fontSize = 12.5.sp)
            }
        }

        // 4. TAMPILAN
        SectionLabel("รูปลักษณ์")
        MinimalCard {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ext.surfaceElevated)
                    .padding(4.dp)
            ) {
                ThemePreference.entries.forEach { t ->
                    BoxChip(
                        label = t.label,
                        selected = config.themePreference == t,
                        modifier = Modifier.weight(1f),
                        onClick = { store.update { it.copy(themePreference = t) } }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val ext = LocalSkydiveColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = ext.textSecondary
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun BoxChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val ext = LocalSkydiveColors.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) MaterialTheme.colorScheme.surface else Color.Transparent)
            .border(if (selected) 1.dp else 0.dp, if (selected) ext.border else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 6.dp)
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.onSurface else ext.textSecondary,
            maxLines = 1
        )
    }
}
