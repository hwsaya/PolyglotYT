package icu.nullptr.polyglot.captions

import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AlignmentSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module

object BilingualFormatter {
    private const val SECONDARY_SCALE = 0.85f
    private const val SECONDARY_COLOR = 0xCCFFFFFF.toInt()

    fun format(original: CharSequence?, translated: String?): CharSequence {
        val originalText = CaptionCue.normalize(original?.toString().orEmpty())
        val translatedText = stripTrailingFullwidthPeriod(CaptionCue.normalize(translated.orEmpty()))
        if (translatedText.isBlank() || translatedText == originalText) {
            return original ?: ""
        }

        val styled = module.config.bilingualStyleEnabled
        val centered = module.config.subtitleCenterAlignEnabled
        return when (module.config.subtitleMode) {
            ConfigManager.SUBTITLE_ORIGINAL_FIRST ->
                if (styled || centered) {
                    formatStyled(originalText, translatedText, originalFirst = true, styled = styled, centered = centered)
                } else {
                    "$originalText\n$translatedText"
                }

            ConfigManager.SUBTITLE_TRANSLATION_FIRST ->
                if (styled || centered) {
                    formatStyled(originalText, translatedText, originalFirst = false, styled = styled, centered = centered)
                } else {
                    "$translatedText\n$originalText"
                }

            ConfigManager.SUBTITLE_TRANSLATION_ONLY ->
                if (centered) applyCenterAlignment(SpannableStringBuilder(translatedText)) else translatedText

            else ->
                if (centered) applyCenterAlignment(SpannableStringBuilder(translatedText)) else translatedText
        }
    }

    private fun formatStyled(
        originalText: String,
        translatedText: String,
        originalFirst: Boolean,
        styled: Boolean,
        centered: Boolean,
    ): CharSequence {
        val builder = SpannableStringBuilder()
        if (originalFirst) {
            val origStart = 0
            builder.append(originalText)
            val origEnd = builder.length
            builder.append('\n')
            builder.append(translatedText)
            if (styled) applySecondaryStyle(builder, origStart, origEnd)
        } else {
            builder.append(translatedText)
            builder.append('\n')
            val origStart = builder.length
            builder.append(originalText)
            val origEnd = builder.length
            if (styled) applySecondaryStyle(builder, origStart, origEnd)
        }
        return if (centered) applyCenterAlignment(builder) else builder
    }

    private fun applySecondaryStyle(builder: SpannableStringBuilder, start: Int, end: Int) {
        if (end <= start) return
        builder.setSpan(RelativeSizeSpan(SECONDARY_SCALE), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        builder.setSpan(ForegroundColorSpan(SECONDARY_COLOR), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun applyCenterAlignment(builder: SpannableStringBuilder): SpannableStringBuilder {
        if (builder.isEmpty()) return builder
        builder.setSpan(
            AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER),
            0,
            builder.length,
            Spanned.SPAN_INCLUSIVE_INCLUSIVE,
        )
        return builder
    }

    private fun stripTrailingFullwidthPeriod(text: String): String {
        val trimmed = text.trimEnd()
        if (trimmed.length >= 2 && trimmed.endsWith('。') && trimmed[trimmed.length - 2] != '。') {
            return trimmed.dropLast(1).trimEnd()
        }
        return trimmed
    }
}
