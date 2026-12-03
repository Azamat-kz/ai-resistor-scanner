package kz.azamat.airesistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor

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
    val isTarget: Boolean // true для номинала 32..48 Ом
)

/**
 * Детектор номиналов резисторов на TensorFlow Lite.
 *
 * Модель: resistor_model.tflite (YOLOv11).
 *   Вход:  640x640 RGB, float32, диапазон [0..1].
 *   Выход: 12 классов по порядку: black, blue, brown, gold, green, grey,
 *          orange, purple, red, silver, white, yellow.
 *
 * Формат выхода адаптивный: [1, 16, N] (channels-first) или [1, N, 16] (channels-last),
 * где первые 4 канала — cx, cy, w, h, следующие 12 — вероятности классов.
 */
class ResistorDetector private constructor(context: Context) {

    private val interpreter: Interpreter
    private val inputSize = 640
    private val numClasses = 12
    private val numAttrs = 4 + numClasses // cx, cy, w, h + 12 оценок

    private val inputBuffer =
        java.nio.ByteBuffer.allocateDirect(1 * inputSize * inputSize * 3 * 4)
            .order(java.nio.ByteOrder.nativeOrder())

    /** Входной и выходной тензоры модели (инициализируются в init). */
    private lateinit var inTensor: Tensor
    private lateinit var outTensor: Tensor
    private lateinit var outShape: IntArray
    private var outNumElements: Long = 0
    private lateinit var outputBuffer: ByteBuffer
    private lateinit var outputArray: FloatArray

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

    private val confThreshold = 0.15f
    private val iouThreshold = 0.45f
    // Порог группировки полосок в один резистор: расстояние между центрами < 3.5 * средняя высота полосы.
    private val clusterDistanceFactor = 3.5f

    /** Последняя диагностическая строка для отображения на экране (HUD). */
    var lastDebugInfo: String = ""
        private set

    /** Сырые детекции полос (до NMS и кластеризации) для отрисовки жёлтым на экране. */
    var lastRawBands: List<Band> = emptyList()
        private set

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

        // Сохраняем ссылки на входной и выходной тензоры как поля класса.
        inTensor = interpreter.getInputTensor(0)
        outTensor = interpreter.getOutputTensor(0)
        outShape = outTensor.shape()
        outNumElements = outShape.fold(1L) { acc, i -> acc * i }
        outputBuffer = ByteBuffer.allocateDirect(outTensor.numBytes()).order(ByteOrder.nativeOrder())
        outputArray = FloatArray(outNumElements.toInt())

        // Проверка входного тензора модели.
        val inShape = inTensor.shape().map { v -> v.toInt() }.toIntArray()
        val inType = inTensor.dataType()
        Log.d("AiResistor", "Input tensor shape: ${inShape.contentToString()}, type: $inType")
        if (inType != org.tensorflow.lite.DataType.FLOAT32) {
            Log.w("AiResistor", "Unexpected input data type: $inType, expected FLOAT32")
        }
        if (inputSize != 640 || inShape.size != 4 || inShape[1] != 640 || inShape[2] != 640 || inShape[3] != 3) {
            Log.w("AiResistor", "Unexpected input shape: ${inShape.contentToString()}, expected [1,640,640,3]")
        }
        Log.d("AiResistor", "Output tensor shape: ${outShape.contentToString()}, numElements: $outNumElements")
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

