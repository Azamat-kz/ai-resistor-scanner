package kz.azamat.airesistor

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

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
        1.0,   // black
        1e6,   // blue
        10.0,  // brown
        0.1,   // gold
        1e5,   // green
        1e8,   // grey   ×100 МОм
        1e3,   // orange
        1e7,   // purple ×10 МОм
        100.0, // red
        0.01,  // silver
        1e9,   // white  ×1 ГОм
        1e4    // yellow
    )
    private val tolerance = doubleArrayOf(
        -1.0, 0.25, 1.0, 5.0, 0.5, 0.05, -1.0, 0.1, 2.0, 10.0, -1.0, -1.0
    )

    // E24 в виде мантисс: 10,11,...,91; для 5 полос — те же ×10.
    private val e24Two = intArrayOf(
        10, 11, 12, 13, 15, 16, 18, 20, 22, 24, 27, 30,
        33, 36, 39, 43, 47, 51, 56, 62, 68, 75, 82, 91
    )
    private val e24Three = e24Two.map { it * 10 }.toSet()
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
    private val e96Three = e96.map { (it * 100).roundToInt() }.toSet()
    private val e96Two = e96.map { (it * 10).roundToInt() }.toSet()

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
            other.score > 0 &&
            other.value <= 4_700_000.0 &&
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

        // Жёсткие правила IEC 60062: невалидное направление = score -100 (здесь null).
        val firstDigit = digit[bands[0].classIndex]
        if (firstDigit !in 1..9) return null // black/gold/silver запрещены на 1-й позиции

        val secondDigit = digit[bands[1].classIndex]
        if (secondDigit !in 0..9) return null // gold/silver запрещены на 2-й позиции

        val multiplierIndex: Int
        val mantissa: Int
        val value: Double
        if (bands.size == 4) {
            multiplierIndex = bands[2].classIndex
            mantissa = firstDigit * 10 + secondDigit
            val m = multiplier[multiplierIndex]
            if (m <= 0.0) return null
            value = mantissa * m
        } else {
            val thirdDigit = digit[bands[2].classIndex]
            if (thirdDigit !in 0..9) return null // gold/silver запрещены на 3-й позиции
            multiplierIndex = bands[3].classIndex
            mantissa = firstDigit * 100 + secondDigit * 10 + thirdDigit
            val m = multiplier[multiplierIndex]
            if (m <= 0.0) return null
            value = mantissa * m
        }

        // Последняя полоса — только стандартный цвет допуска.
        val tol = tolerance[bands.last().classIndex]
        if (tol < 0.0) return null

        if (value <= 0.0 || value > 10_000_000.0) return null

        val inE24 = if (bands.size == 4) mantissa in e24Two else mantissa in e24Three
        val inE96 = if (bands.size == 4) mantissa in e96Two else mantissa in e96Three

        var score = 0
        if (inE24) score += 10
        if (inE96) score += 7

        val extremeMultiplier = multiplierIndex == 5 || multiplierIndex == 10
        if (!extremeMultiplier && value in 1.0..4_700_000.0) score += 5

        if (bands.size == 5 && (bands.last().classIndex == 2 || bands.last().classIndex == 8)) {
            score += 3 // brown ±1% / red ±2% для 5-полосных
        }

        return Candidate(
            value = value,
            tolerancePercent = tol,
            score = score,
            colorNames = bands.map { it.className }
        )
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
