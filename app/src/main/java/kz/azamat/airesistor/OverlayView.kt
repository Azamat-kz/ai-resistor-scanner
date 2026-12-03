package kz.azamat.airesistor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Двухэтапный overlay:
 *  - Этап 1: рамки всех найденных корпусов и счётчик "Найдено резисторов: N".
 *  - Этап 2: рамки резисторов, цветные рамки полос и плашки с номиналами.
 */
class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var stage = 1
    private var liveRects: List<RectF> = emptyList()
    private var measurements: List<ResistorMeasurement> = emptyList()
    private var processing = false
    private var debugInfo: String = ""
    private var fps: String = ""
    private var imageWidth: Int = 640
    private var imageHeight: Int = 640

    private val liveFramePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 255, 180)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.GREEN
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val otherPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val noResultPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 180, 0)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }

    // Порядок классов модели: black, blue, brown, gold, green, grey,
    // orange, purple, red, silver, white, yellow.
    private val classColors = intArrayOf(
        Color.rgb(90, 90, 90),
        Color.BLUE,
        Color.rgb(139, 69, 19),
        Color.rgb(255, 215, 0),
        Color.GREEN,
        Color.GRAY,
        Color.rgb(255, 140, 0),
        Color.rgb(160, 32, 240),
        Color.RED,
        Color.rgb(192, 192, 192),
        Color.WHITE,
        Color.YELLOW
    )

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(4f, 2f, 2f, Color.BLACK)
    }
    private val hudBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 0, 0, 0)
    }
    private val hudTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 18f
    }

    private val bannerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 0, 0, 0)
    }
    private val bannerTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 40f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bannerSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(220, 220, 220)
        textSize = 25f
    }
    private val plateBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 0, 0, 0)
    }
    private val plateTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 29f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val plateColorsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 235, 120)
        textSize = 20f
    }
    private val summaryTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val summaryLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 25f
    }
    private val summaryHintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(210, 210, 210)
        textSize = 20f
    }

    fun setFps(fpsText: String) {
        fps = fpsText
        invalidate()
    }

    fun setDebugInfo(text: String) {
        debugInfo = text
        invalidate()
    }

    fun setLiveDetections(rects: List<RectF>, imageWidth: Int, imageHeight: Int) {
        stage = 1
        liveRects = rects
        measurements = emptyList()
        processing = false
        this.imageWidth = imageWidth.coerceAtLeast(1)
        this.imageHeight = imageHeight.coerceAtLeast(1)
        invalidate()
    }

    fun setFrozenProcessing(rects: List<RectF>, imageWidth: Int, imageHeight: Int) {
        stage = 2
        liveRects = rects
        measurements = emptyList()
        processing = true
        this.imageWidth = imageWidth.coerceAtLeast(1)
        this.imageHeight = imageHeight.coerceAtLeast(1)
        invalidate()
    }

    fun setFrozenMeasurements(
        list: List<ResistorMeasurement>,
        imageWidth: Int,
        imageHeight: Int
    ) {
        stage = 2
        measurements = list
        liveRects = emptyList()
        processing = false
        this.imageWidth = imageWidth.coerceAtLeast(1)
        this.imageHeight = imageHeight.coerceAtLeast(1)
        invalidate()
    }

    fun clear() {
        stage = 1
        liveRects = emptyList()
        measurements = emptyList()
        processing = false
        debugInfo = ""
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || imageWidth <= 0 || imageHeight <= 0) return

        drawHud(canvas, w)

        val scale = maxOf(w / imageWidth.toFloat(), h / imageHeight.toFloat())
        val offsetX = (w - imageWidth * scale) / 2f
        val offsetY = (h - imageHeight * scale) / 2f

        fun sx(v: Float) = v.coerceIn(0f, 1f) * imageWidth * scale + offsetX
        fun sy(v: Float) = v.coerceIn(0f, 1f) * imageHeight * scale + offsetY
        fun screenRect(r: RectF) = RectF(sx(r.left), sy(r.top), sx(r.right), sy(r.bottom))

        if (stage == 1) {
            drawStageOne(canvas, w, h, ::screenRect)
        } else {
            drawStageTwo(canvas, w, h, ::screenRect)
        }
    }

    private fun drawHud(canvas: Canvas, w: Float) {
        if (fps.isEmpty() && debugInfo.isEmpty()) return
        hudTextPaint.textSize = 18f
        val text = if (debugInfo.isEmpty()) "FPS:$fps" else "FPS:$fps | $debugInfo"
        canvas.drawRect(0f, 0f, w, 40f, hudBgPaint)
        canvas.drawText(text, 10f, 27f, hudTextPaint)
    }

    private fun drawStageOne(canvas: Canvas, w: Float, h: Float, screenRect: (RectF) -> RectF) {
        for ((i, rect) in liveRects.withIndex()) {
            val r = screenRect(rect)
            if (r.right <= r.left || r.bottom <= r.top) continue
            canvas.drawRect(r, liveFramePaint)
            canvas.drawText("#${i + 1}", r.left, max(r.top - 8f, 58f), labelPaint)
        }

        val cardBottom = h - 410f
        if (cardBottom < 200f) return
        val cardTop = cardBottom - 112f
        canvas.drawRoundRect(24f, cardTop, w - 24f, cardBottom, 24f, 24f, bannerBgPaint)

        val count = liveRects.size
        val title = if (count > 0) {
            "Найдено резисторов: $count"
        } else {
            "Резисторы не найдены"
        }
        bannerTitlePaint.textSize = 40f
        fitText(bannerTitlePaint, title, w - 80f, 24f)
        canvas.drawText(title, 48f, cardTop + 52f, bannerTitlePaint)
        val sub = if (count > 0) {
            "удерживайте ровно для замера"
        } else {
            "наведите камеру на светлый фон"
        }
        bannerSubPaint.textSize = 25f
        fitText(bannerSubPaint, sub, w - 80f, 18f)
        canvas.drawText(sub, 48f, cardTop + 90f, bannerSubPaint)
    }

    private fun drawStageTwo(canvas: Canvas, w: Float, h: Float, screenRect: (RectF) -> RectF) {
        if (processing) {
            for ((i, rect) in liveRects.withIndex()) {
                val r = screenRect(rect)
                canvas.drawRect(r, liveFramePaint)
                canvas.drawText("#${i + 1}", r.left, max(r.top - 8f, 58f), labelPaint)
            }
            drawBanner(canvas, w, h, "Распознавание номиналов...", "пожалуйста, подождите")
            return
        }

        for (measurement in measurements) {
            val frame = screenRect(measurement.rect)
            if (frame.right <= frame.left || frame.bottom <= frame.top) continue

            val framePaint = when {
                measurement.result == null -> noResultPaint
                measurement.result.isTarget -> targetPaint
                else -> otherPaint
            }
            canvas.drawRect(frame, framePaint)

            for (band in measurement.bands) {
                val br = screenRect(band.rect)
                if (br.right <= br.left || br.bottom <= br.top) continue
                bandPaint.color = classColors.getOrElse(band.classIndex) { Color.YELLOW }
                canvas.drawRect(br, bandPaint)
            }

            drawMeasurementPlate(canvas, w, h, measurement, frame)
        }

        drawSummaryCard(canvas, w, h)
    }

    private fun drawMeasurementPlate(
        canvas: Canvas,
        w: Float,
        h: Float,
        measurement: ResistorMeasurement,
        frame: RectF
    ) {
        val result = measurement.result
        val title = if (result != null) {
            "#${measurement.index}: ${result.nominalText}${toleranceSuffix(result)}"
        } else {
            "#${measurement.index}: полос ${measurement.bandCount} — переснять"
        }
        val colorsLine = if (result != null) result.colorNames.joinToString("-") else ""

        plateTitlePaint.textSize = 29f
        fitText(plateTitlePaint, title, w - 120f, 18f)
        plateColorsPaint.textSize = 20f
        if (colorsLine.isNotEmpty()) {
            fitText(plateColorsPaint, colorsLine, w - 120f, 14f)
        }

        val textWidth = max(
            plateTitlePaint.measureText(title),
            if (colorsLine.isEmpty()) 0f else plateColorsPaint.measureText(colorsLine)
        )
        val plateW = textWidth + 24f
        val plateH = if (colorsLine.isEmpty()) 52f else 78f
        var plateLeft = frame.left
        if (plateLeft + plateW > w - 12f) plateLeft = w - 12f - plateW
        if (plateLeft < 12f) plateLeft = 12f

        var plateTop = frame.top - plateH - 8f
        if (plateTop < 48f) plateTop = frame.bottom + 8f
        val summaryTop = (h - 410f) - 260f
        if (plateTop + plateH > summaryTop) plateTop = summaryTop - plateH
        if (plateTop < 48f) return

        canvas.drawRoundRect(
            plateLeft, plateTop, plateLeft + plateW, plateTop + plateH,
            14f, 14f, plateBgPaint
        )
        canvas.drawText(title, plateLeft + 12f, plateTop + 30f, plateTitlePaint)
        if (colorsLine.isNotEmpty()) {
            canvas.drawText(colorsLine, plateLeft + 12f, plateTop + 60f, plateColorsPaint)
        }
    }

    private fun drawSummaryCard(canvas: Canvas, w: Float, h: Float) {
        val cardBottom = h - 410f
        if (cardBottom < 200f) return

        val lines = if (measurements.isEmpty()) {
            listOf("Резисторы не найдены")
        } else {
            measurements.map { m ->
                val result = m.result
                if (result != null) {
                    "#${m.index}: ${result.nominalText}${toleranceSuffix(result)}"
                } else {
                    "#${m.index}: полос ${m.bandCount} — переснять"
                }
            }
        }
        val lineHeight = 32f
        val cardHeight = 52f + lines.size * lineHeight + 34f
        val cardTop = cardBottom - cardHeight
        if (cardTop < 120f) return

        canvas.drawRoundRect(24f, cardTop, w - 24f, cardBottom, 24f, 24f, bannerBgPaint)
        summaryTitlePaint.textSize = 30f
        fitText(summaryTitlePaint, "Результаты замера", w - 80f, 20f)
        canvas.drawText("Результаты замера", 48f, cardTop + 36f, summaryTitlePaint)

        summaryLinePaint.textSize = 25f
        var y = cardTop + 70f
        for (line in lines) {
            fitText(summaryLinePaint, line, w - 96f, 16f)
            canvas.drawText(line, 48f, y, summaryLinePaint)
            y += lineHeight
        }

        summaryHintPaint.textSize = 20f
        canvas.drawText(
            "Нажмите на экран или кнопку для следующего замера",
            48f, cardBottom - 14f, summaryHintPaint
        )
    }

    private fun drawBanner(canvas: Canvas, w: Float, h: Float, title: String, sub: String) {
        val cardBottom = h - 410f
        if (cardBottom < 200f) return
        val cardTop = cardBottom - 112f
        canvas.drawRoundRect(24f, cardTop, w - 24f, cardBottom, 24f, 24f, bannerBgPaint)
        bannerTitlePaint.textSize = 40f
        fitText(bannerTitlePaint, title, w - 80f, 22f)
        canvas.drawText(title, 48f, cardTop + 52f, bannerTitlePaint)
        bannerSubPaint.textSize = 25f
        fitText(bannerSubPaint, sub, w - 80f, 18f)
        canvas.drawText(sub, 48f, cardTop + 90f, bannerSubPaint)
    }

    private fun toleranceSuffix(result: ResistorResult): String {
        if (result.tolerancePercent < 0.0) return ""
        return " ±" + formatTolerance(result.tolerancePercent) + "%"
    }

    private fun formatTolerance(value: Double): String {
        return when {
            value % 1.0 == 0.0 -> String.format(Locale.US, "%.0f", value)
            (value * 10.0) % 1.0 == 0.0 -> String.format(Locale.US, "%.1f", value)
            else -> String.format(Locale.US, "%.2f", value)
        }
    }

    private fun fitText(paint: Paint, text: String, maxWidth: Float, minSize: Float) {
        var size = paint.textSize
        while (size > minSize && paint.measureText(text) > maxWidth) {
            size -= 1f
            paint.textSize = size
        }
    }
}