    /**
     * Группировка соседних полосок в один резистор по близости центров.
     * Модель обучена только на 12 классах цветных полос (нет отдельного класса «резистор»),
     * поэтому близкие полосы объединяются по расстоянию между центрами.
     */
    private fun cluster(bands: List<Band>): List<List<Band>> {
        val remaining = bands.toMutableList()
        val clusters = mutableListOf<MutableList<Band>>()
        if (remaining.isEmpty()) return emptyList()

        // Средняя высота полосы для определения порога группировки.
        val avgHeight = remaining.map { it.rect.height().toDouble() }.average().let { if (it.isNaN()) 0.0 else it }.toFloat()
        val thr = if (avgHeight == 0f) 0.02f else avgHeight * clusterDistanceFactor

        while (remaining.isNotEmpty()) {
            val seed = remaining.removeAt(0)
            val cluster = mutableListOf<Band>(seed)
            var changed = true
            while (changed) {
                changed = false
                for (i in remaining.indices.reversed()) {
                    val d = remaining[i]
                    if (cluster.any { abs(it.cx - d.cx) < thr && abs(it.cy - d.cy) < thr }) {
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
            inputBuffer.rewind()
            outputBuffer.rewind()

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

            // Инференс с поддержкой одного или нескольких выходных тензоров.
            if (interpreter.outputTensorCount == 1) {
                interpreter.run(inputBuffer, outputBuffer)
            } else {
                val outputs = mutableMapOf<Int, Any>(0 to outputBuffer)
                for (i in 1 until interpreter.outputTensorCount) {
                    val t = interpreter.getOutputTensor(i)
                    outputs[i] = ByteBuffer.allocateDirect(t.numBytes()).order(ByteOrder.nativeOrder())
                }
                interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)
            }
            outputBuffer.rewind()
            outputBuffer.asFloatBuffer().get(outputArray)

            // Парсинг всех боксов с учетом планировки.
            val os = outShape
            if (os.size != 3 || os[0] != 1) {
                Log.w("AiResistor", "Unexpected output tensor rank or batch: ${os.contentToString()}")
                lastDebugInfo = "Shape:${os.contentToString()} | Ошибка: неверный ранг тензора"
                return emptyList()
            }

            val isChannelsFirst = os[1] < os[2]
            val numChannels = if (isChannelsFirst) os[1].toInt() else os[2].toInt()
            val numBoxes = if (isChannelsFirst) os[2].toInt() else os[1].toInt()

            if (numChannels < numAttrs) {
                Log.w("AiResistor", "Too few channels: $numChannels < $numAttrs")
                lastDebugInfo = "Shape:${os.contentToString()} | Ошибка: каналов $numChannels < $numAttrs"
                return emptyList()
            }

            val bands = mutableListOf<Band>()
            var maxConfInFrame = 0f
            var rawDetections = 0

            var box0Left = 0f
            var box0Top = 0f
            var box0Right = 0f
            var box0Bottom = 0f

            for (boxIdx in 0 until numBoxes) {
                // cx, cy, w, h — первые 4 канала.
                val cx = if (isChannelsFirst) outputArray[0 * numBoxes + boxIdx] else outputArray[boxIdx * numChannels + 0]
                val cy = if (isChannelsFirst) outputArray[1 * numBoxes + boxIdx] else outputArray[boxIdx * numChannels + 1]
                val bw = if (isChannelsFirst) outputArray[2 * numBoxes + boxIdx] else outputArray[boxIdx * numChannels + 2]
                val bh = if (isChannelsFirst) outputArray[3 * numBoxes + boxIdx] else outputArray[boxIdx * numChannels + 3]

                // Нормализация ВСЕХ 4 значений: если хоть одно в пикселях (>2.0), делим все на 640f.
                var cxN = cx
                var cyN = cy
                var bwN = bw
                var bhN = bh
                if (cx > 2.0f || cy > 2.0f || bw > 2.0f || bh > 2.0f) {
                    cxN = cx / 640f
                    cyN = cy / 640f
                    bwN = bw / 640f
                    bhN = bh / 640f
                }

                // left/top/right/bottom в нормализованных координатах [0..1].
                val left   = (cxN - bwN / 2f).coerceIn(0f, 1f)
                val top    = (cyN - bhN / 2f).coerceIn(0f, 1f)
                val right  = (cxN + bwN / 2f).coerceIn(0f, 1f)
                val bottom = (cyN + bhN / 2f).coerceIn(0f, 1f)

                if (boxIdx == 0) {
                    box0Left = left
                    box0Top = top
                    box0Right = right
                    box0Bottom = bottom
                }

                // Лучший класс среди 12.
                var bestClass = 0
                var bestScore = 0f
                for (c in 0 until numClasses) {
                    val s = if (isChannelsFirst) outputArray[(4 + c) * numBoxes + boxIdx] else outputArray[boxIdx * numChannels + 4 + c]
                    if (s > bestScore) {
                        bestScore = s
                        bestClass = c
                    }
                }

                if (bestScore > maxConfInFrame) maxConfInFrame = bestScore
                if (bestScore >= confThreshold) {
                    rawDetections++
                    bands.add(
                        Band(
                            bestClass, classNames[bestClass], bestScore,
                            RectF(left, top, right, bottom), cxN, cyN
                        )
                    )
                }
            }

            // Сохраняем сырые полосы для визуальной отладки (жёлтые рамки на экране).
            lastRawBands = bands.toList()

            val kept = nms(bands)
            val clusters = cluster(kept)

            val results = mutableListOf<ResistorResult>()
            for (clusterBands in clusters) {
                if (clusterBands.size != 4 && clusterBands.size != 5) continue
                val result = buildResistor(clusterBands)
                if (result != null) results.add(result)
            }

            // Сохраняем диагностическую строку для HUD.
            lastDebugInfo = "Shape:${os.contentToString()} | MaxConf:${"%.2f".format(maxConfInFrame)} | " +
                "Raw:$rawDetections | NMS:${kept.size} | Clusters:${clusters.size} | Res:${results.size} | " +
                "Box0:(%.2f,%.2f,%.2f,%.2f)".format(box0Left, box0Top, box0Right, box0Bottom)
            Log.d("AiResistor", lastDebugInfo)

            results
        } catch (e: Exception) {
            Log.e("AiResistor", "Detector inference error", e)
            val inInfo = "IN:(${inTensor.shape().contentToString()}/${inTensor.dataType()})"
            val outInfo = (0 until interpreter.outputTensorCount).joinToString("; ") { idx ->
                val t = interpreter.getOutputTensor(idx)
                "OUT${idx}:(${t.shape().contentToString()}/${t.dataType()})"
            }
            val stack = e.stackTrace.take(3).joinToString(" -> ") { "${it.fileName}:${it.lineNumber}" }
            lastDebugInfo = "ERR: ${e.message}\n$inInfo | $outInfo\nAt: $stack"
            emptyList()
        }
    }

    /** Сборка номинала из отсортированных полосок одного резистора. */
    private fun buildResistor(bands: List<Band>): ResistorResult? {
        // Определяем длинную ось и сортируем полоски вдоль неё.
        val widthAvg = bands.map { it.rect.width().toDouble() }.average().let { if (it.isNaN()) 0.0 else it }.toFloat()
        val heightAvg = bands.map { it.rect.height().toDouble() }.average().let { if (it.isNaN()) 0.0 else it }.toFloat()
        val ordered = when {
            widthAvg > heightAvg -> bands.sortedBy { it.rect.centerX() }.toMutableList()
            else -> bands.sortedBy { it.rect.centerY() }.toMutableList()
        }

        // Если первая полоска — золото/серебро (допуск), читаем резистор с другого конца.
        if (ordered.isNotEmpty() && (ordered.first().classIndex == 3 || ordered.first().classIndex == 9)) {
            ordered.reverse()
        }

        val size = ordered.size
        if (size != 4 && size != 5) return null

        val d1 = digit[ordered[0].classIndex]
        val d2 = digit[ordered[1].classIndex]
        if (d1 < 0 || d2 < 0) return null

        val multIdx = ordered[size - 2].classIndex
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
