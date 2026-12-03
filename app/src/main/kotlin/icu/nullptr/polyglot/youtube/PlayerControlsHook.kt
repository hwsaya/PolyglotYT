package icu.nullptr.polyglot.youtube

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.TextView
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.captions.TranslationScheduler
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.ConfigTransfer
import icu.nullptr.polyglot.settings.SettingsOptions
import icu.nullptr.polyglot.translate.TokenUsageTracker
import icu.nullptr.polyglot.util.findAndHookAfter
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logW
import org.luckypray.dexkit.DexKitBridge
import java.util.WeakHashMap

object PlayerControlsHook : BaseHook {
    override val name = "PlayerControlsHook"
    override val totalHooks = 1

    private val translateButtons = WeakHashMap<View, View>()
    private val boundSubtitleButtons = WeakHashMap<View, Boolean>()

    @Volatile
    private var cachedSubtitleButtonId: Int = View.NO_ID

    override fun install(dexkit: DexKitBridge): Int {
        findAndHookAfter(
            clazz = ViewGroup::class.java,
            methodName = "addView",
            View::class.java,
            Integer.TYPE,
            ViewGroup.LayoutParams::class.java,
        ) { chain, _ ->
            val parent = chain.thisObject as? ViewGroup ?: return@findAndHookAfter
            val child = chain.getArg(0) as? View ?: return@findAndHookAfter
            if (child.isPlayerSubtitleButton()) {
                parent.post { parent.ensureTranslateButtonAfter(child) }
            }
        }

        logD(name, "Hooked player controls addView")
        return 1
    }

    private fun ViewGroup.ensureTranslateButtonAfter(subtitleButton: View) {
        runCatching {
            if (indexOfChild(subtitleButton) < 0) return

            val existingButtons = findTranslateButtons()
            val translateButton = translateButtons[subtitleButton]?.takeIf { indexOfChild(it) >= 0 }
                ?: existingButtons.firstOrNull()
                ?: createTranslateButton(subtitleButton)?.also { _ ->
                    logD(
                        name,
                        "Inserted player translate button: parent=${javaClass.name} " +
                                "subtitleParams=${subtitleButton.layoutParams?.javaClass?.name}",
                    )
                }
                ?: return

            translateButton.tag = TRANSLATE_BUTTON_TAG
            translateButtons[subtitleButton] = translateButton
            existingButtons.filter { it !== translateButton }.forEach(::removeView)
            moveTranslateButtonAfter(subtitleButton, translateButton)

            applyTranslateButtonLayout(subtitleButton, translateButton)
            syncTranslateButtonState(subtitleButton, translateButton)
            bindTranslateButton(subtitleButton, translateButton)
        }.onFailure { e ->
            logW(name, "Unable to insert player translate button", e)
        }
    }

    private fun ViewGroup.createTranslateButton(subtitleButton: View): ImageView? {
        val layoutId = context.resourceId("youtube_controls_overlay_subtitle_button", "layout")
        val button = if (layoutId != 0) {
            LayoutInflater.from(context).inflate(layoutId, this, false) as? ImageView
        } else {
            runCatching {
                subtitleButton.javaClass
                    .getConstructor(Context::class.java)
                    .newInstance(context) as? ImageView
            }.getOrNull()
        } ?: return null

        button.id = View.generateViewId()
        button.tag = TRANSLATE_BUTTON_TAG
        button.contentDescription = translateContentDescription()
        button.isClickable = true
        button.isLongClickable = true
        button.isFocusable = true
        button.scaleType = ImageView.ScaleType.CENTER_INSIDE

        copyButtonVisuals(subtitleButton, button)
        button.setImageDrawable(module.res.getDrawable(R.drawable.outline_translate_24, null))
        button.setOnClickListener {
            module.config.enabled = !module.config.enabled
            TranslationScheduler.onEnabledChanged(module.config.enabled)
            syncTranslateButtonState(subtitleButton, button)
            CaptionHook.reapplyVisibleStyle()
            logD(name, "Player translate button changed: enabled=${module.config.enabled}")
        }
        button.setOnLongClickListener {
            openQuickMenu(subtitleButton, button)
            true
        }
        return button
    }

    private fun ViewGroup.moveTranslateButtonAfter(subtitleButton: View, translateButton: View) {
        if (indexOfChild(translateButton) == indexOfChild(subtitleButton) + 1) return
        if (indexOfChild(translateButton) >= 0) {
            removeView(translateButton)
        }

        val insertIndex = (indexOfChild(subtitleButton) + 1).coerceIn(0, childCount)
        addView(translateButton, insertIndex)
    }

