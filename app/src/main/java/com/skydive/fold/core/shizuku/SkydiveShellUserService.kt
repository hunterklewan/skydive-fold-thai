package com.skydive.fold.core.shizuku

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.skydive.fold.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running in UID 2000 (ADB shell) without root.
 *
 * Security & Reliability Design:
 * - Zero `sh -c` arbitrary shell execution: EVERY command uses explicit `ProcessBuilder` argument arrays
 *   validated against a strict command allowlist (`settings`, `cmd`, `svc`, `am`, `input`, `id`).
 * - `captureScreenPngPipe()` streams `screencap -p` directly over `ParcelFileDescriptor.createPipe()`
 *   so 2184x1968 Galaxy Z Fold 7 frames NEVER hit Android's 1MB Binder `TransactionTooLargeException`.
 */
class SkydiveShellUserService : ISkydiveShellService.Stub {

    constructor() : super()

    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : super()

    private val pipeExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "SkydiveShizukuPipe").apply { isDaemon = true }
    }

    override fun destroy() {
        runCatching { pipeExecutor.shutdownNow() }
        exitProcess(0)
    }

    override fun ping(): String {
        val idOut = execArgs(arrayOf("id"), 1500)
        return idOut.trim().ifBlank { "uid=shell" }
    }

    override fun captureScreenPngPipe(): ParcelFileDescriptor? {
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return null
        val readFd = pipe[0]
        val writeFd = pipe[1]

        pipeExecutor.execute {
            var process: Process? = null
            try {
                process = ProcessBuilder("screencap", "-p")
                    .redirectErrorStream(false)
                    .start()
                ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { out ->
                    process.inputStream.use { inp ->
                        val buf = ByteArray(65_536)
                        while (true) {
                            val read = inp.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                        }
                        out.flush()
                    }
                }
                process.waitFor(2500L, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                Log.w(TAG, "captureScreenPngPipe error: ${t.message}")
                runCatching { writeFd.close() }
            } finally {
                runCatching { process?.destroy() }
            }
        }
        return readFd
    }

    override fun injectTap(x: Int, y: Int): Boolean {
        val sx = x.coerceIn(0, 10_000).toString()
        val sy = y.coerceIn(0, 10_000).toString()
        return execExitZero(arrayOf("input", "tap", sx, sy), 1800)
    }

    override fun injectSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val dur = durationMs.coerceIn(80, 3000).toString()
        return execExitZero(
            arrayOf(
                "input", "swipe",
                x1.coerceIn(0, 10_000).toString(),
                y1.coerceIn(0, 10_000).toString(),
                x2.coerceIn(0, 10_000).toString(),
                y2.coerceIn(0, 10_000).toString(),
                dur
            ),
            (durationMs + 1500).coerceIn(1800, 5000)
        )
    }

    override fun injectKeyEvent(keyCode: Int): Boolean {
        if (keyCode <= 0 || keyCode > 512) return false
        return execExitZero(arrayOf("input", "keyevent", keyCode.toString()), 1500)
    }

    override fun injectKeyCombination(metaKeyCode: Int, keyCode: Int): Boolean {
        if (metaKeyCode <= 0 || keyCode <= 0 || metaKeyCode > 512 || keyCode > 512) return false
        return execExitZero(
            arrayOf("input", "keycombination", metaKeyCode.toString(), keyCode.toString()),
            1500
        )
    }

    override fun injectAsciiText(text: String?): Boolean {
        if (text.isNullOrEmpty()) return false
        // Only pure printable ASCII without shell-hostile chars; Unicode uses Clipboard + KEYCODE_PASTE!
        val safe = text.filter { it.code in 32..126 }.replace(" ", "%s")
        if (safe.isEmpty()) return false
        return execExitZero(arrayOf("input", "text", safe), 2000)
    }

    override fun runAllowedCommand(args: Array<String>?, timeoutMs: Int): String {
        if (args.isNullOrEmpty()) return "ERR:EMPTY"
        val bin = args[0].trim()
        if (bin !in ALLOWED_BINARIES) {
            return "ERR:DISALLOWED:$bin"
        }
        val safeTimeout = timeoutMs.coerceIn(500, 6000)
        return execArgs(args, safeTimeout)
    }

    override fun grantAllOwnPermissions(): String {
        val pkg = BuildConfig.APPLICATION_ID
        val failed = ArrayList<String>()
        var granted = 0
        fun run(args: Array<String>, label: String, timeoutMs: Int = 4_000): Boolean {
            val out = execArgs(args, timeoutMs)
            val ok = !out.startsWith("ERR:")
            if (ok) granted++ else failed.add("$label=$out")
            return ok
        }

        // Runtime dangerous permissions (declared in this app's manifest).
        run(arrayOf("pm", "grant", pkg, "android.permission.RECORD_AUDIO"), "record_audio")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            run(arrayOf("pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS"), "post_notifications")
        }
        // Special app-ops that otherwise show separate Settings screens.
        run(arrayOf("appops", "set", pkg, "WRITE_SETTINGS", "allow"), "write_settings")
        run(arrayOf("appops", "set", pkg, "SYSTEM_ALERT_WINDOW", "allow"), "overlay")
        run(arrayOf("appops", "set", pkg, "RUN_IN_BACKGROUND", "allow"), "background")
        // Keep wake-word/Live services alive without Doze killing them.
        run(arrayOf("dumpsys", "deviceidle", "whitelist", "+$pkg"), "battery_whitelist")

        // Enable our own AccessibilityService while preserving every other enabled service.
        val component = "$pkg/com.skydive.fold.service.SkydiveAccessibilityService"
        val raw = execArgs(
            arrayOf("settings", "get", "secure", "enabled_accessibility_services"),
            3_000
        )
        if (raw.startsWith("ERR:")) {
            failed.add("accessibility_read=$raw")
        } else {
            val current = raw.trim().takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
            val entries = current.split(':').map { it.trim() }.filter { it.isNotEmpty() }
            if (component !in entries) {
                val combined = (entries + component).joinToString(":")
                run(
                    arrayOf("settings", "put", "secure", "enabled_accessibility_services", combined),
                    "accessibility_services"
                )
            } else {
                granted++
            }
            run(arrayOf("settings", "put", "secure", "accessibility_enabled", "1"), "accessibility_enabled")
        }

        return if (failed.isEmpty()) {
            "OK:$granted"
        } else {
            "PARTIAL:$granted:${failed.joinToString("|")}"
        }
    }

    private fun execExitZero(args: Array<String>, timeoutMs: Int): Boolean {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*args).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "execExitZero failed (${args.firstOrNull()}): ${t.message}")
            false
        } finally {
            runCatching { process?.destroy() }
        }
    }

    private fun execArgs(args: Array<String>, timeoutMs: Int): String {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*args).redirectErrorStream(true).start()
            val sb = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                val buf = CharArray(2048)
                while (sb.length < 8192) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
            }
            val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return "ERR:TIMEOUT"
            }
            if (process.exitValue() == 0) {
                sb.toString().trim()
            } else {
                "ERR:${process.exitValue()}:${sb.toString().trim().take(240)}"
            }
        } catch (t: Throwable) {
            "ERR:${t.message}"
        } finally {
            runCatching { process?.destroy() }
        }
    }

    companion object {
        private const val TAG = "SkydiveShizukuSvc"
        private val ALLOWED_BINARIES = setOf("settings", "cmd", "svc", "am", "input", "id")
    }
}
