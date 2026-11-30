package icu.nullptr.polyglot.youtube.settings

import android.text.InputType
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.PromptSettings
import icu.nullptr.polyglot.settings.SettingsOptions
import icu.nullptr.polyglot.translate.TranslationCache
import icu.nullptr.polyglot.util.FileLogger

/**
 * Custom settings nodes kept in a separate file from SettingsTree.kt to minimize merge conflicts.
 */
internal object CustomSettingsNodes {
    private const val PROMPT_INPUT_TYPE =
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

    private const val JSON_INPUT_TYPE =
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS

    private fun isOpenAi(): Boolean =
        module.config.provider == ConfigManager.PROVIDER_OPENAI

    private fun isBatchContextMode(): Boolean =
        isOpenAi() && module.config.openAiTranslationMode == ConfigManager.TRANSLATION_MODE_BATCH_CONTEXT

    private fun isSingleLineMode(): Boolean =
        isOpenAi() && module.config.openAiTranslationMode == ConfigManager.TRANSLATION_MODE_SINGLE_LINE

    fun openAiNodes(): List<SettingsNode> =
        listOf(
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
                onSelected = { module.config.openAiTranslationMode = it },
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
                    value.toIntOrNull()?.let { module.config.batchSize = it }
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
                onSelected = { module.config.openAiThinking = it },
            ),
            TextSettingsNode(
                key = "$ENTRY_KEY.openai_thinking_off_params",
                title = module.res.getString(R.string.openai_thinking_off_params),
                icon = SettingsIcon.Endpoint,
                visible = { isOpenAi() && module.config.openAiThinking == ConfigManager.THINKING_OFF },
                inputType = JSON_INPUT_TYPE,
                value = { module.config.openAiThinkingOffParams },
                summary = { PromptSettings.paramsSummary(module.config.openAiThinkingOffParams) },
                onSubmitted = { module.config.openAiThinkingOffParams = it.trim() },
                multiLine = true,
            ),
            TextSettingsNode(
                key = "$ENTRY_KEY.openai_thinking_on_params",
                title = module.res.getString(R.string.openai_thinking_on_params),
                icon = SettingsIcon.Endpoint,
                visible = { isOpenAi() && module.config.openAiThinking == ConfigManager.THINKING_ON },
                inputType = JSON_INPUT_TYPE,
                value = { module.config.openAiThinkingOnParams },
                summary = { PromptSettings.paramsSummary(module.config.openAiThinkingOnParams) },
                onSubmitted = { module.config.openAiThinkingOnParams = it.trim() },
                multiLine = true,
            ),
            TextSettingsNode(
                key = "$ENTRY_KEY.openai_system_prompt",
                title = module.res.getString(R.string.openai_system_prompt),
                icon = SettingsIcon.Prompt,
                visible = ::isOpenAi,
                inputType = PROMPT_INPUT_TYPE,
                value = { module.config.openAiSystemPrompt },
                summary = { PromptSettings.promptSummary(module.config.openAiSystemPrompt) },
                onSubmitted = { module.config.openAiSystemPrompt = it.trim() },
                multiLine = true,
            ),
            TextSettingsNode(
                key = "$ENTRY_KEY.openai_user_prompt",
                title = module.res.getString(R.string.openai_user_prompt),
                icon = SettingsIcon.Prompt,
                visible = ::isSingleLineMode,
                inputType = PROMPT_INPUT_TYPE,
                value = { module.config.openAiUserPrompt },
                summary = { PromptSettings.promptSummary(module.config.openAiUserPrompt) },
                onSubmitted = { module.config.openAiUserPrompt = it.trim() },
                multiLine = true,
            ),
            TextSettingsNode(
                key = "$ENTRY_KEY.openai_batch_prompt",
                title = module.res.getString(R.string.openai_batch_prompt),
                icon = SettingsIcon.Prompt,
                visible = ::isBatchContextMode,
                inputType = PROMPT_INPUT_TYPE,
                value = { module.config.openAiBatchPrompt },
                summary = { PromptSettings.promptSummary(module.config.openAiBatchPrompt) },
                onSubmitted = { module.config.openAiBatchPrompt = it.trim() },
                multiLine = true,
            ),
        )

    fun cacheNodes(): List<SettingsNode> =
        listOf(
            SwitchSettingsNode(
                key = "$ENTRY_KEY.local_cache_enabled",
                title = module.res.getString(R.string.local_cache_enabled),
                icon = SettingsIcon.Cache,
                checked = { module.config.localCacheEnabled },
                summary = { SettingsOptions.enabledSummary(module.config.localCacheEnabled) },
                onChanged = { module.config.localCacheEnabled = it },
                rebuildsScreen = true,
            ),
            ActionSettingsNode(
                key = "$ENTRY_KEY.clear_local_cache",
                title = module.res.getString(R.string.clear_local_cache),
                icon = SettingsIcon.ClearCache,
                visible = { module.config.localCacheEnabled || TranslationCache.stats().entryCount > 0L },
                summary = { PromptSettings.cacheStatsSummary() },
                action = SettingsAction.ClearCache,
            ),
        )

    fun diagnosticsNodes(): List<SettingsNode> =
        listOf(
            ActionSettingsNode(
                key = "$ENTRY_KEY.token_usage",
                title = module.res.getString(R.string.token_usage_title),
                icon = SettingsIcon.TokenUsage,
                summary = { PromptSettings.tokenUsageSummary() },
                action = SettingsAction.ShowTokenUsage,
            ),
            SwitchSettingsNode(
                key = "$ENTRY_KEY.debug_log_enabled",
                title = module.res.getString(R.string.debug_log_enabled),
                icon = SettingsIcon.DebugLog,
                checked = { module.config.debugLogEnabled },
                summary = { SettingsOptions.enabledSummary(module.config.debugLogEnabled) },
                onChanged = { module.config.debugLogEnabled = it },
                rebuildsScreen = true,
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
        )
}
