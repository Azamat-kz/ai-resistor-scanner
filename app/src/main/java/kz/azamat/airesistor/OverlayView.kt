package kz.azamat.airesistor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.withTranslation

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
    private val rawBandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.YELLOW // жёлтый для сырой детекции полосы
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        setShadowLayer(4f, 2f, 2f, Color.BLACK) // читаемость поверх любого фона
    }

    /** Плашка диагностики вверху экрана. */
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 0, 0, 0) // чёрная полупрозрачная
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        setShadowLayer(2f, 1f, 1f, Color.BLACK)
    }

    fun setResults(list: List<ResistorResult>?, debug: String?, raw: List<Band>?) {
        results = list ?: emptyList()
        rawBands = raw ?: emptyList()
        debugInfo = debug ?: ""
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
        if (w == 0f || h == 0f) return

        // === ВСЕГДА рисуем диагностическую плашку вверху экрана (многострочный вывод) ===
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
        }
        val fullText = "AiResistor | $debugInfo | FPS:$fps"
        val textWidth = (w - 40f).coerceAtLeast(100f)
        val staticLayout = StaticLayout.Builder.obtain(
            fullText, 0, fullText.length, textPaint, textWidth.toInt()
        ).setAlignment(Layout.Alignment.ALIGN_NORMAL).build()

        val bgPaint = Paint().apply { color = Color.argb(210, 0, 0, 0) }
        canvas.drawRect(10f, 85f, w - 10f, 95f + staticLayout.height + 16f, bgPaint)
        canvas.withTranslation(20f, 93f) {
            staticLayout.draw(this)
        }

        // === Рисуем сырые полосы жёлтыми тонкими рамками (отладка нейросети) ===
        for (band in rawBands) {
            try {
                val rect = band.rect
                val left = (rect.left.coerceIn(0f, 1f)) * w
                val top = (rect.top.coerceIn(0f, 1f)) * h
                val right = (rect.right.coerceIn(0f, 1f)) * w
                val bottom = (rect.bottom.coerceIn(0f, 1f)) * h
                if (right <= left || bottom <= top) continue
                canvas.drawRect(left, top, right, bottom, rawBandPaint)
                canvas.drawText(band.className, left, maxOf(top - 6f, 14f + hudHeight), textPaint)
            } catch (e: Exception) {
                // Пропускаем битый элемент
            }
        }

        // === Рисуем итоговые рамки резисторов ===
        for (res in results) {
            try {
                val rect = res.rect ?: continue
                // Валидация координат — отсекаем значения вне [0..1]
                val left = (rect.left.coerceIn(0f, 1f)) * w
                val top = (rect.top.coerceIn(0f, 1f)) * h
                val right = (rect.right.coerceIn(0f, 1f)) * w
                val bottom = (rect.bottom.coerceIn(0f, 1f)) * h
                if (right <= left || bottom <= top) continue

                val paint = if (res.isTarget) targetPaint else otherPaint
                canvas.drawRect(left, top, right, bottom, paint)

                val label = "${res.nominalText} [${res.colors.joinToString("")}]" +
                    (if (res.isTarget) " ЦЕЛЬ" else "")
                canvas.drawText(label, left, maxOf(top - 8f, 14f + hudHeight), textPaint)
            } catch (e: Exception) {
                // Пропускаем битый элемент, не падаем целиком
            }
        }
    }
}
