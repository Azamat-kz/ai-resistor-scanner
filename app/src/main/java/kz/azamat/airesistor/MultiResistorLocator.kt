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

        val n = pixels.size
        Arrays.fill(histogram, 0)
        for (i in 0 until n) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            gray[i] = lum
            histogram[(lum * 255f).toInt().coerceIn(0, 255)]++
        }

        // Оцениваем светлоту фона по верхним 15% ярких пикселей.
        var brightCount = 0
        val brightTarget = max(1, (n * 0.15f).toInt())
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

        for (i in 0 until n) {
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

        // Резкость: средний градиент яркости по соседним пикселям.
        var gradientSum = 0f
        var gradientCount = 0
        for (y in 0 until gridH) {
            val row = y * gridW
            for (x in 0 until gridW) {
                val i = row + x
                if (x + 1 < gridW) {
                    gradientSum += abs(gray[i + 1] - gray[i])
                    gradientCount++
                }
                if (y + 1 < gridH) {
                    gradientSum += abs(gray[i + gridW] - gray[i])
                    gradientCount++
                }
            }
        }
        val sharpness = if (gradientCount == 0) 0f else gradientSum / gradientCount

        // Закрываем разрывы от белых/серебряных полос, чтобы корпус был одной компонентой.
        Arrays.fill(dilated, false)
        val radius = 3
        for (y in 0 until gridH) {
            val row = y * gridW
            for (x in 0 until gridW) {
                if (!mask[row + x]) continue
                val y0 = max(0, y - radius)
                val y1 = min(gridH - 1, y + radius)
                val x0 = max(0, x - radius)
                val x1 = min(gridW - 1, x + radius)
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
        for (start in 0 until n) {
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

                val y0 = max(0, y - 1)
                val y1 = min(gridH - 1, y + 1)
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
            if (w < 0.08f || w > 0.85f || h < 0.045f || h > 0.35f) continue
            if (left < 0.02f || top < 0.02f || right > 0.98f || bottom > 0.98f) continue
            val bboxArea = ((tMaxX - tMinX + 1) * (tMaxY - tMinY + 1)).toFloat()
            if (bboxArea <= 0f || trimmedCount / bboxArea < 0.30f) continue

            found.add(RectF(left, top, right, bottom))
        }

        // Стабильная нумерация: сверху вниз.
        found.sortBy { it.top }
        return LocatorResult(found, sharpness)
    }
}
