package kz.azamat.airesistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.tensorflow.lite.Interpreter

/**
 * Одна найденная цветная полоска.
 *
 * rect – нормализованные координаты [0..1] относительно проанализированного кадра (640x640).
 */
data class Band(
    val classIndex: Int,
    val className: String,
    val confidence: Float,
    val rect: RectF,
    val cx: Float,
    val cy: Float
)

/**
 * Итоговое измерение одного резистора после кластеризации полосок.
 *
 * rect – нормализованные координаты [0..1], готовые к отрисовке поверх PreviewView.
 */
data class ResistorResult(
    val rect: RectF,
    val nominalText: String,
    val colors: List<String>, // краткие названия полос в порядке чтения
    val ohms: Double,
    val isTarget: Boolean // true для номинала 30..50 Ом
)

/**
 * Детектор номиналов резисторов на TensorFlow Lite.
 *
 * Модель: resistor_model.tflite (YOLOv11).
 *   Вход:  640x640 RGB, float32, диапазон [0..1].
 *   Выход: 12 классов по порядку: black, blue, brown, gold, green, grey,
 *          orange, purple, red, silver, white, yellow.
 *
 * Формат выхода поддерживается по умолчанию: [1, 16, N] или [1, N, 16],
 * где первые 4 атрибута — cx, cy, w, h (доли кадра), а следующие 12 — оценки классов.
 */
class ResistorDetector private constructor(context: Context) {

    private val interpreter: Interpreter
    private val inputSize = 640
    private val numClasses = 12
    private val numAttrs = 4 + numClasses // cx, cy, w, h + 12 оценок

    private val inputBuffer =
        java.nio.ByteBuffer.allocateDirect(1 * inputSize * inputSize * 3 * 4)
            .order(java.nio.ByteOrder.nativeOrder())

    // 12 классов в том же порядке, что и на выходе модели.
    private val classNames = listOf(
        "black", "blue", "brown", "gold", "green", "grey",
        "orange", "purple", "red", "silver", "white", "yellow"
    )
    private val shortNames = listOf(
        "ч", "си", "к", "зл", "з", "ср", "о", "п", "кр", "сб", "б", "ж"
    )

    // Цифра для позиций 1..3. -1 = не цифра (золото/серебро — это множитель/допуск).
    private val digit = intArrayOf(0, 6, 1, -1, 5, 8, 3, 7, 2, -1, 9, 4)
    // Множитель по цвету.
    private val multiplier = doubleArrayOf(
        1.0,   // black   x1
        1e6,   // blue    x1 000 000
        10.0,  // brown   x10
        0.1,   // gold    x0.1
        1e5,   // green   x100 000
        1.0,   // grey    (не используется как множитель)
        1e3,   // orange  x1 000
        1.0,   // purple  (не используется)
        100.0, // red     x100
        0.01,  // silver  x0.01
        1.0,   // white   (не используется)
        1e4    // yellow  x10 000
    )
    // Допуск, % (-1 = не применимо).
    private val tolerancePercent = doubleArrayOf(
        -1.0, -1.0, -1.0, 5.0, -1.0, -1.0, -1.0, -1.0, -1.0, 10.0, -1.0, -1.0
    )

    private val confThreshold = 0.25f
    private val iouThreshold = 0.45f
    // Доля от размера кадра, в рамках которой полоски объединяются в один резистор.
    private val clusterThreshold = 0.09f

    companion object {
        @Volatile private var instance: ResistorDetector? = null

        fun get(context: Context): ResistorDetector {
            return instance ?: synchronized(this) {
                instance ?: ResistorDetector(context.applicationContext).also { instance = it }
            }
        }
    }

    init {
        // TFLite читает модель из файла, поэтому копируем ассет в кэш.
        val modelFile = File(context.cacheDir, "resistor_model.tflite")
        if (!modelFile.exists()) {
            context.assets.open("resistor_model.tflite").use { input ->
                FileOutputStream(modelFile).use { output -> input.copyTo(output) }
            }
        }

        val options = Interpreter.Options().apply {
            setNumThreads(4)
            setUseNNAPI(true)
        }
        interpreter = Interpreter(modelFile, options)
    }

    private fun rect(cx: Float, cy: Float, w: Float, h: Float): RectF =
        RectF(
            max(0f, cx - w / 2),
            max(0f, cy - h / 2),
            min(1f, cx + w / 2),
            min(1f, cy + h / 2)
        )

    private fun iou(a: RectF, b: RectF): Float {
        val interLeft = max(a.left, b.left)
        val interTop = max(a.top, b.top)
        val interRight = min(a.right, b.right)
        val interBottom = min(a.bottom, b.bottom)
        if (interRight <= interLeft || interBottom <= interTop) return 0f
        val inter = (interRight - interLeft) * (interBottom - interTop)
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        return inter / (areaA + areaB - inter)
    }

