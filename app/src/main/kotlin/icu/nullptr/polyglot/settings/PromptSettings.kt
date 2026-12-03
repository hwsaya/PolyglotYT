package icu.nullptr.polyglot.settings

import com.google.gson.JsonParser
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.TokenUsageTracker
import icu.nullptr.polyglot.translate.TranslationCache
import icu.nullptr.polyglot.util.FileLogger
import java.util.Locale

object PromptDefaults {
    const val SYSTEM = "You are a professional subtitle translator."
    const val USER = "Translate this subtitle into {{to}}. Keep it concise and natural. " +
        "If translation is unnecessary, return the original text. Output ONLY the translation:\n\n{{origin}}"
    const val BATCH = "Translate the numbered subtitle lines into {{to}}. " +
        "Use neighbouring lines to resolve pronouns and terminology, keep each line concise and natural, " +
        "and return unchanged if no translation is needed."
}

object PromptSettings {
    private const val MAX_SUMMARY_PRESET_NAMES = 3

    fun serviceScreenSummary(): String {
        val providerLabel = SettingsOptions.providerLabel(module.config.provider)
        if (module.config.provider == ConfigManager.PROVIDER_OPENAI) {
            val model = module.config.openAiModel.trim().ifEmpty { module.res.getString(R.string.not_set) }
            return "$providerLabel · $model"
        }
        return providerLabel
    }

    fun translationScreenSummary(): String {
        val targetLang = SettingsOptions.languageLabel(module.config.targetLanguage)
        if (module.config.provider == ConfigManager.PROVIDER_OPENAI) {
            val modeLabel = if (module.config.openAiTranslationMode == ConfigManager.TRANSLATION_MODE_BATCH_CONTEXT) {
                module.res.getString(R.string.translation_mode_batch_short)
            } else {
                module.res.getString(R.string.translation_mode_single_short)
            }
            return "$modeLabel · $targetLang"
        }
        val subtitleMode = SettingsOptions.subtitleModeLabel(module.config.subtitleMode)
        return "$targetLang · $subtitleMode"
    }

    fun cacheUsageScreenSummary(): String {
        val todayText = TokenUsageTracker.formatCompact(TokenUsageTracker.snapshot().today.totalTokens)
        val cacheCount = TranslationCache.stats().entryCount
        return module.res.getString(R.string.screen_cache_usage_summary, todayText, cacheCount)
    }

    fun diagnosticsScreenSummary(): String =
        if (module.config.debugLogEnabled) {
            module.res.getString(R.string.screen_diagnostics_summary_logging)
        } else {
            module.res.getString(R.string.screen_diagnostics_summary_default)
        }

    fun promptSummary(value: String): String {
        if (value.isBlank()) return module.res.getString(R.string.prompt_default)
        return value.replace(Regex("\\s+"), " ").trim().take(60)
    }

    fun paramsSummary(raw: String): String {
        if (raw.isBlank()) return module.res.getString(R.string.not_set)
        val valid = runCatching { JsonParser.parseString(raw).isJsonObject }.getOrDefault(false)
        return if (valid) raw.trim() else module.res.getString(R.string.json_invalid)
    }

    fun temperatureSummary(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return module.res.getString(R.string.temperature_model_default)
        val value = trimmed.toDoubleOrNull()
        return if (value != null && value in 0.0..2.0) {
            trimmed
        } else {
            module.res.getString(R.string.temperature_invalid)
        }
    }

    fun glossaryEntriesSummary(): String {
        val count = GlossaryManager.parseEntries().size
        return if (count == 0) {
            module.res.getString(R.string.glossary_empty)
        } else {
            module.res.getString(R.string.glossary_entries_count, count)
        }
    }

    fun dailyBudgetSummary(): String {
        val budget = module.config.dailyTokenBudget
        if (budget <= 0L) return module.res.getString(R.string.daily_budget_unlimited)
        val todayTotal = TokenUsageTracker.snapshot().today.totalTokens
        val budgetText = TokenUsageTracker.formatCompact(budget)
        return if (todayTotal >= budget) {
            module.res.getString(R.string.daily_budget_reached_summary, budgetText)
        } else {
            module.res.getString(
                R.string.daily_budget_active_summary,
                TokenUsageTracker.formatCompact(todayTotal),
                budgetText,
            )
        }
    }

    fun presetsSummary(): String {
        val saved = ConfigTransfer.loadPresets()
        if (saved.isEmpty()) return module.res.getString(R.string.presets_empty)
        val preview = saved.take(MAX_SUMMARY_PRESET_NAMES).joinToString(" / ") { it.name }
        return if (saved.size > MAX_SUMMARY_PRESET_NAMES) {
            module.res.getString(R.string.presets_saved_summary_more, saved.size, preview)
        } else {
            module.res.getString(R.string.presets_saved_summary_dynamic, saved.size, preview)
        }
    }

    fun cacheStatsSummary(): String {
        val stats = TranslationCache.stats()
        if (stats.entryCount <= 0L) {
            return module.res.getString(R.string.local_cache_empty)
        }
        val sizeText = formatBytes(stats.sizeBytes)
        return module.res.getString(R.string.local_cache_stats, stats.entryCount, sizeText)
    }

