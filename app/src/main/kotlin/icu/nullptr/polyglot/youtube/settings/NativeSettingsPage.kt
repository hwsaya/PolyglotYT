package icu.nullptr.polyglot.youtube.settings

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.window.OnBackInvokedCallback
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logW
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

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
    private val dialogs = SettingsDialogs(
        dialogContextProvider = { activity ?: context },
        mainHandler = mainHandler,
        onSyncScreen = ::syncCurrentScreenInPlace,
        onRefreshSummaries = ::refreshSummaries,
    )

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
                    if (node.syncsScreenInPlace) {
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
                    dialogs.openSelectionDialog(node)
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
                    dialogs.openTextInputDialog(node)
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
                    dialogs.handleAction(node.action)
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
    }
}
