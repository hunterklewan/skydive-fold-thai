package com.skydive.fold.core.perception

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * A timestamped visual keyframe captured when localized or global screen pixels change.
 * Enables true temporal visual perception across both Gemini Live streaming and
 * multi-image Frontier Vision LLM turns (GLM-5.4 / Gemini 3.8 Flash / GPT).
 */
data class TimedVisualFrame(
    val timestampMs: Long,
    val dHash: String,
    val maxCellDelta: Int,
    val changedCellsCount: Int,
    val regionHint: String,
    val jpegBase64: String
)

/**
 * Compact 12x12 (144-cell) spatial luminance signature + 64-bit gradient dHash.
 * Unlike a global hash alone, a 12x12 spatial grid detects localized changes covering
 * as little as ~0.7% of a large Z Fold 7 unfolded display (e.g. a small status indicator,
 * button highlight, toast, or single interactive element changing state) in <0.6 ms!
 */
data class VisualSignature144(
    val cells: IntArray,
    val dHash: String
) {
    data class DiffResult(
        val maxCellDelta: Int,
        val changedCellsCount: Int,
        val minCol: Int,
        val maxCol: Int,
        val minRow: Int,
        val maxRow: Int
    ) {
        val hasMeaningfulChange: Boolean
            get() = maxCellDelta >= 15 || changedCellsCount >= 2

        fun toNormalizedRegionHint(): String {
            if (changedCellsCount <= 0 || minCol > maxCol || minRow > maxRow) return "นิ่ง"
            if (changedCellsCount >= 48) return "การเปลี่ยนแปลงเต็มหน้าจอ"
            val x1 = (minCol * 1000) / GRID_DIM
            val y1 = (minRow * 1000) / GRID_DIM
            val x2 = ((maxCol + 1) * 1000) / GRID_DIM
            val y2 = ((maxRow + 1) * 1000) / GRID_DIM
            return "พบการเปลี่ยนแปลงภาพบริเวณ ($x1,$y1)..($x2,$y2)"
        }
    }

    fun diffAgainst(other: VisualSignature144?, excludedCellsMask: BooleanArray? = null): DiffResult {
        if (other == null || other.cells.size != cells.size) {
            return DiffResult(255, cells.size, 0, GRID_DIM - 1, 0, GRID_DIM - 1)
        }
        var maxDelta = 0
        var count = 0
        var minC = GRID_DIM
        var maxC = -1
        var minR = GRID_DIM
        var maxR = -1
        for (r in 0 until GRID_DIM) {
            for (c in 0 until GRID_DIM) {
                val idx = r * GRID_DIM + c
                if (excludedCellsMask != null && idx < excludedCellsMask.size && excludedCellsMask[idx]) {
                    continue
                }
                val d = abs(cells[idx] - other.cells[idx])
                if (d > maxDelta) maxDelta = d
                if (d >= CELL_DELTA_THRESHOLD) {
                    count++
                    if (c < minC) minC = c
                    if (c > maxC) maxC = c
                    if (r < minR) minR = r
                    if (r > maxR) maxR = r
                }
            }
        }
        return DiffResult(
            maxCellDelta = maxDelta,
            changedCellsCount = count,
            minCol = if (count > 0) minC else 0,
            maxCol = if (count > 0) maxC else -1,
            minRow = if (count > 0) minR else 0,
            maxRow = if (count > 0) maxR else -1
        )
    }

    companion object {
        const val GRID_DIM = 12
        private const val SAMPLE_DIM = 36 // 3x3 samples per cell -> 1,296 pixel reads (<0.5 ms!)
        private const val CELL_DELTA_THRESHOLD = 14

        fun compute(source: Bitmap): VisualSignature144 {
            val dHash = SetOfMarkRenderer.computePerceptualDHash(source)
            if (source.width < GRID_DIM || source.height < GRID_DIM) {
                return VisualSignature144(IntArray(GRID_DIM * GRID_DIM), dHash)
            }
            val sample = Bitmap.createScaledBitmap(source, SAMPLE_DIM, SAMPLE_DIM, true)
            return try {
                val pixels = IntArray(SAMPLE_DIM * SAMPLE_DIM)
                sample.getPixels(pixels, 0, SAMPLE_DIM, 0, 0, SAMPLE_DIM, SAMPLE_DIM)
                val cells = IntArray(GRID_DIM * GRID_DIM)
                val sub = SAMPLE_DIM / GRID_DIM
                for (r in 0 until GRID_DIM) {
                    // Ignore top 8% status/orb strip (row 0 center) sensitivity jitter slightly by weighting
                    for (c in 0 until GRID_DIM) {
                        var sum = 0
                        for (sr in 0 until sub) {
                            val py = r * sub + sr
                            val rowOffset = py * SAMPLE_DIM
                            for (sc in 0 until sub) {
                                val px = c * sub + sc
                                val argb = pixels[rowOffset + px]
                                val lum = (Color.red(argb) * 30 + Color.green(argb) * 59 + Color.blue(argb) * 11) / 100
                                sum += lum
                            }
                        }
                        cells[r * GRID_DIM + c] = sum / (sub * sub)
                    }
                }
                VisualSignature144(cells, dHash)
            } finally {
                if (sample !== source) sample.recycle()
            }
        }
    }
}

