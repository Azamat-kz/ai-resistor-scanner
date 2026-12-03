package kz.azamat.airesistor

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Двухэтапный сканер резисторов.
 *
 * Этап 1: быстрый MultiResistorLocator ищет корпуса всех резисторов на живом кадре.
 * Этап 2: после стабилизации кадр замораживается в RAM, каждый резистор кропается,
 *         масштабируется с сохранением пропорций и распознаётся TFLite-моделью.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlayView: OverlayView
    private lateinit var frozenImageView: ImageView
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var torchButton: Button
    private lateinit var btnCapture: Button
    private lateinit var btnNextResistor: Button
    private lateinit var bottomControls: View

    private var cameraControl: CameraControl? = null
    private var torchOn = false
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val locator = MultiResistorLocator()

    /** Переиспользуемые Bitmap, чтобы не аллоцировать память на каждый кадр. */
    private var reuseBitmap: Bitmap? = null
    private var reuseRotatedBitmap: Bitmap? = null
    private var pixelBuffer = IntArray(0)

    /** Замороженный кадр хранится только в оперативной памяти. */
    private var frozenBitmap: Bitmap? = null
    @Volatile private var isFrozen = false
    @Volatile private var pendingManualCapture = false
    @Volatile private var resumeGraceUntilNs = 0L

    // Стабильность Этапа 1.
    private var lastStableRects: List<RectF> = emptyList()
    private var lastLocatedRects: List<RectF> = emptyList()
    private var stableFrameCount = 0
    private val requiredStableFrames = 2
    private val minSharpness = 0.012f

    private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
    private val REQUEST_CODE = 1
    private val PREFS_NAME = "AiResistorPrefs"
    private val PREFS_CRASH_KEY = "last_crash"

    private var lastFrameTimeNs = 0L
    private var smoothFps = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            val stackTrace = Log.getStackTraceString(throwable)
            val prefs: SharedPreferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(PREFS_CRASH_KEY, stackTrace).apply()
            try {
                runOnUiThread { showCrashDialog(stackTrace) }
            } catch (_: Exception) {
                // UI может быть уже разрушен.
            }
        }

        super.onCreate(savedInstanceState)

        val prefs: SharedPreferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastCrash = prefs.getString(PREFS_CRASH_KEY, null)
        if (lastCrash != null && lastCrash.isNotEmpty()) {
            prefs.edit().remove(PREFS_CRASH_KEY).apply()
            showCrashDialog(lastCrash)
        }

        setContentView(R.layout.activity_main)
        requestHomeScreenShortcutOnce()

        previewView = findViewById(R.id.previewView)
        overlayView = findViewById(R.id.overlayView)
        frozenImageView = findViewById(R.id.frozenImageView)
        zoomSeekBar = findViewById(R.id.zoomSeekBar)
        torchButton = findViewById(R.id.torchButton)
        btnCapture = findViewById(R.id.btnCapture)
        btnNextResistor = findViewById(R.id.btnNextResistor)
        bottomControls = findViewById(R.id.bottomControls)

        frozenImageView.setOnClickListener { if (isFrozen) resumeScanning() }
        overlayView.setOnClickListener { if (isFrozen) resumeScanning() }
        btnNextResistor.setOnClickListener { resumeScanning() }
        btnCapture.setOnClickListener { pendingManualCapture = true }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isFrozen) {
                    resumeScanning()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        zoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val zoom = progress.coerceIn(0, 10) / 10f
                    cameraControl?.setLinearZoom(zoom)
                }
            }

            override fun onStartTrackingTouch(p0: SeekBar?) {}
            override fun onStopTrackingTouch(p0: SeekBar?) {}
        })

        torchButton.setOnClickListener {
            torchOn = !torchOn
            cameraControl?.enableTorch(torchOn)
            torchButton.text = if (torchOn) getString(R.string.torch_on) else getString(R.string.torch_off)
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE)
        }
    }

    private fun showCrashDialog(crashText: String) {
        AlertDialog.Builder(this)
            .setTitle("Предыдущий сбой приложения")
            .setMessage(crashText.take(2000))
            .setPositiveButton("Скопировать") { _, _ ->
                try {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("crash_log", crashText))
                } catch (_: Exception) {}
            }
            .setNegativeButton("Закрыть") { _, _ -> }
            .setCancelable(false)
            .show()
    }

    private fun requestHomeScreenShortcutOnce() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        if (prefs.getBoolean("shortcut_requested", false)) return

        if (ShortcutManagerCompat.isRequestPinShortcutSupported(this)) {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val pinShortcutInfo = ShortcutInfoCompat.Builder(this, "airesistor_main_shortcut")
                .setShortLabel("AiResistor")
                .setLongLabel("AiResistor Scanner")
                .setIcon(IconCompat.createWithResource(this, R.mipmap.ic_launcher))
                .setIntent(launchIntent)
                .build()

            ShortcutManagerCompat.requestPinShortcut(this, pinShortcutInfo, null)
            prefs.edit().putBoolean("shortcut_requested", true).apply()
        }
    }

    override fun onDestroy() {
        isFrozen = true
        frozenImageView.setImageDrawable(null)
        releaseFrozenBitmap()
        super.onDestroy()
        executor.shutdown()
        reuseBitmap?.let { it.recycle() }
        reuseBitmap = null
        reuseRotatedBitmap?.let { it.recycle() }
        reuseRotatedBitmap = null
    }

    private fun releaseFrozenBitmap() {
        frozenBitmap?.let { if (!it.isRecycled) it.recycle() }
        frozenBitmap = null
    }

    /** Возврат к Этапу 1: очищает замороженный кадр и overlay. */
    private fun resumeScanning() {
        pendingManualCapture = false
        frozenImageView.setImageDrawable(null)
        frozenImageView.visibility = View.GONE
        releaseFrozenBitmap()
        btnNextResistor.visibility = View.GONE
        bottomControls.visibility = View.VISIBLE
        overlayView.clear()
        lastStableRects = emptyList()
        lastLocatedRects = emptyList()
        stableFrameCount = 0
        resumeGraceUntilNs = System.nanoTime() + 800_000_000L
        isFrozen = false
    }

    private fun allPermissionsGranted(): Boolean =
        REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().apply {
                setSurfaceProvider(previewView.surfaceProvider)
            }

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            imageAnalysis.setAnalyzer(executor) { proxy ->
                if (isFrozen) {
                    proxy.close()
                    return@setAnalyzer
                }
                try {
                    val nowNs = System.nanoTime()
                    if (lastFrameTimeNs != 0L) {
                        val dtNs = nowNs - lastFrameTimeNs
                        if (dtNs > 0L) {
                            val instantFps = 1_000_000_000f / dtNs
                            smoothFps = if (smoothFps == 0f) {
                                instantFps
                            } else {
                                smoothFps * 0.9f + instantFps * 0.1f
                            }
                        }
                    }
                    lastFrameTimeNs = nowNs

                    val bitmap = proxyToBitmap(proxy, reuseBitmap) ?: return@setAnalyzer
                    reuseBitmap = bitmap

                    val rotationDegrees = proxy.imageInfo.rotationDegrees
                    val frameBitmap = if (rotationDegrees != 0) {
                        rotateBitmap(bitmap, rotationDegrees.toFloat())
                    } else {
                        bitmap
                    }

                    // Этап 1: быстрый поиск корпусов всех резисторов.
                    val located = locator.locate(frameBitmap)
                    val rects = located.rects
                    lastLocatedRects = rects

                    val sharpEnough = located.sharpness >= minSharpness
                    val stable = rects.isNotEmpty() && sharpEnough &&
                        sameRects(rects, lastStableRects)
                    stableFrameCount = if (stable) {
                        stableFrameCount + 1
                    } else if (rects.isNotEmpty()) {
                        1
                    } else {
                        0
                    }
                    lastStableRects = rects

                    val imgW = frameBitmap.width
                    val imgH = frameBitmap.height
                    val fpsText = "%.1f".format(Locale.US, smoothFps)
                    val debug = "Loc:${rects.size} Sharp:${"%.3f".format(Locale.US, located.sharpness)} " +
                        "Stable:$stableFrameCount"

                    val manualCapture = pendingManualCapture
                    if (manualCapture) pendingManualCapture = false
                    val autoCapture = stableFrameCount >= requiredStableFrames &&
                        System.nanoTime() >= resumeGraceUntilNs

                    if (manualCapture || autoCapture) {
                        freezeAndMeasure(frameBitmap, rects)
                    } else {
                        overlayView.post {
                            overlayView.setFps(fpsText)
                            overlayView.setDebugInfo(debug)
                            overlayView.setLiveDetections(rects, imgW, imgH)
                        }
                    }
                } catch (e: Exception) {
                    Log.e("AiResistor", "Frame processing error", e)
                } finally {
                    proxy.close()
                }
            }

            val camera: Camera = provider.bindToLifecycle(
                this@MainActivity,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                imageAnalysis
            )
            cameraControl = camera.cameraControl

            if (camera.cameraInfo.hasFlashUnit()) {
                torchButton.isEnabled = true
                torchButton.text = getString(R.string.torch_off)
            } else {
                torchButton.isEnabled = false
                torchButton.text = getString(R.string.torch_unavailable)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    /**
     * Этап 2: замораживает кадр, показывает его сразу и распознаёт каждый резистор.
     * Копии Bitmap создаются в фоновом потоке, UI обновляется через runOnUiThread.
     */
    private fun freezeAndMeasure(frame: Bitmap, rects: List<RectF>) {
        if (isFrozen) return
        isFrozen = true

        val displayBitmap = try {
            frame.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Exception) {
            Log.e("AiResistor", "Freeze display copy failed", e)
            null
        }
        val workBitmap = try {
            frame.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Exception) {
            Log.e("AiResistor", "Freeze work copy failed", e)
            null
        }
        if (displayBitmap == null || workBitmap == null) {
            displayBitmap?.recycle()
            workBitmap?.recycle()
            isFrozen = false
            return
        }

        runOnUiThread {
            if (!isFrozen) {
                displayBitmap.recycle()
                return@runOnUiThread
            }
            releaseFrozenBitmap()
            frozenBitmap = displayBitmap
            frozenImageView.setImageBitmap(displayBitmap)
            frozenImageView.visibility = View.VISIBLE
            bottomControls.visibility = View.GONE
            btnNextResistor.visibility = View.VISIBLE
            overlayView.setFrozenProcessing(rects, displayBitmap.width, displayBitmap.height)
        }

        val measurements = measureResistors(workBitmap, rects)
        workBitmap.recycle()

        runOnUiThread {
            if (!isFrozen) return@runOnUiThread
            overlayView.setFrozenMeasurements(
                measurements, displayBitmap.width, displayBitmap.height
            )
        }
    }

    private fun measureResistors(frame: Bitmap, rects: List<RectF>): List<ResistorResult> {
        if (rects.isEmpty()) return emptyList()
        val detector = ResistorDetector.get(this)
        val result = mutableListOf<ResistorResult>()
        rects.sortedBy { it.top }.forEachIndexed { index, rect ->
            result.add(measureOne(frame, rect, index + 1, detector))
        }
        return result
    }

    private fun measureOne(
        frame: Bitmap,
        located: RectF,
        index: Int,
        detector: ResistorDetector
    ): ResistorResult {
        val expanded = expandedRect(located)
        val left = (expanded.left * frame.width).toInt().coerceIn(0, frame.width - 1)
        val top = (expanded.top * frame.height).toInt().coerceIn(0, frame.height - 1)
        val right = (expanded.right * frame.width).roundToInt().coerceIn(left + 1, frame.width)
        val bottom = (expanded.bottom * frame.height).roundToInt().coerceIn(top + 1, frame.height)
        val cropW = right - left
        val cropH = bottom - top
        if (cropW < 8 || cropH < 8) {
            return ResistorResult(
                index, located, emptyList(), "полос 0 — переснять", ""
            )
        }

        var working: Bitmap? = null
        var letterbox: Bitmap? = null
        try {
            var current = Bitmap.createBitmap(frame, left, top, cropW, cropH)
            working = current
            var rotated = false
            if (current.height > current.width * 1.2f) {
                val rotatedBitmap = rotateCrop90(current)
                current.recycle()
                current = rotatedBitmap
                working = current
                rotated = true
            }

            val contentW = current.width
            val contentH = current.height
            val scale = min(640f / contentW, 640f / contentH)
            val newW = max(1, (contentW * scale).roundToInt())
            val newH = max(1, (contentH * scale).roundToInt())
            val padX = (640 - newW) / 2
            val padY = (640 - newH) / 2

            val box = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
            letterbox = box
            box.eraseColor(Color.rgb(245, 245, 245))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            Canvas(box).drawBitmap(
                current, null,
                RectF(
                    padX.toFloat(), padY.toFloat(),
                    (padX + newW).toFloat(), (padY + newH).toFloat()
                ),
                paint
            )

            val detected = detector.detect(box)
            val best = detected.maxByOrNull { it.rect.width() * it.rect.height() }
            val rawBands = detector.lastRawBands
            val bands = best?.bands ?: rawBands
            val bandCount = best?.bands?.size
                ?: (detector.lastClusterSizes.maxOrNull() ?: rawBands.size)

            fun mapPoint(nx: Float, ny: Float): PointF {
                val contentX = ((nx * 640f - padX) / newW).coerceIn(0f, 1f)
                val contentY = ((ny * 640f - padY) / newH).coerceIn(0f, 1f)
                // Обратный поворот на 90° по часовой стрелке.
                val ox = if (rotated) contentY else contentX
                val oy = if (rotated) 1f - contentX else contentY
                return PointF(
                    expanded.left + ox * expanded.width(),
                    expanded.top + oy * expanded.height()
                )
            }

            fun mapRect(r: RectF): RectF {
                val p1 = mapPoint(r.left, r.top)
                val p2 = mapPoint(r.right, r.bottom)
                return RectF(
                    min(p1.x, p2.x), min(p1.y, p2.y),
                    max(p1.x, p2.x), max(p1.y, p2.y)
                )
            }

            val mappedBands = bands.map { band ->
                val mapped = mapRect(band.rect)
                band.copy(rect = mapped, cx = mapped.centerX(), cy = mapped.centerY())
            }
            val nominalText = if (best != null) {
                best.nominalText + toleranceSuffix(best)
            } else {
                "полос $bandCount — переснять"
            }
            val colorsText = best?.colorNames?.joinToString("-") ?: ""

            return ResistorResult(index, located, mappedBands, nominalText, colorsText)
        } catch (e: Exception) {
            Log.e("AiResistor", "Crop recognition failed for #$index", e)
            return ResistorResult(
                index, located, emptyList(), "полос 0 — переснять", ""
            )
        } finally {
            letterbox?.let { if (!it.isRecycled) it.recycle() }
            working?.let { if (it !== frame && !it.isRecycled) it.recycle() }
        }
    }

    private fun toleranceSuffix(result: DecodedResistor): String {
        if (result.tolerancePercent < 0.0) return ""
        val value = result.tolerancePercent
        val text = when {
            value % 1.0 == 0.0 -> String.format(Locale.US, "%.0f", value)
            (value * 10.0) % 1.0 == 0.0 -> String.format(Locale.US, "%.1f", value)
            else -> String.format(Locale.US, "%.2f", value)
        }
        return " ±$text%"
    }

    private fun expandedRect(rect: RectF): RectF {
        val padX = rect.width() * 0.15f
        val padY = rect.height() * 0.25f
        return RectF(
            (rect.left - padX).coerceIn(0f, 1f),
            (rect.top - padY).coerceIn(0f, 1f),
            (rect.right + padX).coerceIn(0f, 1f),
            (rect.bottom + padY).coerceIn(0f, 1f)
        )
    }

    private fun rotateCrop90(source: Bitmap): Bitmap {
        val matrix = Matrix().apply { postRotate(90f) }
        val bounds = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
        matrix.mapRect(bounds)
        matrix.postTranslate(-bounds.left, -bounds.top)
        val rotated = Bitmap.createBitmap(
            bounds.width().toInt().coerceAtLeast(1),
            bounds.height().toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        )
        Canvas(rotated).drawBitmap(
            source, matrix,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )
        return rotated
    }

    /**
     * Стабильность Этапа 1: совпадает количество N >= 1 и центры боксов
     * сместились не более чем на 0.035f. Сопоставление идёт по ближайшему центру,
     * а не по жёстким индексам #1/#2.
     */
    private fun sameRects(a: List<RectF>, b: List<RectF>): Boolean {
        if (a.isEmpty() || a.size != b.size) return false
        val used = BooleanArray(b.size)
        val maxDistanceSq = 0.035f * 0.035f
        for (ra in a) {
            var bestIndex = -1
            var bestDistanceSq = Float.MAX_VALUE
            for (j in b.indices) {
                if (used[j]) continue
                val dx = ra.centerX() - b[j].centerX()
                val dy = ra.centerY() - b[j].centerY()
                val distanceSq = dx * dx + dy * dy
                if (distanceSq < bestDistanceSq) {
                    bestDistanceSq = distanceSq
                    bestIndex = j
                }
            }
            if (bestIndex < 0 || bestDistanceSq > maxDistanceSq) return false
            used[bestIndex] = true
        }
        return true
    }

    /**
     * Поворачивает кадр в отдельный переиспользуемый Bitmap.
     * Исходный [bitmap] не освобождается.
     */
    private fun rotateBitmap(bitmap: Bitmap, degrees: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees) }
        val bounds = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
        matrix.mapRect(bounds)
        matrix.postTranslate(-bounds.left, -bounds.top)

        val targetW = bounds.width().toInt().coerceAtLeast(1)
        val targetH = bounds.height().toInt().coerceAtLeast(1)

        var rotated = reuseRotatedBitmap
        if (rotated == null || rotated.isRecycled ||
            rotated.width != targetW || rotated.height != targetH
        ) {
            rotated?.recycle()
            rotated = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            reuseRotatedBitmap = rotated
        } else {
            rotated.eraseColor(Color.TRANSPARENT)
        }

        Canvas(rotated).drawBitmap(
            bitmap, matrix,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )
        return rotated
    }

    private fun proxyToBitmap(proxy: ImageProxy, previousBitmap: Bitmap?): Bitmap? {
        val image = proxy.image ?: return null

        val plane = image.planes[0]
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        var bitmap = previousBitmap
        if (bitmap == null || bitmap.isRecycled ||
            bitmap.width != width || bitmap.height != height
        ) {
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }

        val count = width * height
        if (pixelBuffer.size != count) {
            pixelBuffer = IntArray(count)
        }
        val pixels = pixelBuffer
        var idx = 0
        for (y in 0 until height) {
            val rowStart = y * rowStride
            for (x in 0 until width) {
                val pos = rowStart + x * pixelStride
                val r = buffer.get(pos).toInt() and 0xFF
                val g = buffer.get(pos + 1).toInt() and 0xFF
                val b = buffer.get(pos + 2).toInt() and 0xFF
                val a = buffer.get(pos + 3).toInt() and 0xFF
                pixels[idx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                idx++
            }
        }
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }
}
