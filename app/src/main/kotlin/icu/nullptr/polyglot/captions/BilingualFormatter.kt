package icu.nullptr.polyglot.captions

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module

object BilingualFormatter {
    private const val SECONDARY_SCALE = 0.85f
    private const val SECONDARY_COLOR = 0xCCFFFFFF.toInt()

    fun format(original: CharSequence?, translated: String?): CharSequence {
        val originalText = CaptionCue.normalize(original?.toString().orEmpty())
        val translatedText = CaptionCue.normalize(translated.orEmpty())
        if (translatedText.isBlank() || translatedText == originalText) {
            return original ?: ""
        }

        val styled = module.config.bilingualStyleEnabled
        return when (module.config.subtitleMode) {
            ConfigManager.SUBTITLE_ORIGINAL_FIRST ->
                if (styled) formatStyled(originalText, translatedText, originalFirst = true)
                else "$originalText\n$translatedText"

            ConfigManager.SUBTITLE_TRANSLATION_FIRST ->
                if (styled) formatStyled(originalText, translatedText, originalFirst = false)
                else "$translatedText\n$originalText"

            ConfigManager.SUBTITLE_TRANSLATION_ONLY -> translatedText
            else -> translatedText
        }
    }

    private fun formatStyled(
        originalText: String,
        translatedText: String,
        originalFirst: Boolean,
    ): CharSequence {
        val builder = SpannableStringBuilder()
        if (originalFirst) {
            val origStart = 0
            builder.append(originalText)
            val origEnd = builder.length
            builder.append('\n')
            builder.append(translatedText)
            applySecondaryStyle(builder, origStart, origEnd)
        } else {
            builder.append(translatedText)
            builder.append('\n')
            val origStart = builder.length
            builder.append(originalText)
            val origEnd = builder.length
            applySecondaryStyle(builder, origStart, origEnd)
        }
        return builder
    }

    private fun applySecondaryStyle(builder: SpannableStringBuilder, start: Int, end: Int) {
        if (end <= start) return
        builder.setSpan(RelativeSizeSpan(SECONDARY_SCALE), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.setSpan(ForegroundColorSpan(SECONDARY_COLOR), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
