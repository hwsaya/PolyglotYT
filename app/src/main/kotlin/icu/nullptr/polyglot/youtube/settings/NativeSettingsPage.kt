package icu.nullptr.polyglot.youtube.settings

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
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
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logW
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal class NativeSettingsPage(
    private var fragment: Any,
    private var rootScreen: Any,
    private val context: Context,
    private val classes: HostPreferenceClasses,
    private val adapter: HostPreferenceAdapter,
    private val controller: SettingsPageController,
    val activity: Activity?,
) {
    private val toolbarTitle = HostToolbarTitle(activity, context.hostSettingsTitle())
    private val backStackKeys = ArrayDeque<String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectivityTestRunning = AtomicBoolean(false)

    private var currentScreen: ScreenState? = null
    private var systemBackCallback: OnBackInvokedCallback? = null
    private var pendingHostReloadRunnable: Runnable? = null
    private var pendingVerifyRunnable: Runnable? = null
    private var pendingAnchor: ScrollAnchor? = null

    fun open() {
        toolbarTitle.capture()
        backStackKeys.clear()
        cancelPendingReloadCallbacks()
        pendingAnchor = null

        val screen = renderScreen(PolyglotSettingsTree.root()) ?: return
        currentScreen = null
        navigateTo(screen, pushCurrent = false)
    }

    /**
     * Called when YouTube asynchronously reloads its root settings.
     * - Checks which PreferenceScreen the Fragment is actually showing right now.
     * - If it is ALREADY showing our screen on the same Fragment, skips showPreferenceScreen
     *   (avoiding AOSP PreferenceManager.setPreferences returning false on identical object)
     *   and syncs in-place.
     * - Otherwise builds a brand-new PreferenceScreen so setPreferences is guaranteed to rebind,
     *   reads back the active screen to verify, and schedules a 100ms post-check to catch
     *   host async races where YouTube calls setPreferenceScreen(root) right after us.
     */
    fun onHostRootReloaded(newFragment: Any, newRootScreen: Any) {
        val activeKey = currentScreen?.node?.key
        val sameFragment = (fragment === newFragment)
        val captured = captureScrollAnchor()
        if (captured != null && (pendingAnchor == null || captured.rowIndex > 0 || captured.topOffset != 0)) {
            pendingAnchor = captured
        }
        fragment = newFragment
        rootScreen = newRootScreen
        if (activeKey == null) return

        cancelPendingReloadCallbacks()
        val runnable = Runnable {
            pendingHostReloadRunnable = null
            restoreActiveAfterHostReload(
                activeKey = activeKey,
                sameFragment = sameFragment,
                allowRetry = true,
            )
        }
        pendingHostReloadRunnable = runnable
        mainHandler.post(runnable)
    }

    private fun restoreActiveAfterHostReload(
        activeKey: String,
        sameFragment: Boolean,
        allowRetry: Boolean,
    ) {
        val active = currentScreen ?: return
        val screenBefore = adapter.preferenceScreenOrNull(fragment)
        val alreadyShowingOurs = sameFragment && screenBefore === active.screen

        if (alreadyShowingOurs) {
            logD(
                TAG,
                "onHostRootReloaded: sameFragment=$sameFragment, screenBefore=${screenTag(screenBefore)} " +
                    "-> already showing our screen, syncCurrentScreenInPlace (no showPreferenceScreen)",
            )
            toolbarTitle.show(active.node.title)
            syncCurrentScreenInPlace()
            schedulePostAttachVerify(activeKey, allowRetry)
            return
        }

        // Host replaced the screen (or created a new Fragment): build a fresh PreferenceScreen so
        // PreferenceManager.setPreferences always sees a new instance and returns true.
        val freshRoot = PolyglotSettingsTree.root()
        val targetNode = findScreenNodeByKey(freshRoot, activeKey) ?: freshRoot
        val rebuilt = renderScreen(targetNode) ?: return
        val shown = adapter.showPreferenceScreen(fragment, rebuilt.screen)
        val screenAfter = adapter.preferenceScreenOrNull(fragment)
        val verified = (screenAfter === rebuilt.screen)

        logD(
            TAG,
            "onHostRootReloaded: sameFragment=$sameFragment, screenBefore=${screenTag(screenBefore)}, " +
                "target=${screenTag(rebuilt.screen)}, showReturned=$shown, " +
                "screenAfter=${screenTag(screenAfter)}, verified=$verified, allowRetry=$allowRetry",
        )

        currentScreen = rebuilt
        toolbarTitle.show(rebuilt.node.title)
        refreshSummaries()

        if (verified) {
            val anchor = pendingAnchor
            pendingAnchor = null
            restoreScrollAnchorAfterLayout(anchor)
        }

        schedulePostAttachVerify(activeKey, allowRetry)
    }

    private fun schedulePostAttachVerify(activeKey: String, allowRetry: Boolean) {
        pendingVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        if (!allowRetry) {
            pendingVerifyRunnable = null
            return
        }
        val verify = Runnable {
            pendingVerifyRunnable = null
            val active = currentScreen ?: return@Runnable
            val liveScreen = adapter.preferenceScreenOrNull(fragment)
            if (liveScreen === active.screen) {
                logD(TAG, "onHostRootReloaded 100ms verify OK: screen=${screenTag(liveScreen)}")
                return@Runnable
            }
            logW(
                TAG,
                "onHostRootReloaded 100ms verify MISMATCH: live=${screenTag(liveScreen)}, " +
                    "expected=${screenTag(active.screen)} -> retrying fresh re-attach",
            )
            restoreActiveAfterHostReload(
                activeKey = activeKey,
                sameFragment = false,
                allowRetry = false,
            )
        }
        pendingVerifyRunnable = verify
        mainHandler.postDelayed(verify, VERIFY_DELAY_MS)
    }

    private fun cancelPendingReloadCallbacks() {
        pendingHostReloadRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHostReloadRunnable = null
        pendingVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingVerifyRunnable = null
    }

    private fun screenTag(screen: Any?): String {
        if (screen == null) return "null"
        val id = Integer.toHexString(System.identityHashCode(screen))
        val role = when {
            screen === rootScreen -> "hostRoot"
            screen === currentScreen?.screen -> "polyglot(${currentScreen?.node?.key})"
            else -> screen.javaClass.simpleName
        }
        return "$role@$id"
    }

    fun navigateBack(): Boolean {
        cancelPendingReloadCallbacks()
        val previousKey = if (backStackKeys.isEmpty()) null else backStackKeys.removeLast()
        if (previousKey == null) {
            return returnToRoot()
        }

        val freshRoot = PolyglotSettingsTree.root()
        val targetNode = findScreenNodeByKey(freshRoot, previousKey) ?: freshRoot
        val screen = renderScreen(targetNode) ?: return returnToRoot()
        currentScreen = screen
        val shown = adapter.showPreferenceScreen(fragment, screen.screen)
        if (shown) {
            toolbarTitle.show(screen.node.title)
            refreshSummaries()
        }
        return shown
    }

    fun refreshSummaries() {
        val screen = currentScreen ?: return
        for (row in screen.rows) {
            val summary = row.node.summary() ?: continue
            adapter.setSummary(row.preference, summary)
        }
    }

    fun detachFromHostRoot() {
        clearActiveState()
        toolbarTitle.restore()
    }

    private fun clearActiveState() {
        cancelPendingReloadCallbacks()
        pendingAnchor = null
        backStackKeys.clear()
        currentScreen = null
        unregisterSystemBackCallback()
        activity?.let { controller.deactivate(it) }
    }

    private fun navigateTo(screen: ScreenState, pushCurrent: Boolean): Boolean {
        if (pushCurrent) {
            currentScreen?.node?.key?.let { backStackKeys.addLast(it) }
        }

        currentScreen = screen
        activity?.let { controller.activate(it, this) }
        registerSystemBackCallback()

        val shown = adapter.showPreferenceScreen(fragment, screen.screen)
        if (shown) {
            toolbarTitle.show(screen.node.title)
            refreshSummaries()
        }
        return shown
    }

    private fun returnToRoot(): Boolean {
        val shown = adapter.showPreferenceScreen(fragment, rootScreen)
        clearActiveState()
        toolbarTitle.restore()
        return shown
    }

    private fun renderScreen(node: SettingsScreenNode): ScreenState? {
        val screen = adapter.createPreferenceScreen(
            fragment = fragment,
            context = context,
            key = node.key,
            title = node.title,
        ) ?: return null

        val rows = mutableListOf<RenderedRow>()
        node.children.forEachIndexed { index, child ->
            if (!child.visible()) return@forEachIndexed
            val preference = renderPreference(child) ?: return@forEachIndexed
            adapter.setOrder(preference, index * ORDER_STEP, context, classes.preference)
            if (adapter.addPreference(screen, preference, classes.preference)) {
                if (child is SwitchSettingsNode) {
                    adapter.syncSwitchChecked(context, classes, preference, child.checked())
                }
                rows += RenderedRow(node = child, preference = preference)
            }
        }

        return ScreenState(node = node, screen = screen, rows = rows)
    }

    /**
     * Updates the EXISTING PreferenceScreen in-place by adding/removing only changed items and
     * refreshing summaries/switch states. Never replaces the PreferenceScreen or RecyclerView Adapter,
     * so RecyclerView preserves the exact scroll position natively with zero jump-to-top.
     */
    private fun syncCurrentScreenInPlace() {
        val active = currentScreen ?: return
        val freshRoot = PolyglotSettingsTree.root()
        val freshNode = findScreenNodeByKey(freshRoot, active.node.key) ?: freshRoot
        val existingByKey = active.rows.associateBy { it.node.key }
        val updatedRows = mutableListOf<RenderedRow>()

        var added = 0
        var removed = 0
        var updated = 0
        var removeFailed = false

        val freshVisibleKeys = HashSet<String>()
        freshNode.children.forEachIndexed { index, child ->
            val shouldShow = child.visible()
            val existing = existingByKey[child.key]
            if (shouldShow) {
                freshVisibleKeys.add(child.key)
                if (existing != null) {
                    adapter.setOrder(existing.preference, index * ORDER_STEP, context, classes.preference)
                    child.summary()?.let { adapter.setSummary(existing.preference, it) }
                    if (child is SwitchSettingsNode) {
                        adapter.syncSwitchChecked(context, classes, existing.preference, child.checked())
                    }
                    updatedRows += RenderedRow(node = child, preference = existing.preference)
                    updated++
                } else {
                    val preference = renderPreference(child)
                    if (preference != null) {
                        adapter.setOrder(preference, index * ORDER_STEP, context, classes.preference)
                        if (adapter.addPreference(active.screen, preference, classes.preference)) {
                            if (child is SwitchSettingsNode) {
                                adapter.syncSwitchChecked(context, classes, preference, child.checked())
                            }
                            updatedRows += RenderedRow(node = child, preference = preference)
                            added++
                        }
                    }
                }
            } else if (existing != null) {
                if (adapter.removePreference(active.screen, existing.preference, classes.preference)) {
                    removed++
                } else {
                    removeFailed = true
                }
            }
        }

        for (row in active.rows) {
            if (row.node.key !in freshVisibleKeys && freshNode.children.none { it.key == row.node.key }) {
                if (adapter.removePreference(active.screen, row.preference, classes.preference)) {
                    removed++
                } else {
                    removeFailed = true
                }
            }
        }

        if (removeFailed) {
            logW(TAG, "In-place removePreference failed on ${active.node.key}; falling back to full rebuild with anchor")
            rebuildCurrentScreenWithAnchor()
            return
        }

        active.rows.clear()
        active.rows.addAll(updatedRows)
        logD(TAG, "syncCurrentScreenInPlace: screen=${active.node.key}, added=$added, removed=$removed, updated=$updated")
    }

    private fun rebuildCurrentScreenWithAnchor() {
        val active = currentScreen ?: return
        val anchor = captureScrollAnchor()
        val freshRoot = PolyglotSettingsTree.root()
        val targetNode = findScreenNodeByKey(freshRoot, active.node.key) ?: freshRoot
        val screen = renderScreen(targetNode) ?: return
        currentScreen = screen

        if (adapter.showPreferenceScreen(fragment, screen.screen)) {
            toolbarTitle.show(screen.node.title)
            refreshSummaries()
            restoreScrollAnchorAfterLayout(anchor)
        }
    }

    private fun renderPreference(node: SettingsNode): Any? =
        when (node) {
            is SwitchSettingsNode -> adapter.createSwitchPreference(
                context = context,
                classes = classes,
                key = node.key,
                title = node.title,
                icon = node.icon,
                summary = node.summary(),
                checked = node.checked(),
                onChanged = { checked ->
                    node.onChanged(checked)
                    if (node.rebuildsScreen) {
                        mainHandler.post { syncCurrentScreenInPlace() }
                    } else {
                        refreshSummaries()
                    }
                },
            )
            is SelectionSettingsNode -> adapter.createPreference(
                context = context,
                classes = classes,
                key = node.key,
                title = node.title,
                icon = node.icon,
                summary = node.summary(),
            ).also { preference ->
                controller.registerClickHandler(preference) {
                    openSelectionDialog(node)
                    true
                }
            }
            is TextSettingsNode -> adapter.createPreference(
                context = context,
                classes = classes,
                key = node.key,
                title = node.title,
                icon = node.icon,
                summary = node.summary(),
            ).also { preference ->
                controller.registerClickHandler(preference) {
                    openTextInputDialog(node)
                    true
                }
            }
            is ActionSettingsNode -> adapter.createPreference(
                context = context,
                classes = classes,
                key = node.key,
                title = node.title,
                icon = node.icon,
                summary = node.summary(),
            ).also { preference ->
                controller.registerClickHandler(preference) {
                    handleSettingsAction(node.action)
                    true
                }
            }
            is SettingsScreenNode -> adapter.createPreference(
                context = context,
                classes = classes,
                key = node.key,
                title = node.title,
                icon = node.icon,
                summary = node.summary?.invoke(),
            ).also { preference ->
                controller.registerClickHandler(preference) {
                    val freshNode = findScreenNodeByKey(PolyglotSettingsTree.root(), node.key) ?: node
                    val subScreen = renderScreen(freshNode)
                    if (subScreen != null) {
                        navigateTo(subScreen, pushCurrent = true)
                    }
                    true
                }
            }
        }

    private fun openSelectionDialog(node: SelectionSettingsNode) {
        val labels = node.options.map { it.label as CharSequence }.toTypedArray()
        val checkedIndex = node.options.indexOfFirst { it.value == node.selectedValue() }

        AlertDialog.Builder(dialogContext())
            .setTitle(node.title)
            .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                val option = node.options.getOrNull(which) ?: return@setSingleChoiceItems
                if (option.value != node.selectedValue()) {
                    node.onSelected(option.value)
                    syncCurrentScreenInPlace()
                } else {
                    refreshSummaries()
                }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openTextInputDialog(node: TextSettingsNode) {
        val dialogContext = dialogContext()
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
                syncCurrentScreenInPlace()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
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

    private fun handleSettingsAction(action: SettingsAction) {
        when (action) {
            SettingsAction.TestConnectivity -> testConnectivity()
            SettingsAction.ClearCache -> clearLocalCache()
            SettingsAction.ShowTokenUsage -> showTokenUsageDialog()
            SettingsAction.ExportLog -> exportDebugLog()
            SettingsAction.ClearLog -> clearDebugLog()
            SettingsAction.ManagePresets -> openPresetsDialog()
            SettingsAction.ExportConfig -> exportConfig()
            SettingsAction.ImportConfig -> openImportConfigDialog()
            SettingsAction.ShowHookStatus -> showHookStatusDialog()
        }
    }

    private fun showHookStatusDialog() {
        AlertDialog.Builder(dialogContext())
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

        AlertDialog.Builder(dialogContext())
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

        AlertDialog.Builder(dialogContext())
            .setTitle(module.res.getString(R.string.preset_slot_title, slot + 1))
            .setItems(actions.toTypedArray()) { _, which ->
                val chosen = actions[which]
                when (chosen) {
                    module.res.getString(R.string.preset_action_apply) -> {
                        val applied = ConfigTransfer.applySlot(slot)
                        if (applied != null) {
                            Toast.makeText(
                                dialogContext(),
                                module.res.getString(R.string.preset_applied_toast, applied.name),
                                Toast.LENGTH_SHORT,
                            ).show()
                            syncCurrentScreenInPlace()
                        }
                    }
                    module.res.getString(R.string.preset_action_save_current) -> {
                        openSavePresetNameDialog(slot, existingName)
                    }
                    module.res.getString(R.string.preset_action_clear) -> {
                        ConfigTransfer.clearSlot(slot)
                        Toast.makeText(
                            dialogContext(),
                            module.res.getString(R.string.preset_cleared_toast, slot + 1),
                            Toast.LENGTH_SHORT,
                        ).show()
                        syncCurrentScreenInPlace()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openSavePresetNameDialog(slot: Int, existingName: String?) {
        val dialogContext = dialogContext()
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
                    dialogContext(),
                    module.res.getString(R.string.preset_saved_toast, slot + 1),
                    Toast.LENGTH_SHORT,
                ).show()
                syncCurrentScreenInPlace()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    private fun exportConfig() {
        val appContext = dialogContext().applicationContext
        Thread(
            {
                val result = ConfigTransfer.exportToClipboardAndDownloads(appContext)
                mainHandler.post {
                    result.onSuccess { path ->
                        Toast.makeText(
                            dialogContext(),
                            module.res.getString(R.string.export_config_success, path),
                            Toast.LENGTH_LONG,
                        ).show()
                    }.onFailure { error ->
                        val reason = error.message ?: "Unknown error"
                        Toast.makeText(
                            dialogContext(),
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
        val dialogContext = dialogContext()
        val prefill = ConfigTransfer.readClipboardJsonOrEmpty(dialogContext)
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
                            dialogContext(),
                            module.res.getString(R.string.import_config_success, count),
                            Toast.LENGTH_SHORT,
                        ).show()
                        syncCurrentScreenInPlace()
                    }
                    .onFailure { error ->
                        val reason = error.message ?: "Invalid JSON"
                        Toast.makeText(
                            dialogContext(),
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
        val cleared = TranslationCache.clear()
        Toast.makeText(
            dialogContext(),
            module.res.getString(R.string.clear_local_cache_done, cleared),
            Toast.LENGTH_SHORT,
        ).show()
        syncCurrentScreenInPlace()
    }

    private fun showTokenUsageDialog() {
        AlertDialog.Builder(dialogContext())
            .setTitle(module.res.getString(R.string.token_usage_title))
            .setMessage(PromptSettings.tokenUsageDetailMessage())
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(module.res.getString(R.string.token_usage_reset)) { _, _ ->
                TokenUsageTracker.reset()
                Toast.makeText(
                    dialogContext(),
                    module.res.getString(R.string.token_usage_reset_done),
                    Toast.LENGTH_SHORT,
                ).show()
                refreshSummaries()
            }
            .show()
    }

    private fun exportDebugLog() {
        val appContext = dialogContext().applicationContext
        Thread(
            {
                val result = FileLogger.exportToDownloads(appContext)
                mainHandler.post {
                    result.onSuccess { path ->
                        Toast.makeText(
                            dialogContext(),
                            module.res.getString(R.string.export_debug_log_success, path),
                            Toast.LENGTH_LONG,
                        ).show()
                    }.onFailure { error ->
                        val reason = error.message ?: "Unknown error"
                        Toast.makeText(
                            dialogContext(),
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
        FileLogger.clear()
        Toast.makeText(
            dialogContext(),
            module.res.getString(R.string.clear_debug_log_done),
            Toast.LENGTH_SHORT,
        ).show()
        syncCurrentScreenInPlace()
    }

    private fun testConnectivity() {
        if (!connectivityTestRunning.compareAndSet(false, true)) {
            Toast.makeText(
                dialogContext(),
                module.res.getString(R.string.connectivity_test_running),
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        Toast.makeText(
            dialogContext(),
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

        AlertDialog.Builder(dialogContext())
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

    private fun findScreenNodeByKey(node: SettingsScreenNode, key: String): SettingsScreenNode? {
        if (node.key == key) return node
        for (child in node.children) {
            if (child is SettingsScreenNode) {
                findScreenNodeByKey(child, key)?.let { return it }
            }
        }
        return null
    }

    /**
     * Captures the first visible preference item's node key and top pixel offset as a stable scroll anchor.
     */
    private fun captureScrollAnchor(): ScrollAnchor? {
        val active = currentScreen ?: return null
        val rootView = findFragmentRootView()
        val listView = rootView?.let { findScrollableListView(it) }
        if (listView == null || listView.childCount == 0) {
            logD(TAG, "captureScrollAnchor: listViewFound=${listView != null}, children=${listView?.childCount ?: 0}")
            return null
        }

        val firstChild = listView.getChildAt(0) ?: return null
        val topOffset = firstChild.top
        val visibleTitles = collectTextStrings(firstChild)
        val matchedIndex = active.rows.indexOfFirst { row ->
            val titleStr = row.node.title.toString()
            visibleTitles.any { it == titleStr }
        }
        val anchorKey = if (matchedIndex >= 0) active.rows[matchedIndex].node.key else null
        logD(
            TAG,
            "captureScrollAnchor: listView=${listView.javaClass.simpleName}, anchorKey=$anchorKey, " +
                "rowIndex=$matchedIndex, topOffset=$topOffset",
        )
        if (anchorKey == null) return null
        return ScrollAnchor(key = anchorKey, rowIndex = matchedIndex, topOffset = topOffset)
    }

    /**
     * Waits for the newly bound RecyclerView to lay out its children, then scrolls to the anchor key's
     * new index using LinearLayoutManager.scrollToPositionWithOffset(position, offset).
     */
    private fun restoreScrollAnchorAfterLayout(anchor: ScrollAnchor?) {
        if (anchor == null) return
        val active = currentScreen ?: return
        val targetIndex = active.rows.indexOfFirst { it.node.key == anchor.key }
            .takeIf { it >= 0 }
            ?: anchor.rowIndex.coerceIn(0, (active.rows.size - 1).coerceAtLeast(0))

        mainHandler.post {
            val rootView = findFragmentRootView()
            val listView = rootView?.let { findScrollableListView(it) }
            if (listView == null) {
                logD(TAG, "restoreScrollAnchor: listView not found for key=${anchor.key}")
                return@post
            }

            val restored = AtomicBoolean(false)
            fun applyNow(target: ViewGroup) {
                if (!restored.compareAndSet(false, true)) return
                val scrollBinding = extractScrollToPositionWithOffset(target)
                val success = if (scrollBinding != null) {
                    runCatching {
                        scrollBinding.scrollMethod.invoke(scrollBinding.layoutManager, targetIndex, anchor.topOffset)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
                logD(
                    TAG,
                    "restoreScrollAnchor: key=${anchor.key}, targetIndex=$targetIndex, " +
                        "topOffset=${anchor.topOffset}, methodFound=${scrollBinding != null}, success=$success",
                )
            }

            val listener = object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int,
                ) {
                    val vg = v as? ViewGroup ?: return
                    if (vg.childCount > 0) {
                        vg.removeOnLayoutChangeListener(this)
                        applyNow(vg)
                    }
                }
            }
            listView.addOnLayoutChangeListener(listener)

            listView.post {
                if (!restored.get() && listView.childCount > 0) {
                    listView.removeOnLayoutChangeListener(listener)
                    applyNow(listView)
                }
            }
        }
    }

    private fun collectTextStrings(view: View): List<String> {
        val out = ArrayList<String>(4)
        fun walk(v: View) {
            if (v is TextView) {
                val t = v.text?.toString()
                if (!t.isNullOrEmpty()) out.add(t)
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(view)
        return out
    }

    private fun findFragmentRootView(): View? {
        val methods = fragment.javaClass.methodsInHierarchy()
            .filter { !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && View::class.java.isAssignableFrom(it.returnType) }
        for (method in methods) {
            val view = runCatching {
                method.isAccessible = true
                method.invoke(fragment) as? View
            }.getOrNull()
            if (view != null) return view
        }
        return activity?.window?.decorView
    }

    private fun findScrollableListView(root: View): ViewGroup? {
        if (root is ViewGroup) {
            if (extractScrollToPositionWithOffset(root) != null) return root
            for (i in 0 until root.childCount) {
                findScrollableListView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun extractScrollToPositionWithOffset(viewGroup: ViewGroup): ScrollMethodBinding? {
        val getters = viewGroup.javaClass.methodsInHierarchy().filter { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.parameterCount == 0 &&
                !method.returnType.isPrimitive &&
                method.returnType != Any::class.java &&
                method.returnType != String::class.java &&
                !View::class.java.isAssignableFrom(method.returnType) &&
                !Context::class.java.isAssignableFrom(method.returnType)
        }

        for (getter in getters) {
            val candidate = runCatching {
                getter.isAccessible = true
                getter.invoke(viewGroup)
            }.getOrNull() ?: continue

            val scrollMethod = candidate.javaClass.methodsInHierarchy().firstOrNull { method ->
                !Modifier.isStatic(method.modifiers) &&
                    Modifier.isPublic(method.modifiers) &&
                    method.returnType == Void.TYPE &&
                    method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == Integer.TYPE &&
                    method.parameterTypes[1] == Integer.TYPE
            } ?: continue

            scrollMethod.isAccessible = true
            return ScrollMethodBinding(candidate, scrollMethod)
        }
        return null
    }

    private fun dialogContext(): Context =
        activity ?: context

    private fun Context.dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private fun registerSystemBackCallback() {
        val hostActivity = activity
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hostActivity == null || systemBackCallback != null) {
            return
        }

        val callback = OnBackInvokedCallback { navigateBack() }

        runCatching {
            hostActivity.onBackInvokedDispatcher.registerOnBackInvokedCallback(BACK_CALLBACK_PRIORITY, callback)
            systemBackCallback = callback
            logD(TAG, "Registered PolyglotYT native settings system back callback")
        }.onFailure { e ->
            logW(TAG, "Unable to register PolyglotYT native settings system back callback", e)
        }
    }

    private fun unregisterSystemBackCallback() {
        val callback = systemBackCallback ?: return
        val hostActivity = activity
        systemBackCallback = null

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hostActivity == null) {
            return
        }

        runCatching {
            hostActivity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
            logD(TAG, "Unregistered PolyglotYT native settings system back callback")
        }.onFailure { e ->
            logW(TAG, "Unable to unregister PolyglotYT native settings system back callback", e)
        }
    }

    private data class ScrollMethodBinding(
        val layoutManager: Any,
        val scrollMethod: Method,
    )

    private data class ScrollAnchor(
        val key: String,
        val rowIndex: Int,
        val topOffset: Int,
    )

    private data class ScreenState(
        val node: SettingsScreenNode,
        val screen: Any,
        val rows: MutableList<RenderedRow>,
    )

    private data class RenderedRow(
        val node: SettingsNode,
        val preference: Any,
    )

    private companion object {
        const val TAG = "NativeSettingsPage"
        const val ORDER_STEP = 10
        const val VERIFY_DELAY_MS = 100L
        const val CONNECTIVITY_TEST_THREAD_NAME = "PolyglotYT-ConnectivityTest"
        const val EXPORT_LOG_THREAD_NAME = "PolyglotYT-ExportLog"
        const val EXPORT_CONFIG_THREAD_NAME = "PolyglotYT-ExportConfig"
        const val MAX_CONNECTIVITY_RESULT_LENGTH = 1000
    }
}
