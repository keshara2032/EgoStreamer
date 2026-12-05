package com.egostreamer.app

import java.util.Locale

/**
 * Turns the server's raw labels into short, readable HUD text.
 *
 * Feedback arrives as "label (0.62)" — e.g. "chest_compressions (0.62)" or
 * "Cardiac Arrest (0.91)" — and detections use model class names such as
 * "dummy" or "bp monitor".
 */
object HudText {

    data class Parsed(val text: String, val confidence: Float?)

    private val TRAILING_CONFIDENCE = Regex("""^(.*?)\s*\(\s*([0-9]*\.?[0-9]+)\s*\)\s*$""")

    private val ACRONYMS = setOf(
        "aed", "bvm", "bp", "iv", "cpr", "ecg", "ekg", "spo2", "ems", "gcs",
        "stemi", "copd", "chf", "ob", "als", "bls", "etco2", "io", "im"
    )

    private val SMALL_WORDS = setOf("a", "an", "and", "as", "at", "by", "for", "in", "of", "on", "or", "the", "to", "with")

    private val OBJECT_NAMES = mapOf(
        "dummy" to "Manikin",
        "iv needle" to "IV needle",
        "bp monitor" to "BP monitor",
        "bvm" to "BVM",
        "defib pads" to "Defib pads",
        "hands" to "Hands"
    )

    private val ACTION_NAMES = mapOf(
        "administer_shock_aed" to "Administer shock",
        "turn_on_aed" to "Turn on AED",
        "place_bvm" to "Place BVM"
    )

    /** Labels that mean "no confident action" and must not replace the last one. */
    private val NON_ACTIONS = setOf("", "not confident", "no action", "no_action", "none", "unknown", "n/a")

    fun parse(raw: String): Parsed {
        val trimmed = raw.trim()
        val match = TRAILING_CONFIDENCE.matchEntire(trimmed) ?: return Parsed(trimmed, null)
        val confidence = match.groupValues[2].toFloatOrNull()?.takeIf { it in 0f..1f }
        return if (confidence == null) Parsed(trimmed, null) else Parsed(match.groupValues[1].trim(), confidence)
    }

    fun isNonAction(label: String): Boolean {
        val key = label.trim().lowercase(Locale.US)
        return key in NON_ACTIONS || key.startsWith("buffering") || key.startsWith("unavailable")
    }

    fun isChestCompressions(label: String): Boolean {
        val key = label.trim().lowercase(Locale.US).replace('_', ' ')
        return key.contains("chest compression")
    }

    /** "chest_compressions" -> "Chest compressions", "turn_on_aed" -> "Turn on AED". */
    fun prettyAction(raw: String): String {
        val key = raw.trim().lowercase(Locale.US)
        ACTION_NAMES[key]?.let { return it }
        return sentenceCase(raw)
    }

    /** "dummy" -> "Manikin", "bp monitor" -> "BP monitor". */
    fun prettyObject(raw: String): String {
        val key = raw.trim().lowercase(Locale.US).replace('_', ' ')
        OBJECT_NAMES[key]?.let { return it }
        return sentenceCase(raw)
    }

    /** Keeps the server's casing; all-lowercase names get title case. */
    fun prettyProtocol(raw: String): String {
        val text = raw.replace('_', ' ').trim().replace(Regex("\\s+"), " ")
        if (text.any { it.isUpperCase() }) return text
        return text.split(' ').mapIndexed { i, word ->
            when {
                word.lowercase(Locale.US) in ACRONYMS -> word.uppercase(Locale.US)
                i > 0 && word in SMALL_WORDS -> word
                else -> word.replaceFirstChar { it.titlecase(Locale.US) }
            }
        }.joinToString(" ")
    }

    private fun sentenceCase(raw: String): String {
        val words = raw.replace('_', ' ').trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.mapIndexed { i, word ->
            val lower = word.lowercase(Locale.US)
            when {
                lower in ACRONYMS -> lower.uppercase(Locale.US)
                i == 0 -> lower.replaceFirstChar { it.titlecase(Locale.US) }
                else -> lower
            }
        }.joinToString(" ")
    }
}
