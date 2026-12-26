package com.gotcha.tools

import android.accessibilityservice.AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.gotcha.service.GotchaAccessibilityService
import com.gotcha.service.MediaProjectionService
import com.gotcha.util.GotchaLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference

object ScreenPerception {

    /**
     * Set by MainActivity after the user grants MediaProjection consent.
     *
     * Single-use: on API 34+ a consent token backs exactly one capture session, so
     * [captureRawBytes] clears this as it consumes it. A null value is what makes
     * [com.gotcha.agent.AgentEngine.injectReadScreenObservation] ask for consent
     * again; leaving a spent token here would silently break every later capture.
     *
     * Backed by an [AtomicReference] so that concurrent callers of
     * [compressScreenshot] cannot both claim the same token — see
     * [consumeMediaProjectionResultData].
     */
    private val mediaProjectionToken = AtomicReference<android.content.Intent?>(null)

    var mediaProjectionResultData: android.content.Intent?
        get() = mediaProjectionToken.get()
        set(value) {
            mediaProjectionToken.set(value)
        }

    /**
     * Atomically takes the single-use consent token. At most one caller gets a
     * non-null result; everyone else sees null and falls through to the next path.
     */
    private fun consumeMediaProjectionResultData(): android.content.Intent? =
        mediaProjectionToken.getAndSet(null)

    /** Application context — set by ChatViewModel.init(). Used by captureRawBytes. */
    @Volatile
    var appContext: android.content.Context? = null

    data class CompressedScreenshot(
        val base64: String,
        val width: Int,
        val height: Int,
        val format: String,
        val originalSizeBytes: Long
    )

    data class UiElement(
        val index: Int,
        val className: String,
        val text: String,
        val bounds: String,
        val clickable: Boolean,
        val scrollable: Boolean,
        val checked: Boolean?,
        val enabled: Boolean,
        val editable: Boolean = false,
        val focused: Boolean = false,
        val selected: Boolean = false,
        val resourceId: String? = null
    )

