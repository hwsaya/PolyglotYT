package icu.nullptr.polyglot.youtube.settings

import android.text.InputType
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.captions.TranslationScheduler
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.SettingsOption
import icu.nullptr.polyglot.settings.SettingsOptions

internal object PolyglotSettingsTree {
    fun root(): SettingsScreenNode =
        SettingsScreenNode(
            key = "$ENTRY_KEY.screen",
            title = ENTRY_TITLE,
            children = buildList {
                addAll(CustomSettingsNodes.hookWarningNodes())
                add(
                    SwitchSettingsNode(
                        key = "$ENTRY_KEY.enabled",
                        title = module.res.getString(R.string.enable_module),
                        icon = SettingsIcon.Enable,
                        checked = { module.config.enabled },
                        summary = { SettingsOptions.enabledSummary(module.config.enabled) },
                        onChanged = {
                            module.config.enabled = it
                            TranslationScheduler.onEnabledChanged(it)
                        },
                    ),
                )
                add(
                    ActionSettingsNode(
                        key = "$ENTRY_KEY.test_connectivity",
                        title = module.res.getString(R.string.test_connectivity),
                        icon = SettingsIcon.NetworkCheck,
                        summary = { module.res.getString(R.string.test_connectivity_summary) },
                        action = SettingsAction.TestConnectivity,
                    ),
                )
                add(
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
                )
                add(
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
                )
                add(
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
                )
                add(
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
                )
                add(
                    TextSettingsNode(
                        key = "$ENTRY_KEY.openai_endpoint",
                        title = module.res.getString(R.string.openai_endpoint),
                        icon = SettingsIcon.Endpoint,
                        visible = { module.config.provider == ConfigManager.PROVIDER_OPENAI },
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
                        value = { module.config.openAiEndpoint },
                        summary = { SettingsOptions.textOrNotSet(module.config.openAiEndpoint) },
                        onSubmitted = {
                            module.config.openAiEndpoint = it.trim()
                            TranslationScheduler.onConfigChanged()
                        },
                    ),
                )
                add(
                    TextSettingsNode(
                        key = "$ENTRY_KEY.openai_api_key",
                        title = module.res.getString(R.string.openai_api_key),
                        icon = SettingsIcon.ApiKey,
                        visible = { module.config.provider == ConfigManager.PROVIDER_OPENAI },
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
                )
                add(
                    TextSettingsNode(
                        key = "$ENTRY_KEY.openai_model",
                        title = module.res.getString(R.string.openai_model),
                        icon = SettingsIcon.Model,
                        visible = { module.config.provider == ConfigManager.PROVIDER_OPENAI },
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                        value = { module.config.openAiModel },
                        summary = { SettingsOptions.textOrNotSet(module.config.openAiModel) },
                        onSubmitted = {
                            module.config.openAiModel = it.trim()
                            TranslationScheduler.onConfigChanged()
                        },
                    ),
                )
                addAll(CustomSettingsNodes.openAiNodes())
                add(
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
                )
                add(
                    SelectionSettingsNode(
                        key = "$ENTRY_KEY.subtitle_mode",
                        title = module.res.getString(R.string.subtitle_mode),
                        icon = SettingsIcon.Subtitle,
                        options = SettingsOptions.subtitleMode,
                        selectedValue = { module.config.subtitleMode },
                        selectedLabel = { SettingsOptions.subtitleModeLabel(module.config.subtitleMode) },
                        onSelected = { module.config.subtitleMode = it },
                    ),
                )
                addAll(CustomSettingsNodes.bilingualStyleNodes())
                addAll(CustomSettingsNodes.cacheNodes())
                addAll(CustomSettingsNodes.diagnosticsNodes())
            },
        )
}

internal sealed interface SettingsNode {
    val key: String
    val title: CharSequence
    val icon: SettingsIcon?
    val visible: () -> Boolean
}

internal data class SettingsScreenNode(
    override val key: String,
    override val title: CharSequence,
    override val icon: SettingsIcon? = null,
    override val visible: () -> Boolean = { true },
    val children: List<SettingsNode>,
) : SettingsNode

internal data class SwitchSettingsNode(
    override val key: String,
    override val title: CharSequence,
    override val icon: SettingsIcon? = null,
    override val visible: () -> Boolean = { true },
    val checked: () -> Boolean,
    val summary: () -> CharSequence,
    val onChanged: (Boolean) -> Unit,
    val rebuildsScreen: Boolean = false,
) : SettingsNode

internal data class SelectionSettingsNode(
    override val key: String,
    override val title: CharSequence,
    override val icon: SettingsIcon? = null,
    override val visible: () -> Boolean = { true },
    val options: List<SettingsOption>,
    val selectedValue: () -> String,
    val selectedLabel: () -> CharSequence,
    val onSelected: (String) -> Unit,
) : SettingsNode

internal data class TextSettingsNode(
    override val key: String,
    override val title: CharSequence,
    override val icon: SettingsIcon? = null,
    override val visible: () -> Boolean = { true },
    val inputType: Int,
    val value: () -> String,
    val summary: () -> CharSequence,
    val onSubmitted: (String) -> Unit,
    val multiLine: Boolean = false,
) : SettingsNode

internal data class ActionSettingsNode(
    override val key: String,
    override val title: CharSequence,
    override val icon: SettingsIcon? = null,
    override val visible: () -> Boolean = { true },
    val summary: () -> CharSequence,
    val action: SettingsAction,
) : SettingsNode

internal enum class SettingsAction {
    TestConnectivity,
    ClearCache,
    ShowTokenUsage,
    ExportLog,
    ClearLog,
    ManagePresets,
    ExportConfig,
    ImportConfig,
    ShowHookStatus,
}

internal fun SettingsNode.summary(): CharSequence? =
    when (this) {
        is SwitchSettingsNode -> summary()
        is SelectionSettingsNode -> selectedLabel()
        is TextSettingsNode -> summary()
        is ActionSettingsNode -> summary()
        is SettingsScreenNode -> null
    }

internal enum class SettingsIcon(val drawableRes: Int) {
    Entry(R.drawable.outline_translate_24),
    Enable(R.drawable.outline_check_circle_24),
    Service(R.drawable.outline_linked_services_24),
    Endpoint(R.drawable.outline_data_object_24),
    ApiKey(R.drawable.outline_key_24),
    Model(R.drawable.outline_deployed_code_24),
    NetworkCheck(R.drawable.outline_network_check_24),
    Language(R.drawable.outline_language_24),
    Subtitle(R.drawable.outline_closed_caption_24),
    TranslationMode(R.drawable.outline_tune_24),
    Probe(R.drawable.outline_bolt_24),
    Debounce(R.drawable.outline_timer_24),
    BatchSize(R.drawable.outline_view_agenda_24),
    Prefetch(R.drawable.outline_fast_forward_24),
    Thinking(R.drawable.outline_psychology_24),
    Prompt(R.drawable.outline_chat_24),
    Cache(R.drawable.outline_database_24),
    ClearCache(R.drawable.outline_delete_sweep_24),
    TokenUsage(R.drawable.outline_bar_chart_24),
    DebugLog(R.drawable.outline_bug_report_24),
    ExportLog(R.drawable.outline_download_24),
    ClearLog(R.drawable.outline_delete_24),
    Presets(R.drawable.outline_bookmarks_24),
    Temperature(R.drawable.outline_thermostat_24),
    ExportConfig(R.drawable.outline_upload_24),
    ImportConfig(R.drawable.outline_file_open_24),
    Warning(R.drawable.outline_warning_24),
    Glossary(R.drawable.outline_menu_book_24),
    Budget(R.drawable.outline_savings_24),
    SubtitleStyle(R.drawable.outline_format_size_24),
}
