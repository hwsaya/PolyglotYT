package icu.nullptr.polyglot.youtube.settings

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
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
    private var pendingRestoreScroll: SavedScrollState? = null

    fun open() {
        toolbarTitle.capture()
        backStackKeys.clear()
        pendingRestoreScroll = null

        val screen = renderScreen(PolyglotSettingsTree.root()) ?: return
        currentScreen = null
        navigateTo(screen, pushCurrent = false)
    }

    /**
     * Called when YouTube asynchronously reloads its root settings (sometimes twice within milliseconds).
     * Coalesces rapid reloads, preserves any non-zero pending scroll position, and rebinds onto the new Fragment.
     */
    fun onHostRootReloaded(newFragment: Any, newRootScreen: Any) {
        val activeKey = currentScreen?.node?.key
        val captured = captureScrollState()
        if (captured != null && (pendingRestoreScroll == null || captured.verticalOffset > 0)) {
            pendingRestoreScroll = captured
        }
        fragment = newFragment
        rootScreen = newRootScreen
        if (activeKey == null) return

        pendingHostReloadRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingHostReloadRunnable = null
            if (currentScreen == null) return@Runnable
            val freshRoot = PolyglotSettingsTree.root()
            val targetNode = findScreenNodeByKey(freshRoot, activeKey) ?: freshRoot
            val rebuilt = renderScreen(targetNode) ?: return@Runnable
            currentScreen = rebuilt
            if (adapter.showPreferenceScreen(fragment, rebuilt.screen)) {
                toolbarTitle.show(rebuilt.node.title)
                refreshSummaries()
                val toRestore = pendingRestoreScroll
                pendingRestoreScroll = null
                restoreScrollAfterLayout(toRestore)
            }
        }
        pendingHostReloadRunnable = runnable
        mainHandler.post(runnable)
    }

    fun navigateBack(): Boolean {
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
        pendingHostReloadRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHostReloadRunnable = null
        pendingRestoreScroll = null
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
        for (child in node.children) {
            if (!child.visible()) continue
            val preference = renderPreference(child) ?: continue
            if (adapter.addPreference(screen, preference, classes.preference)) {
                if (child is SwitchSettingsNode) {
                    adapter.syncSwitchChecked(context, classes, preference, child.checked())
                }
                rows += RenderedRow(node = child, preference = preference)
            }
        }

        return ScreenState(node = node, screen = screen, rows = rows)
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
                        mainHandler.post { rebuildCurrentScreen() }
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
                    rebuildCurrentScreen()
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
                rebuildCurrentScreen()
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
                            rebuildCurrentScreen()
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
                        rebuildCurrentScreen()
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
                rebuildCurrentScreen()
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
                        rebuildCurrentScreen()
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
        rebuildCurrentScreen()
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
        rebuildCurrentScreen()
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

    /**
     * Rebuilds whichever screen (root or sub-screen) is currently active without discarding
     * the back stack or losing the user's scroll position.
     */
    private fun rebuildCurrentScreen() {
        val active = currentScreen ?: return
        val savedScroll = captureScrollState()
        val freshRoot = PolyglotSettingsTree.root()
        val targetNode = findScreenNodeByKey(freshRoot, active.node.key) ?: freshRoot
        val screen = renderScreen(targetNode) ?: return
        currentScreen = screen

        if (adapter.showPreferenceScreen(fragment, screen.screen)) {
            toolbarTitle.show(screen.node.title)
            refreshSummaries()
            restoreScrollAfterLayout(savedScroll)
        }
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

    private fun captureScrollState(): SavedScrollState? =
        runCatching {
            val rootView = findFragmentRootView() ?: return@runCatching null
            val listView = findScrollableListView(rootView) ?: return@runCatching null
            val offset = listView.verticalScrollOffsetCompat()
            val parcelable = extractLayoutManagerBinding(listView)?.let { binding ->
                binding.saveMethod.invoke(binding.layoutManager) as? Parcelable
            }
            if (offset <= 0 && parcelable == null) return@runCatching null
            SavedScrollState(verticalOffset = offset, layoutParcelable = parcelable)
        }.getOrNull()

    /**
     * Waits for the live list view to complete its real layout pass (no blind fixed-delay timers)
     * and restores the exact scroll position via LayoutManager Parcelable + framework scrollBy fallback.
     */
    private fun restoreScrollAfterLayout(saved: SavedScrollState?) {
        if (saved == null) return
        if (saved.verticalOffset <= 0 && saved.layoutParcelable == null) return

        mainHandler.post {
            val rootView = findFragmentRootView() ?: return@post
            val listView = findScrollableListView(rootView) ?: return@post

            val restored = AtomicBoolean(false)
            fun applyNow(target: ViewGroup) {
                if (!restored.compareAndSet(false, true)) return
                runCatching {
                    val parcelable = saved.layoutParcelable
                    if (parcelable != null) {
                        extractLayoutManagerBinding(target)?.let { binding ->
                            binding.restoreMethod.invoke(binding.layoutManager, parcelable)
                        }
                    }
                    // Fallback using unobfuscated Android Framework View.scrollBy if still at top.
                    if (saved.verticalOffset > 0) {
                        target.post {
                            val current = target.verticalScrollOffsetCompat()
                            val delta = saved.verticalOffset - current
                            if (delta > 0) {
                                runCatching { target.scrollBy(0, delta) }
                            }
                        }
                    }
                }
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

            // Safety cleanup in case the layout pass already finished before listener attachment.
            listView.post {
                if (!restored.get() && listView.childCount > 0) {
                    listView.removeOnLayoutChangeListener(listener)
                    applyNow(listView)
                }
            }
        }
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
            if (extractLayoutManagerBinding(root) != null) return root
            if (root.canScrollVertically(-1) || root.canScrollVertically(1)) return root
            for (i in 0 until root.childCount) {
                findScrollableListView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun View.verticalScrollOffsetCompat(): Int =
        runCatching {
            val method = computeVerticalScrollOffsetMethod ?: return@runCatching scrollY
            (method.invoke(this) as? Int) ?: scrollY
        }.getOrDefault(scrollY)

    private fun extractLayoutManagerBinding(viewGroup: ViewGroup): LayoutManagerBinding? {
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

            val lmClass = candidate.javaClass
            val lmMethods = lmClass.methodsInHierarchy().filter {
                !Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers)
            }
            val saveMethod = lmMethods.firstOrNull {
                it.parameterCount == 0 && it.returnType == Parcelable::class.java
            } ?: continue
            val restoreMethod = lmMethods.firstOrNull {
                it.returnType == Void.TYPE &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == Parcelable::class.java
            } ?: continue

            saveMethod.isAccessible = true
            restoreMethod.isAccessible = true
            return LayoutManagerBinding(viewGroup, candidate, saveMethod, restoreMethod)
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

    private data class LayoutManagerBinding(
        val listView: View,
        val layoutManager: Any,
        val saveMethod: Method,
        val restoreMethod: Method,
    )

    private data class SavedScrollState(
        val verticalOffset: Int,
        val layoutParcelable: Parcelable?,
    )

    private data class ScreenState(
        val node: SettingsScreenNode,
        val screen: Any,
        val rows: List<RenderedRow>,
    )

    private data class RenderedRow(
        val node: SettingsNode,
        val preference: Any,
    )

    private companion object {
        const val TAG = "NativeSettingsPage"
        const val CONNECTIVITY_TEST_THREAD_NAME = "PolyglotYT-ConnectivityTest"
        const val EXPORT_LOG_THREAD_NAME = "PolyglotYT-ExportLog"
        const val EXPORT_CONFIG_THREAD_NAME = "PolyglotYT-ExportConfig"
        const val MAX_CONNECTIVITY_RESULT_LENGTH = 1000

        val computeVerticalScrollOffsetMethod: Method? = runCatching {
            View::class.java.getDeclaredMethod("computeVerticalScrollOffset").apply {
                isAccessible = true
            }
        }.getOrNull()
    }
}
