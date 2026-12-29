package icu.nullptr.polyglot.youtube.settings

import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.captions.TranslationScheduler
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
                add(CustomSettingsNodes.serviceScreen())
                add(CustomSettingsNodes.translationScreen())
                add(CustomSettingsNodes.cacheUsageScreen())
                add(CustomSettingsNodes.diagnosticsScreen())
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
    val summary: (() -> CharSequence)? = null,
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
    val syncsScreenInPlace: Boolean = false,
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

internal data class CategorySettingsNode(
    override val key: String,
    override val title: CharSequence,
    override val visible: () -> Boolean = { true },
) : SettingsNode {
    override val icon: SettingsIcon? = null
}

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
        is SettingsScreenNode -> summary?.invoke()
        is CategorySettingsNode -> null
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
    Diagnostics(R.drawable.outline_build_24),
    Timeout(R.drawable.outline_hourglass_24),
    Retry(R.drawable.outline_refresh_24),
    WatchPageOnly(R.drawable.outline_ondemand_video_24),
}
