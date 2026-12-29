package icu.nullptr.polyglot.youtube.settings

import android.text.InputType
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.captions.CaptionLanguageState
import icu.nullptr.polyglot.captions.PlayerModeGuard
import icu.nullptr.polyglot.captions.TranslationScheduler
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.PromptSettings
import icu.nullptr.polyglot.settings.SettingsOptions
import icu.nullptr.polyglot.translate.TranslationCache
import icu.nullptr.polyglot.util.DegradeNotifier
import icu.nullptr.polyglot.util.FileLogger
import icu.nullptr.polyglot.util.HookStatus
import icu.nullptr.polyglot.youtube.CaptionHook

internal object CustomSettingsNodes {
    private const val MULTILINE_INPUT_TYPE =
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    private const val DECIMAL_INPUT_TYPE =
        InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    private const val INTEGER_INPUT_TYPE = InputType.TYPE_CLASS_NUMBER
    private val skipLanguagesSplitRegex = Regex("[,;，、\\s]+")

    private fun isOpenAi(): Boolean =
        module.config.provider == ConfigManager.PROVIDER_OPENAI

    private fun isBatchContextMode(): Boolean =
        isOpenAi() && module.config.openAiTranslationMode == ConfigManager.TRANSLATION_MODE_BATCH_CONTEXT

    private fun isSingleLineMode(): Boolean =
        isOpenAi() && module.config.openAiTranslationMode == ConfigManager.TRANSLATION_MODE_SINGLE_LINE

    fun hookWarningNodes(): List<SettingsNode> =
        listOf(
            ActionSettingsNode(
                key = "$ENTRY_KEY.hook_status_warning",
                title = module.res.getString(R.string.hook_status_warning_title),
                icon = SettingsIcon.Warning,
                visible = { HookStatus.hasFailures() },
                summary = { HookStatus.warningSummary() },
                action = SettingsAction.ShowHookStatus,
            ),
        )

