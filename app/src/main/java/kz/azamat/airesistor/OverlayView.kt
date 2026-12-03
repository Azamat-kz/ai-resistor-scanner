package kz.azamat.airesistor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Наложение поверх камеры: рамки вокруг найденных резисторов и подписи nominal + цвета полосок.
 *
 * Ярко-зелёная рамка — номинал в целевом диапазоне 32..48 Ом,
 * голубая — все остальные.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var results: List<ResistorResult> = emptyList()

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
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        setShadowLayer(4f, 2f, 2f, Color.BLACK) // читаемость поверх любого фона
    }

    fun setResults(list: List<ResistorResult>?) {
        results = list ?: emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return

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
                canvas.drawText(label, left, maxOf(top - 8f, 14f), textPaint)
            } catch (e: Exception) {
                // Пропускаем битый элемент, не падаем целиком
            }
        }
    }
}