    private fun ViewGroup.applyTranslateButtonLayout(subtitleButton: View, translateButton: View) {
        val subtitleParams = subtitleButton.layoutParams ?: return
        translateButton.layoutParams = subtitleParams.copyForParent()

        if (this !is RelativeLayout) {
            return
        }

        val sourceParams = subtitleButton.layoutParams as? RelativeLayout.LayoutParams ?: return
        val targetId = sourceParams.firstRelativeTarget()
            ?: findViewIdByEntryName("player_overflow_button")
            ?: findViewIdByEntryName("player_overflow_button_container")
            ?: findViewIdByEntryName("new_player_overflow_button")
            ?: return

        val subtitleRelativeParams = RelativeLayout.LayoutParams(sourceParams).apply {
            replaceHorizontalTarget(translateButton.id)
        }
        val translateRelativeParams = RelativeLayout.LayoutParams(sourceParams).apply {
            replaceHorizontalTarget(targetId)
        }

        subtitleButton.layoutParams = subtitleRelativeParams
        translateButton.layoutParams = translateRelativeParams
    }

    private fun bindTranslateButton(subtitleButton: View, translateButton: View) {
        if (boundSubtitleButtons[subtitleButton] == true) return
        boundSubtitleButtons[subtitleButton] = true

        subtitleButton.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            (subtitleButton.parent as? ViewGroup)?.let { parent ->
                parent.applyTranslateButtonLayout(subtitleButton, translateButton)
                syncTranslateButtonState(subtitleButton, translateButton)
            }
        }