    /** NMS по Intersection-over-Union (независимо от класса). */
    private fun nms(bands: List<Band>): List<Band> {
        val sorted = bands.sortedByDescending { it.confidence }
        val kept = mutableListOf<Band>()
        for (b in sorted) {
            if (kept.none { iou(it.rect, b.rect) > iouThreshold }) {
                kept.add(b)
            }
        }
        return kept
    }

    /** Группировка соседних полосок в один резистор по близости центров. */
    private fun cluster(bands: List<Band>): List<List<Band>> {
        val remaining = bands.toMutableList()
        val clusters = mutableListOf<MutableList<Band>>()
        val thr = clusterThreshold * inputSize
        while (remaining.isNotEmpty()) {
            val seed = remaining.removeAt(0)
            val cluster = mutableListOf<Band>(seed)
            var changed = true
            while (changed) {
                changed = false
                for (i in remaining.indices.reversed()) {
                    val d = remaining[i]
                    if (cluster.any { abs(it.cx - d.cx) * inputSize < thr &&
                        abs(it.cy - d.cy) * inputSize < thr }) {
                        cluster.add(d)
                        remaining.removeAt(i)
                        changed = true
                    }
                }
            }
            clusters.add(cluster)
        }
        return clusters
    }

    /**
     * Инференс одного кадра.
     * @param bitmap изображение с Preview (любого размера; ресайзится в 640x640).
     * @return результаты в нормализованных координатах [0..1], готовые для OverlayView.
     */
    fun detect(bitmap: Bitmap): List<ResistorResult> {
        return try {
            inputBuffer.clear()

            val scaled = Bitmap.createScaledBitmap(bitmap, inputSize, inputSize, false)
            val pixels = IntArray(inputSize * inputSize)
            scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
            // RGB -> float32 [0..1], порядок каналов R, G, B.
            for (i in pixels.indices) {
                val p = pixels[i]
                inputBuffer.putFloat(((p shr 16) and 0xFF) / 255f) // R
                inputBuffer.putFloat(((p shr 8) and 0xFF) / 255f)  // G
                inputBuffer.putFloat((p and 0xFF) / 255f)          // B
            }

            val outTensor = interpreter.getOutputTensor(0)
            val shape = outTensor.shape().map { it.toInt() }.toIntArray()
            // Защита от неверного размера выхода модели.
            if (shape.size < 2 || shape[1] == 0 || shape.size > 3) {
                Log.w("AiResistor", "Unexpected output tensor shape: ${shape.contentToString()}")
                return emptyList()
            }
            val total = shape.fold(1L) { acc, v -> acc * v }
            if (total > Int.MAX_VALUE.toLong()) {
                Log.w("AiResistor", "Output tensor too large: $total")
                return emptyList()
            }
            val output = FloatArray(total.toInt())
            interpreter.run(inputBuffer, arrayOf(output))

            val bands = parseOutput(output, shape)
            val kept = nms(bands)

            val results = mutableListOf<ResistorResult>()
            for (cluster in cluster(kept)) {
                if (cluster.size != 4 && cluster.size != 5) continue
                val result = buildResistor(cluster)
                if (result != null) results.add(result)
            }
            results
        } catch (e: Exception) {
            Log.e("AiResistor", "Detector inference error", e)
            emptyList()
        }
    }

