package icu.nullptr.polyglot.settings

import icu.nullptr.polyglot.module
import java.util.Locale

data class GlossaryEntry(
    val source: String,
    val target: String,
)

/**
 * Lightweight user-defined glossary ("source=target" per line).
 * Matches only terms present in the current batch to avoid spending tokens on unused entries,
 * and applies safe word-boundary fallback replacement if the model left an ASCII term untranslated.
 */
object GlossaryManager {
    private val asciiWordRegex = Regex("^[A-Za-z0-9_\\- ]+$")

    fun parseEntries(raw: String = module.config.glossaryText): List<GlossaryEntry> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<GlossaryEntry>()
        val seen = HashSet<String>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val sepIndex = trimmed.indexOf('=')
            if (sepIndex <= 0 || sepIndex >= trimmed.lastIndex) continue
            val source = trimmed.substring(0, sepIndex).trim()
            val target = trimmed.substring(sepIndex + 1).trim()
            if (source.isEmpty() || target.isEmpty()) continue
            val key = source.lowercase(Locale.ROOT)
            if (seen.add(key)) {
                result.add(GlossaryEntry(source = source, target = target))
            }
        }
        return result
    }

    fun activeEntries(): List<GlossaryEntry> {
        if (!module.config.glossaryEnabled) return emptyList()
        return parseEntries()
    }

    /** Returns only glossary entries that actually appear in [texts] (zero overhead if none match). */
    fun matchForTexts(texts: List<String>): List<GlossaryEntry> {
        val entries = activeEntries()
        if (entries.isEmpty() || texts.isEmpty()) return emptyList()
        val combined = texts.joinToString("\n").lowercase(Locale.ROOT)
        return entries.filter { entry ->
            val needle = entry.source.lowercase(Locale.ROOT)
            if (asciiWordRegex.matches(entry.source)) {
                Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(entry.source)}(?![A-Za-z0-9])")
                    .containsMatchIn(combined)
            } else {
                combined.contains(needle)
            }
        }
    }

    /**
     * Safe post-translation fallback: only replaces an English/ASCII source term if the model
     * left it verbatim in the output (never mutates already-translated CJK text).
     */
    fun applyPostFallback(translated: String, matchedEntries: List<GlossaryEntry>): String {
        if (translated.isBlank() || matchedEntries.isEmpty()) return translated
        var output = translated
        for (entry in matchedEntries) {
            if (entry.source.equals(entry.target, ignoreCase = true)) continue
            if (!asciiWordRegex.matches(entry.source)) continue
            val pattern = Regex("(?i)(?<![A-Za-z0-9])${Regex.escape(entry.source)}(?![A-Za-z0-9])")
            if (pattern.containsMatchIn(output)) {
                output = pattern.replace(output, Regex.escapeReplacement(entry.target))
            }
        }
        return output
    }

    /** Returns a normalized string representing the active glossary for cache-key fingerprinting. */
    fun fingerprintSource(): String {
        if (!module.config.glossaryEnabled) return ""
        val entries = parseEntries()
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { "${it.source.lowercase(Locale.ROOT)}=${it.target}" }
    }
}