        subtitleButton.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                (view.parent as? ViewGroup)?.post {
                    (view.parent as? ViewGroup)?.ensureTranslateButtonAfter(view)
                }
            }

            override fun onViewDetachedFromWindow(view: View) {
                val button = translateButtons.remove(view) ?: return
                boundSubtitleButtons.remove(view)
                val parent = button.parent as? ViewGroup ?: return
                if (!parent.hasPlayerSubtitleButton()) {
                    parent.removeView(button)
                }
            }
        })
    }

    private fun syncTranslateButtonState(subtitleButton: View, translateButton: View) {
        translateButton.visibility = subtitleButton.visibility
        translateButton.isEnabled = subtitleButton.isEnabled
        translateButton.alpha = subtitleButton.alpha
        translateButton.contentDescription = translateContentDescription()
        (translateButton as? ImageView)?.imageAlpha = if (module.config.enabled) 255 else 120
    }

    private fun copyButtonVisuals(source: View, target: ImageView) {
        target.minimumWidth = source.minimumWidth
        target.minimumHeight = source.minimumHeight
        target.setPaddingRelative(
            source.paddingStart,
            source.paddingTop,
            source.paddingEnd,
            source.paddingBottom,
        )
        target.background = source.background?.constantState?.newDrawable()?.mutate()

        val sourceImage = source as? ImageView
        target.imageTintList = sourceImage?.imageTintList ?: ColorStateList.valueOf(Color.WHITE)
    }

    private fun View.isPlayerSubtitleButton(): Boolean {
        val viewId = id
        if (viewId == View.NO_ID) return false
        val cachedId = cachedSubtitleButtonId
        if (cachedId != View.NO_ID) {
            return viewId == cachedId
        }
        val resolvedId = context.resourceId(SUBTITLE_BUTTON_ENTRY_NAME, "id")
        if (resolvedId != 0) {
            cachedSubtitleButtonId = resolvedId
            return viewId == resolvedId
        }
        val matched = runCatching {
            resources.getResourceEntryName(viewId) == SUBTITLE_BUTTON_ENTRY_NAME
        }.getOrDefault(false)
        if (matched) {
            cachedSubtitleButtonId = viewId
        }
        return matched
    }

    private fun View.isTranslateButton(): Boolean =
        tag == TRANSLATE_BUTTON_TAG || tag == LEGACY_TRANSLATE_BUTTON_TAG_BOUND

    private fun ViewGroup.findTranslateButtons(): List<View> =
        (0 until childCount).mapNotNull { index ->
            getChildAt(index).takeIf { it.isTranslateButton() }
        }

    private fun ViewGroup.hasPlayerSubtitleButton(): Boolean =
        (0 until childCount).any { index ->
            getChildAt(index).isPlayerSubtitleButton()
        }

    private fun ViewGroup.findViewIdByEntryName(entryName: String): Int? {
        val directId = context.resourceId(entryName, "id").takeIf { it != 0 }
        if (directId != null && findViewById<View>(directId) != null) return directId

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val childEntryName = runCatching { child.resources.getResourceEntryName(child.id) }.getOrNull()
            if (childEntryName == entryName) return child.id
        }
        return null
    }

    private fun Context.resourceId(name: String, type: String): Int =
        resources.getIdentifier(name, type, packageName)

    private fun ViewGroup.LayoutParams.copyForParent(): ViewGroup.LayoutParams =
        runCatching {
            javaClass.getConstructor(javaClass).newInstance(this) as ViewGroup.LayoutParams
        }.getOrNull() ?: when (this) {
            is RelativeLayout.LayoutParams -> RelativeLayout.LayoutParams(this)
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(this)
            else -> ViewGroup.LayoutParams(this)
        }

    private fun RelativeLayout.LayoutParams.firstRelativeTarget(): Int? =
        listOf(RelativeLayout.START_OF, RelativeLayout.LEFT_OF).firstNotNullOfOrNull { rule ->
            getRule(rule).takeIf { it > 0 }
        }

    private fun RelativeLayout.LayoutParams.replaceHorizontalTarget(targetId: Int) {
        removeRule(RelativeLayout.START_OF)
        removeRule(RelativeLayout.LEFT_OF)
        addRule(RelativeLayout.START_OF, targetId)
    }

    private fun ViewGroup.openQuickMenu(subtitleButton: View, translateButton: View) {
        val dialogContext = context.findActivity() ?: context
        val isNight = (dialogContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val themeRes = if (isNight) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        val primaryColor = if (isNight) Color.WHITE else Color.parseColor("#1F1F1F")
        val secondaryColor = if (isNight) Color.parseColor("#B3FFFFFF") else Color.parseColor("#66000000")
        val accentColor = if (isNight) Color.parseColor("#8AB4F8") else Color.parseColor("#1A73E8")
        val dividerColor = if (isNight) Color.parseColor("#24FFFFFF") else Color.parseColor("#1F000000")
        val dp = dialogContext.resources.displayMetrics.density
        fun dpPx(value: Int): Int = (value * dp + 0.5f).toInt()

        val container = LinearLayout(dialogContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(20), dpPx(8), dpPx(20), dpPx(8))
        }

        val headerView = TextView(dialogContext).apply {
            text = quickMenuHeaderSummary()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(secondaryColor)
            setPadding(0, dpPx(2), 0, dpPx(10))
        }
        container.addView(headerView)

        var dialog: AlertDialog? = null

        fun addSectionHeader(titleRes: Int, first: Boolean = false) {
            if (!first) {
                container.addView(
                    View(dialogContext).apply {
                        setBackgroundColor(dividerColor)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dpPx(1),
                        ).apply {
                            topMargin = dpPx(8)
                            bottomMargin = dpPx(8)
                        }
                    },
                )
            }
            container.addView(
                TextView(dialogContext).apply {
                    text = module.res.getString(titleRes)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(accentColor)
                    setPadding(0, dpPx(4), 0, dpPx(4))
                },
            )
        }

        fun addActionRow(
            title: String,
            subtitle: String? = null,
            active: Boolean = false,
            onClick: (subtitleView: TextView?) -> Unit,
        ) {
            val row = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(dpPx(8), dpPx(10), dpPx(8), dpPx(10))
                val outValue = TypedValue()
                if (dialogContext.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
                    setBackgroundResource(outValue.resourceId)
                }
            }
            val titleText = if (active) {
                "$title  [${module.res.getString(R.string.quick_menu_current_badge)}]"
            } else {
                title
            }
            val titleView = TextView(dialogContext).apply {
                text = titleText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTextColor(if (active) accentColor else primaryColor)
                if (active) setTypeface(typeface, Typeface.BOLD)
            }
            row.addView(titleView)

            val subtitleView = if (subtitle != null) {
                TextView(dialogContext).apply {
                    text = subtitle
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(secondaryColor)
                    setPadding(0, dpPx(2), 0, 0)
                }.also { row.addView(it) }
            } else {
                null
            }

            row.setOnClickListener { onClick(subtitleView) }
            container.addView(row)
        }

        // Section 1: Subtitle mode
        addSectionHeader(R.string.quick_menu_section_subtitle_mode, first = true)
        val currentMode = module.config.subtitleMode
        for (option in SettingsOptions.subtitleMode) {
            addActionRow(
                title = option.label,
                active = option.value == currentMode,
            ) {
                if (module.config.subtitleMode != option.value) {
                    module.config.subtitleMode = option.value
                    CaptionHook.reapplyVisibleStyle()
                    logD(name, "Quick menu changed subtitleMode=${option.value}")
                }
                dialog?.dismiss()
            }
        }

        // Section 2: Quick appearance toggles
        addSectionHeader(R.string.quick_menu_section_appearance)
        if (module.config.subtitleMode != ConfigManager.SUBTITLE_TRANSLATION_ONLY) {
            addActionRow(
                title = module.res.getString(R.string.bilingual_style_enabled),
                subtitle = toggleStateLabel(module.config.bilingualStyleEnabled),
            ) { subtitleView ->
                val next = !module.config.bilingualStyleEnabled
                module.config.bilingualStyleEnabled = next
                subtitleView?.text = toggleStateLabel(next)
                CaptionHook.reapplyVisibleStyle()
                logD(name, "Quick menu toggled bilingualStyleEnabled=$next")
            }
        }
        addActionRow(
            title = module.res.getString(R.string.subtitle_center_align_enabled),
            subtitle = toggleStateLabel(module.config.subtitleCenterAlignEnabled),
        ) { subtitleView ->
            val next = !module.config.subtitleCenterAlignEnabled
            module.config.subtitleCenterAlignEnabled = next
            subtitleView?.text = toggleStateLabel(next)
            CaptionHook.reapplyVisibleStyle()
            logD(name, "Quick menu toggled subtitleCenterAlignEnabled=$next")
        }

        // Section 3: Saved OpenAI model presets
        if (module.config.provider == ConfigManager.PROVIDER_OPENAI) {
            val presets = ConfigTransfer.loadPresets()
            if (presets.isNotEmpty()) {
                addSectionHeader(R.string.quick_menu_section_presets)
                val currentEndpoint = module.config.openAiEndpoint.trim()
                val currentModel = module.config.openAiModel.trim()
                for (preset in presets) {
                    val isCurrent = preset.model.trim() == currentModel &&
                        preset.endpoint.trim() == currentEndpoint
                    addActionRow(
                        title = preset.name,
                        subtitle = preset.model.ifBlank { preset.endpoint },
                        active = isCurrent,
                    ) {
                        ConfigTransfer.applyPreset(preset.id)
                        syncTranslateButtonState(subtitleButton, translateButton)
                        logD(name, "Quick menu applied preset=${preset.name} model=${preset.model}")
                        dialog?.dismiss()
                    }
                }
            }
        }

        val scrollView = ScrollView(dialogContext).apply {
            addView(container)
        }

        runCatching {
            dialog = AlertDialog.Builder(dialogContext, themeRes)
                .setTitle(module.res.getString(R.string.quick_menu_title))
                .setView(scrollView)
                .setNegativeButton(module.res.getString(R.string.quick_menu_close), null)
                .show()
        }.onFailure { e ->
            logW(name, "Unable to show player quick menu", e)
        }
    }

    private fun quickMenuHeaderSummary(): String {
        val snap = TokenUsageTracker.snapshot()
        val todayCompact = TokenUsageTracker.formatCompact(snap.today.totalTokens)
        val activeEngine = if (module.config.provider == ConfigManager.PROVIDER_OPENAI) {
            module.config.openAiModel.trim().ifEmpty { SettingsOptions.providerLabel(module.config.provider) }
        } else {
            SettingsOptions.providerLabel(module.config.provider)
        }
        return module.res.getString(R.string.quick_menu_header_summary, activeEngine, todayCompact)
    }

    private fun toggleStateLabel(enabled: Boolean): String =
        module.res.getString(if (enabled) R.string.enabled else R.string.disabled)

    private tailrec fun Context.findActivity(): Activity? =
        when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext?.findActivity()
            else -> null
        }

    private fun translateContentDescription(): String {
        val state = module.res.getString(if (module.config.enabled) R.string.enabled else R.string.disabled)
        return "${module.res.getString(R.string.subtitle_quick_switch_title)} $state"
    }

    private const val SUBTITLE_BUTTON_ENTRY_NAME = "player_subtitle_button"
    private const val TRANSLATE_BUTTON_TAG = "icu.nullptr.polyglot.player_translate_button"
    private const val LEGACY_TRANSLATE_BUTTON_TAG_BOUND = "icu.nullptr.polyglot.player_translate_button_bound"
}
