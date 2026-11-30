package icu.nullptr.polyglot.captions

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class CaptionSession {
    private val translations = ConcurrentHashMap<String, String>()
    private val observedCues = ConcurrentHashMap<String, CaptionCue>()
    private val renderedTexts = ConcurrentHashMap<String, Long>()
    private val observedCueCounter = AtomicInteger(0)

    fun translationFor(original: String?): String? {
        if (original == null) return null
        return translations[normalize(original)]
    }

    /**
     * Fuzzy fragment lookup used ONLY when exact lookup fails.
     * Guards against short words (e.g. "Yes", "No", "OK") or mid-word substrings hijacking unrelated cues.
     */
    fun translatedCueContaining(fragment: String?): CaptionTranslation? {
        val normalized = normalize(fragment.orEmpty())
        if (normalized.length < MIN_CONTAINING_FRAGMENT_LENGTH) return null

        for (cue in observedCues.values) {
            val cueText = cue.normalizedText()
            if (cueText == normalized) continue
            val matchIndex = cueText.indexOf(normalized)
            if (matchIndex < 0) continue
            if (!hasCleanBoundary(cueText, matchIndex, normalized.length)) continue

            val translated = translations[cueText] ?: continue
            return CaptionTranslation(cueText, translated)
        }
        return null
    }

    fun putTranslation(original: String?, translated: String?) {
        if (original == null || translated == null) return
        translations[normalize(original)] = translated
    }

    fun clear() {
        translations.clear()
        observedCues.clear()
        renderedTexts.clear()
        observedCueCounter.set(0)
    }

    fun observeCue(cue: CaptionCue): Boolean {
        if (cue.normalizedText().isEmpty()) return false
        val previous = observedCues.putIfAbsent(cue.cacheKey(), cue)
        if (previous == null) {
            observedCueCounter.incrementAndGet()
            return true
        }
        return false
    }

    fun observeNewCues(cues: Iterable<CaptionCue>): List<CaptionCue> {
        val newCues = ArrayList<CaptionCue>()
        for (cue in cues) {
            if (observeCue(cue)) {
                newCues += cue
            }
        }
        return newCues
    }

    fun observeRenderedText(text: CharSequence?): Boolean {
        val normalized = normalize(text?.toString().orEmpty())
        if (normalized.isEmpty()) return false
        val now = System.currentTimeMillis()
        val previous = renderedTexts.put(normalized, now)
        return previous == null || now - previous > RENDERED_TEXT_LOG_INTERVAL_MS
    }

    fun observedCueCount(): Int = observedCueCounter.get()

    private fun hasCleanBoundary(cueText: String, start: Int, length: Int): Boolean {
        val end = start + length
        val startChar = cueText[start]
        val endChar = cueText[end - 1]
        if (startChar.isAsciiWordChar() && start > 0 && cueText[start - 1].isAsciiWordChar()) {
            return false
        }
        if (endChar.isAsciiWordChar() && end < cueText.length && cueText[end].isAsciiWordChar()) {
            return false
        }
        return true
    }

    private fun Char.isAsciiWordChar(): Boolean =
        (this in 'a'..'z') || (this in 'A'..'Z') || (this in '0'..'9')

    private fun normalize(text: String): String =
        CaptionCue.normalize(text)

    private companion object {
        const val RENDERED_TEXT_LOG_INTERVAL_MS = 30_000L
        const val MIN_CONTAINING_FRAGMENT_LENGTH = 4
    }

    data class CaptionTranslation(
        val original: String,
        val translated: String,
    )
}
