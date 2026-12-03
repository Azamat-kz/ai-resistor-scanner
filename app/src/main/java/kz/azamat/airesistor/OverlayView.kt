package kz.azamat.airesistor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.withTranslation
import java.util.Locale

/**
 * Наложение поверх камеры: рамки вокруг найденных резисторов и подписи nominal + цвета полосок.
 *
 * Ярко-зелёная рамка — номинал в целевом диапазоне 32..48 Ом,
 * голубая — все остальные.
 * Жёлтая тонкая рамка — сырая детекция цветной полосы нейросетью (для отладки).
 *
 * В верхней части экрана всегда рисуется техническая плашка (HUD) с формой тензора,
 * max confidence, количеством боксов и FPS — для отладки работы нейросети на устройстве.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var results: List<ResistorResult> = emptyList()
    private var rawBands: List<Band> = emptyList()
    private var debugInfo: String = ""
    private var fps: String = ""
    private var clusterSizes: List<Int> = emptyList()
    private var frozen: Boolean = false
    // Размеры кадра после поворота (до ресайза в модель), для корректного перевода
    // нормализованных координат 0..1 в пиксели экрана с учётом FILL_CENTER.
    private var imageWidth: Int = 640
    private var imageHeight: Int = 640

    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN // ярко-зелёный для целевого диапазона
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val otherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN // голубой для остальных
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    // Цвета классов в порядке модели: black, blue, brown, gold, green, grey,
    // orange, purple, red, silver, white, yellow.
    private val classColors = intArrayOf(
        Color.rgb(70, 70, 70),       // black
        Color.BLUE,                  // blue
        Color.rgb(139, 69, 19),      // brown
        Color.rgb(255, 215, 0),      // gold
        Color.GREEN,                 // green
        Color.GRAY,                  // grey
        Color.rgb(255, 140, 0),      // orange
        Color.rgb(160, 32, 240),     // purple
        Color.RED,                   // red
        Color.rgb(192, 192, 192),    // silver
        Color.WHITE,                 // white
        Color.YELLOW                 // yellow
    )
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        setShadowLayer(4f, 2f, 2f, Color.BLACK) // читаемость поверх любого фона
    }

    /** Плашка диагностики вверху экрана. */
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 0, 0, 0) // чёрная полупрозрачная
    }
    private val hudTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        setShadowLayer(2f, 1f, 1f, Color.BLACK)
    }
    // Кэш многострочной плашки: пересобираем только при изменении текста или ширины.
    private var hudLayout: StaticLayout? = null
    private var hudLayoutKey: String = ""

    /** Крупная карточка распознанного номинала внизу экрана. */
    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 0, 0, 0)
    }
    private val cardNominalPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 60f
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(6f, 2f, 2f, Color.BLACK)
    }
    private val cardColorsPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 235, 120)
        textSize = 30f
        typeface = Typeface.DEFAULT
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
    }
    private val cardHintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(4f, 1f, 1f, Color.BLACK)
    }
    private val cardHintSmallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(220, 220, 220)
        textSize = 24f
        typeface = Typeface.DEFAULT
        setShadowLayer(3f, 1f, 1f, Color.BLACK)
    }

    fun setFrozen(value: Boolean) {
        frozen = value
        invalidate()
    }

    fun clear() {
        results = emptyList()
        rawBands = emptyList()
        clusterSizes = emptyList()
        debugInfo = ""
        frozen = false
        invalidate()
    }

    fun setResults(
        list: List<ResistorResult>?,
        debug: String?,
        raw: List<Band>?,
        imageWidth: Int,
        imageHeight: Int,
        clusterSizes: List<Int> = emptyList()
    ) {
        results = list ?: emptyList()
        rawBands = raw ?: emptyList()
        debugInfo = debug ?: ""
        this.clusterSizes = clusterSizes
        this.imageWidth = imageWidth.coerceAtLeast(1)
        this.imageHeight = imageHeight.coerceAtLeast(1)
        invalidate()
    }

    fun setFps(fpsText: String) {
        fps = fpsText
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f || imageWidth == 0 || imageHeight == 0) return

        // === ВСЕГДА рисуем диагностическую плашку вверху экрана (многострочный вывод) ===
        val fullText = "AiResistor | FPS:$fps | $debugInfo"
        val textWidth = (w - 40f).coerceAtLeast(100f).toInt()
        val layoutKey = "$textWidth|$fullText"
        if (hudLayout == null || hudLayoutKey != layoutKey) {
            hudLayout = StaticLayout.Builder.obtain(
                fullText, 0, fullText.length, hudTextPaint, textWidth
            ).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()
            hudLayoutKey = layoutKey
        }
        val staticLayout = hudLayout ?: return

        canvas.drawRect(10f, 85f, w - 10f, 95f + staticLayout.height + 16f, hudPaint)
        canvas.withTranslation(20f, 93f) {
            staticLayout.draw(this)
        }

        // === Перевод нормализованных координат 0..1 в пиксели экрана с учётом
        //     PreviewView scaleType=fillCenter (FILL_CENTER) ===
        val scale = maxOf(w / imageWidth.toFloat(), h / imageHeight.toFloat())
        val scaledW = imageWidth.toFloat() * scale
        val scaledH = imageHeight.toFloat() * scale
        val offsetX = (w - scaledW) / 2f
        val offsetY = (h - scaledH) / 2f

        fun toScreenLeft(v: Float) = v * imageWidth.toFloat() * scale + offsetX
        fun toScreenTop(v: Float) = v * imageHeight.toFloat() * scale + offsetY
        fun toScreenRight(v: Float) = v * imageWidth.toFloat() * scale + offsetX
        fun toScreenBottom(v: Float) = v * imageHeight.toFloat() * scale + offsetY

        // === Рисуем сырые полосы жёлтыми тонкими рамками (отладка нейросети) ===
        for (band in rawBands) {
            try {
                val rect = band.rect
                val screenLeft = toScreenLeft(rect.left.coerceIn(0f, 1f))
                val screenTop = toScreenTop(rect.top.coerceIn(0f, 1f))
                val screenRight = toScreenRight(rect.right.coerceIn(0f, 1f))
                val screenBottom = toScreenBottom(rect.bottom.coerceIn(0f, 1f))
                if (screenRight <= screenLeft || screenBottom <= screenTop) continue
                bandPaint.color = classColors.getOrElse(band.classIndex) { Color.YELLOW }
                canvas.drawRect(screenLeft, screenTop, screenRight, screenBottom, bandPaint)
                canvas.drawText(band.className, screenLeft, maxOf(screenTop - 6f, 14f), textPaint)
            } catch (e: Exception) {
                // Пропускаем битый элемент
            }
        }

        // === Рисуем итоговые рамки резисторов ===
        for (res in results) {
            try {
                val rect = res.rect
                // Валидация координат — отсекаем значения вне [0..1]
                val screenLeft = toScreenLeft(rect.left.coerceIn(0f, 1f))
                val screenTop = toScreenTop(rect.top.coerceIn(0f, 1f))
                val screenRight = toScreenRight(rect.right.coerceIn(0f, 1f))
                val screenBottom = toScreenBottom(rect.bottom.coerceIn(0f, 1f))
                if (screenRight <= screenLeft || screenBottom <= screenTop) continue

                val paint = if (res.isTarget) targetPaint else otherPaint
                canvas.drawRect(screenLeft, screenTop, screenRight, screenBottom, paint)

                val label = "${res.nominalText} [${res.colors.joinToString("")}]" +
                    (if (res.isTarget) " ЦЕЛЬ" else "")
                canvas.drawText(label, screenLeft, maxOf(screenTop - 8f, 24f), textPaint)
            } catch (e: Exception) {
                // Пропускаем битый элемент, не падаем целиком
            }
        }

        // === Крупная карточка с номиналом и цветами полос ===
        drawReadoutCard(canvas, w, h)
    }

    /**
     * Крупно показывает распознанный номинал и порядок цветов.
     * Если полос меньше 4, подсказывает, сколько полос найдено.
     */
    private fun drawReadoutCard(canvas: Canvas, w: Float, h: Float) {
        val result = results.firstOrNull()
        val largestCluster = clusterSizes.maxOrNull() ?: 0
        if (result == null && largestCluster == 0 && !frozen) return

        val margin = 24f
        val left = margin
        val right = w - margin
        val innerPadding = 28f
        val cardBottom = h - 410f
        if (cardBottom < 200f) return
        val maxTextWidth = right - left - innerPadding * 2

        if (result != null) {
            val cardHeight = if (frozen) 240f else 210f
            val cardTop = cardBottom - cardHeight
            if (cardTop < 140f) return
            canvas.drawRoundRect(left, cardTop, right, cardBottom, 24f, 24f, cardBgPaint)

            val toleranceText = if (result.tolerancePercent >= 0.0) {
                " ±" + formatTolerance(result.tolerancePercent) + "%"
            } else {
                ""
            }
            val title = result.nominalText + toleranceText
            cardNominalPaint.textSize = 60f
            while (cardNominalPaint.measureText(title) > maxTextWidth &&
                cardNominalPaint.textSize > 30f
            ) {
                cardNominalPaint.textSize -= 2f
            }
            canvas.drawText(title, left + innerPadding, cardTop + 82f, cardNominalPaint)

            val colorsLine = "Полосы: " + result.colorNames.joinToString(" → ")
            cardColorsPaint.textSize = 30f
            while (cardColorsPaint.measureText(colorsLine) > maxTextWidth &&
                cardColorsPaint.textSize > 18f
            ) {
                cardColorsPaint.textSize -= 1f
            }
            canvas.drawText(colorsLine, left + innerPadding, cardTop + 150f, cardColorsPaint)

            if (frozen) {
                cardHintSmallPaint.textSize = 24f
                canvas.drawText(
                    context.getString(R.string.frozen_hint),
                    left + innerPadding, cardTop + 200f, cardHintSmallPaint
                )
            }
        } else {
            val cardHeight = if (frozen) 170f else 150f
            val cardTop = cardBottom - cardHeight
            if (cardTop < 140f) return
            canvas.drawRoundRect(left, cardTop, right, cardBottom, 24f, 24f, cardBgPaint)

            val title = when {
                largestCluster > 0 -> "Полос: $largestCluster (нужно 4 или 5)"
                frozen -> "Кадр заморожен"
                else -> return
            }
            cardHintPaint.textSize = 38f
            while (cardHintPaint.measureText(title) > maxTextWidth &&
                cardHintPaint.textSize > 22f
            ) {
                cardHintPaint.textSize -= 1f
            }
            canvas.drawText(title, left + innerPadding, cardTop + 64f, cardHintPaint)

            if (frozen) {
                cardHintSmallPaint.textSize = 23f
                canvas.drawText(
                    context.getString(R.string.frozen_hint),
                    left + innerPadding, cardTop + 118f, cardHintSmallPaint
                )
            } else {
                cardColorsPaint.textSize = 28f
                canvas.drawText(
                    "Наведите камеру ровно на резистор",
                    left + innerPadding, cardTop + 112f, cardColorsPaint
                )
            }
        }
    }

    private fun formatTolerance(value: Double): String {
        return when {
            value % 1.0 == 0.0 -> String.format(Locale.US, "%.0f", value)
            (value * 10.0) % 1.0 == 0.0 -> String.format(Locale.US, "%.1f", value)
            else -> String.format(Locale.US, "%.2f", value)
        }
    }
}
