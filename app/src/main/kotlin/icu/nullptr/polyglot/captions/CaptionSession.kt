package icu.nullptr.polyglot.captions

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class CaptionSession {
    private val translations = ConcurrentHashMap<String, String>()
    private val observedCues = ConcurrentHashMap<String, CaptionCue>()
    private val observedCueOrder = ConcurrentHashMap<String, Long>()
    private val renderedTexts = ConcurrentHashMap<String, Long>()
    private val observedCueCounter = AtomicInteger(0)
    private val observedSequence = AtomicLong(0L)

    fun translationFor(original: String?): String? {
        if (original == null) return null
        return translations[normalize(original)]
    }

    fun translatedCueContaining(
        fragment: String?,
        nearStartMs: Long = CaptionCue.UNKNOWN_TIME_MS,
    ): CaptionTranslation? =
        findTranslatedCueContaining(fragment, nearStartMs).match

    fun findTranslatedCueContaining(
        fragment: String?,
        nearStartMs: Long = CaptionCue.UNKNOWN_TIME_MS,
    ): ContainingLookupResult {
        val normalized = normalize(fragment.orEmpty())
        if (normalized.length < MIN_CONTAINING_FRAGMENT_LENGTH) {
            return ContainingLookupResult(match = null, candidateCount = 0, ambiguous = false)
        }
        val candidatesByText = LinkedHashMap<String, CandidateCue>()
        for (cue in observedCues.values) {
            val cueText = cue.normalizedText()
            if (cueText == normalized) continue
            val matchIndex = cueText.indexOf(normalized)
            if (matchIndex < 0) continue
            if (!hasCleanBoundary(cueText, matchIndex, normalized.length)) continue
            val translated = translations[cueText] ?: continue
            val distance = if (nearStartMs >= 0L && cue.startMs >= 0L) {
                abs(cue.startMs - nearStartMs)
            } else {
                Long.MAX_VALUE
            }
            val endsWith = cueText.endsWith(normalized)
            val order = observedCueOrder[cueText] ?: 0L
            val existing = candidatesByText[cueText]
            if (existing == null || distance < existing.distance ||
                (distance == existing.distance && order > existing.observedOrder)
            ) {
                candidatesByText[cueText] = CandidateCue(
                    translation = CaptionTranslation(cueText, translated),
                    startMs = cue.startMs,
                    distance = distance,
                    endsWith = endsWith,
                    observedOrder = order,
                )
            }
        }
        if (candidatesByText.isEmpty()) {
            return ContainingLookupResult(match = null, candidateCount = 0, ambiguous = false)
        }
        if (candidatesByText.size == 1) {
            return ContainingLookupResult(
                match = candidatesByText.values.first().translation,
                candidateCount = 1,
                ambiguous = false,
            )
        }
        val allCandidates = candidatesByText.values.toList()
        val hasValidTimeAnchor = nearStartMs >= 0L && allCandidates.any { it.distance != Long.MAX_VALUE }
        if (hasValidTimeAnchor) {
            val sorted = allCandidates.sortedWith(
                compareBy<CandidateCue> { it.distance }
                    .thenByDescending { it.endsWith }
                    .thenByDescending { it.observedOrder },
            )
            val best = sorted[0]
            val second = sorted[1]
            if (best.distance == second.distance &&
                best.endsWith == second.endsWith &&
                best.observedOrder == second.observedOrder
            ) {
                return ContainingLookupResult(
                    match = null,
                    candidateCount = allCandidates.size,
                    ambiguous = true,
                )
            }
            return ContainingLookupResult(
                match = best.translation,
                candidateCount = allCandidates.size,
                ambiguous = false,
            )
        }
        val endsWithCandidates = allCandidates.filter { it.endsWith }
        val pool = if (endsWithCandidates.isNotEmpty()) endsWithCandidates else allCandidates
        if (pool.size == 1) {
            return ContainingLookupResult(
                match = pool[0].translation,
                candidateCount = allCandidates.size,
                ambiguous = false,
            )
        }
        val sorted = pool.sortedByDescending { it.observedOrder }
        val best = sorted[0]
        val second = sorted[1]
        if (best.observedOrder == second.observedOrder) {
            return ContainingLookupResult(
                match = null,
                candidateCount = allCandidates.size,
                ambiguous = true,
            )
        }
        return ContainingLookupResult(
            match = best.translation,
            candidateCount = allCandidates.size,
            ambiguous = false,
        )
    }

    fun putTranslation(original: String?, translated: String?) {
        if (original == null || translated == null) return
        translations[normalize(original)] = translated
    }

    fun clear() {
        translations.clear()
        observedCues.clear()
        observedCueOrder.clear()
        renderedTexts.clear()
        observedCueCounter.set(0)
        observedSequence.set(0L)
    }

    fun observeCue(cue: CaptionCue): Boolean {
        val normalized = cue.normalizedText()
        if (normalized.isEmpty()) return false
        observedCueOrder[normalized] = observedSequence.incrementAndGet()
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

    private data class CandidateCue(
        val translation: CaptionTranslation,
        val startMs: Long,
        val distance: Long,
        val endsWith: Boolean,
        val observedOrder: Long,
    )

    private companion object {
        const val RENDERED_TEXT_LOG_INTERVAL_MS = 30_000L
        const val MIN_CONTAINING_FRAGMENT_LENGTH = 4
    }

    data class CaptionTranslation(
        val original: String,
        val translated: String,
    )

    data class ContainingLookupResult(
        val match: CaptionTranslation?,
        val candidateCount: Int,
        val ambiguous: Boolean,
    )
}