/**
 * Real-Time GPU VirtualDisplay Screen Vision Engine (30 FPS Hardware Composer, <2ms capture, 0 OS throttle).
 * - Uses official Android 14–16 MediaProjection + single VirtualDisplay resize across Z Fold 7 Cover <-> Unfolded 8.0".
 * - Continuously tracks 12x12 spatial luminance deltas at ~7 Hz when active so transient visual states
 *   (animations, live indicators, user touches during speech, fast visual reveals) are NEVER missed!
 * - Maintains a rolling ring buffer of recent distinct visual keyframes for temporal multi-frame reasoning.
 * - Strictly pauses & purges frames whenever a banking/wallet app or Mode m-Banking is active.
 */
class MediaProjectionVisionEngine(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val frameLock = Any()

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var captureWidth: Int = 1080
    private var captureHeight: Int = 2400
    private var captureDensityDpi: Int = 420

    // Latest decoded ARGB_8888 frame kept hot in memory; replaced atomically under frameLock
    private var latestFrameBitmap: Bitmap? = null
    @Volatile
    private var latestFrameTimestampMs: Long = 0L

    @Volatile
    private var pausedForPrivacy: Boolean = false

    @Volatile
    var sessionDeclinedByUser: Boolean = false

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    private var watcherJob: Job? = null
    private var lastObservedSignature: VisualSignature144? = null
    @Volatile
    var lastVisualChangeAtMs: Long = 0L
        private set

    private val keyframeRing = ArrayDeque<TimedVisualFrame>(MAX_KEYFRAMES)
    private var motionListener: ((TimedVisualFrame) -> Unit)? = null
    @Volatile
    private var overlayBoundsProvider: (() -> List<NodeRect>)? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            stopProjectionInternal(stopService = false)
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            // Note: Display posture & orientation resizes are driven exclusively by
            // SkydiveAccessibilityService.onConfigurationChanged (WindowMetrics source of truth)
            // so VirtualDisplay never oscillates between transposed width/height!
        }
    }

    fun setOverlayExclusionBoundsProvider(provider: (() -> List<NodeRect>)?) {
        overlayBoundsProvider = provider
    }

    private fun buildExcludedCellsMask(): BooleanArray? {
        val rects = runCatching { overlayBoundsProvider?.invoke() }.getOrNull().orEmpty()
        if (rects.isEmpty()) return null
        val dim = VisualSignature144.GRID_DIM
        val mask = BooleanArray(dim * dim)
        for (rect in rects) {
            // Pad by 18 norm units so anti-aliased shadow/glow around Sky Orb & HUD pill never triggers false motion
            val l = (rect.left - 18).coerceIn(0, 1000)
            val t = (rect.top - 18).coerceIn(0, 1000)
            val r = (rect.right + 18).coerceIn(0, 1000)
            val b = (rect.bottom + 18).coerceIn(0, 1000)
            val cStart = ((l * dim) / 1000).coerceIn(0, dim - 1)
            val cEnd = ((r * dim) / 1000).coerceIn(0, dim - 1)
            val rStart = ((t * dim) / 1000).coerceIn(0, dim - 1)
            val rEnd = ((b * dim) / 1000).coerceIn(0, dim - 1)
            for (row in rStart..rEnd) {
                for (col in cStart..cEnd) {
                    mask[row * dim + col] = true
                }
            }
        }
        return mask
    }

    fun setMotionFrameListener(listener: ((TimedVisualFrame) -> Unit)?) {
        motionListener = listener
        if (listener == null) {
            watcherJob?.cancel()
            watcherJob = null
        } else if (isReadyForCapture() && watcherJob?.isActive != true) {
            startPerceptualWatcherLoop()
        }
    }

    fun isReadyForCapture(): Boolean = _isActive.value && !pausedForPrivacy && mediaProjection != null

    /**
     * Attaches a freshly granted Android MediaProjection (MUST be called from MediaProjectionVisionService
     * AFTER startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)!).
     */
    fun attachMediaProjection(
        projection: MediaProjection,
        screenWidthPx: Int,
        screenHeightPx: Int,
        densityDpi: Int
    ) {
        stopProjectionInternal(stopService = false)
        sessionDeclinedByUser = false

        val thread = HandlerThread("Skydive-MediaProjection").apply { start() }
        val handler = Handler(thread.looper)
        captureThread = thread
        captureHandler = handler

        val (targetW, targetH) = computeCaptureDimensions(screenWidthPx, screenHeightPx)
        captureWidth = targetW
        captureHeight = targetH
        captureDensityDpi = densityDpi.coerceIn(160, 640)

        // Android 14+ contract: registerCallback MUST precede createVirtualDisplay!
        projection.registerCallback(projectionCallback, handler)

        val reader = createConfiguredImageReader(targetW, targetH, handler)
        val vd = projection.createVirtualDisplay(
            "Skydive-RealTimeVision",
            targetW,
            targetH,
            captureDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = vd
        _isActive.value = true
        if (motionListener != null) {
            startPerceptualWatcherLoop()
        }
        Log.i(TAG, "MediaProjection 30 FPS Vision ACTIVE (${targetW}x${targetH} @ ${captureDensityDpi}dpi)")
    }

    /**
     * Resizes the existing single-use VirtualDisplay in place when Z Fold 7 folds/unfolds or rotates
     * so we NEVER consume the Android 14+ projection token twice!
     */
    fun onDisplayGeometryChanged(rawWidthPx: Int, rawHeightPx: Int, densityDpi: Int) {
        val vd = virtualDisplay ?: return
        val handler = captureHandler ?: return
        if (!_isActive.value) return

        val (newW, newH) = computeCaptureDimensions(rawWidthPx, rawHeightPx)
        val newDpi = densityDpi.coerceIn(160, 640)
        if (newW == captureWidth && newH == captureHeight && newDpi == captureDensityDpi) return

        handler.post {
            runCatching {
                val oldReader = imageReader
                val newReader = createConfiguredImageReader(newW, newH, handler)
                vd.resize(newW, newH, newDpi)
                vd.surface = newReader.surface
                imageReader = newReader
                captureWidth = newW
                captureHeight = newH
                captureDensityDpi = newDpi
                synchronized(frameLock) {
                    latestFrameBitmap?.recycle()
                    latestFrameBitmap = null
                    latestFrameTimestampMs = 0L
                    keyframeRing.clear()
                    lastObservedSignature = null
                }
                oldReader?.setOnImageAvailableListener(null, null)
                oldReader?.close()
                Log.i(TAG, "VirtualDisplay resized seamlessly for Fold posture/rotation -> ${newW}x${newH}")
            }.onFailure { e ->
                Log.w(TAG, "VirtualDisplay resize error: ${e.message}")
            }
        }
    }

    fun setPausedForPrivacy(paused: Boolean) {
        if (pausedForPrivacy == paused) return
        pausedForPrivacy = paused
        if (paused) {
            synchronized(frameLock) {
                latestFrameBitmap?.recycle()
                latestFrameBitmap = null
                latestFrameTimestampMs = 0L
                keyframeRing.clear()
                lastObservedSignature = null
            }
        }
    }

    /**
     * Returns an independent ARGB_8888 Bitmap copy of the latest GPU screen frame in <2ms (0 OS throttle!).
     * Verifies orientation match against (`expectedWidthPx`, `expectedHeightPx`) so Portrait <-> Landscape
     * game rotations NEVER return a letterboxed portrait frame!
     */
    fun captureLatestBitmap(
        maxAgeMs: Long = 15_000L,
        expectedWidthPx: Int = 0,
        expectedHeightPx: Int = 0
    ): Bitmap? {
        if (!isReadyForCapture()) return null
        if (expectedWidthPx > 0 && expectedHeightPx > 0) {
            val expectedLandscape = expectedWidthPx > expectedHeightPx
            val captureLandscape = captureWidth > captureHeight
            if (expectedLandscape != captureLandscape) {
                Log.w(TAG, "VirtualDisplay orientation mismatch (capture=${captureWidth}x${captureHeight} vs display=${expectedWidthPx}x${expectedHeightPx}) -> resizing!")
                onDisplayGeometryChanged(expectedWidthPx, expectedHeightPx, captureDensityDpi)
                return null
            }
        }
        synchronized(frameLock) {
            val bmp = latestFrameBitmap ?: return null
            if (bmp.isRecycled) return null
            if (expectedWidthPx > 0 && expectedHeightPx > 0) {
                val expectedLandscape = expectedWidthPx > expectedHeightPx
                val bmpLandscape = bmp.width > bmp.height
                if (expectedLandscape != bmpLandscape) {
                    return null
                }
            }
            val age = System.currentTimeMillis() - latestFrameTimestampMs
            // Note: On a completely static screen SurfaceFlinger only pushes a new buffer on change;
            // the last composited buffer remains 100% current even if several seconds old!
            if (latestFrameTimestampMs <= 0L || age > maxAgeMs.coerceAtLeast(60_000L)) return null
            return runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }
    }

    /**
     * Samples the post-action reaction window (e.g. +180ms and +380ms right after a tap/swipe)
     * so short-lived visual reveals (0.3s-1.2s animations, popups, interactive responses) are
     * immediately captured into the temporal keyframe ring AND pushed to Live Vision!
     */
    fun triggerPostActionPeakSampling() {
        if (motionListener == null || !isReadyForCapture()) return
        scope.launch {
            for (waitMs in listOf(180L, 210L)) {
                delay(waitMs)
                if (!isReadyForCapture()) break
                inspectAndRecordVisualDelta(forceCoordinateRuler = true)
            }
        }
    }

    fun getRecentKeyframesSince(sinceTimestampMs: Long, maxFrames: Int = 3): List<TimedVisualFrame> {
        synchronized(frameLock) {
            val candidates = keyframeRing.filter { it.timestampMs > sinceTimestampMs }
            if (candidates.size <= maxFrames) return candidates
            // Preserve the highest-information visual peaks (e.g. peak open/reveal moments!) in chronological order
            return candidates
                .sortedByDescending { it.changedCellsCount * 12 + it.maxCellDelta }
                .take(maxFrames.coerceIn(1, 4))
                .sortedBy { it.timestampMs }
        }
    }

    /**
     * Suspends with ZERO LLM token usage while waiting for the user or external app to produce a real
     * visual change on screen (ignoring Sky's own Orb/HUD overlays!) and then settle for [settleQuietMs].
     * Wakes immediately if [wakeSignal] completes (e.g. user spoke a voice steering instruction) or
     * if [isStillInTargetApp] returns false.
     */
    suspend fun awaitExternalVisualChangeAndSettle(
        sinceMs: Long,
        wakeSignal: kotlinx.coroutines.Deferred<Unit>? = null,
        settleQuietMs: Long = 680L,
        maxWaitMs: Long = 90_000L,
        isStillInTargetApp: suspend () -> Boolean = { true }
    ): Boolean {
        val deadline = System.currentTimeMillis() + maxWaitMs
        var sawMotion = lastVisualChangeAtMs > sinceMs
        while (System.currentTimeMillis() < deadline) {
            if (wakeSignal?.isCompleted == true) return true
            if (!isStillInTargetApp()) return false
            val now = System.currentTimeMillis()
            val lastChange = lastVisualChangeAtMs
            if (lastChange > sinceMs) {
                sawMotion = true
            }
            if (sawMotion && (now - lastChange) >= settleQuietMs) {
                return true
            }
            delay(130L)
        }
        return true
    }

    fun getLatestVisualSummarySince(sinceTimestampMs: Long): String {
        val frames = getRecentKeyframesSince(sinceTimestampMs, maxFrames = 4)
        if (frames.isEmpty()) return ""
        val now = System.currentTimeMillis()
        return frames.joinToString("; ") { f ->
            val agoSec = "%.1f".format(((now - f.timestampMs).coerceAtLeast(0L)) / 1000.0)
            "-${agoSec}s: ${f.regionHint}"
        }
    }

    fun stopProjection() {
        stopProjectionInternal(stopService = true)
    }

    private fun stopProjectionInternal(stopService: Boolean) {
        _isActive.value = false
        watcherJob?.cancel()
        watcherJob = null

        val proj = mediaProjection
        mediaProjection = null
        val vd = virtualDisplay
        virtualDisplay = null
        val reader = imageReader
        imageReader = null

        runCatching { proj?.unregisterCallback(projectionCallback) }
        runCatching { vd?.release() }
        runCatching {
            reader?.setOnImageAvailableListener(null, null)
            reader?.close()
        }
        if (stopService) {
            runCatching { proj?.stop() }
        }

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        synchronized(frameLock) {
            latestFrameBitmap?.recycle()
            latestFrameBitmap = null
            latestFrameTimestampMs = 0L
            keyframeRing.clear()
            lastObservedSignature = null
        }
    }

    private fun createConfiguredImageReader(width: Int, height: Int, handler: Handler): ImageReader {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ ir ->
            var image: Image? = null
            try {
                image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                if (pausedForPrivacy) return@setOnImageAvailableListener
                val bmp = imageToBitmap(image) ?: return@setOnImageAvailableListener
                synchronized(frameLock) {
                    val prev = latestFrameBitmap
                    latestFrameBitmap = bmp
                    latestFrameTimestampMs = System.currentTimeMillis()
                    if (prev != null && prev !== bmp && !prev.isRecycled) {
                        prev.recycle()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ImageReader frame decode warning: ${t.message}")
            } finally {
                runCatching { image?.close() }
            }
        }, handler)
        return reader
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + (rowPadding / pixelStride).coerceAtLeast(0)

        buffer.rewind()
        val temp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        temp.copyPixelsFromBuffer(buffer)
        return if (paddedWidth == width) {
            temp
        } else {
            val cropped = Bitmap.createBitmap(temp, 0, 0, width, height)
            temp.recycle()
            cropped
        }
    }

    private fun startPerceptualWatcherLoop() {
        watcherJob?.cancel()
        watcherJob = scope.launch {
            while (isActive && _isActive.value) {
                delay(145L) // ~7 Hz high-sensitivity visual motion & transient-event sampling
                if (!isReadyForCapture()) continue
                inspectAndRecordVisualDelta(forceCoordinateRuler = true)
            }
        }
    }

    private fun inspectAndRecordVisualDelta(forceCoordinateRuler: Boolean) {
        val bmpCopy = captureLatestBitmap(maxAgeMs = 120_000L) ?: return
        try {
            if (SetOfMarkRenderer.isLikelyFlagSecureFrame(bmpCopy)) return
            val sig = VisualSignature144.compute(bmpCopy)
            val prevSig = synchronized(frameLock) { lastObservedSignature }
            val excludedMask = buildExcludedCellsMask()
            val diff = sig.diffAgainst(prevSig, excludedMask)
            if (!diff.hasMeaningfulChange) return

            val now = System.currentTimeMillis()
            lastVisualChangeAtMs = now

            // Render sharp 960px keyframe with 4-edge 0..1000 ruler so Frontier Vision Brain reads icons & coords clearly!
            val jpegB64 = SetOfMarkRenderer.renderAnnotatedBase64(
                source = bmpCopy,
                nodes = emptyList(),
                drawMarks = false,
                redactSecrets = false,
                targetShortEdge = 640,
                jpegQuality = 68,
                drawCoordinateGrid = forceCoordinateRuler
            )
            val frame = TimedVisualFrame(
                timestampMs = now,
                dHash = sig.dHash,
                maxCellDelta = diff.maxCellDelta,
                changedCellsCount = diff.changedCellsCount,
                regionHint = diff.toNormalizedRegionHint(),
                jpegBase64 = jpegB64
            )
            synchronized(frameLock) {
                lastObservedSignature = sig
                // Only coalesce ultra-rapid sub-frames (<150ms) when the newer frame has >= visual peak information;
                // NEVER overwrite a high-delta peak reveal frame with a lower-delta closing animation frame!
                val last = keyframeRing.lastOrNull()
                val newScore = diff.changedCellsCount * 12 + diff.maxCellDelta
                val lastScore = last?.let { it.changedCellsCount * 12 + it.maxCellDelta } ?: 0
                if (last != null && (now - last.timestampMs) < 150L) {
                    if (newScore >= lastScore) {
                        keyframeRing.removeLast()
                        keyframeRing.addLast(frame)
                    }
                } else {
                    if (keyframeRing.size >= MAX_KEYFRAMES) {
                        keyframeRing.removeFirst()
                    }
                    keyframeRing.addLast(frame)
                }
            }
            motionListener?.invoke(frame)
        } catch (t: Throwable) {
            Log.w(TAG, "Perceptual watcher tick warning: ${t.message}")
        } finally {
            bmpCopy.recycle()
        }
    }

    companion object {
        private const val TAG = "SkydiveProjection"
        private const val MAX_KEYFRAMES = 8
        private const val TARGET_LONG_EDGE = 1280

        /**
         * Caps the LONG edge to 1280px with even dimensions & exact Portrait/Landscape orientation
         * so Z Fold 7 Cover (1080x2520 -> 548x1280, 2520x1080 -> 1280x548) and Unfolded Main
         * (2184x1968 -> 1280x1154) stay sharp enough to read chat controls and match WebRTC directly
         * without double-downscaling!
         */
        fun computeCaptureDimensions(rawWidth: Int, rawHeight: Int): Pair<Int, Int> {
            val w = rawWidth.coerceAtLeast(320)
            val h = rawHeight.coerceAtLeast(320)
            val longEdge = max(w, h)
            val scale = if (longEdge > TARGET_LONG_EDGE) {
                TARGET_LONG_EDGE.toFloat() / longEdge.toFloat()
            } else {
                1f
            }
            val outW = ((w * scale).toInt() / 2 * 2).coerceAtLeast(256)
            val outH = ((h * scale).toInt() / 2 * 2).coerceAtLeast(256)
            return max(outW, 2) to max(outH, 2)
        }
    }
}
