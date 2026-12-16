package com.bibin.visioneye.currency

/**
 * Enumerates Indian Rupee (INR) banknote denominations recognized by the currency detection model.
 *
 * Preserves the exact 6-class mapping from the training data.yaml:
 * - Class 0 = ₹10
 * - Class 1 = ₹100
 * - Class 2 = ₹20
 * - Class 3 = ₹200
 * - Class 4 = ₹50
 * - Class 5 = ₹500
 */
enum class CurrencyDenomination(
    val classId: Int,
    val numericValue: Int,
    val label: String,
    val spokenName: String,
    val pluralSpokenName: String,
    val hyphenatedWord: String
) {
    TEN(
        classId = 0,
        numericValue = 10,
        label = "10",
        spokenName = "Ten rupees.",
        pluralSpokenName = "ten rupees",
        hyphenatedWord = "ten"
    ),
    ONE_HUNDRED(
        classId = 1,
        numericValue = 100,
        label = "100",
        spokenName = "One hundred rupees.",
        pluralSpokenName = "one hundred rupees",
        hyphenatedWord = "one-hundred"
    ),
    TWENTY(
        classId = 2,
        numericValue = 20,
        label = "20",
        spokenName = "Twenty rupees.",
        pluralSpokenName = "twenty rupees",
        hyphenatedWord = "twenty"
    ),
    TWO_HUNDRED(
        classId = 3,
        numericValue = 200,
        label = "200",
        spokenName = "Two hundred rupees.",
        pluralSpokenName = "two hundred rupees",
        hyphenatedWord = "two-hundred"
    ),
    FIFTY(
        classId = 4,
        numericValue = 50,
        label = "50",
        spokenName = "Fifty rupees.",
        pluralSpokenName = "fifty rupees",
        hyphenatedWord = "fifty"
    ),
    FIVE_HUNDRED(
        classId = 5,
        numericValue = 500,
        label = "500",
        spokenName = "Five hundred rupees.",
        pluralSpokenName = "five hundred rupees",
        hyphenatedWord = "five-hundred"
    );

    companion object {
        private val classIdMap = entries.associateBy { it.classId }
        private val labelMap = entries.associateBy { it.label }

        fun fromClassId(classId: Int): CurrencyDenomination? = classIdMap[classId]

        fun fromLabel(label: String): CurrencyDenomination? = labelMap[label.trim()]

        /**
         * Formats a concise, unambiguous spoken utterance without calculating total value:
         * - Single note: "Ten rupees.", "One hundred rupees.", "Five hundred rupees."
         * - Repeated identical note: "Two notes of one hundred rupees each."
         * - Mixed notes (highest to lowest): "One five-hundred-rupee note and one fifty-rupee note."
         */
        fun formatSpokenAnnouncement(denominations: List<CurrencyDenomination>): String {
            if (denominations.isEmpty()) return ""

            val counts = denominations.groupingBy { it }.eachCount()
            val sortedEntries = counts.entries.sortedByDescending { it.key.numericValue }

            if (sortedEntries.size == 1) {
                val (denom, count) = sortedEntries.first()
                return if (count == 1) {
                    denom.spokenName
                } else {
                    "${countWord(count, capitalize = true)} notes of ${denom.pluralSpokenName} each."
                }
            }

            val phrases = sortedEntries.map { (denom, count) ->
                if (count == 1) {
                    "one ${denom.hyphenatedWord}-rupee note"
                } else {
                    "${countWord(count, capitalize = false)} ${denom.hyphenatedWord}-rupee notes"
                }
            }

            val combined = when (phrases.size) {
                2 -> "${phrases[0]} and ${phrases[1]}"
                else -> {
                    val head = phrases.dropLast(1).joinToString(", ")
                    "$head, and ${phrases.last()}"
                }
            }
            return combined.replaceFirstChar { it.uppercaseChar() } + "."
        }

        private fun countWord(count: Int, capitalize: Boolean): String {
            val lower = when (count) {
                1 -> "one"
                2 -> "two"
                3 -> "three"
                4 -> "four"
                5 -> "five"
                else -> count.toString()
            }
            return if (capitalize) lower.replaceFirstChar { it.uppercaseChar() } else lower
        }
    }
}
