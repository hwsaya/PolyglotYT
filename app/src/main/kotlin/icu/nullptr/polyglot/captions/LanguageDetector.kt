package icu.nullptr.polyglot.captions

import java.util.Locale

/**
 * Lightweight, zero-dependency local subtitle language detector used strictly as a fallback
 * when YouTube caption track metadata cannot identify the source language ("auto").
 */
object LanguageDetector {
    // Colloquial high-frequency simplified-only Han characters + literary supplements.
    private val simplifiedOnlyChars: Set<Char> = (
        "个们来没还会现时间问题让给听见开关" +
            "体国学发对为说话车门乐业龙龟云电广厂义习旧归丽达过这边进远连选际证读课馆头"
        ).toHashSet()

    // Colloquial high-frequency traditional-only Han characters + literary supplements.
    private val traditionalOnlyChars: Set<Char> = (
        "個們來沒還會現時間問題讓給聽見開關" +
            "體國學發對為說話車門樂業龍龜雲電廣廠義習舊歸麗達過這邊進遠連選際證讀課館頭"
        ).toHashSet()

    private val latinWordRegex = Regex("[\\p{L}]+")

    private val latinStopwords: Map<String, Set<String>> = mapOf(
        "en" to setOf(
            "the", "and", "is", "are", "you", "that", "with", "this",
            "for", "have", "not", "but", "they", "from", "was",
        ),
        "fr" to setOf(
            "le", "la", "les", "de", "des", "une", "est", "et",
            "dans", "que", "pour", "qui", "sur", "pas", "avec",
        ),
        "de" to setOf(
            "der", "die", "das", "und", "ist", "ein", "eine", "nicht",
            "von", "zu", "den", "mit", "sich", "des", "auf",
        ),
        "es" to setOf(
            "el", "la", "los", "las", "de", "que", "en", "un",
            "una", "es", "con", "por", "se", "su", "para",
        ),
        "it" to setOf(
            "il", "lo", "la", "di", "che", "non", "un", "una",
            "per", "con", "sono", "da", "in", "le", "del",
        ),
        "pt" to setOf(
            "o", "a", "os", "as", "de", "que", "em", "um",
            "uma", "com", "não", "para", "do", "da", "dos", "das",
        ),
    )

    private const val MIN_LATIN_STOPWORD_HITS = 2

    /**
     * Detects a normalized language code from subtitle text, or returns null if indeterminate.
     * Note: Cyrillic script approximates to "ru" (acceptable for skip-language fallback).
     */
    fun detectFromText(text: String): String? {
        if (text.isBlank()) return null

        var hasKana = false
        var hasHangul = false
        var hasHan = false
        var simpCount = 0
        var tradCount = 0
        var hasCyrillic = false
        var hasArabic = false
        var hasHebrew = false
        var hasThai = false
        var hasDevanagari = false
        var hasGreek = false
        var hasLatin = false

        for (ch in text) {
            val code = ch.code
            when {
                code in 0x3040..0x309F || code in 0x30A0..0x30FF -> {
                    hasKana = true
                }
                code in 0xAC00..0xD7A3 || code in 0x1100..0x11FF || code in 0x3130..0x318F -> {
                    hasHangul = true
                }
                code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF -> {
                    hasHan = true
                    if (ch in simplifiedOnlyChars) simpCount++
                    else if (ch in traditionalOnlyChars) tradCount++
                }
                code in 0x0400..0x04FF -> hasCyrillic = true
                code in 0x0600..0x06FF -> hasArabic = true
                code in 0x0590..0x05FF -> hasHebrew = true
                code in 0x0E00..0x0E7F -> hasThai = true
                code in 0x0900..0x097F -> hasDevanagari = true
                code in 0x0370..0x03FF -> hasGreek = true
                (code in 0x0041..0x005A) || (code in 0x0061..0x007A) || (code in 0x00C0..0x024F) -> {
                    hasLatin = true
                }
            }
        }

        if (hasKana) return "ja"
        if (hasHangul) return "ko"
        if (hasHan) {
            return when {
                tradCount > simpCount -> "zh-Hant"
                simpCount > tradCount -> "zh-Hans"
                else -> "zh"
            }
        }
        if (hasCyrillic) return "ru"
        if (hasArabic) return "ar"
        if (hasHebrew) return "he"
        if (hasThai) return "th"
        if (hasDevanagari) return "hi"
        if (hasGreek) return "el"
        if (hasLatin) return detectLatinLanguage(text)
        return null
    }

    private fun detectLatinLanguage(text: String): String? {
        val scores = HashMap<String, Int>(latinStopwords.size * 2)
        for (match in latinWordRegex.findAll(text)) {
            val word = match.value.lowercase(Locale.ROOT)
            for ((lang, words) in latinStopwords) {
                if (word in words) {
                    scores[lang] = (scores[lang] ?: 0) + 1
                }
            }
        }
        if (scores.isEmpty()) return null
        var bestLang: String? = null
        var bestScore = 0
        var secondScore = 0
        for ((lang, score) in scores) {
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestLang = lang
            } else if (score > secondScore) {
                secondScore = score
            }
        }
        return if (bestLang != null && bestScore >= MIN_LATIN_STOPWORD_HITS && bestScore > secondScore) {
            bestLang
        } else {
            null
        }
    }
}
