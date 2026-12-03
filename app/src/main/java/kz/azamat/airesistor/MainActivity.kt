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

/**
 * Главный экран: живой сканинг номиналов резисторов.
 *
 * - CameraX: Preview + ImageAnalysis (RGBA_8888).
 * - SeekBar -> плавный CameraControl.setLinearZoom.
 * - Кнопка фонаря -> CameraControl.enableTorch.
 * - Кадры передаются в ResistorDetector, результаты рисуются OverlayView.
 * - Thread.setDefaultUncaughtExceptionHandler сохраняет стектрейс в SharedPreferences
 *   и показывает его в AlertDialog при следующем запуске.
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
    /** Переиспользуемые Bitmap, чтобы не аллоцировать память на каждый кадр (защита от OOM). */
    private var reuseBitmap: Bitmap? = null
    private var reuseRotatedBitmap: Bitmap? = null
    /** Переиспользуемый буфер пикселей для пакетного getPixels/setPixels. */
    private var pixelBuffer = IntArray(0)

    /** Замороженный кадр хранится только в оперативной памяти и никогда не пишется на диск. */
    private var frozenBitmap: Bitmap? = null
    @Volatile private var isFrozen = false
    @Volatile private var pendingManualCapture = false
    @Volatile private var resumeGraceUntilNs = 0L

    private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
    private val REQUEST_CODE = 1
    private val PREFS_NAME = "AiResistorPrefs"
    private val PREFS_CRASH_KEY = "last_crash"

    // FPS подсчёт (сглаженный, через System.nanoTime()).
    private var lastFrameTimeNs = 0L
    private var smoothFps = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        // Глобальный перехватчик необработанных исключений — сохраняем стектрейс до super.onCreate.
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            val stackTrace = Log.getStackTraceString(throwable)
            val prefs: SharedPreferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(PREFS_CRASH_KEY, stackTrace).apply()
            try {
                runOnUiThread { showCrashDialog(stackTrace) }
            } catch (_: Exception) {
                // UI может быть уже разрушен — игнорируем
            }
        }

        super.onCreate(savedInstanceState)

        // Показываем диалог с предыдущим крашем, если такой был сохранён.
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

        // Тап по замороженному снимку (или по overlay) возвращает к сканированию.
        frozenImageView.setOnClickListener { if (isFrozen) resumeScanning() }
        overlayView.setOnClickListener { if (isFrozen) resumeScanning() }
        btnNextResistor.setOnClickListener { resumeScanning() }

        // Ручной снимок: следующий кадр будет заморожен в RAM.
        btnCapture.setOnClickListener { pendingManualCapture = true }

        // Системный «Назад» на замороженном кадре не закрывает приложение, а возвращает камеру.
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

        // Плавный зум камеры от SeekBar (0.0 .. 1.0).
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

        // Переключение фонаря по кнопке.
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

    /**
     * Один раз просит закрепить ярлык приложения на главном экране.
     * Флаг сохраняется, чтобы предложение не появлялось при каждом запуске.
     */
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

    /** Освобождает замороженный кадр (только RAM). */
    private fun releaseFrozenBitmap() {
        frozenBitmap?.let { if (!it.isRecycled) it.recycle() }
        frozenBitmap = null
    }

    /** Мгновенный возврат к камере: очищает снимок, overlay и снимает паузу. */
    private fun resumeScanning() {
        pendingManualCapture = false
        frozenImageView.setImageDrawable(null)
        frozenImageView.visibility = View.GONE
        releaseFrozenBitmap()
        btnNextResistor.visibility = View.GONE
        bottomControls.visibility = View.VISIBLE
        overlayView.clear()
        // Небольшая пауза, чтобы тот же резистор не заморозил кадр повторно сразу же.
        resumeGraceUntilNs = System.nanoTime() + 1_000_000_000L
        isFrozen = false
    }

    /**
     * Замораживает текущий кадр в RAM и показывает его с результатами распознавания.
     * Вызывается из фонового анализатора; сам Bitmap копируется до передачи в UI.
     */
    private fun freezeFrame(
        frame: Bitmap,
        results: List<ResistorResult>,
        debugInfo: String,
        rawBands: List<Band>,
        clusterSizes: List<Int>,
        imgW: Int,
        imgH: Int
    ) {
        if (isFrozen) return
        isFrozen = true

        val snapshot = try {
            frame.copy(Bitmap.Config.ARGB_8888, false)
        } catch (e: Exception) {
            Log.e("AiResistor", "Freeze bitmap copy failed", e)
            null
        }
        if (snapshot == null) {
            isFrozen = false
            return
        }

        runOnUiThread {
            if (!isFrozen) {
                snapshot.recycle()
                return@runOnUiThread
            }
            releaseFrozenBitmap()
            frozenBitmap = snapshot
            frozenImageView.setImageBitmap(snapshot)
            frozenImageView.visibility = View.VISIBLE
            bottomControls.visibility = View.GONE
            btnNextResistor.visibility = View.VISIBLE
            overlayView.setFrozen(true)
            overlayView.setResults(results, debugInfo, rawBands, imgW, imgH, clusterSizes)
        }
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
                // На паузе кадры сразу закрываются и не обрабатываются.
                if (isFrozen) {
                    proxy.close()
                    return@setAnalyzer
                }
                try {
                    // Сглаженный FPS обновляется на каждом кадре по System.nanoTime().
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

                    // Поворот ДО ресайза в 640x640: вход модели совпадает с портретной ориентацией экрана.
                    val rotationDegrees = proxy.imageInfo.rotationDegrees
                    val frameBitmap = if (rotationDegrees != 0) {
                        rotateBitmap(bitmap, rotationDegrees.toFloat())
                    } else {
                        bitmap
                    }

                    val detector = ResistorDetector.get(this@MainActivity)
                    val results = detector.detect(frameBitmap)
                    val debugInfo = detector.lastDebugInfo
                    val rawBands = detector.lastRawBands
                    val clusterSizes = detector.lastClusterSizes
                    val imgW = frameBitmap.width
                    val imgH = frameBitmap.height
                    val fpsText = "%.1f".format(Locale.US, smoothFps)

                    val manualCapture = pendingManualCapture
                    if (manualCapture) pendingManualCapture = false
                    // Автозахват — только для 4/5 полос со средней уверенностью >= 0.35.
                    val autoCapture = results.any {
                        it.colors.size in 4..5 && it.averageConfidence >= 0.35f
                    } && System.nanoTime() >= resumeGraceUntilNs

                    if (manualCapture || autoCapture) {
                        // Автозахват валидного резистора или ручная кнопка «СНЯТЬ».
                        freezeFrame(
                            frameBitmap, results, debugInfo, rawBands, clusterSizes, imgW, imgH
                        )
                    } else {
                        // Обычный режим: FPS, результаты, отладочная строка и размеры кадра.
                        overlayView.post {
                            overlayView.setFps(fpsText)
                            overlayView.setResults(
                                results, debugInfo, rawBands, imgW, imgH, clusterSizes
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.e("AiResistor", "Frame processing error", e)
                } finally {
                    // Всегда освобождаем кадр, иначе CameraX заблокирует конвейер.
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
     * Поворачивает кадр в отдельный переиспользуемый Bitmap.
     * Исходный [bitmap] не освобождается — он продолжает переиспользоваться в [proxyToBitmap].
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

        Canvas(rotated).drawBitmap(bitmap, matrix, null)
        return rotated
    }

    /**
     * Превращает кадр ImageProxy (RGBA_8888) в Bitmap.
     * Переиспользует previousBitmap и буфер пикселей, если размеры совпадают.
     */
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
