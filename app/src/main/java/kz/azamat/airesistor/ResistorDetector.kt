package kz.azamat.airesistor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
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
data class DecodedResistor(
    val rect: RectF,
    val bands: List<Band>, // распознанные полосы в координатах кропа
    val nominalText: String,
    val colors: List<String>, // краткие названия полос в порядке чтения
    val colorNames: List<String>, // полные названия цветов в порядке чтения
    val tolerancePercent: Double, // -1 = допуск не определён
    val averageConfidence: Float, // средняя уверенность полос резистора
    val ohms: Double,
    val isTarget: Boolean // true для номинала 30..50 Ом
)

/**
 * Детектор номиналов резисторов на TensorFlow Lite.
 *
 * Модель: resistor_model.tflite (YOLOv11).
 *   Вход:  [1, 3, 640, 640] NCHW FLOAT32, диапазон [0..1].
 *   Выход: [1, 16, 8400] FLOAT32 — каналы 0..3 = cx, cy, w, h; каналы 4..15 = 12 классов.
 *
 * Формат выхода адаптивный: [1, 16, N] (channels-first) или [1, N, 16] (channels-last).
 */
class ResistorDetector private constructor(context: Context) {

    private val interpreter: Interpreter
    private val inputSize = 640
    private val numClasses = 12
    private val numAttrs = 4 + numClasses // cx, cy, w, h + 12 оценок

    // Входной буфер NCHW: [1, 3, 640, 640] — сначала весь канал R, затем весь G, затем весь B.
    private val inputBuffer =
        ByteBuffer.allocateDirect(1 * 3 * inputSize * inputSize * 4)
            .order(ByteOrder.nativeOrder())

    /** Входной и выходной тензоры модели (инициализируются в init). */
    private val inTensor: Tensor
    private val outTensor: Tensor
    private val outShape: IntArray

    // Планировка выходного тензора.
    private val numChannels: Int
    private val numBoxes: Int
    private val isChannelsFirst: Boolean

    // Выходной буфер 3D: [1, 16, 8400] — соответствует форме тензора TFLite, чтобы избежать
    // ошибки "Cannot copy from a TensorFlowLite tensor ... to a Java object with shape [134400]".
    private val outputBuffer: Array<Array<FloatArray>>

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

    // Допуск, % по цвету последней полосы (-1 = не применимо).
    // Порядок классов: black, blue, brown, gold, green, grey, orange, purple, red, silver, white, yellow.
    private val tolerancePercent = doubleArrayOf(
        -1.0, // black
        0.25, // blue
        1.0,  // brown
        5.0,  // gold
        0.5,  // green
        0.05, // grey
        -1.0, // orange
        0.1,  // purple
        2.0,  // red
        10.0, // silver
        -1.0, // white
        -1.0  // yellow
    )

    private val confThreshold = 0.15f
    private val iouThreshold = 0.25f
    // Порог группировки полосок в один резистор: расстояние между центрами < 3.5 * средняя высота полосы.
    private val clusterDistanceFactor = 3.5f

    /** Последняя диагностическая строка для отображения на экране (HUD). */
    var lastDebugInfo: String = ""
        private set

    /** Детекции полос после NMS для отрисовки жёлтым на экране (без дублей и мусорных боксов). */
    var lastRawBands: List<Band> = emptyList()
        private set

