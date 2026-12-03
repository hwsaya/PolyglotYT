package icu.nullptr.polyglot.youtube.settings

import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Handler
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.ConfigTransfer
import icu.nullptr.polyglot.settings.OpenAiPreset
import icu.nullptr.polyglot.settings.PromptSettings
import icu.nullptr.polyglot.translate.ConnectivityTestResult
import icu.nullptr.polyglot.translate.ConnectivityTester
import icu.nullptr.polyglot.translate.TokenUsageTracker
import icu.nullptr.polyglot.translate.TranslationCache
import icu.nullptr.polyglot.util.FileLogger
import icu.nullptr.polyglot.util.HookStatus
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal class SettingsDialogs(
    private val dialogContextProvider: () -> Context,
    private val mainHandler: Handler,
    private val onSyncScreen: () -> Unit,
    private val onRefreshSummaries: () -> Unit,
) {
    private val connectivityTestRunning = AtomicBoolean(false)

    fun openSelectionDialog(node: SelectionSettingsNode) {
        val labels = node.options.map { it.label as CharSequence }.toTypedArray()
        val checkedIndex = node.options.indexOfFirst { it.value == node.selectedValue() }
        AlertDialog.Builder(themedDialogContext())
            .setTitle(node.title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val option = node.options.getOrNull(which) ?: return@setSingleChoiceItems
                if (option.value != node.selectedValue()) {
                    node.onSelected(option.value)
                    onSyncScreen()
                } else {
                    onRefreshSummaries()
                }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun openTextInputDialog(node: TextSettingsNode) {
        val dialogContext = themedDialogContext()
        val input = EditText(dialogContext).apply {
            inputType = node.inputType
            if (node.multiLine) {
                setSingleLine(false)
                minLines = 6
                maxLines = 14
                gravity = Gravity.TOP or Gravity.START
                isVerticalScrollBarEnabled = true
            } else {
                setSingleLine(true)
            }
            setText(node.value())
            setSelection(text?.length ?: 0)
        }
        val container = wrapInputInContainer(dialogContext, input)
        val dialog = AlertDialog.Builder(dialogContext)
            .setTitle(node.title)
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                node.onSubmitted(input.text?.toString().orEmpty())
                onSyncScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    fun handleAction(action: SettingsAction) {
        when (action) {
            SettingsAction.TestConnectivity -> testConnectivity()
            SettingsAction.ClearCache -> clearLocalCache()
            SettingsAction.ShowTokenUsage -> showTokenUsageDialog()
            SettingsAction.ExportLog -> exportDebugLog()
            SettingsAction.ClearLog -> clearDebugLog()
            SettingsAction.ManagePresets -> openPresetsDialog()
            SettingsAction.ExportConfig -> openExportConfigDialog()
            SettingsAction.ImportConfig -> openImportConfigDialog()
            SettingsAction.ShowHookStatus -> showHookStatusDialog()
        }
    }

    private fun showHookStatusDialog() {
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.hook_status_warning_title))
            .setMessage(HookStatus.detailMessage())
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openPresetsDialog() {
        val dialogContext = themedDialogContext()
        val presets = ConfigTransfer.loadPresets()
        val isNight = isNightMode(dialogContext)
        val primaryColor = if (isNight) 0xFFEAEAEA.toInt() else 0xFF1F1F1F.toInt()
        val secondaryColor = if (isNight) 0xFFA8A8A8.toInt() else 0xFF666666.toInt()
        val badgeColor = if (isNight) 0xFF8AB4F8.toInt() else 0xFF1A73E8.toInt()
        val dividerColor = if (isNight) 0x29FFFFFF else 0x1F000000

        val density = dialogContext.resources.displayMetrics.density
        val padH = (20 * density).roundToInt()
        val padV = (12 * density).roundToInt()
        val dividerH = maxOf(1, (1 * density).roundToInt())

        val listContainer = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (6 * density).roundToInt(), 0, (4 * density).roundToInt())
        }

        var listDialog: AlertDialog? = null

        if (presets.isEmpty()) {
            listContainer.addView(
                TextView(dialogContext).apply {
                    text = module.res.getString(R.string.presets_dialog_empty_hint)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTextColor(secondaryColor)
                    setPadding(padH, (18 * density).roundToInt(), padH, (18 * density).roundToInt())
                },
            )
        } else {
            val selectableBg = TypedValue()
            val hasSelectableBg = dialogContext.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                selectableBg,
                true,
            )
            presets.forEachIndexed { index, preset ->
                val row = LinearLayout(dialogContext).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(padH, padV, padH, padV)
                    isClickable = true
                    isFocusable = true
                    if (hasSelectableBg && selectableBg.resourceId != 0) {
                        setBackgroundResource(selectableBg.resourceId)
                    }
                    setOnClickListener {
                        listDialog?.dismiss()
                        openPresetActionDialog(preset)
                    }
                }

                val titleBuilder = SpannableStringBuilder(preset.name)
                if (ConfigTransfer.isCurrentPreset(preset)) {
                    val badge = "  ${module.res.getString(R.string.preset_current_badge)}"
                    val start = titleBuilder.length
                    titleBuilder.append(badge)
                    titleBuilder.setSpan(
                        ForegroundColorSpan(badgeColor),
                        start,
                        titleBuilder.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    titleBuilder.setSpan(
                        RelativeSizeSpan(0.82f),
                        start,
                        titleBuilder.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    titleBuilder.setSpan(
                        StyleSpan(Typeface.BOLD),
                        start,
                        titleBuilder.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }

                val titleView = TextView(dialogContext).apply {
                    text = titleBuilder
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(primaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                row.addView(titleView)

                val modelText = preset.model.trim().ifEmpty { "-" }
                val hostText = extractEndpointHost(preset.endpoint)
                val subtitleText = if (hostText.isNotEmpty()) "$modelText · $hostText" else modelText
                val subtitleView = TextView(dialogContext).apply {
                    text = subtitleText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(secondaryColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, (3 * density).roundToInt(), 0, 0)
                }
                row.addView(subtitleView)

                listContainer.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )

                if (index < presets.lastIndex) {
                    val divider = View(dialogContext).apply {
                        setBackgroundColor(dividerColor)
                    }
                    listContainer.addView(
                        divider,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dividerH,
                        ).apply {
                            marginStart = padH
                            marginEnd = padH
                        },
                    )
                }
            }
        }

        val scrollView = ScrollView(dialogContext).apply {
            addView(
                listContainer,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        listDialog = AlertDialog.Builder(dialogContext)
            .setTitle(module.res.getString(R.string.openai_presets_title))
            .setView(scrollView)
            .setPositiveButton(module.res.getString(R.string.preset_action_add_new)) { _, _ ->
                if (presets.size >= ConfigTransfer.MAX_PRESET_COUNT) {
                    Toast.makeText(
                        baseContext(),
                        module.res.getString(R.string.preset_limit_reached_toast, ConfigTransfer.MAX_PRESET_COUNT),
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    openAddPresetDialog()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openPresetActionDialog(preset: OpenAiPreset) {
        val applyLabel = module.res.getString(R.string.preset_action_apply)
        val overwriteLabel = module.res.getString(R.string.preset_action_overwrite_current)
        val renameLabel = module.res.getString(R.string.preset_action_rename)
        val deleteLabel = module.res.getString(R.string.preset_action_delete)
        val actions = arrayOf<CharSequence>(applyLabel, overwriteLabel, renameLabel, deleteLabel)

        AlertDialog.Builder(themedDialogContext())
            .setTitle(preset.name)
            .setItems(actions) { _, which ->
                when (actions[which].toString()) {
                    applyLabel -> {
                        val applied = ConfigTransfer.applyPreset(preset.id)
                        if (applied != null) {
                            Toast.makeText(
                                baseContext(),
                                module.res.getString(R.string.preset_applied_toast, applied.name),
                                Toast.LENGTH_SHORT,
                            ).show()
                            onSyncScreen()
                        }
                    }
                    overwriteLabel -> {
                        val updated = ConfigTransfer.overwritePresetWithCurrent(preset.id)
                        if (updated != null) {
                            Toast.makeText(
                                baseContext(),
                                module.res.getString(R.string.preset_overwritten_toast, updated.name),
                                Toast.LENGTH_SHORT,
                            ).show()
                            onSyncScreen()
                        }
                    }
                    renameLabel -> openRenamePresetDialog(preset)
                    deleteLabel -> confirmDeletePreset(preset)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openAddPresetDialog() {
        val dialogContext = themedDialogContext()
        val defaultName = module.config.openAiModel.trim().ifEmpty {
            "Preset ${ConfigTransfer.loadPresets().size + 1}"
        }
        val input = EditText(dialogContext).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            setText(defaultName)
            setSelection(text?.length ?: 0)
        }
        val dialog = AlertDialog.Builder(dialogContext)
            .setTitle(module.res.getString(R.string.preset_add_name_prompt))
            .setView(wrapInputInContainer(dialogContext, input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val created = ConfigTransfer.addPresetFromCurrent(input.text?.toString().orEmpty())
                if (created != null) {
                    Toast.makeText(
                        baseContext(),
                        module.res.getString(R.string.preset_added_toast, created.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                    onSyncScreen()
                } else {
                    Toast.makeText(
                        baseContext(),
                        module.res.getString(R.string.preset_limit_reached_toast, ConfigTransfer.MAX_PRESET_COUNT),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun openRenamePresetDialog(preset: OpenAiPreset) {
        val dialogContext = themedDialogContext()
        val input = EditText(dialogContext).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            setText(preset.name)
            setSelection(text?.length ?: 0)
        }
        val dialog = AlertDialog.Builder(dialogContext)
            .setTitle(module.res.getString(R.string.preset_rename_prompt))
            .setView(wrapInputInContainer(dialogContext, input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val renamed = ConfigTransfer.renamePreset(preset.id, input.text?.toString().orEmpty())
                if (renamed != null) {
                    Toast.makeText(
                        baseContext(),
                        module.res.getString(R.string.preset_renamed_toast, renamed.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                    onSyncScreen()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun confirmDeletePreset(preset: OpenAiPreset) {
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.preset_action_delete))
            .setMessage(module.res.getString(R.string.preset_delete_confirm_message, preset.name))
            .setPositiveButton(module.res.getString(R.string.preset_action_delete)) { _, _ ->
                val removed = ConfigTransfer.deletePreset(preset.id)
                if (removed != null) {
                    Toast.makeText(
                        baseContext(),
                        module.res.getString(R.string.preset_deleted_toast, removed.name),
                        Toast.LENGTH_SHORT,
                    ).show()
                    onSyncScreen()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun extractEndpointHost(endpoint: String): String {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty()) return ""
        return runCatching { URL(trimmed).host.orEmpty() }.getOrDefault("")
    }

    private fun openExportConfigDialog() {
        val options = arrayOf<CharSequence>(
            module.res.getString(R.string.export_config_safe_option),
            module.res.getString(R.string.export_config_full_option),
        )
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.export_config_title))
            .setItems(options) { _, which ->
                exportConfig(includeSecrets = (which == 1))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportConfig(includeSecrets: Boolean) {
        val appContext = baseContext().applicationContext
        Thread(
            {
                val result = ConfigTransfer.exportToClipboardAndDownloads(
                    context = appContext,
                    includeSecrets = includeSecrets,
                )
                mainHandler.post {
                    result.onSuccess { path ->
                        val msgRes = if (includeSecrets) {
                            R.string.export_config_success_full
                        } else {
                            R.string.export_config_success_safe
                        }
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(msgRes, path),
                            Toast.LENGTH_LONG,
                        ).show()
                    }.onFailure { error ->
                        val reason = error.message ?: "Unknown error"
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(R.string.export_config_failed, reason),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            },
            EXPORT_CONFIG_THREAD_NAME,
        ).apply { isDaemon = true }.start()
    }

    private fun openImportConfigDialog() {
        val dialogContext = themedDialogContext()
        val prefill = ConfigTransfer.readClipboardJsonOrEmpty(baseContext())
        val input = EditText(dialogContext).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(false)
            minLines = 6
            maxLines = 14
            gravity = Gravity.TOP or Gravity.START
            isVerticalScrollBarEnabled = true
            hint = module.res.getString(R.string.import_config_hint)
            if (prefill.isNotEmpty()) {
                setText(prefill)
                setSelection(prefill.length)
            }
        }
        val dialog = AlertDialog.Builder(dialogContext)
            .setTitle(module.res.getString(R.string.import_config_title))
            .setView(wrapInputInContainer(dialogContext, input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val raw = input.text?.toString().orEmpty()
                ConfigTransfer.importFromJson(raw)
                    .onSuccess { count ->
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(R.string.import_config_success, count),
                            Toast.LENGTH_SHORT,
                        ).show()
                        onSyncScreen()
                    }
                    .onFailure { error ->
                        val reason = error.message ?: "Invalid JSON"
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(R.string.import_config_failed, reason),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun clearLocalCache() {
        val stats = TranslationCache.stats()
        if (stats.entryCount <= 0L) {
            Toast.makeText(
                baseContext(),
                module.res.getString(R.string.local_cache_empty),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val sizeText = formatBytes(stats.sizeBytes)
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.clear_local_cache))
            .setMessage(
                module.res.getString(
                    R.string.clear_local_cache_confirm_message,
                    stats.entryCount,
                    sizeText,
                ),
            )
            .setPositiveButton(module.res.getString(R.string.confirm_clear_action)) { _, _ ->
                val cleared = TranslationCache.clear()
                Toast.makeText(
                    baseContext(),
                    module.res.getString(R.string.clear_local_cache_done, cleared),
                    Toast.LENGTH_SHORT,
                ).show()
                onSyncScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showTokenUsageDialog() {
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.token_usage_title))
            .setMessage(PromptSettings.tokenUsageDetailMessage())
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(module.res.getString(R.string.token_usage_reset)) { _, _ ->
                confirmResetTokenUsage()
            }
            .show()
    }

    private fun confirmResetTokenUsage() {
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.token_usage_reset))
            .setMessage(module.res.getString(R.string.token_usage_reset_confirm_message))
            .setPositiveButton(module.res.getString(R.string.token_usage_reset)) { _, _ ->
                TokenUsageTracker.reset()
                Toast.makeText(
                    baseContext(),
                    module.res.getString(R.string.token_usage_reset_done),
                    Toast.LENGTH_SHORT,
                ).show()
                onRefreshSummaries()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun exportDebugLog() {
        val appContext = baseContext().applicationContext
        Thread(
            {
                val result = FileLogger.exportToDownloads(appContext)
                mainHandler.post {
                    result.onSuccess { path ->
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(R.string.export_debug_log_success, path),
                            Toast.LENGTH_LONG,
                        ).show()
                    }.onFailure { error ->
                        val reason = error.message ?: "Unknown error"
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(R.string.export_debug_log_failed, reason),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            },
            EXPORT_LOG_THREAD_NAME,
        ).apply { isDaemon = true }.start()
    }

    private fun clearDebugLog() {
        val stats = FileLogger.stats()
        if (!stats.exists) {
            Toast.makeText(
                baseContext(),
                module.res.getString(R.string.debug_log_empty),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val sizeText = formatBytes(stats.sizeBytes)
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.clear_debug_log))
            .setMessage(module.res.getString(R.string.clear_debug_log_confirm_message, sizeText))
            .setPositiveButton(module.res.getString(R.string.confirm_clear_action)) { _, _ ->
                FileLogger.clear()
                Toast.makeText(
                    baseContext(),
                    module.res.getString(R.string.clear_debug_log_done),
                    Toast.LENGTH_SHORT,
                ).show()
                onSyncScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun testConnectivity() {
        if (!connectivityTestRunning.compareAndSet(false, true)) {
            Toast.makeText(
                baseContext(),
                module.res.getString(R.string.connectivity_test_running),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        Toast.makeText(
            baseContext(),
            module.res.getString(R.string.connectivity_test_running),
            Toast.LENGTH_SHORT,
        ).show()
        Thread(
            {
                val result = ConnectivityTester.testCurrentProvider()
                mainHandler.post {
                    connectivityTestRunning.set(false)
                    showConnectivityTestResult(result)
                    onRefreshSummaries()
                }
            },
            CONNECTIVITY_TEST_THREAD_NAME,
        ).apply { isDaemon = true }.start()
    }

    private fun showConnectivityTestResult(result: ConnectivityTestResult) {
        val (title, message) = when (result) {
            is ConnectivityTestResult.Success -> {
                val response = result.response.compactForDialog().ifBlank { "OK" }
                module.res.getString(R.string.connectivity_test_success_title) to
                    module.res.getString(R.string.connectivity_test_success_message, response)
            }
            is ConnectivityTestResult.Failure ->
                module.res.getString(R.string.connectivity_test_failed_title) to result.message.compactForDialog()
        }
        AlertDialog.Builder(themedDialogContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun String.compactForDialog(): String =
        replace(Regex("\\s+"), " ")
            .trim()
            .let { text ->
                if (text.length <= MAX_CONNECTIVITY_RESULT_LENGTH) text
                else text.take(MAX_CONNECTIVITY_RESULT_LENGTH) + "..."
            }

    private fun baseContext(): Context = dialogContextProvider()

    private fun isNightMode(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun themedDialogContext(): Context {
        val base = baseContext()
        val themeRes = if (isNightMode(base)) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        return ContextThemeWrapper(base, themeRes)
    }

    private fun wrapInputInContainer(context: Context, input: EditText): FrameLayout {
        val density = context.resources.displayMetrics.density
        val horizontalPadding = (20 * density).roundToInt()
        val topPadding = (8 * density).roundToInt()
        return FrameLayout(context).apply {
            setPadding(horizontalPadding, topPadding, horizontalPadding, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    private fun formatBytes(bytes: Long): String =
        when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }

    private companion object {
        const val CONNECTIVITY_TEST_THREAD_NAME = "PolyglotYT-ConnectivityTest"
        const val EXPORT_CONFIG_THREAD_NAME = "PolyglotYT-ExportConfig"
        const val EXPORT_LOG_THREAD_NAME = "PolyglotYT-ExportLog"
        const val MAX_CONNECTIVITY_RESULT_LENGTH = 1000
    }
}