    suspend fun compressScreenshot(
        maxDimension: Int = 2000,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG,
        quality: Int = 50,
        drawGrid: Boolean = false,
        observation: Observation? = null,
        allowFallback: Boolean = true,
        onCaptureFailure: (Int) -> Unit = {}
    ): CompressedScreenshot? {
        return try {
            GotchaLog.d("ScreenCapture") { "compressScreenshot: starting capture..." }
            var secureWindow = false
            val direct = GotchaAccessibilityService.instance?.takeScreenshotBitmap(mutable = drawGrid) { code ->
                secureWindow = code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                onCaptureFailure(code)
            }
            val bytes = if (direct == null && allowFallback && !secureWindow) {
                captureRawBytes(useAccessibility = false)
            } else null
            val bitmap = direct ?: bytes?.let {
                BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply {
                    inMutable = drawGrid
                    inScaled = false
                })
            } ?: return null
            val originalSize = bytes?.size?.toLong() ?: bitmap.byteCount.toLong()
            val output = ByteArrayOutputStream()
            var encoded = bitmap
            val (sw, sh) = try {
                if (drawGrid) {
                    val elements = observation?.elements.orEmpty()
                    if (elements.isEmpty()) drawCoordinateGrid(bitmap) else drawElementOverlays(bitmap, elements)
                }
                if (maxDimension > 0) encoded = downscale(bitmap, maxDimension)
                if (!encoded.compress(format, quality, output)) return null
                encoded.width to encoded.height
            } finally {
                if (encoded !== bitmap) encoded.recycle()
                bitmap.recycle()
            }
            val base64 = Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
            // WEBP_LOSSY/WEBP_LOSSLESS enum fields need API 30 — match by name instead.
            val fmtName = when {
                format == Bitmap.CompressFormat.JPEG -> "jpeg"
                format == Bitmap.CompressFormat.PNG -> "png"
                format.name.startsWith("WEBP") -> "webp"
                else -> "jpeg"
            }
            CompressedScreenshot(base64, sw, sh, fmtName, originalSize)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("ScreenCapture", "compressScreenshot failed with throwable: ${e.message}", e)
            null
        }
    }

    internal suspend fun saveNavigationDebugFrame(context: android.content.Context, screenshot: CompressedScreenshot) {
        withContext(Dispatchers.IO) {
            try {
                writeNavigationDebugFrame(navigationDebugDirectory(context), Base64.decode(screenshot.base64, Base64.NO_WRAP))
            } catch (e: Exception) {
                Log.w("ScreenCapture", "Failed to save navigation diagnostics", e)
            }
        }
    }

    private fun navigationDebugDirectory(context: android.content.Context): File =
        File(context.cacheDir, "navigation_debug")

    @Synchronized
    internal fun clearNavigationDebugFrames(context: android.content.Context) {
        navigationDebugDirectory(context).deleteRecursively()
    }

    @Synchronized
    internal fun writeNavigationDebugFrame(directory: File, jpeg: ByteArray) {
        if (!directory.isDirectory && !directory.mkdirs()) return
        val frame = File.createTempFile("navigation_frame_", ".jpg", directory)
        try {
            frame.writeBytes(jpeg)
        } catch (e: java.io.IOException) {
            frame.delete()
            throw e
        }
        directory.listFiles { file -> file != frame && file.name.startsWith("navigation_frame_") }
            ?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
    }

    internal data class WindowIdentity(
        val connection: Long,
        val windowId: Int,
        val packageName: String,
        val width: Int,
        val height: Int,
        val windowGeneration: Long = 0
    )

    class Observation internal constructor(
        val id: Long,
        internal val window: WindowIdentity,
        elements: List<UiElement>
    ) {
        val elements: List<UiElement> = java.util.Collections.unmodifiableList(elements.toList())
        val width: Int get() = window.width
        val height: Int get() = window.height
        val packageName: String get() = window.packageName

        internal fun matches(current: Observation?): Boolean =
            current != null && window == current.window && elements == current.elements

        internal fun sameContent(current: Observation?): Boolean = current != null &&
            window.copy(windowGeneration = 0) == current.window.copy(windowGeneration = 0) && elements == current.elements

        internal fun sameControls(current: Observation): Boolean =
            packageName == current.packageName && width == current.width && height == current.height &&
                elements == current.elements

        internal fun resolve(index: Int): UiElement? =
            elements.firstOrNull { it.index == index && it.enabled }

        internal fun hierarchy(): String = elements.joinToString("\n") { element ->
            val properties = buildString {
                if (element.clickable) append(" clickable")
                if (element.scrollable) append(" scrollable")
                if (element.editable) append(" editable")
                if (element.focused) append(" focused")
                if (element.selected) append(" selected")
                element.checked?.let { append(if (it) " checked" else " unchecked") }
                if (!element.enabled) append(" disabled")
            }
            "${element.index}. ${element.className} ${element.text} (${element.bounds})$properties"
        }.ifEmpty { "(no UI elements found)" }
    }

    internal fun observe(id: Long, maxElements: Int = 100): Observation? {
        val service = GotchaAccessibilityService.instance ?: return null
        return try {
            val revision = service.windowGeneration.get()
            val root = service.rootInActiveWindow ?: return null
            try {
                val pkg = root.packageName?.toString() ?: return null
                val window = root.window
                val displayId = try { window?.displayId } finally { window?.recycle() }
                if (displayId != null && displayId != android.view.Display.DEFAULT_DISPLAY) return null
                val (width, height) = service.displaySize()
                val elements = mutableListOf<UiElement>()
                collectElements(root, elements, maxElements)
                if (revision != service.windowGeneration.get() || service !== GotchaAccessibilityService.instance) return null
                Observation(id, WindowIdentity(service.connectionId, root.windowId, pkg, width, height, revision), elements)
            } finally {
                root.recycle()
            }
        } catch (e: Exception) {
            Log.w("ScreenCapture", "Unable to read active window", e)
            null
        }
    }

    fun buildObservationText(screenshot: CompressedScreenshot?, observation: Observation): String =
        buildString {
            appendLine("[Screen State] observation_id=${observation.id}, package=${observation.packageName}")
            appendLine("Display: ${observation.width} x ${observation.height} native pixels.")
            if (screenshot != null) {
                appendLine("Image: ${screenshot.width} x ${screenshot.height}. " +
                    if (observation.elements.isEmpty()) "Coordinate grid." else "Numbered element boxes.")
            } else {
                appendLine("Image unavailable. Use the hierarchy.")
            }
            appendLine("UI element bounds are in native pixels. Coordinates default to [0, 1000] normalized to the full display.")
            appendLine(observation.hierarchy())
        }

    internal fun resolveElementByIndex(targetIndex: Int, observation: Observation?): UiElement? {
        if (observation == null || !observation.matches(observe(observation.id))) return null
        return observation.resolve(targetIndex)
    }

    fun normalizeToPixel(modelX: Int, modelY: Int, displayW: Int, displayH: Int): Pair<Int, Int> {
        val actualX = (modelX.toFloat() / 1000f * displayW).toInt().coerceIn(0, displayW - 1)
        val actualY = (modelY.toFloat() / 1000f * displayH).toInt().coerceIn(0, displayH - 1)
        return Pair(actualX, actualY)
    }

    fun denormalizeToModel(pixelX: Int, pixelY: Int, displayW: Int, displayH: Int): Pair<Int, Int> {
        val modelX = (pixelX.toFloat() / displayW * 1000f).toInt().coerceIn(0, 1000)
        val modelY = (pixelY.toFloat() / displayH * 1000f).toInt().coerceIn(0, 1000)
        return Pair(modelX, modelY)
    }

    fun getScreenDimensions(): Pair<Int, Int> =
        GotchaAccessibilityService.instance?.displaySize()
            ?: (appContext?.resources?.displayMetrics?.let { it.widthPixels to it.heightPixels } ?: (1080 to 2340))

    fun getCurrentPackageName(): String? {
        val service = GotchaAccessibilityService.instance ?: return null
        val root = service.rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString()
        root.recycle()
        return pkg
    }

    private fun drawCoordinateGrid(bitmap: Bitmap): Bitmap {
        val canvas = Canvas(bitmap)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        val divisions = 10

        val linePaint = Paint().apply {
            color = Color.argb(60, 180, 180, 200)
            strokeWidth = 1.5f
            isAntiAlias = true
        }
        val labelPaint = Paint().apply {
            color = Color.argb(160, 255, 255, 255)
            textSize = 20f
            isAntiAlias = true
            setShadowLayer(2f, 1f, 1f, Color.argb(128, 0, 0, 0))
        }

        for (i in 0..divisions) {
            val x = w * i / divisions
            val y = h * i / divisions
            canvas.drawLine(x, 0f, x, h, linePaint)
            canvas.drawLine(0f, y, w, y, linePaint)

            val labelX = (i * 100).toString()
            val labelY = (i * 100).toString()
            if (i > 0 && i < divisions) {
                canvas.drawText(labelX, x - 10f, h - 6f, labelPaint)
                canvas.drawText(labelY, 4f, y - 6f, labelPaint)
            }
            canvas.drawText("0", 4f, h - 6f, labelPaint)
            canvas.drawText("1000", w - 42f, h - 6f, labelPaint)
            canvas.drawText("1000", 4f, 16f, labelPaint)
        }

        val centerPaint = Paint().apply {
            color = Color.argb(100, 255, 200, 50)
            strokeWidth = 2f
        }
        val cx = w / 2
        val cy = h / 2
        canvas.drawCircle(cx, cy, 8f, centerPaint)

        return bitmap
    }

    private fun drawElementOverlays(bitmap: Bitmap, elements: List<UiElement>): Bitmap {
        val canvas = Canvas(bitmap)

        val boxPaint = Paint().apply {
            color = Color.argb(120, 255, 50, 50)
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        val labelBgPaint = Paint().apply {
            color = Color.argb(220, 0, 0, 0)
            style = Paint.Style.FILL
        }
        val textPaint = Paint().apply {
            color = Color.WHITE
            textSize = 28f
            isAntiAlias = true
            setShadowLayer(2f, 1f, 1f, Color.argb(255, 0, 0, 0))
        }

        // Draw boxes and tags
        for (el in elements) {
            val parts = el.bounds.split(",").mapNotNull { it.trim().toIntOrNull() }
            if (parts.size == 4) {
                val left = parts[0].toFloat()
                val top = parts[1].toFloat()
                val right = parts[2].toFloat()
                val bottom = parts[3].toFloat()

                // Draw bounding box
                canvas.drawRect(left, top, right, bottom, boxPaint)

                // Draw label [Index] at the top-left of the box
                val label = "[${el.index}]"
                val textWidth = textPaint.measureText(label)
                val fontMetrics = textPaint.fontMetrics
                val textHeight = fontMetrics.descent - fontMetrics.ascent

                // Keep label within bounds
                val bgLeft = left
                var bgTop = top - textHeight - 4f
                if (bgTop < 0) bgTop = top // If goes off top edge, push inside the box

                val bgRight = bgLeft + textWidth + 8f
                val bgBottom = bgTop + textHeight + 8f

                canvas.drawRect(bgLeft, bgTop, bgRight, bgBottom, labelBgPaint)
                canvas.drawText(label, bgLeft + 4f, bgBottom - fontMetrics.descent - 4f, textPaint)
            }
        }
        return bitmap
    }

    /** Public entry point: capture raw screenshot PNG bytes. */
    suspend fun captureRawScreenshotBytes(): ByteArray? = captureRawBytes()

    private suspend fun captureRawBytes(useAccessibility: Boolean = true): ByteArray? {
        // Path 1: AccessibilityService.takeScreenshot() — API 30+, no special perms.
        val service = GotchaAccessibilityService.instance.takeIf { useAccessibility }
        GotchaLog.d("ScreenCapture") { "Path1: service=${service != null}" }
        if (service != null) {
            for (attempt in 1..2) {
                GotchaLog.d("ScreenCapture") { "Path1: takeScreenshotBitmap attempt $attempt" }
                val bitmap = service.takeScreenshotBitmap()
                GotchaLog.d("ScreenCapture") { "Path1: takeScreenshotBitmap returned ${bitmap != null}" }
                if (bitmap != null) {
                    val bytes = withContext(Dispatchers.Default) {
                        val stream = ByteArrayOutputStream()
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                        bitmap.recycle()
                        stream.toByteArray()
                    }
                    GotchaLog.d("ScreenCapture") { "Path1: compressed to ${bytes.size} bytes" }
                    if (bytes.isNotEmpty()) return bytes
                }
                if (attempt < 2) delay(1100)
            }
            Log.w("ScreenCapture", "Path1: both attempts failed")
        }
        // Path 2: MediaProjection — works on all devices if user granted consent.
        val ctx = appContext ?: GotchaAccessibilityService.instance?.applicationContext
        // The token is spent by this attempt whether or not a frame comes back, so
        // take it and clear it in one atomic step: the next capture asks for fresh
        // consent instead of silently retrying with a dead token, and a concurrent
        // capture cannot claim the same single-use token.
        val projectionData = if (ctx != null) consumeMediaProjectionResultData() else null
        GotchaLog.d("ScreenCapture") {
            "Path2: projectionData=${projectionData != null}, ctx=${ctx != null}, appContext=${appContext != null}"
        }
        if (projectionData != null && ctx != null) {
            GotchaLog.d("ScreenCapture") { "Path2: calling MediaProjectionService.capture()" }
            val bytes = withContext(Dispatchers.IO) {
                MediaProjectionService.capture(ctx, projectionData)
            }
            GotchaLog.d("ScreenCapture") {
                "Path2: MediaProjectionService.capture returned ${bytes?.size ?: "null"} bytes"
            }
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        // Path 3: screencap via shell (works on rooted devices / emulators).
        GotchaLog.d("ScreenCapture") { "Path3: trying screencap -p" }
        return try {
            withContext(Dispatchers.IO) {
                val process = Runtime.getRuntime().exec("screencap -p")
                val bytes = process.inputStream.use { it.readBytes() }
                process.waitFor()
                GotchaLog.d("ScreenCapture") {
                    "Path3: screencap returned ${bytes.size} bytes, exit=${process.exitValue()}"
                }
                if (bytes.isEmpty()) null else bytes
            }
        } catch (e: Exception) {
            Log.e("ScreenCapture", "Path3: screencap failed: ${e.message}")
            null
        }
    }

    fun compressBitmap(
        bitmap: Bitmap,
        maxDimension: Int = 1024,
        quality: Int = 85,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG,
        recycleInput: Boolean = false
    ): String? {
        return try {
            val forEncoding = if (maxDimension > 0) downscale(bitmap, maxDimension) else bitmap
            val output = ByteArrayOutputStream()
            forEncoding.compress(format, quality, output)
            if (forEncoding !== bitmap) {
                forEncoding.recycle()
            }
            if (recycleInput) {
                bitmap.recycle()
            }
            Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e("ScreenCapture", "compressBitmap failed: ${e.message}", e)
            null
        }
    }

    private fun downscale(bitmap: Bitmap, maxDim: Int): Bitmap {
        val (w, h) = if (bitmap.width > maxDim || bitmap.height > maxDim) {
            val ratio = minOf(maxDim.toFloat() / bitmap.width, maxDim.toFloat() / bitmap.height)
            (bitmap.width * ratio).toInt() to (bitmap.height * ratio).toInt()
        } else {
            bitmap.width to bitmap.height
        }
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun collectElements(
        node: AccessibilityNodeInfo?,
        out: MutableList<UiElement>,
        max: Int,
        index: IntArray = intArrayOf(0)
    ) {
        if (node == null || index[0] >= max) return
        if (!node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() < 1 || bounds.height() < 1) return

        val text = if (node.isPassword) "(password field)" else node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim() ?: ""
        val label = text.ifBlank { desc }.take(240)

        val isInteractable = node.isClickable || node.isScrollable || node.isEditable || node.isCheckable
        val hasMeaningfulContent = label.isNotEmpty()

        if (isInteractable || hasMeaningfulContent) {
            index[0]++
            out.add(
                UiElement(
                    index = index[0],
                    className = node.className?.toString()?.substringAfterLast('.') ?: "Unknown",
                    text = label,
                    bounds = "${bounds.left}, ${bounds.top}, ${bounds.right}, ${bounds.bottom}",
                    clickable = node.isClickable,
                    scrollable = node.isScrollable,
                    checked = if (node.isCheckable) node.isChecked else null,
                    enabled = node.isEnabled,
                    editable = node.isEditable,
                    focused = node.isFocused,
                    selected = node.isSelected,
                    resourceId = node.viewIdResourceName
                )
            )
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            try {
                collectElements(child, out, max, index)
            } finally {
                child?.recycle()
            }
        }
    }
}
