package kz.azamat.airesistor

import android.graphics.RectF

/** Полоса в нормализованных координатах экрана. */
typealias Detection = Band

/**
 * Единая модель результата распознавания одного резистора.
 * box и bands всегда относятся к одному и тому же резистору.
 */
data class ResistorResult(
    val index: Int,              // 1..N (строго сверху вниз по box.top)
    val box: RectF,              // нормализованные координаты корпуса резистора (0..1)
    val bands: List<Detection>,  // полосы в нормализованных координатах экрана (0..1)
    val nominalText: String,     // "1.50 кОм ±1%" или "полос 3 — переснять"
    val colorsText: String       // "brown-green-black-black-brown"
)
