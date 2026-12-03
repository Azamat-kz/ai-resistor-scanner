package kz.azamat.airesistor

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/**
 * Декодер номинала по цветным полосам.
 * Оценивает прямое и обратное направления и добавляет альтернативу,
 * если обратное направление даёт реалистичный номинал.
 */
object ResistorNominalDecoder {

    data class Candidate(
        val value: Double,
        val tolerancePercent: Double,
        val score: Int,
        val colorNames: List<String>
    )

    data class DecodeResult(
        val primary: Candidate,
        val alternative: Candidate?,
        val nominalText: String,
        val colorsText: String
    )

    // Порядок классов модели: black, blue, brown, gold, green, grey,
    // orange, purple, red, silver, white, yellow.
    private val digit = intArrayOf(0, 6, 1, -1, 5, 8, 3, 7, 2, -1, 9, 4)
    private val multiplier = doubleArrayOf(
        1.0, 1e6, 10.0, 0.1, 1e5, 1.0, 1e3, 1.0, 100.0, 0.01, 1.0, 1e4
    )
    private val tolerance = doubleArrayOf(
        -1.0, 0.25, 1.0, 5.0, 0.5, 0.05, -1.0, 0.1, 2.0, 10.0, -1.0, -1.0
    )

    private val e24 = doubleArrayOf(
        1.0, 1.1, 1.2, 1.3, 1.5, 1.6, 1.8, 2.0, 2.2, 2.4, 2.7, 3.0,
        3.3, 3.6, 3.9, 4.3, 4.7, 5.1, 5.6, 6.2, 6.8, 7.5, 8.2, 9.1
    )
    private val e96 = doubleArrayOf(
        1.00, 1.02, 1.05, 1.07, 1.10, 1.13, 1.15, 1.18, 1.21, 1.24, 1.27, 1.30,
        1.33, 1.37, 1.40, 1.43, 1.47, 1.50, 1.54, 1.58, 1.62, 1.65, 1.69, 1.74,
        1.78, 1.82, 1.87, 1.91, 1.96, 2.00, 2.05, 2.10, 2.15, 2.21, 2.26, 2.32,
        2.37, 2.43, 2.49, 2.55, 2.61, 2.67, 2.74, 2.80, 2.87, 2.94, 3.01, 3.09,
        3.16, 3.24, 3.32, 3.40, 3.48, 3.57, 3.65, 3.74, 3.83, 3.92, 4.02, 4.12,
        4.22, 4.32, 4.42, 4.53, 4.64, 4.75, 4.87, 4.99, 5.11, 5.23, 5.36, 5.49,
        5.62, 5.76, 5.90, 6.04, 6.19, 6.34, 6.49, 6.65, 6.81, 6.98, 7.15, 7.32,
        7.50, 7.68, 7.87, 8.06, 8.25, 8.45, 8.66, 8.87, 9.09, 9.31, 9.53, 9.76
    )

    fun decode(bands: List<Band>): DecodeResult? {
        val ordered = normalize(bands)
        if (ordered.size !in 4..5) return null

        val forward = decodeOne(ordered)
        val reverse = decodeOne(ordered.reversed())

        val primary = when {
            forward != null && reverse != null ->
                if (reverse.score > forward.score) reverse else forward
            forward != null -> forward
            else -> reverse
        } ?: return null

        val other = if (primary === forward) reverse else forward
        val alternative = if (other != null &&
            other.value <= 10_000_000.0 &&
            abs(other.value - primary.value) > max(0.01, primary.value * 1e-6)
        ) {
            other
        } else {
            null
        }

        val text = buildString {
            append(formatCandidate(primary))
            if (alternative != null) {
                append(" (обр: ")
                append(formatCandidate(alternative))
                append(")")
            }
        }

        return DecodeResult(
            primary = primary,
            alternative = alternative,
            nominalText = text,
            colorsText = primary.colorNames.joinToString("-")
        )
    }

    /** Убирает слабые blue и оставляет топ-5, сохраняя исходный порядок слева направо. */
    private fun normalize(bands: List<Band>): List<Band> {
        if (bands.size <= 5) return bands
        val indexed = bands.withIndex().toList()
        var filtered = indexed

        val withoutWeakBlue = indexed.filterNot {
            it.value.className == "blue" && it.value.confidence < 0.45f
        }
        if (withoutWeakBlue.size in 4..5) {
            filtered = withoutWeakBlue
        }
        if (filtered.size > 5) {
            filtered = filtered
                .sortedByDescending { it.value.confidence }
                .take(5)
                .sortedBy { it.index }
        }
        return filtered.map { it.value }
    }

    private fun decodeOne(bands: List<Band>): Candidate? {
        if (bands.size !in 4..5) return null

        val d1 = digit[bands[0].classIndex]
        val d2 = digit[bands[1].classIndex]
        if (d1 < 0 || d2 < 0) return null

        val value: Double
        if (bands.size == 4) {
            val m = multiplier[bands[2].classIndex]
            if (m <= 0.0) return null
            value = (d1 * 10 + d2) * m
        } else {
            val d3 = digit[bands[2].classIndex]
            if (d3 < 0) return null
            val m = multiplier[bands[3].classIndex]
            if (m <= 0.0) return null
            value = (d1 * 100 + d2 * 10 + d3) * m
        }

        if (value <= 0.0 || value > 10_000_000.0) return null

        val tol = tolerance[bands.last().classIndex]
        var score = 0
        if (value in 1.0..4_700_000.0) score += 4 else score += 1
        if (tol >= 0.0) score += 2
        if (isStandardValue(value)) score += 2

        return Candidate(
            value = value,
            tolerancePercent = tol,
            score = score,
            colorNames = bands.map { it.className }
        )
    }

    private fun isStandardValue(value: Double): Boolean {
        if (value <= 0.0) return false
        var normalized = value
        while (normalized >= 10.0) normalized /= 10.0
        while (normalized < 1.0) normalized *= 10.0
        return e24.any { abs(normalized - it) <= it * 0.02 } ||
            e96.any { abs(normalized - it) <= it * 0.01 }
    }

    private fun formatCandidate(candidate: Candidate): String {
        return formatValue(candidate.value) + toleranceSuffix(candidate.tolerancePercent)
    }

    private fun formatValue(value: Double): String = when {
        value >= 1e6 -> String.format(Locale.US, "%.2f МОм", value / 1e6)
        value >= 1e3 -> String.format(Locale.US, "%.2f кОм", value / 1e3)
        else -> String.format(Locale.US, "%.2f Ом", value)
    }

    private fun toleranceSuffix(value: Double): String {
        if (value < 0.0) return ""
        val text = when {
            value % 1.0 == 0.0 -> String.format(Locale.US, "%.0f", value)
            (value * 10.0) % 1.0 == 0.0 -> String.format(Locale.US, "%.1f", value)
            else -> String.format(Locale.US, "%.2f", value)
        }
        return " ±$text%"
    }
}
