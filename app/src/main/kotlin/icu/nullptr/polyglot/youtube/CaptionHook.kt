package icu.nullptr.polyglot.youtube

import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.util.SparseArray
import android.view.View
import icu.nullptr.polyglot.captions.BilingualFormatter
import icu.nullptr.polyglot.captions.CaptionCue
import icu.nullptr.polyglot.captions.CaptionLanguageState
import icu.nullptr.polyglot.captions.CaptionSession
import icu.nullptr.polyglot.captions.PlayerModeGuard
import icu.nullptr.polyglot.captions.TranslationScheduler
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.util.AlignDiag
import icu.nullptr.polyglot.util.hook
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logI
import icu.nullptr.polyglot.util.logV
import icu.nullptr.polyglot.util.logW
import icu.nullptr.polyglot.util.toMethod
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.result.ClassData
import org.luckypray.dexkit.result.MethodData
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

object CaptionHook : BaseHook {
    override val name = "CaptionHook"
    override val totalHooks = 4
    private val session = CaptionSession()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rendererStates = WeakHashMap<Any, RendererState>()
    private val originalHorizontalPaddings = WeakHashMap<View, Pair<Int, Int>>()
    private val rendererSequence = AtomicLong(0L)
    private val applyingTranslatedText = ThreadLocal.withInitial { false }

    override fun install(dexkit: DexKitBridge): Int {
        var installed = 0
        if (installTimelineBuildHook(dexkit)) {
            installed++
        }
        if (installOverlayUpdateHooks(dexkit)) {
            installed++
        }
        if (installRenderTextHooks(dexkit)) {
            installed++
        }
        if (installCaptionLanguageHooks(dexkit)) {
            installed++
        }
        logI(name, "Installed $installed caption hook(s)")
        return installed
    }

    fun formatCaption(original: CharSequence?): CharSequence {
        val translated = session.translationFor(original?.toString())
        return BilingualFormatter.format(original, translated)
    }

    private inline fun <T> withApplyingTranslatedText(block: () -> T): T {
        val previous = applyingTranslatedText.get() ?: false
        applyingTranslatedText.set(true)
        return try {
            block()
        } finally {
            applyingTranslatedText.set(previous)
        }
    }

    private fun installTimelineBuildHook(dexkit: DexKitBridge): Boolean {
        val method = dexkit.findCaptionTimelineBuildMethod()
            ?.toMethod() ?: run {
            logW(name, "Caption timeline builder not found")
            return false
        }
        hook(method) { chain ->
            val result = chain.proceed()
            val cues = extractTimelineCues(result)
            if (cues.isNotEmpty()) {
                TranslationScheduler.onTimelineObserved(cues, session, ::refreshVisibleRenderers)
                logObservedCueCount(cues.size, source = "timeline")
            }
            result
        }
        logD(name, "Hooked caption timeline builder: ${method.shortName()}")
        return true
    }

