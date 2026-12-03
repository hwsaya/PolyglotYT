package icu.nullptr.polyglot.youtube.settings

import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.ConfigTransfer
import icu.nullptr.polyglot.settings.PromptSettings
import icu.nullptr.polyglot.translate.ConnectivityTestResult
import icu.nullptr.polyglot.translate.ConnectivityTester
import icu.nullptr.polyglot.translate.TokenUsageTracker
import icu.nullptr.polyglot.translate.TranslationCache
import icu.nullptr.polyglot.util.FileLogger
import icu.nullptr.polyglot.util.HookStatus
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
        val presets = ConfigTransfer.loadPresets()
        val items = Array<CharSequence>(ConfigTransfer.PRESET_SLOT_COUNT) { idx ->
            val preset = presets[idx]
            if (preset == null) {
                module.res.getString(R.string.preset_slot_empty, idx + 1)
            } else {
                module.res.getString(
                    R.string.preset_slot_filled,
                    idx + 1,
                    preset.name,
                    preset.model.ifBlank { "-" },
                )
            }
        }
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.openai_presets_title))
            .setItems(items) { _, slot ->
                openPresetSlotActionDialog(slot, presets[slot]?.name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openPresetSlotActionDialog(slot: Int, existingName: String?) {
        val actions = buildList {
            if (existingName != null) {
                add(module.res.getString(R.string.preset_action_apply))
            }
            add(module.res.getString(R.string.preset_action_save_current))
            if (existingName != null) {
                add(module.res.getString(R.string.preset_action_clear))
            }
        }
        AlertDialog.Builder(themedDialogContext())
            .setTitle(module.res.getString(R.string.preset_slot_title, slot + 1))
            .setItems(actions.toTypedArray()) { _, which ->
                val chosen = actions[which]
                when (chosen) {
                    module.res.getString(R.string.preset_action_apply) -> {
                        val applied = ConfigTransfer.applySlot(slot)
                        if (applied != null) {
                            Toast.makeText(
                                baseContext(),
                                module.res.getString(R.string.preset_applied_toast, applied.name),
                                Toast.LENGTH_SHORT,
                            ).show()
                            onSyncScreen()
                        }
                    }
                    module.res.getString(R.string.preset_action_save_current) -> {
                        openSavePresetNameDialog(slot, existingName)
                    }
                    module.res.getString(R.string.preset_action_clear) -> {
                        ConfigTransfer.clearSlot(slot)
                        Toast.makeText(
                            baseContext(),
                            module.res.getString(R.string.preset_cleared_toast, slot + 1),
                            Toast.LENGTH_SHORT,
                        ).show()
                        onSyncScreen()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openSavePresetNameDialog(slot: Int, existingName: String?) {
        val dialogContext = themedDialogContext()
        val defaultName = existingName ?: module.config.openAiModel.ifBlank { "Preset ${slot + 1}" }
        val input = EditText(dialogContext).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            setText(defaultName)
            setSelection(text?.length ?: 0)
        }
        val dialog = AlertDialog.Builder(dialogContext)
            .setTitle(module.res.getString(R.string.preset_name_prompt, slot + 1))
            .setView(wrapInputInContainer(dialogContext, input))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text?.toString().orEmpty()
                ConfigTransfer.saveCurrentToSlot(slot, name)
                Toast.makeText(
                    baseContext(),
                    module.res.getString(R.string.preset_saved_toast, slot + 1),
                    Toast.LENGTH_SHORT,
                ).show()
                onSyncScreen()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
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

    private fun wrapInputInContainer(dialogContext: Context, input: EditText): FrameLayout =
        FrameLayout(dialogContext).apply {
            val horizontalPadding = dialogContext.dp(24)
            val topPadding = dialogContext.dp(8)
            val bottomPadding = dialogContext.dp(4)
            setPadding(horizontalPadding, topPadding, horizontalPadding, bottomPadding)
            addView(
                input,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

    private fun String.compactForDialog(): String =
        replace(Regex("\\s+"), " ")
            .trim()
            .let { text ->
                if (text.length <= MAX_CONNECTIVITY_RESULT_LENGTH) text
                else text.take(MAX_CONNECTIVITY_RESULT_LENGTH) + "..."
            }

    private fun formatBytes(bytes: Long): String =
        when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }

    private fun baseContext(): Context = dialogContextProvider()

    private fun themedDialogContext(): Context {
        val base = baseContext()
        val isNight = (base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val themeRes = if (isNight) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        return ContextThemeWrapper(base, themeRes)
    }

    private fun Context.dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val CONNECTIVITY_TEST_THREAD_NAME = "PolyglotYT-ConnectivityTest"
        const val EXPORT_LOG_THREAD_NAME = "PolyglotYT-ExportLog"
        const val EXPORT_CONFIG_THREAD_NAME = "PolyglotYT-ExportConfig"
        const val MAX_CONNECTIVITY_RESULT_LENGTH = 1000
    }
}
