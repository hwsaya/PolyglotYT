package icu.nullptr.polyglot.captions

import java.util.Locale

/**
 * Filters out meaningless subtitle lines (music notes, pure punctuation/numbers, sound-effect tags)
 * so they pass through unchanged at zero token cost.
 */
object SubtitleFilter {
    private val musicAndSymbolsOnly = Regex("^[\\s\\p{P}\\p{S}\\d♪♫♬♩♭♯🎵🎶👏😂🤣]+$")
    private val bracketedTag = Regex("^[\\[\\(（【<]([^\\]\\)）】>]{1,24})[\\]\\)）】>]$")

    private val nonSpeechTags = setOf(
        "music",
        "applause",
        "laughter",
        "laughing",
        "cheering",
        "sigh",
        "sighs",
        "cough",
        "coughs",
        "groan",
        "groans",
        "inaudible",
        "silence",
        "bleep",
        "chuckles",
        "snickers",
        "giggles",
        "screaming",
        "crying",
        "bell",
        "beep",
        "音乐",
        "掌声",
        "笑声",
        "欢呼",
        "叹气",
        "咳嗽",
        "沉默",
        "鼓掌",
        "音楽",
        "拍手",
        "笑い",
    )

    fun shouldSkip(normalizedText: String): Boolean {
        if (normalizedText.isBlank()) return true
        if (musicAndSymbolsOnly.matches(normalizedText)) return true

        val tagMatch = bracketedTag.matchEntire(normalizedText)
        if (tagMatch != null) {
            val inner = tagMatch.groupValues[1].trim().lowercase(Locale.ROOT)
            if (inner.isEmpty() || inner in nonSpeechTags || musicAndSymbolsOnly.matches(inner)) {
                return true
            }
        }
        return false
    }
}