    private fun installRenderTextHooks(dexkit: DexKitBridge): Boolean {
        val methods = dexkit.findCaptionRenderTextMethods()
            .map { it.toMethod() }
            .filter { method ->
                View::class.java.isAssignableFrom(method.declaringClass) &&
                    method.declaringClass.hasInstanceFieldAssignableTo(Editable::class.java)
            }
            .distinctBy { it.stableId() }
        var installed = 0
        for (method in methods) {
            hook(method) { chain ->
                if (applyingTranslatedText.get() == true) {
                    return@hook chain.proceed()
                }
                val thisObject = chain.thisObject ?: return@hook chain.proceed()
                if (!module.config.enabled) {
                    restoreSubtitleHorizontalPadding(thisObject)
                    return@hook chain.proceed()
                }
                if (!thisObject.javaClass.hasInstanceFieldAssignableTo(Editable::class.java)) {
                    return@hook chain.proceed()
                }
                if (!PlayerModeGuard.isTranslationAllowed(thisObject as? View, "render")) {
                    restoreSubtitleHorizontalPadding(thisObject)
                    return@hook chain.proceed()
                }
                applySubtitleHorizontalPadding(thisObject)
                val original = chain.getArg(0) as? CharSequence
                    ?: return@hook chain.proceed()
                val normalizedOriginal = CaptionCue.normalize(original.toString())
                if (session.observeRenderedText(original)) {
                    val length = normalizedOriginal.length
                    logV(name, "Observed rendered caption text, length=$length")
                }
                val matched = TranslationScheduler.onRenderedText(
                    normalizedOriginal,
                    session,
                    ::refreshVisibleRenderers,
                )
                rememberRendererState(
                    renderer = thisObject,
                    method = method,
                    normalizedText = normalizedOriginal,
                    cueText = matched?.cue?.normalizedText(),
                    cueIndex = matched?.index,
                )
                if (matched != null) {
                    val cueText = matched.cue.normalizedText()
                    val translated = session.translationFor(cueText)
                    if (!translated.isNullOrBlank()) {
                        val replacement = replacementForTranslatedCue(
                            cueText = cueText,
                            renderedFragment = normalizedOriginal,
                            translated = translated,
                        )
                        AlignDiag.log {
                            "render decision=matched_cue cueIndex=${matched.index} " +
                                "frag=${AlignDiag.textSummary(normalizedOriginal)} " +
                                "cue=${AlignDiag.textSummary(cueText)} " +
                                "trans=${AlignDiag.textSummary(translated)} " +
                                "action=${if (replacement.isEmpty()) "blank" else "block"}"
                        }
                        return@hook withApplyingTranslatedText {
                            chain.proceed(arrayOf(replacement))
                        }
                    }
                    AlignDiag.log {
                        "render decision=matched_pending cueIndex=${matched.index} " +
                            "frag=${AlignDiag.textSummary(normalizedOriginal)} " +
                            "cue=${AlignDiag.textSummary(cueText)} action=passthrough"
                    }
                    return@hook chain.proceed()
                }
                val formatted = formatCaption(original)
                if (formatted !== original && formatted.toString() != original.toString()) {
                    AlignDiag.log {
                        "render decision=exact_fallback cueIndex=null " +
                            "frag=${AlignDiag.textSummary(normalizedOriginal)} action=block"
                    }
                    return@hook withApplyingTranslatedText {
                        chain.proceed(arrayOf(formatted))
                    }
                }
                val nearStartMs = TranslationScheduler.currentPlaybackMs()
                val lookup = session.findTranslatedCueContaining(
                    fragment = normalizedOriginal,
                    nearStartMs = nearStartMs,
                )
                lookup.match?.let { translation ->
                    val replacement = replacementForTranslatedCue(
                        cueText = translation.original,
                        renderedFragment = normalizedOriginal,
                        translated = translation.translated,
                    )
                    AlignDiag.log {
                        "render decision=containing_fallback cueIndex=null nearMs=$nearStartMs " +
                            "candidates=${lookup.candidateCount} " +
                            "frag=${AlignDiag.textSummary(normalizedOriginal)} " +
                            "cue=${AlignDiag.textSummary(translation.original)} " +
                            "trans=${AlignDiag.textSummary(translation.translated)} " +
                            "action=${if (replacement.isEmpty()) "blank" else "block"}"
                    }
                    return@hook withApplyingTranslatedText {
                        chain.proceed(arrayOf(replacement))
                    }
                }
                if (lookup.ambiguous) {
                    AlignDiag.log {
                        "render decision=containing_ambiguous cueIndex=null nearMs=$nearStartMs " +
                            "candidates=${lookup.candidateCount} " +
                            "frag=${AlignDiag.textSummary(normalizedOriginal)} action=passthrough"
                    }
                }
                chain.proceed()
            }
            logD(name, "Hooked caption renderer: ${method.shortName()}")
            installed++
        }
        if (installed == 0) {
            logW(name, "Caption renderer not found")
        }
        return installed > 0
    }

    private fun installCaptionLanguageHooks(dexkit: DexKitBridge): Boolean {
        val trackClassName = dexkit.findCaptionTrackClassName() ?: run {
            logW(name, "Caption track class not found")
            return false
        }
        val methods = dexkit.findCaptionTrackStateMethods(trackClassName)
            .map { it.toMethod() }
            .distinctBy { it.stableId() }
        if (methods.isEmpty()) {
            logW(name, "Caption language methods not found")
            return false
        }
        for (method in methods) {
            hook(method) { chain ->
                observeCaptionTrack(chain.getArg(0), "${method.shortName()} arg0")
                val result = chain.proceed()
                result
            }
        }
        logD(name, "Hooked caption language trackers: ${methods.size}")
        return true
    }