    fun serviceScreen(): SettingsScreenNode =
        SettingsScreenNode(
            key = "$ENTRY_KEY.screen_service",
            title = module.res.getString(R.string.screen_service_title),
            icon = SettingsIcon.Service,
            summary = { PromptSettings.serviceScreenSummary() },
            children = listOf(
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.provider",
                    title = module.res.getString(R.string.translation_service),
                    icon = SettingsIcon.Service,
                    options = SettingsOptions.providers,
                    selectedValue = { module.config.provider },
                    selectedLabel = { SettingsOptions.providerLabel(module.config.provider) },
                    onSelected = {
                        module.config.provider = it
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.microsoft_endpoint",
                    title = module.res.getString(R.string.microsoft_endpoint),
                    icon = SettingsIcon.Endpoint,
                    visible = { module.config.provider == ConfigManager.PROVIDER_MICROSOFT },
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                    value = { module.config.microsoftEndpoint },
                    summary = { SettingsOptions.textOrNotSet(module.config.microsoftEndpoint) },
                    onSubmitted = {
                        module.config.microsoftEndpoint = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.microsoft_api_key",
                    title = module.res.getString(R.string.microsoft_api_key),
                    icon = SettingsIcon.ApiKey,
                    visible = { module.config.provider == ConfigManager.PROVIDER_MICROSOFT },
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    value = { module.config.microsoftApiKey },
                    summary = { SettingsOptions.secretSummary(module.config.microsoftApiKey) },
                    onSubmitted = {
                        module.config.microsoftApiKey = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.microsoft_region",
                    title = module.res.getString(R.string.microsoft_region),
                    icon = SettingsIcon.Language,
                    visible = { module.config.provider == ConfigManager.PROVIDER_MICROSOFT },
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    value = { module.config.microsoftRegion },
                    summary = { SettingsOptions.textOrNotSet(module.config.microsoftRegion) },
                    onSubmitted = {
                        module.config.microsoftRegion = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_endpoint",
                    title = module.res.getString(R.string.openai_endpoint),
                    icon = SettingsIcon.Endpoint,
                    visible = ::isOpenAi,
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                    value = { module.config.openAiEndpoint },
                    summary = { SettingsOptions.textOrNotSet(module.config.openAiEndpoint) },
                    onSubmitted = {
                        module.config.openAiEndpoint = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_api_key",
                    title = module.res.getString(R.string.openai_api_key),
                    icon = SettingsIcon.ApiKey,
                    visible = ::isOpenAi,
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    value = { module.config.openAiApiKey },
                    summary = { SettingsOptions.secretSummary(module.config.openAiApiKey) },
                    onSubmitted = {
                        module.config.openAiApiKey = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_model",
                    title = module.res.getString(R.string.openai_model),
                    icon = SettingsIcon.Model,
                    visible = ::isOpenAi,
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    value = { module.config.openAiModel },
                    summary = { SettingsOptions.textOrNotSet(module.config.openAiModel) },
                    onSubmitted = {
                        module.config.openAiModel = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.openai_presets",
                    title = module.res.getString(R.string.openai_presets_title),
                    icon = SettingsIcon.Presets,
                    visible = ::isOpenAi,
                    summary = { PromptSettings.presetsSummary() },
                    action = SettingsAction.ManagePresets,
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.test_connectivity",
                    title = module.res.getString(R.string.test_connectivity),
                    icon = SettingsIcon.NetworkCheck,
                    summary = { module.res.getString(R.string.test_connectivity_summary) },
                    action = SettingsAction.TestConnectivity,
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.request_timeout_ms",
                    title = module.res.getString(R.string.request_timeout_title),
                    icon = SettingsIcon.Timeout,
                    options = PromptSettings.requestTimeoutOptions(),
                    selectedValue = { module.config.requestTimeoutMs.toString() },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.requestTimeoutOptions(),
                            module.config.requestTimeoutMs.toString(),
                        )
                    },
                    onSelected = { value ->
                        value.toIntOrNull()?.let { module.config.requestTimeoutMs = it }
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.max_retries",
                    title = module.res.getString(R.string.max_retries_title),
                    icon = SettingsIcon.Retry,
                    options = PromptSettings.maxRetriesOptions(),
                    selectedValue = { module.config.maxRetries.toString() },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.maxRetriesOptions(),
                            module.config.maxRetries.toString(),
                        )
                    },
                    onSelected = { value ->
                        value.toIntOrNull()?.let { module.config.maxRetries = it }
                    },
                ),
            ),
        )

    fun translationScreen(): SettingsScreenNode =
        SettingsScreenNode(
            key = "$ENTRY_KEY.screen_translation",
            title = module.res.getString(R.string.screen_translation_title),
            icon = SettingsIcon.TranslationMode,
            summary = { PromptSettings.translationScreenSummary() },
            children = listOf(
                CategorySettingsNode(
                    key = "$ENTRY_KEY.cat_translation_display",
                    title = module.res.getString(R.string.category_translation_display),
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.target_language",
                    title = module.res.getString(R.string.target_language),
                    icon = SettingsIcon.Language,
                    options = SettingsOptions.targetLanguages,
                    selectedValue = { module.config.targetLanguage },
                    selectedLabel = { SettingsOptions.languageLabel(module.config.targetLanguage) },
                    onSelected = {
                        module.config.targetLanguage = it
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.skip_languages",
                    title = module.res.getString(R.string.skip_languages),
                    icon = SettingsIcon.Language,
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    value = { module.config.skipLanguages },
                    summary = {
                        module.config.skipLanguages.ifBlank {
                            module.res.getString(R.string.skip_languages_empty)
                        }
                    },
                    onSubmitted = { raw ->
                        val valid = LinkedHashSet<String>()
                        val invalid = ArrayList<String>()
                        for (token in raw.split(skipLanguagesSplitRegex)) {
                            val trimmed = token.trim()
                            if (trimmed.isEmpty()) continue
                            val normalized = CaptionLanguageState.normalizeLanguageCode(trimmed)
                            if (normalized != null) {
                                valid.add(normalized)
                            } else {
                                invalid.add(trimmed)
                            }
                        }
                        module.config.skipLanguages = valid.joinToString(", ")
                        if (invalid.isNotEmpty()) {
                            DegradeNotifier.notifyInvalidLanguageCodes(invalid.joinToString(", "))
                        }
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.subtitle_mode",
                    title = module.res.getString(R.string.subtitle_mode),
                    icon = SettingsIcon.Subtitle,
                    options = SettingsOptions.subtitleMode,
                    selectedValue = { module.config.subtitleMode },
                    selectedLabel = { SettingsOptions.subtitleModeLabel(module.config.subtitleMode) },
                    onSelected = {
                        module.config.subtitleMode = it
                        CaptionHook.reapplyVisibleStyle()
                    },
                ),
                SwitchSettingsNode(
                    key = "$ENTRY_KEY.bilingual_style_enabled",
                    title = module.res.getString(R.string.bilingual_style_enabled),
                    icon = SettingsIcon.SubtitleStyle,
                    visible = { module.config.subtitleMode != ConfigManager.SUBTITLE_TRANSLATION_ONLY },
                    checked = { module.config.bilingualStyleEnabled },
                    summary = {
                        if (module.config.bilingualStyleEnabled) {
                            module.res.getString(R.string.bilingual_style_enabled_summary)
                        } else {
                            module.res.getString(R.string.disabled)
                        }
                    },
                    onChanged = {
                        module.config.bilingualStyleEnabled = it
                        CaptionHook.reapplyVisibleStyle()
                    },
                ),
                SwitchSettingsNode(
                    key = "$ENTRY_KEY.subtitle_center_align_enabled",
                    title = module.res.getString(R.string.subtitle_center_align_enabled),
                    icon = SettingsIcon.SubtitleStyle,
                    checked = { module.config.subtitleCenterAlignEnabled },
                    summary = {
                        if (module.config.subtitleCenterAlignEnabled) {
                            module.res.getString(R.string.subtitle_center_align_enabled_summary)
                        } else {
                            module.res.getString(R.string.disabled)
                        }
                    },
                    onChanged = {
                        module.config.subtitleCenterAlignEnabled = it
                        CaptionHook.reapplyVisibleStyle()
                    },
                ),
                SwitchSettingsNode(
                    key = "$ENTRY_KEY.watch_page_only_enabled",
                    title = module.res.getString(R.string.watch_page_only_enabled),
                    icon = SettingsIcon.WatchPageOnly,
                    checked = { module.config.watchPageOnlyEnabled },
                    summary = {
                        if (module.config.watchPageOnlyEnabled) {
                            module.res.getString(R.string.watch_page_only_enabled_summary)
                        } else {
                            module.res.getString(R.string.disabled)
                        }
                    },
                    onChanged = {
                        module.config.watchPageOnlyEnabled = it
                        PlayerModeGuard.onSettingChanged(it)
                        CaptionHook.reapplyVisibleStyle()
                    },
                ),
                CategorySettingsNode(
                    key = "$ENTRY_KEY.cat_translation_batch",
                    title = module.res.getString(R.string.category_translation_batch),
                    visible = ::isOpenAi,
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.openai_translation_mode",
                    title = module.res.getString(R.string.openai_translation_mode),
                    icon = SettingsIcon.TranslationMode,
                    visible = ::isOpenAi,
                    options = PromptSettings.translationModeOptions(),
                    selectedValue = { module.config.openAiTranslationMode },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.translationModeOptions(),
                            module.config.openAiTranslationMode,
                        )
                    },
                    onSelected = {
                        module.config.openAiTranslationMode = it
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.probe_lines",
                    title = module.res.getString(R.string.probe_lines),
                    icon = SettingsIcon.Probe,
                    visible = ::isBatchContextMode,
                    options = PromptSettings.probeLinesOptions(),
                    selectedValue = { module.config.probeLines.toString() },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.probeLinesOptions(),
                            module.config.probeLines.toString(),
                        )
                    },
                    onSelected = { value ->
                        value.toIntOrNull()?.let { module.config.probeLines = it }
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.debounce_ms",
                    title = module.res.getString(R.string.debounce_delay),
                    icon = SettingsIcon.Debounce,
                    visible = ::isBatchContextMode,
                    options = PromptSettings.debounceMsOptions(),
                    selectedValue = { module.config.debounceMs.toString() },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.debounceMsOptions(),
                            module.config.debounceMs.toString(),
                        )
                    },
                    onSelected = { value ->
                        value.toLongOrNull()?.let { module.config.debounceMs = it }
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.batch_size",
                    title = module.res.getString(R.string.batch_size),
                    icon = SettingsIcon.BatchSize,
                    visible = ::isBatchContextMode,
                    options = PromptSettings.batchSizeOptions(),
                    selectedValue = { module.config.batchSize.toString() },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.batchSizeOptions(),
                            module.config.batchSize.toString(),
                        )
                    },
                    onSelected = { value ->
                        value.toIntOrNull()?.let {
                            module.config.batchSize = it
                            TranslationScheduler.onConfigChanged()
                        }
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.prefetch_chunks",
                    title = module.res.getString(R.string.prefetch_chunks),
                    icon = SettingsIcon.Prefetch,
                    visible = ::isBatchContextMode,
                    options = PromptSettings.prefetchChunksOptions(),
                    selectedValue = { module.config.prefetchChunks.toString() },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.prefetchChunksOptions(),
                            module.config.prefetchChunks.toString(),
                        )
                    },
                    onSelected = { value ->
                        value.toIntOrNull()?.let { module.config.prefetchChunks = it }
                    },
                ),
                CategorySettingsNode(
                    key = "$ENTRY_KEY.cat_translation_model",
                    title = module.res.getString(R.string.category_translation_model),
                    visible = ::isOpenAi,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_temperature",
                    title = module.res.getString(R.string.openai_temperature),
                    icon = SettingsIcon.Temperature,
                    visible = ::isOpenAi,
                    inputType = DECIMAL_INPUT_TYPE,
                    value = { module.config.openAiTemperature },
                    summary = { PromptSettings.temperatureSummary(module.config.openAiTemperature) },
                    onSubmitted = {
                        module.config.openAiTemperature = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                SelectionSettingsNode(
                    key = "$ENTRY_KEY.openai_thinking",
                    title = module.res.getString(R.string.openai_thinking),
                    icon = SettingsIcon.Thinking,
                    visible = ::isOpenAi,
                    options = PromptSettings.thinkingOptions(),
                    selectedValue = { module.config.openAiThinking },
                    selectedLabel = {
                        PromptSettings.labelFor(
                            PromptSettings.thinkingOptions(),
                            module.config.openAiThinking,
                        )
                    },
                    onSelected = {
                        module.config.openAiThinking = it
                        TranslationScheduler.onConfigChanged()
                    },
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_thinking_off_params",
                    title = module.res.getString(R.string.openai_thinking_off_params),
                    icon = SettingsIcon.Endpoint,
                    visible = { isOpenAi() && module.config.openAiThinking == ConfigManager.THINKING_OFF },
                    inputType = MULTILINE_INPUT_TYPE,
                    value = { module.config.openAiThinkingOffParams },
                    summary = { PromptSettings.paramsSummary(module.config.openAiThinkingOffParams) },
                    onSubmitted = {
                        module.config.openAiThinkingOffParams = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                    multiLine = true,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_thinking_on_params",
                    title = module.res.getString(R.string.openai_thinking_on_params),
                    icon = SettingsIcon.Endpoint,
                    visible = { isOpenAi() && module.config.openAiThinking == ConfigManager.THINKING_ON },
                    inputType = MULTILINE_INPUT_TYPE,
                    value = { module.config.openAiThinkingOnParams },
                    summary = { PromptSettings.paramsSummary(module.config.openAiThinkingOnParams) },
                    onSubmitted = {
                        module.config.openAiThinkingOnParams = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                    multiLine = true,
                ),
                SwitchSettingsNode(
                    key = "$ENTRY_KEY.glossary_enabled",
                    title = module.res.getString(R.string.glossary_enabled),
                    icon = SettingsIcon.Glossary,
                    visible = ::isOpenAi,
                    checked = { module.config.glossaryEnabled },
                    summary = { SettingsOptions.enabledSummary(module.config.glossaryEnabled) },
                    onChanged = {
                        module.config.glossaryEnabled = it
                        TranslationScheduler.onConfigChanged()
                    },
                    syncsScreenInPlace = true,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.glossary_entries",
                    title = module.res.getString(R.string.glossary_entries_title),
                    icon = SettingsIcon.Prompt,
                    visible = { isOpenAi() && module.config.glossaryEnabled },
                    inputType = MULTILINE_INPUT_TYPE,
                    value = { module.config.glossaryText },
                    summary = { PromptSettings.glossaryEntriesSummary() },
                    onSubmitted = {
                        module.config.glossaryText = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                    multiLine = true,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_system_prompt",
                    title = module.res.getString(R.string.openai_system_prompt),
                    icon = SettingsIcon.Prompt,
                    visible = ::isOpenAi,
                    inputType = MULTILINE_INPUT_TYPE,
                    value = { module.config.openAiSystemPrompt },
                    summary = { PromptSettings.promptSummary(module.config.openAiSystemPrompt) },
                    onSubmitted = {
                        module.config.openAiSystemPrompt = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                    multiLine = true,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_user_prompt",
                    title = module.res.getString(R.string.openai_user_prompt),
                    icon = SettingsIcon.Prompt,
                    visible = ::isSingleLineMode,
                    inputType = MULTILINE_INPUT_TYPE,
                    value = { module.config.openAiUserPrompt },
                    summary = { PromptSettings.promptSummary(module.config.openAiUserPrompt) },
                    onSubmitted = {
                        module.config.openAiUserPrompt = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                    multiLine = true,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.openai_batch_prompt",
                    title = module.res.getString(R.string.openai_batch_prompt),
                    icon = SettingsIcon.Prompt,
                    visible = ::isBatchContextMode,
                    inputType = MULTILINE_INPUT_TYPE,
                    value = { module.config.openAiBatchPrompt },
                    summary = { PromptSettings.promptSummary(module.config.openAiBatchPrompt) },
                    onSubmitted = {
                        module.config.openAiBatchPrompt = it.trim()
                        TranslationScheduler.onConfigChanged()
                    },
                    multiLine = true,
                ),
            ),
        )

    fun cacheUsageScreen(): SettingsScreenNode =
        SettingsScreenNode(
            key = "$ENTRY_KEY.screen_cache_usage",
            title = module.res.getString(R.string.screen_cache_usage_title),
            icon = SettingsIcon.Cache,
            summary = { PromptSettings.cacheUsageScreenSummary() },
            children = listOf(
                SwitchSettingsNode(
                    key = "$ENTRY_KEY.local_cache_enabled",
                    title = module.res.getString(R.string.local_cache_enabled),
                    icon = SettingsIcon.Cache,
                    checked = { module.config.localCacheEnabled },
                    summary = { SettingsOptions.enabledSummary(module.config.localCacheEnabled) },
                    onChanged = { module.config.localCacheEnabled = it },
                    syncsScreenInPlace = true,
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.clear_local_cache",
                    title = module.res.getString(R.string.clear_local_cache),
                    icon = SettingsIcon.ClearCache,
                    visible = { module.config.localCacheEnabled || TranslationCache.stats().entryCount > 0L },
                    summary = { PromptSettings.cacheStatsSummary() },
                    action = SettingsAction.ClearCache,
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.token_usage",
                    title = module.res.getString(R.string.token_usage_title),
                    icon = SettingsIcon.TokenUsage,
                    summary = { PromptSettings.tokenUsageSummary() },
                    action = SettingsAction.ShowTokenUsage,
                ),
                TextSettingsNode(
                    key = "$ENTRY_KEY.daily_token_budget",
                    title = module.res.getString(R.string.daily_budget_title),
                    icon = SettingsIcon.Budget,
                    inputType = INTEGER_INPUT_TYPE,
                    value = { module.config.dailyTokenBudget.takeIf { it > 0L }?.toString().orEmpty() },
                    summary = { PromptSettings.dailyBudgetSummary() },
                    onSubmitted = { raw ->
                        val parsed = raw.trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                        module.config.dailyTokenBudget = parsed
                    },
                ),
            ),
        )

    fun diagnosticsScreen(): SettingsScreenNode =
        SettingsScreenNode(
            key = "$ENTRY_KEY.screen_diagnostics",
            title = module.res.getString(R.string.screen_diagnostics_title),
            icon = SettingsIcon.Diagnostics,
            summary = { PromptSettings.diagnosticsScreenSummary() },
            children = listOf(
                ActionSettingsNode(
                    key = "$ENTRY_KEY.export_config",
                    title = module.res.getString(R.string.export_config_title),
                    icon = SettingsIcon.ExportConfig,
                    summary = { module.res.getString(R.string.export_config_summary) },
                    action = SettingsAction.ExportConfig,
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.import_config",
                    title = module.res.getString(R.string.import_config_title),
                    icon = SettingsIcon.ImportConfig,
                    summary = { module.res.getString(R.string.import_config_summary) },
                    action = SettingsAction.ImportConfig,
                ),
                SwitchSettingsNode(
                    key = "$ENTRY_KEY.debug_log_enabled",
                    title = module.res.getString(R.string.debug_log_enabled),
                    icon = SettingsIcon.DebugLog,
                    checked = { module.config.debugLogEnabled },
                    summary = { SettingsOptions.enabledSummary(module.config.debugLogEnabled) },
                    onChanged = { module.config.debugLogEnabled = it },
                    syncsScreenInPlace = true,
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.export_debug_log",
                    title = module.res.getString(R.string.export_debug_log),
                    icon = SettingsIcon.ExportLog,
                    visible = { module.config.debugLogEnabled || FileLogger.stats().exists },
                    summary = { PromptSettings.debugLogStatsSummary() },
                    action = SettingsAction.ExportLog,
                ),
                ActionSettingsNode(
                    key = "$ENTRY_KEY.clear_debug_log",
                    title = module.res.getString(R.string.clear_debug_log),
                    icon = SettingsIcon.ClearLog,
                    visible = { FileLogger.stats().exists },
                    summary = { module.res.getString(R.string.clear_debug_log_summary) },
                    action = SettingsAction.ClearLog,
                ),
            ),
        )
}