    /** Размеры кластеров (сколько полос попало в каждый резистор) для подсказки в UI. */
    var lastClusterSizes: List<Int> = emptyList()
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
            // XNNPACK ускоряет float32-модель на CPU; NNAPI отключён, чтобы не перехватывать делегирование.
            setUseXNNPACK(true)
            setUseNNAPI(false)
        }
        interpreter = Interpreter(modelFile, options)

        // Сохраняем ссылки на входной и выходной тензоры как поля класса.
        inTensor = interpreter.getInputTensor(0)
        outTensor = interpreter.getOutputTensor(0)
        outShape = outTensor.shape().map { v -> v.toInt() }.toIntArray()

        // Определяем планировку тензора: channels-first [1, C, N] или channels-last [1, N, C].
        isChannelsFirst = outShape.size == 3 && outShape[1] < outShape[2]
        numChannels = when {
            outShape.size != 3 -> numAttrs
            isChannelsFirst -> outShape[1]
            else -> outShape[2]
        }
        numBoxes = when {
            outShape.size != 3 -> 8400
            isChannelsFirst -> outShape[2]
            else -> outShape[1]
        }

        // Выходной буфер 3D: [1, numChannels, numBoxes] — строго под форму тензора TFLite.
        outputBuffer = Array(1) { Array(numChannels) { FloatArray(numBoxes) } }

        Log.d("AiResistor", "Output tensor shape: [${outShape.contentToString()}], channelsFirst=$isChannelsFirst, numChannels=$numChannels, numBoxes=$numBoxes")

        // Проверка входного тензора модели.
        val inShape = inTensor.shape().map { v -> v.toInt() }.toIntArray()
        val inType = inTensor.dataType()
        Log.d("AiResistor", "Input tensor shape: ${inShape.contentToString()}, type: $inType")
        if (inType != org.tensorflow.lite.DataType.FLOAT32) {
            Log.w("AiResistor", "Unexpected input data type: $inType, expected FLOAT32")
        }
        if (inShape.size != 4 || inShape[0] != 1 || inShape[1] != 3 || inShape[2] != 640 || inShape[3] != 640) {
            Log.w("AiResistor", "Unexpected input shape: ${inShape.contentToString()}, expected [1,3,640,640] NCHW")
        }
    }

    private fun rect(cx: Float, cy: Float, w: Float, h: Float): RectF =
        RectF(
            max(0f, cx - w / 2),
            max(0f, cy - h / 2),
            min(1f, cx + w / 2),
            min(1f, cy + h / 2)
        )

    /**
     * NMS с подавлением вложенных и горизонтально перекрывающихся рамок.
     * 1) IoU > 0.25 — только внутри одного класса.
     * 2) IoMin > 0.45 — независимо от класса (две полосы не могут занимать одно место).
     * 3) Центры по X ближе половины меньшей ширины — оставляем более уверенный бокс.
     */
    private fun nms(bands: List<Band>): List<Band> {
        val sorted = bands.sortedByDescending { it.confidence }
        val kept = mutableListOf<Band>()
        for (b in sorted) {
            if (kept.none { shouldSuppress(it, b) }) {
                kept.add(b)
            }
        }
        return kept
    }

    private fun shouldSuppress(a: Band, b: Band): Boolean {
        val ra = a.rect
        val rb = b.rect
        val areaA = ra.width() * ra.height()
        val areaB = rb.width() * rb.height()
        val minArea = min(areaA, areaB)
        if (minArea <= 0f) return true

        val interLeft = max(ra.left, rb.left)
        val interTop = max(ra.top, rb.top)
        val interRight = min(ra.right, rb.right)
        val interBottom = min(ra.bottom, rb.bottom)
        val interW = interRight - interLeft
        val interH = interBottom - interTop
        val intersection = if (interW > 0f && interH > 0f) interW * interH else 0f
        val union = areaA + areaB - intersection

        val sameClass = a.classIndex == b.classIndex
        if (sameClass && union > 0f && intersection / union > iouThreshold) return true
        if (intersection / minArea > 0.45f) return true

        // 1D-NMS по горизонтали: полосы идут последовательно и не перекрываются по X.
        val minWidth = min(ra.width(), rb.width())
        if (minWidth > 0f && abs(ra.centerX() - rb.centerX()) < 0.5f * minWidth) {
            return true
        }
        return false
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
    fun detect(bitmap: Bitmap): List<DecodedResistor> {
        // Не оставляем данные прошлого кадра, если текущий кадр обработать не удалось.
        lastRawBands = emptyList()
        lastClusterSizes = emptyList()
        return try {
            inputBuffer.rewind()

            val scaled = Bitmap.createScaledBitmap(bitmap, inputSize, inputSize, true)
            val pixels = IntArray(inputSize * inputSize)
            scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

            // NCHW: сначала весь канал R (640*640), затем весь G, затем весь B.
            for (i in pixels.indices) {
                inputBuffer.putFloat(((pixels[i] shr 16) and 0xFF) / 255f) // канал 0: все R подряд
            }
            for (i in pixels.indices) {
                inputBuffer.putFloat(((pixels[i] shr 8) and 0xFF) / 255f)  // канал 1: все G подряд
            }
            for (i in pixels.indices) {
                inputBuffer.putFloat((pixels[i] and 0xFF) / 255f)          // канал 2: все B подряд
            }

            // Инференс через 3D массив — форма точно совпадает с тензором TFLite [1, 16, 8400].
            interpreter.run(inputBuffer, outputBuffer)

            // Парсинг всех боксов с учетом планировки тензора.
            if (outShape.size != 3 || outShape[0] != 1) {
                Log.w("AiResistor", "Unexpected output tensor rank or batch: ${outShape.contentToString()}")
                lastDebugInfo = "Shape:${outShape.contentToString()} | Ошибка: неверный ранг тензора"
                return emptyList()
            }

            if (numChannels < numAttrs) {
                Log.w("AiResistor", "Too few channels: $numChannels < $numAttrs")
                lastDebugInfo = "Shape:[${outShape.contentToString()}] | Ошибка: каналов $numChannels < $numAttrs"
                return emptyList()
            }

            val data = outputBuffer[0] // [numChannels][numBoxes]
            val bands = mutableListOf<Band>()
            var maxConfInFrame = 0f
            var rawDetections = 0

            for (boxIdx in 0 until numBoxes) {
                // ВАЖНО: bitmap уже повёрнут в MainActivity на rotationDegrees ДО ресайза в 640x640,
                // поэтому cx/cy/w/h уже в портретной ориентации. Никаких "1f - y", смены осей
                // или повторного поворота прямоугольника здесь быть не должно.
                // cx, cy, w, h — первые 4 канала.
                // channels-first [1, C, N]:  data[channel][boxIdx]
                // channels-last  [1, N, C]:  data[boxIdx][channel]
                var cx = if (isChannelsFirst) data[0][boxIdx] else data[boxIdx][0]
                var cy = if (isChannelsFirst) data[1][boxIdx] else data[boxIdx][1]
                var bw = if (isChannelsFirst) data[2][boxIdx] else data[boxIdx][2]
                var bh = if (isChannelsFirst) data[3][boxIdx] else data[boxIdx][3]

                // Нормализация всех 4 значений: если хоть одно в пикселях (>1.0),
                // делим на размер входа модели: cx/w — на ширину, cy/h — на высоту (640x640).
                if (cx > 1.0f || cy > 1.0f || bw > 1.0f || bh > 1.0f) {
                    val size = inputSize.toFloat()
                    cx /= size
                    cy /= size
                    bw /= size
                    bh /= size
                }

                // left/top/right/bottom в нормализованных координатах [0..1].
                // RectF(left, top, right, bottom) — Android принимает ПРАВУЮ и НИЖНЕЕ границы, а не размер!
                val left   = (cx - bw / 2f).coerceIn(0f, 1f)
                val top    = (cy - bh / 2f).coerceIn(0f, 1f)
                val right  = (cx + bw / 2f).coerceIn(0f, 1f)
                val bottom = (cy + bh / 2f).coerceIn(0f, 1f)

                // Жёсткий фильтр размеров одной цветовой полосы.
                // Полоса всегда узкая: широкий бокс — это ложный захват всего корпуса резистора.
                val boxW = right - left
                val boxH = bottom - top
                if (boxW < 0.008f || boxH < 0.015f) continue
                if (boxW > 0.18f || boxH > 0.35f) continue

                // Лучший класс среди 12 — каналы 4..15, индекс класса = c - 4.
                var bestClassIdx = -1
                var bestScore = 0f
                val classEnd = min(numChannels, 4 + numClasses)
                for (c in 4 until classEnd) {
                    val score = if (isChannelsFirst) data[c][boxIdx] else data[boxIdx][c]
                    if (score > bestScore) {
                        bestScore = score
                        bestClassIdx = c - 4
                    }
                }

                if (bestScore > maxConfInFrame) maxConfInFrame = bestScore
                if (bestScore >= confThreshold && bestClassIdx >= 0) {
                    rawDetections++
                    bands.add(
                        Band(
                            bestClassIdx, classNames[bestClassIdx], bestScore,
                            RectF(left, top, right, bottom), cx, cy
                        )
                    )
                }
            }

            val kept = nms(bands)
            // Жёлтые рамки показываем только по прошедшим NMS детекциям, без мусорных анкоров.
            lastRawBands = kept.toList()

            // Box0 — первая реальная детекция после NMS, а не первый анкор выходного тензора.
            val firstDetection = kept.firstOrNull()

            val clusters = cluster(kept)
            lastClusterSizes = clusters.map { it.size }

            val results = mutableListOf<DecodedResistor>()
            for (clusterBands in clusters) {
                val finalBands = normalizeBands(clusterBands)
                if (finalBands.size != 4 && finalBands.size != 5) continue
                val result = buildResistor(finalBands)
                if (result != null) results.add(result)
            }

            // Сохраняем диагностическую строку для HUD.
            val box0Text = if (firstDetection != null) {
                val r = firstDetection.rect
                "Box0:(%.2f,%.2f,%.2f,%.2f)".format(
                    Locale.US, r.left, r.top, r.right, r.bottom
                )
            } else {
                "Box0:none"
            }
            lastDebugInfo = "Shape:[${outShape.contentToString()}] | " +
                "MaxConf:${"%.2f".format(Locale.US, maxConfInFrame)} | " +
                "Raw:$rawDetections | NMS:${kept.size} | Clusters:${clusters.size} | Res:${results.size} | " +
                box0Text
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

    /**
     * Нормализует количество полос до 5:
     *  - убирает слабые ложные "blue" (корпус/блик) с уверенностью < 0.45;
     *  - если полос всё ещё больше 5, оставляет топ-5 по уверенности;
     *  - сортирует строго слева направо по X.
     */
    private fun normalizeBands(bands: List<Band>): List<Band> {
        var finalBands = bands
        if (finalBands.size > 5) {
            val withoutWeakBlue = finalBands.filterNot {
                it.className == "blue" && it.confidence < 0.45f
            }
            if (withoutWeakBlue.size in 4..5) {
                finalBands = withoutWeakBlue
            }
        }
        if (finalBands.size > 5) {
            finalBands = finalBands
                .sortedByDescending { it.confidence }
                .take(5)
        }
        return finalBands.sortedBy { it.rect.centerX() }
    }

    /** Сборка номинала из отсортированных полосок одного резистора. */
    private fun buildResistor(bands: List<Band>): DecodedResistor? {
        // Сортируем вдоль доминирующей оси. Для обычного горизонтального резистора —
        // слева направо по centerX; для вертикального — сверху вниз по centerY.
        val minX = bands.minOf { it.rect.centerX() }
        val maxX = bands.maxOf { it.rect.centerX() }
        val minY = bands.minOf { it.rect.centerY() }
        val maxY = bands.maxOf { it.rect.centerY() }
        val ordered = if (maxX - minX >= maxY - minY) {
            bands.sortedBy { it.rect.centerX() }.toMutableList()
        } else {
            bands.sortedBy { it.rect.centerY() }.toMutableList()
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
        if (size == 4) {
            // 4 полоски: цифра, цифра, множитель, допуск.
            value = (d1 * 10 + d2) * m
        } else {
            // 5 полосок: цифра, цифра, цифра, множитель, допуск.
            val d3 = digit[ordered[2].classIndex]
            if (d3 < 0) return null
            value = (d1 * 100 + d2 * 10 + d3) * m
        }

        val tolerance = tolerancePercent[ordered[size - 1].classIndex]
        val averageConfidence = ordered.map { it.confidence.toDouble() }.average().toFloat()
        val isTarget = value in 30.0..50.0
        val rect = unionRect(ordered)
        return DecodedResistor(
            rect = rect,
            bands = ordered.toList(),
            nominalText = formatNominal(value),
            colors = ordered.map { shortNames[it.classIndex] },
            colorNames = ordered.map { it.className },
            tolerancePercent = tolerance,
            averageConfidence = averageConfidence,
            ohms = value,
            isTarget = isTarget
        )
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
            ohms >= 1e6 -> String.format(Locale.US, "%.2f МОм", ohms / 1e6)
            ohms >= 1e3 -> String.format(Locale.US, "%.2f кОм", ohms / 1e3)
            else -> String.format(Locale.US, "%.2f Ом", ohms)
        }
    }

    fun close() {
        interpreter.close()
    }
}
