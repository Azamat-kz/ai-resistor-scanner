package kz.azamat.airesistor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Результат быстрого поиска корпусов резисторов на кадре. */
data class LocatorResult(
    val rects: List<RectF>,
    val sharpness: Float
)

/** Один резистор на замороженном кадре: рамка, полосы и распознанный номинал. */
data class ResistorMeasurement(
    val index: Int,
    val rect: RectF,
    val bands: List<Band>,
    val bandCount: Int,
    val result: ResistorResult?
)

/**
 * Быстрый детектор корпусов резисторов по цвету на светлом фоне.
 * Работает на уменьшенной сетке 160x213, чтобы уложиться примерно в 10 мс.
 */
class MultiResistorLocator {

    private val gridW = 160
    private val gridH = 213
    // Рабочая зона по вертикали: игнорируем верхние 15% и нижние 18% кадра.
    private val roiTop = (gridH * 0.15f).toInt()
    private val roiBottom = (gridH * 0.82f).toInt()
    private val maxResistorHeight = 0.20f
    private val gridBitmap = Bitmap.createBitmap(gridW, gridH, Bitmap.Config.ARGB_8888)
    private val gridCanvas = Canvas(gridBitmap)
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val gridRect = Rect(0, 0, gridW, gridH)

    private val pixels = IntArray(gridW * gridH)
    private val gray = FloatArray(gridW * gridH)
    private val histogram = IntArray(256)
    private val mask = BooleanArray(gridW * gridH)
    private val dilated = BooleanArray(gridW * gridH)
    private val visited = BooleanArray(gridW * gridH)
    private val queue = IntArray(gridW * gridH)
    private val colHeight = IntArray(gridW)

    fun locate(bitmap: Bitmap): LocatorResult {
        gridCanvas.drawBitmap(bitmap, null, gridRect, gridPaint)
        gridBitmap.getPixels(pixels, 0, gridW, 0, 0, gridW, gridH)

        Arrays.fill(histogram, 0)
        var roiPixels = 0
        for (y in roiTop..roiBottom) {
            val row = y * gridW
            for (x in 0 until gridW) {
                val i = row + x
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
                gray[i] = lum
                histogram[(lum * 255f).toInt().coerceIn(0, 255)]++
                roiPixels++
            }
        }

        // Оцениваем светлоту фона по верхним 15% ярких пикселей внутри ROI.
        var brightCount = 0
        val brightTarget = max(1, (roiPixels * 0.15f).toInt())
        var backgroundLum = 0f
        for (bin in 255 downTo 0) {
            brightCount += histogram[bin]
            if (brightCount >= brightTarget) {
                backgroundLum = bin / 255f
                break
            }
        }
        // Тёмный кадр (камера закрыта/нет листа) не должен давать ложные корпуса.
        if (backgroundLum < 0.30f) {
            return LocatorResult(emptyList(), 0f)
        }

        Arrays.fill(mask, false)
        for (y in roiTop..roiBottom) {
            val row = y * gridW
            for (x in 0 until gridW) {
                val i = row + x
                val p = pixels[i]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val v = maxC / 255f
                val s = if (maxC == 0) 0f else (maxC - minC).toFloat() / maxC

                // В маску корпуса попадают только насыщенные цветные пиксели.
                // Серые проволоки, тени и бумага имеют S < 0.12 и отсекаются.
                mask[i] = s > 0.18f && v in 0.12f..0.95f
            }
        }

        // Резкость: средний градиент яркости по соседним пикселям внутри ROI.
        var gradientSum = 0f
        var gradientCount = 0
        for (y in roiTop..roiBottom) {
            val row = y * gridW
            for (x in 0 until gridW) {
                val i = row + x
                if (x + 1 < gridW) {
                    gradientSum += abs(gray[i + 1] - gray[i])
                    gradientCount++
                }
                if (y < roiBottom) {
                    gradientSum += abs(gray[i + gridW] - gray[i])
                    gradientCount++
                }
            }
        }
        val sharpness = if (gradientCount == 0) 0f else gradientSum / gradientCount

        // Закрываем разрывы от белых/серебряных полос по горизонтали,
        // но почти не расширяемся по вертикали, чтобы не склеивать соседние резисторы.
        Arrays.fill(dilated, false)
        val radiusX = 3
        val radiusY = 1
        for (y in roiTop..roiBottom) {
            val row = y * gridW
            for (x in 0 until gridW) {
                if (!mask[row + x]) continue
                val y0 = max(roiTop, y - radiusY)
                val y1 = min(roiBottom, y + radiusY)
                val x0 = max(0, x - radiusX)
                val x1 = min(gridW - 1, x + radiusX)
                for (yy in y0..y1) {
                    val dstRow = yy * gridW
                    for (xx in x0..x1) {
                        dilated[dstRow + xx] = true
                    }
                }
            }
        }

        Arrays.fill(visited, false)
        val found = mutableListOf<RectF>()
        val roiStart = roiTop * gridW
        val roiEnd = (roiBottom + 1) * gridW
        for (start in roiStart until roiEnd) {
            if (!dilated[start] || visited[start]) continue

            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            var minX = gridW
            var maxX = -1
            var minY = gridH
            var maxY = -1
            var count = 0

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % gridW
                val y = idx / gridW
                count++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                val y0 = max(roiTop, y - 1)
                val y1 = min(roiBottom, y + 1)
                val x0 = max(0, x - 1)
                val x1 = min(gridW - 1, x + 1)
                for (yy in y0..y1) {
                    val row = yy * gridW
                    for (xx in x0..x1) {
                        val ni = row + xx
                        if (dilated[ni] && !visited[ni]) {
                            visited[ni] = true
                            queue[tail++] = ni
                        }
                    }
                }
            }

            if (count < 20) continue

            // Core Body Trimming: считаем высоту каждого столбца компоненты.
            // Тонкие провода и тени дают низкие столбцы и отрезаются, остаётся тело с полосами.
            Arrays.fill(colHeight, 0)
            for (q in 0 until tail) {
                colHeight[queue[q] % gridW]++
            }
            var maxColHeight = 0
            for (x in minX..maxX) {
                if (colHeight[x] > maxColHeight) maxColHeight = colHeight[x]
            }
            if (maxColHeight <= 0) continue
            val minColumnHeight = max(1, (maxColHeight * 0.40f).toInt())

            var tMinX = gridW
            var tMaxX = -1
            var tMinY = gridH
            var tMaxY = -1
            var trimmedCount = 0
            for (q in 0 until tail) {
                val idx = queue[q]
                val x = idx % gridW
                if (colHeight[x] < minColumnHeight) continue
                val y = idx / gridW
                trimmedCount++
                if (x < tMinX) tMinX = x
                if (x > tMaxX) tMaxX = x
                if (y < tMinY) tMinY = y
                if (y > tMaxY) tMaxY = y
            }
            if (tMaxX < tMinX || trimmedCount < 40) continue

            val left = tMinX.toFloat() / gridW
            val top = tMinY.toFloat() / gridH
            val right = (tMaxX + 1).toFloat() / gridW
            val bottom = (tMaxY + 1).toFloat() / gridH
            val w = right - left
            val h = bottom - top

            // Геометрия корпуса резистора; отсекаем шум, лист и рамку экрана.
            if (w < 0.08f || w > 0.85f || h < 0.045f || h > maxResistorHeight) continue
            if (left < 0.02f || top < 0.02f || right > 0.98f || bottom > 0.98f) continue
            val bboxArea = ((tMaxX - tMinX + 1) * (tMaxY - tMinY + 1)).toFloat()
            if (bboxArea <= 0f || trimmedCount / bboxArea < 0.30f) continue

            found.add(RectF(left, top, right, bottom))
        }