    private fun installOverlayUpdateHooks(dexkit: DexKitBridge): Boolean {
        val methods = dexkit.findCaptionOverlayUpdateMethods()
            .map { it.toMethod() }
            .filter { method ->
                View::class.java.isAssignableFrom(method.declaringClass) &&
                    method.declaringClass.hasInstanceFieldAssignableTo(SparseArray::class.java)
            }
            .distinctBy { it.stableId() }
        var installed = 0
        for (method in methods) {
            hook(method) { chain ->
                if (module.config.enabled &&
                    PlayerModeGuard.isTranslationAllowed(chain.thisObject as? View, "overlay")
                ) {
                    val cues = extractCueList(chain.getArg(0))
                    if (cues.isNotEmpty()) {
                        val newCount = TranslationScheduler.onOverlayObserved(cues, session, ::refreshVisibleRenderers)
                        logObservedCueCount(newCount, source = "overlay")
                    }
                }
                chain.proceed()
            }
            logD(name, "Hooked caption overlay update: ${method.shortName()}")
            installed++
        }
        if (installed == 0) {
            logW(name, "Caption overlay update methods not found")
        }
        return installed > 0
    }

    private fun extractTimelineCues(result: Any?): List<CaptionCue> {
        if (result == null) return emptyList()
        val lists = result.instanceFieldValues()
            .filterIsInstance<List<*>>()
            .filter { it.isNotEmpty() }
        val texts = lists.firstOrNull { list -> list.any { it is CharSequence } } ?: return emptyList()
        val timeLists = lists.filter { list -> list.all { it is Number } }
        if (timeLists.size < 2) return emptyList()
        val (starts, ends) = orderedTimelineTimeLists(timeLists[0], timeLists[1])
        val size = minOf(starts.size, ends.size, texts.size)
        if (size == 0) return emptyList()
        val cues = ArrayList<CaptionCue>(size)
        for (index in 0 until size) {
            val text = texts[index] as? CharSequence ?: continue
            val normalized = CaptionCue.normalize(text.toString())
            if (normalized.isEmpty()) continue
            cues.add(
                CaptionCue(
                    videoId = "",
                    startMs = (starts[index] as? Number)?.toLong() ?: CaptionCue.UNKNOWN_TIME_MS,
                    endMs = (ends[index] as? Number)?.toLong() ?: CaptionCue.UNKNOWN_TIME_MS,
                    text = normalized,
                ),
            )
        }
        return cues
    }

