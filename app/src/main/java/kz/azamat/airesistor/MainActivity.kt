package kz.azamat.airesistor

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.SeekBar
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
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var torchButton: Button

    private var cameraControl: CameraControl? = null
    private var torchOn = false
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    /** Переиспользуемый Bitmap, чтобы не аллоцировать новый на каждый кадр (защита от OOM). */
    private var reuseBitmap: Bitmap? = null

    private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
    private val REQUEST_CODE = 1
    private val PREFS_NAME = "AiResistorPrefs"
    private val PREFS_CRASH_KEY = "last_crash"

    // FPS подсчёт (сглаженный, через elapsedRealtime).
    private var lastFrameTimeMs = 0L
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

        previewView = findViewById(R.id.previewView)
        overlayView = findViewById(R.id.overlayView)
        zoomSeekBar = findViewById(R.id.zoomSeekBar)
        torchButton = findViewById(R.id.torchButton)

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

    override fun onDestroy() {
        super.onDestroy()
        executor.shutdown()
        reuseBitmap?.let { it.recycle() }
        reuseBitmap = null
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
                var bitmap: Bitmap? = null
                try {
                    // FPS подсчёт (сглаженный, через elapsedRealtime).
                    val nowMs = SystemClock.elapsedRealtime()
                    if (lastFrameTimeMs == 0L) {
                        lastFrameTimeMs = nowMs
                    } else {
                        val dt = (nowMs - lastFrameTimeMs).coerceAtLeast(1L)
                        val instantFps = 1000f / dt
                        smoothFps = if (smoothFps == 0f) instantFps else (smoothFps * 0.8f + instantFps * 0.2f)
                    }
                    lastFrameTimeMs = nowMs

                    bitmap = proxyToBitmap(proxy, reuseBitmap)
                    if (bitmap != null) {
                        reuseBitmap = bitmap
                    }
                    if (bitmap == null) return@setAnalyzer

                    // Поворот кадра под угол сенсора камеры (портретная ориентация обычно даёт 90°).
                    val rotationDegrees = proxy.imageInfo.rotationDegrees
                    val rotatedBitmap = if (rotationDegrees != 0) {
                        rotateBitmap(bitmap, rotationDegrees.toFloat())
                    } else {
                        bitmap
                    }
                    if (rotatedBitmap != bitmap) {
                        bitmap.recycle()
                    }

                    val detector = ResistorDetector.get(this@MainActivity)
                    val results = detector.detect(rotatedBitmap)
                    val debugInfo = detector.lastDebugInfo
                    val imgW = rotatedBitmap.width
                    val imgH = rotatedBitmap.height
                    overlayView.post { overlayView.setResults(results, debugInfo, detector.lastRawBands, imgW, imgH) }
                    overlayView.post { overlayView.setFps("${"%.1f".format(smoothFps)}") }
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

    private fun rotateBitmap(bitmap: Bitmap, degrees: Float): Bitmap {
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    /**
     * Превращает кадр ImageProxy (RGBA_8888) в Bitmap.
     * Переиспользует previousBitmap, если размер совпадает — защита от OutOfMemoryError.
     */
    private fun proxyToBitmap(proxy: ImageProxy, previousBitmap: Bitmap?): Bitmap? {
        val image = proxy.image ?: return null

        val plane = image.planes[0]
        val buffer = plane.buffer
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride ?: 1
        val rowStride = plane.rowStride ?: width

        var bitmap = previousBitmap
        if (bitmap == null || bitmap.width != width || bitmap.height != height) {
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }

        val pixels = IntArray(width * height)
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
        bitmap?.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap
    }
}