    fun tokenUsageSummary(): String {
        val snap = TokenUsageTracker.snapshot()
        val todayText = TokenUsageTracker.formatCompact(snap.today.totalTokens)
        val totalText = TokenUsageTracker.formatCompact(snap.total.totalTokens)
        val budget = module.config.dailyTokenBudget
        if (budget > 0L) {
            val budgetText = TokenUsageTracker.formatCompact(budget)
            return module.res.getString(R.string.token_usage_summary_with_budget, todayText, budgetText, totalText)
        }
        return module.res.getString(R.string.token_usage_summary, todayText, totalText)
    }

    fun tokenUsageDetailMessage(): String {
        val snap = TokenUsageTracker.snapshot()
        val t = snap.today
        val a = snap.total
        return module.res.getString(
            R.string.token_usage_detail_message,
            snap.todayDate,
            t.requests,
            t.promptTokens,
            t.cachedPromptTokens,
            t.completionTokens,
            t.totalTokens,
            t.cacheHitLines,
            a.requests,
            a.promptTokens,
            a.cachedPromptTokens,
            a.completionTokens,
            a.totalTokens,
            a.cacheHitLines,
            formatCacheHitRate(t.cachedPromptTokens, t.promptTokens),
            formatCacheHitRate(a.cachedPromptTokens, a.promptTokens),
        )
    }

    private fun formatCacheHitRate(cached: Long, prompt: Long): String {
        if (prompt <= 0L || cached <= 0L) return "0%"
        val pct = (cached.toDouble() * 100.0 / prompt.toDouble()).coerceIn(0.0, 100.0)
        return String.format(Locale.US, "%.1f%%", pct)
    }

    fun debugLogStatsSummary(): String {
        val stats = FileLogger.stats()
        if (!stats.exists) {
            return module.res.getString(R.string.debug_log_empty)
        }
        return module.res.getString(R.string.debug_log_size, formatBytes(stats.sizeBytes))
    }

    fun requestTimeoutOptions(): List<SettingsOption> =
        listOf(
            SettingsOption("15000", module.res.getString(R.string.seconds_int, 15)),
            SettingsOption("30000", module.res.getString(R.string.seconds_recommended, 30)),
            SettingsOption("45000", module.res.getString(R.string.seconds_int, 45)),
            SettingsOption("60000", module.res.getString(R.string.seconds_int, 60)),
        )

    fun maxRetriesOptions(): List<SettingsOption> =
        listOf(
            SettingsOption("0", module.res.getString(R.string.retries_off)),
            SettingsOption("1", module.res.getString(R.string.retries_recommended, 1)),
            SettingsOption("2", module.res.getString(R.string.retries_count, 2)),
            SettingsOption("3", module.res.getString(R.string.retries_count, 3)),
        )

    fun translationModeOptions(): List<SettingsOption> =
        listOf(
            SettingsOption(
                ConfigManager.TRANSLATION_MODE_BATCH_CONTEXT,
                module.res.getString(R.string.translation_mode_batch_context),
            ),
            SettingsOption(
                ConfigManager.TRANSLATION_MODE_SINGLE_LINE,
                module.res.getString(R.string.translation_mode_single_line),
            ),
        )

    fun probeLinesOptions(): List<SettingsOption> =
        listOf(
            SettingsOption("0", module.res.getString(R.string.probe_lines_off)),
            SettingsOption("1", module.res.getString(R.string.lines_count, 1)),
            SettingsOption("3", module.res.getString(R.string.lines_count_recommended, 3)),
            SettingsOption("5", module.res.getString(R.string.lines_count, 5)),
        )

    fun debounceMsOptions(): List<SettingsOption> =
        listOf(
            SettingsOption("0", module.res.getString(R.string.debounce_off)),
            SettingsOption("1500", module.res.getString(R.string.seconds_decimal, "1.5")),
            SettingsOption("3000", module.res.getString(R.string.seconds_recommended, 3)),
            SettingsOption("5000", module.res.getString(R.string.seconds_int, 5)),
        )

    fun batchSizeOptions(): List<SettingsOption> =
        listOf(
            SettingsOption("6", module.res.getString(R.string.lines_count, 6)),
            SettingsOption("8", module.res.getString(R.string.lines_count, 8)),
            SettingsOption("10", module.res.getString(R.string.lines_count, 10)),
            SettingsOption("15", module.res.getString(R.string.lines_count_recommended, 15)),
            SettingsOption("20", module.res.getString(R.string.lines_count, 20)),
            SettingsOption("30", module.res.getString(R.string.lines_count, 30)),
        )

    fun prefetchChunksOptions(): List<SettingsOption> =
        listOf(
            SettingsOption("0", module.res.getString(R.string.prefetch_off)),
            SettingsOption("1", module.res.getString(R.string.chunks_count_recommended, 1)),
            SettingsOption("2", module.res.getString(R.string.chunks_count, 2)),
            SettingsOption("3", module.res.getString(R.string.chunks_count, 3)),
        )

    fun thinkingOptions(): List<SettingsOption> =
        listOf(
            SettingsOption(ConfigManager.THINKING_DEFAULT, module.res.getString(R.string.thinking_default)),
            SettingsOption(ConfigManager.THINKING_OFF, module.res.getString(R.string.thinking_off)),
            SettingsOption(ConfigManager.THINKING_ON, module.res.getString(R.string.thinking_on)),
        )

    fun labelFor(options: List<SettingsOption>, value: String): String =
        options.firstOrNull { it.value == value }?.label ?: value

    private fun formatBytes(bytes: Long): String =
        when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
}