    private fun extractCueList(arg: Any?): List<CaptionCue> {
        val list = arg as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            item?.toCaptionCue()
        }
    }

    private fun Any.toCaptionCue(): CaptionCue? {
        val texts = instanceFieldValues()
            .filterIsInstance<CharSequence>()
            .map { CaptionCue.normalize(it.toString()) }
            .filter { it.isNotEmpty() }
        if (texts.any { it.startsWith("LithoView:") }) {
            return null
        }
        val text = texts.maxByOrNull { it.length } ?: return null
        return CaptionCue(
            videoId = "",
            startMs = firstInstanceFieldValue<Long>() ?: CaptionCue.UNKNOWN_TIME_MS,
            endMs = CaptionCue.UNKNOWN_TIME_MS,
            text = text,
            windowId = firstInstanceFieldValue<Int>() ?: CaptionCue.UNKNOWN_WINDOW_ID,
        )
    }

    private fun orderedTimelineTimeLists(first: List<*>, second: List<*>): Pair<List<*>, List<*>> {
        val comparableSize = minOf(first.size, second.size)
        var firstBeforeSecond = 0
        var secondBeforeFirst = 0
        for (index in 0 until comparableSize) {
            val a = (first[index] as? Number)?.toLong() ?: continue
            val b = (second[index] as? Number)?.toLong() ?: continue
            if (a <= b) firstBeforeSecond++ else secondBeforeFirst++
        }
        return if (firstBeforeSecond >= secondBeforeFirst) {
            first to second
        } else {
            second to first
        }
    }

    private inline fun <reified T> Any.firstInstanceFieldValue(): T? =
        instanceFieldValues().firstNotNullOfOrNull { it as? T }

    private fun Any.instanceFieldValues(): List<Any?> {
        val values = ArrayList<Any?>()
        var clazz: Class<*>? = javaClass
        while (clazz != null) {
            for (field in clazz.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                values += field.getValueOrNull(this)
            }
            clazz = clazz.superclass
        }
        return values
    }

    private fun Field.getValueOrNull(instance: Any): Any? =
        runCatching {
            isAccessible = true
            get(instance)
        }.getOrNull()

    private fun Class<*>.hasInstanceFieldAssignableTo(type: Class<*>): Boolean {
        var clazz: Class<*>? = this
        while (clazz != null) {
            for (field in clazz.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) && type.isAssignableFrom(field.type)) {
                    return true
                }
            }
            clazz = clazz.superclass
        }
        return false
    }

    private fun logObservedCueCount(newCueCount: Int, source: String) {
        if (newCueCount <= 0) return
        val total = session.observedCueCount()
        if (total <= 5 || total % 25 == 0) {
            logV(name, "Observed $newCueCount new caption cue(s) from $source, total=$total")
        }
    }

    private fun observeCaptionTrack(track: Any?, source: String) {
        val update = CaptionLanguageState.inspectCaptionTrack(track, source)
        val shouldClearRenderers = TranslationScheduler.onCaptionTrackChanged(
            languageChanged = update.languageChanged,
            disabled = update.captionsDisabled,
            resolvedFromAuto = update.resolvedFromAuto,
            videoChanged = update.videoChanged,
            videoId = update.videoId,
            trackKey = update.trackKey,
        )
        if (!shouldClearRenderers) return
        synchronized(rendererStates) {
            rendererStates.clear()
        }
        rendererSequence.set(0L)
    }

    fun reapplyVisibleStyle() {
        mainHandler.post {
            val now = System.currentTimeMillis()
            val snapshot = synchronized(rendererStates) {
                rendererStates.entries
                    .filter { (_, state) -> now - state.updatedAtMs <= STYLE_REAPPLY_TTL_MS }
                    .map { (renderer, state) -> renderer to state }
            }
            if (snapshot.isEmpty()) return@post
            val enabled = module.config.enabled
            for ((renderer, state) in snapshot) {
                if (!enabled) {
                    invokeRenderer(
                        renderer = renderer,
                        method = state.method,
                        text = state.normalizedText,
                        source = "style_reapply_off",
                        originalLength = state.normalizedText.length,
                        applyPadding = false,
                    )
                    continue
                }
                val cueText = state.cueText?.takeIf { it.isNotEmpty() } ?: state.normalizedText
                val translated = session.translationFor(cueText)
                val nextText: CharSequence = if (!translated.isNullOrBlank()) {
                    replacementForTranslatedCue(
                        cueText = cueText,
                        renderedFragment = state.normalizedText,
                        translated = translated,
                    )
                } else {
                    formatCaption(state.normalizedText)
                }
                invokeRenderer(
                    renderer = renderer,
                    method = state.method,
                    text = nextText,
                    source = "style_reapply",
                    originalLength = state.normalizedText.length,
                    applyPadding = true,
                )
            }
        }
    }

    private fun rememberRendererState(
        renderer: Any,
        method: Method,
        normalizedText: String,
        cueText: String?,
        cueIndex: Int?,
    ) {
        if (normalizedText.isEmpty()) return
        synchronized(rendererStates) {
            rendererStates[renderer] = RendererState(
                method = method,
                normalizedText = normalizedText,
                cueText = cueText,
                cueIndex = cueIndex,
                sequence = rendererSequence.incrementAndGet(),
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private fun replacementForTranslatedCue(
        cueText: String,
        renderedFragment: String,
        translated: String,
    ): CharSequence {
        val normalizedCue = CaptionCue.normalize(cueText)
        val normalizedFragment = CaptionCue.normalize(renderedFragment)
        if (normalizedCue.isEmpty() || normalizedFragment.isEmpty()) return renderedFragment
        val shouldDisplayBlock = normalizedCue == normalizedFragment ||
            normalizedCue.endsWith(normalizedFragment)
        return if (shouldDisplayBlock) {
            BilingualFormatter.format(normalizedCue, translated)
        } else {
            ""
        }
    }

    private fun refreshVisibleRenderers(
        original: String,
        source: String,
        cueIndices: Set<Int>,
    ) {
        val normalized = CaptionCue.normalize(original)
        if (normalized.isEmpty()) return
        mainHandler.post {
            val now = System.currentTimeMillis()
            val snapshot = synchronized(rendererStates) {
                rendererStates.entries
                    .filter { (_, state) -> now - state.updatedAtMs <= RENDERER_STATE_TTL_MS }
                    .map { (renderer, state) -> renderer to state }
            }
            val formatted = formatCaption(normalized)
            if (formatted.toString() == normalized) return@post
            fun isCueCompatible(state: RendererState): Boolean {
                val stateCueIndex = state.cueIndex
                if (cueIndices.isEmpty() || stateCueIndex == null) return true
                return stateCueIndex in cueIndices
            }
            val exactTargets = snapshot.filter { (_, state) ->
                state.normalizedText == normalized && isCueCompatible(state)
            }
            if (exactTargets.isNotEmpty()) {
                AlignDiag.log {
                    "refresh mode=exact source=$source cueIndices=$cueIndices targets=${exactTargets.size} " +
                        "orig=${AlignDiag.textSummary(normalized)}"
                }
                for ((renderer, state) in exactTargets) {
                    invokeRenderer(renderer, state.method, formatted, source, normalized.length)
                }
                return@post
            }
            val coveredTargets = snapshot
                .filter { (_, state) ->
                    state.normalizedText.isNotEmpty() &&
                        normalized.contains(state.normalizedText) &&
                        isCueCompatible(state)
                }
                .sortedBy { (_, state) -> state.sequence }
            if (coveredTargets.isEmpty()) return@post
            AlignDiag.log {
                "refresh mode=covered source=$source cueIndices=$cueIndices targets=${coveredTargets.size} " +
                    "orig=${AlignDiag.textSummary(normalized)}"
            }
            for ((renderer, state) in coveredTargets.dropLast(1)) {
                invokeRenderer(renderer, state.method, "", source, normalized.length)
            }
            val anchor = coveredTargets.last()
            invokeRenderer(anchor.first, anchor.second.method, formatted, source, normalized.length)
        }
    }

    private fun applySubtitleHorizontalPadding(renderer: Any) {
        val view = renderer as? View ?: return
        val original = synchronized(originalHorizontalPaddings) {
            originalHorizontalPaddings.getOrPut(view) { view.paddingLeft to view.paddingRight }
        }
        if (module.config.subtitleCenterAlignEnabled) {
            val minPadPx = (SUBTITLE_HORIZONTAL_PADDING_DP * view.resources.displayMetrics.density + 0.5f).toInt()
            val targetLeft = maxOf(original.first, minPadPx)
            val targetRight = maxOf(original.second, minPadPx)
            if (view.paddingLeft != targetLeft || view.paddingRight != targetRight) {
                view.setPadding(targetLeft, view.paddingTop, targetRight, view.paddingBottom)
            }
        } else if (view.paddingLeft != original.first || view.paddingRight != original.second) {
            view.setPadding(original.first, view.paddingTop, original.second, view.paddingBottom)
        }
    }

    private fun restoreSubtitleHorizontalPadding(renderer: Any) {
        val view = renderer as? View ?: return
        val original = synchronized(originalHorizontalPaddings) {
            originalHorizontalPaddings[view]
        } ?: return
        if (view.paddingLeft != original.first || view.paddingRight != original.second) {
            view.setPadding(original.first, view.paddingTop, original.second, view.paddingBottom)
        }
    }

    private fun invokeRenderer(
        renderer: Any,
        method: Method,
        text: CharSequence,
        source: String,
        originalLength: Int,
        applyPadding: Boolean = true,
    ) {
        runCatching {
            if (applyPadding) {
                applySubtitleHorizontalPadding(renderer)
            } else {
                restoreSubtitleHorizontalPadding(renderer)
            }
            withApplyingTranslatedText {
                method.invoke(renderer, text)
            }
        }.onSuccess {
            if (text.isNotEmpty()) {
                logV(name, "Refreshed visible caption from $source, length=$originalLength")
            }
        }.onFailure { e ->
            logW(name, "Unable to refresh visible caption", e)
        }
    }

    private fun Executable.shortName(): String =
        "${declaringClass.name}#$name(${parameterTypes.joinToString { it.simpleName }})"

    private fun Executable.stableId(): String =
        "${declaringClass.name}#$name#${parameterTypes.joinToString { it.name }}"

    private fun DexKitBridge.findCaptionTimelineBuildMethod(): MethodData? {
        val addLineMethod = findMethod {
            matcher {
                returnType("void")
                paramTypes("java.lang.CharSequence", "long", "long")
                usingEqStrings(NON_DECREASING_SUBTITLE_TIME_ERROR)
            }
        }.singleOrNull()
        val builderClass = addLineMethod?.declaredClass ?: return null
        val candidates = builderClass.methods.filter { method ->
            method.isMethod &&
                method.paramCount == 0 &&
                method.returnTypeName != "void" &&
                method.returnType?.hasAtLeastListFields(count = 3) == true
        }
        return candidates.singleOrNull() ?: candidates.firstOrNull()
    }

    private fun ClassData.hasAtLeastListFields(count: Int): Boolean =
        fields.count { !Modifier.isStatic(it.modifiers) && it.typeName == "java.util.List" } >= count

    private fun ClassData.hasInstanceFieldTypeInHierarchy(typeName: String): Boolean {
        var clazz: ClassData? = this
        while (clazz != null) {
            if (clazz.fields.any { !Modifier.isStatic(it.modifiers) && it.typeName == typeName }) {
                return true
            }
            clazz = clazz.superClass
        }
        return false
    }

    private fun DexKitBridge.findCaptionRenderTextMethods(): List<MethodData> =
        findMethod {
            matcher {
                returnType("void")
                paramTypes("java.lang.CharSequence")
            }
        }.filter { method ->
            method.declaredClass?.hasInstanceFieldTypeInHierarchy(EDITABLE_TYPE) == true &&
                !method.isConstructor
        }

    private fun DexKitBridge.findCaptionOverlayUpdateMethods(): List<MethodData> =
        findMethod {
            matcher {
                returnType("void")
                paramTypes("java.util.List")
            }
        }.filter { method ->
            method.declaredClass?.hasInstanceFieldTypeInHierarchy(SPARSE_ARRAY_TYPE) == true &&
                !method.isConstructor
        }

    private fun DexKitBridge.findCaptionTrackClassName(): String? =
        findMethod {
            matcher {
                returnType("boolean")
                usingEqStrings(AUTO_TRANSLATE_CAPTIONS_OPTION)
            }
        }.singleOrNull { method -> method.isMethod && method.paramCount == 0 }
            ?.toMethod()
            ?.declaringClass
            ?.name

    private fun DexKitBridge.findCaptionTrackStateMethods(trackClassName: String): List<MethodData> =
        findMethod {
            matcher {
                returnType("void")
                paramTypes(trackClassName)
                usingEqStrings(MENU_ITEM_CAPTIONS_KEY)
            }
        }.filter { method ->
            method.isMethod &&
                !Modifier.isAbstract(method.modifiers)
        }

    private const val NON_DECREASING_SUBTITLE_TIME_ERROR =
        "subtitles are not given in non-decreasing start time order"
    private const val AUTO_TRANSLATE_CAPTIONS_OPTION = "AUTO_TRANSLATE_CAPTIONS_OPTION"
    private const val MENU_ITEM_CAPTIONS_KEY = "menu_item_captions"
    private const val EDITABLE_TYPE = "android.text.Editable"
    private const val SPARSE_ARRAY_TYPE = "android.util.SparseArray"
    private const val RENDERER_STATE_TTL_MS = 2_000L
    private const val STYLE_REAPPLY_TTL_MS = 15_000L
    private const val SUBTITLE_HORIZONTAL_PADDING_DP = 20f

    private data class RendererState(
        val method: Method,
        val normalizedText: String,
        val cueText: String?,
        val cueIndex: Int?,
        val sequence: Long,
        val updatedAtMs: Long,
    )
}