    private fun parseOutput(output: FloatArray, shape: IntArray): List<Band> {
        val bands = mutableListOf<Band>()

        when {
            // [1, 16, N]: атрибуты по оси 1, детекции по оси 2.
            shape.size == 3 && shape[1] == numAttrs && shape[2] > numAttrs -> {
                val count = shape[2].toInt()
                val maxIdx = 3 * count + count - 1
                if (maxIdx >= output.size) {
                    Log.w("AiResistor", "Output array too small for [1,16,N] schema")
                    return emptyList()
                }
                for (i in 0 until count) {
                    val cx = output[0 * count + i]
                    val cy = output[1 * count + i]
                    val w = output[2 * count + i]
                    val h = output[3 * count + i]
                    val (bestClass, bestScore) = bestClass(output, count, i)
                    if (bestScore >= confThreshold) {
                        bands.add(
                            Band(
                                bestClass, classNames[bestClass], bestScore,
                                rect(cx, cy, w, h), cx, cy
                            )
                        )
                    }
                }
            }
            // [1, N, 16]: детекции по оси 1, атрибуты по оси 2.
            shape.size == 3 && shape[2] == numAttrs -> {
                val count = shape[1].toInt()
                val maxIdx = count * numAttrs - 1
                if (maxIdx >= output.size) {
                    Log.w("AiResistor", "Output array too small for [1,N,16] schema")
                    return emptyList()
                }
                for (i in 0 until count) {
                    val base = i * numAttrs
                    val cx = output[base + 0]
                    val cy = output[base + 1]
                    val w = output[base + 2]
                    val h = output[base + 3]
                    val (bestClass, bestScore) = bestClassAt(output, base)
                    if (bestScore >= confThreshold) {
                        bands.add(
                            Band(
                                bestClass, classNames[bestClass], bestScore,
                                rect(cx, cy, w, h), cx, cy
                            )
                        )
                    }
                }
            }
            else -> {
                // Фолбэк: плоский массив, считаем схему [1, N, 16].
                val count = if (shape.size >= 2) shape[1] else 0
                for (i in 0 until count) {
                    val base = i * numAttrs
                    if (base + numAttrs > output.size) break
                    val cx = output[base]
                    val cy = output[base + 1]
                    val w = output[base + 2]
                    val h = output[base + 3]
                    val (bestClass, bestScore) = bestClassAt(output, base)
                    if (bestScore >= confThreshold) {
                        bands.add(
                            Band(
                                bestClass, classNames[bestClass], bestScore,
                                rect(cx, cy, w, h), cx, cy
                            )
                        )
                    }
                }
            }
        }
        return bands
    }

    private fun bestClass(output: FloatArray, count: Int, i: Int): Pair<Int, Float> {
        var bestScore = 0f
        var bestClass = 0
        for (c in 0 until numClasses) {
            val s = output[(4 + c) * count + i]
            if (s > bestScore) {
                bestScore = s
                bestClass = c
            }
        }
        return Pair(bestClass, bestScore)
    }

    private fun bestClassAt(output: FloatArray, base: Int): Pair<Int, Float> {
        var bestScore = 0f
        var bestClass = 0
        for (c in 0 until numClasses) {
            val s = output[base + 4 + c]
            if (s > bestScore) {
                bestScore = s
                bestClass = c
            }
        }
        return Pair(bestClass, bestScore)
    }

    /** Сборка номинала из отсортированных полосок одного резистора. */
    private fun buildResistor(bands: List<Band>): ResistorResult? {
        // Определяем длинную ось и сортируем полоски вдоль неё.
        val ordered = if (bands.map { it.rect.width() }.average() > bands.map { it.rect.height() }.average()) {
            bands.sortedBy { it.rect.centerX() }
        } else {
            bands.sortedBy { it.rect.centerY() }
        }.toMutableList()

        // Если первая полоска — золото/серебро (допуск), читаем резистор с другого конца.
        if (ordered.first().classIndex == 3 || ordered.first().classIndex == 9) {
            ordered.reverse()
        }

        val size = ordered.size
        if (size != 4 && size != 5) return null

        val d1 = digit[ordered[0].classIndex]
        val d2 = digit[ordered[1].classIndex]
        if (d1 < 0 || d2 < 0) return null

        val multIdx = ordered[size - 2].classIndex
        val tolIdx = ordered[size - 1].classIndex
        val m = multiplier[multIdx]
        if (m <= 0) return null

        val value: Double
        val colors = mutableListOf<String>()
        if (size == 4) {
            // 4 полоски: цифра, цифра, множитель, допуск.
            value = (d1 * 10 + d2) * m
            for (b in ordered) colors.add(shortNames[b.classIndex])
        } else {
            // 5 полосок: цифра, цифра, цифра, множитель, допуск.
            val d3 = digit[ordered[2].classIndex]
            if (d3 < 0) return null
            value = (d1 * 100 + d2 * 10 + d3) * m
            for (b in ordered) colors.add(shortNames[b.classIndex])
        }

        val isTarget = value in 32.0..48.0
        val rect = unionRect(ordered)
        return ResistorResult(rect, formatNominal(value), colors, value, isTarget)
    }

    private fun unionRect(bands: List<Band>): RectF {
        var l = 1f
        var t = 1f
        var r = 0f
        var btm = 0f
        for (band in bands) {
            l = min(l, band.rect.left)
            t = min(t, band.rect.top)
            r = max(r, band.rect.right)
            btm = max(btm, band.rect.bottom)
        }
        val pad = 0.02f
        return RectF(max(0f, l - pad), max(0f, t - pad), min(1f, r + pad), min(1f, btm + pad))
    }

    private fun formatNominal(ohms: Double): String {
        return when {
            ohms >= 1e6 -> "%.2f МОм".format(ohms / 1e6)
            ohms >= 1e3 -> "%.2f кОм".format(ohms / 1e3)
            else -> "%.2f Ом".format(ohms)
        }
    }

    fun close() {
        interpreter.close()
    }
}