        // Склеиваем только фрагменты одного горизонтального резистора, разорванные полосой.
        val merged = mergeFragments(found)
            .filter {
                it.height() in 0.045f..maxResistorHeight &&
                    it.width() in 0.08f..0.85f
            }
            // Стабильная нумерация: сверху вниз.
            .sortedBy { it.top }
        return LocatorResult(merged, sharpness)
    }

    /**
     * Разрешает объединять фрагменты только если они лежат на одной горизонтали,
     * почти не имеют зазора и вместе не превышают максимальную высоту резистора.
     */
    private fun mergeFragments(source: List<RectF>): List<RectF> {
        val list = source.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            var i = 0
            while (i < list.size) {
                var j = i + 1
                var mergedHere = false
                while (j < list.size) {
                    val a = list[i]
                    val b = list[j]
                    val mergedTop = min(a.top, b.top)
                    val mergedBottom = max(a.bottom, b.bottom)
                    val mergedLeft = min(a.left, b.left)
                    val mergedRight = max(a.right, b.right)
                    val mergedHeight = mergedBottom - mergedTop
                    val mergedWidth = mergedRight - mergedLeft
                    val centerYDiff = abs(a.centerY() - b.centerY())
                    val gap = when {
                        a.right < b.left -> b.left - a.right
                        b.right < a.left -> a.left - b.right
                        else -> 0f
                    }

                    if (centerYDiff < 0.04f &&
                        gap <= 0.035f &&
                        mergedHeight <= maxResistorHeight &&
                        mergedWidth <= 0.85f
                    ) {
                        list[i] = RectF(mergedLeft, mergedTop, mergedRight, mergedBottom)
                        list.removeAt(j)
                        changed = true
                        mergedHere = true
                        break
                    }
                    j++
                }
                if (!mergedHere) i++
            }
        }
        return list
    }
}
