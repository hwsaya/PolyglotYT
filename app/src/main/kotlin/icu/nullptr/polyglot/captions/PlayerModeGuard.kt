package icu.nullptr.polyglot.captions

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.util.logD
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object PlayerModeGuard {
    private const val TAG = "PlayerModeGuard"
    private const val MAX_ANCESTOR_DEPTH = 24
    private const val BLOCK_LOG_INTERVAL_MS = 10_000L
    private const val MIN_WATCH_PLAYER_HEIGHT_DP = 140

    private val ALLOWED_PLAYER_TYPES = setOf(
        "WATCH_WHILE_MAXIMIZED",
        "WATCH_WHILE_FULLSCREEN",
    )

    private val INACTIVE_PLAYER_TYPES = setOf(
        "NONE",
        "HIDDEN",
    )

    private val BLOCKED_ID_KEYWORDS = arrayOf(
        "inline_player",
        "inline_playback",
        "inline_muted",
        "feed_player",
        "reel_",
        "shorts_",
    )

    private val STRICT_BLOCKED_CLASS_KEYWORDS = arrayOf(
        "inlineplayer",
        "reelplayer",
        "reelwatch",
        "shortsplayer",
    )

    private val FALLBACK_BLOCKED_CLASS_KEYWORDS = arrayOf(
        "recyclerview",
    )

    private val resourceIdNameCache = ConcurrentHashMap<Int, String>()

    @Volatile
    private var playerTypeHookInstalled: Boolean = false

    @Volatile
    private var currentPlayerType: String? = null

    @Volatile
    private var hasObservedActivePlayerType: Boolean = false

    @Volatile
    private var lastBlockSignature: String = ""

    @Volatile
    private var lastBlockLogMs: Long = 0L

    @Volatile
    private var lastAllowedState: Boolean? = null

    fun markPlayerTypeHookInstalled(installed: Boolean) {
        playerTypeHookInstalled = installed
        logD(TAG, "PlayerType hook installed=$installed")
    }

    fun onPlayerTypeObserved(modeName: String, source: String) {
        val normalized = modeName.trim().uppercase(Locale.ROOT)
        if (normalized.isEmpty()) return
        if (normalized !in INACTIVE_PLAYER_TYPES) {
            hasObservedActivePlayerType = true
        }
        val previous = currentPlayerType
        if (previous == normalized) return
        val wasAllowed = previous != null && previous in ALLOWED_PLAYER_TYPES
        val nowAllowed = normalized in ALLOWED_PLAYER_TYPES
        currentPlayerType = normalized
        logD(TAG, "PlayerType changed: ${previous ?: "NONE"} -> $normalized (allowed=$nowAllowed) from $source")
        if (module.config.watchPageOnlyEnabled && wasAllowed != nowAllowed) {
            TranslationScheduler.onPlayerModeChanged(allowed = nowAllowed)
        }
    }

    fun onSettingChanged(enabled: Boolean) {
        lastBlockSignature = ""
        lastBlockLogMs = 0L
        lastAllowedState = null
        logD(TAG, "watchPageOnlyEnabled changed to $enabled (currentPlayerType=${currentPlayerType ?: "UNOBSERVED"})")
        if (enabled && playerTypeHookInstalled && hasObservedActivePlayerType) {
            val mode = currentPlayerType
            if (mode == null || mode !in ALLOWED_PLAYER_TYPES) {
                TranslationScheduler.onPlayerModeChanged(allowed = false)
            }
        }
    }

    fun isTranslationAllowed(view: View?, source: String): Boolean {
        if (!module.config.watchPageOnlyEnabled) {
            return true
        }
        val activity = view?.context?.findActivityOrNull()
        if (activity != null && activity.isInPictureInPictureMode) {
            recordDecision(allowed = false, reason = "pip", source = source, view = view)
            return false
        }
        if (view != null) {
            val blockedAncestor = findBlockedAncestor(view, includeFallbackClasses = !playerTypeHookInstalled)
            if (blockedAncestor != null) {
                recordDecision(allowed = false, reason = "view_tree:$blockedAncestor", source = source, view = view)
                return false
            }
        }
        if (playerTypeHookInstalled) {
            val mode = currentPlayerType
            if (mode != null && mode in ALLOWED_PLAYER_TYPES) {
                recordDecision(allowed = true, reason = "allowed", source = source, view = view)
                return true
            }
            if (!hasObservedActivePlayerType && view != null && isInsideFullSizeWatchPlayer(view)) {
                recordDecision(allowed = true, reason = "watch_player_fallback", source = source, view = view)
                return true
            }
            val reason = if (mode == null) "player_type_unobserved" else "player_type:$mode"
            recordDecision(allowed = false, reason = reason, source = source, view = view)
            return false
        }
        if (view != null && isInsideMiniWatchPlayer(view)) {
            recordDecision(allowed = false, reason = "mini_watch_player", source = source, view = view)
            return false
        }
        recordDecision(allowed = true, reason = "allowed", source = source, view = view)
        return true
    }

    private fun recordDecision(allowed: Boolean, reason: String, source: String, view: View?) {
        val prevAllowed = lastAllowedState
        if (allowed) {
            if (prevAllowed != true) {
                lastAllowedState = true
                lastBlockSignature = ""
                logD(
                    TAG,
                    "Allowed translation from $source (reason=$reason, " +
                        "playerType=${currentPlayerType ?: "UNOBSERVED"}, " +
                        "hookInstalled=$playerTypeHookInstalled)",
                )
            }
            return
        }
        lastAllowedState = false
        val now = System.currentTimeMillis()
        val signature = "$source|$reason|${currentPlayerType ?: "UNOBSERVED"}"
        if (signature == lastBlockSignature && now - lastBlockLogMs < BLOCK_LOG_INTERVAL_MS) {
            return
        }
        lastBlockSignature = signature
        lastBlockLogMs = now
        val hierarchy = if (module.config.debugLogEnabled && view != null) {
            " ancestors=[${summarizeAncestors(view)}]"
        } else {
            ""
        }
        logD(
            TAG,
            "Blocked translation from $source: reason=$reason, " +
                "playerType=${currentPlayerType ?: "UNOBSERVED"}, " +
                "hookInstalled=$playerTypeHookInstalled$hierarchy",
        )
    }

    private fun findBlockedAncestor(view: View, includeFallbackClasses: Boolean): String? {
        var current: View? = view
        var depth = 0
        while (current != null && depth < MAX_ANCESTOR_DEPTH) {
            val idName = resolveIdName(current)
            if (idName.isNotEmpty()) {
                val loweredId = idName.lowercase(Locale.ROOT)
                for (keyword in BLOCKED_ID_KEYWORDS) {
                    if (loweredId.contains(keyword)) {
                        return "id=$idName"
                    }
                }
            }
            val className = current.javaClass.name.lowercase(Locale.ROOT)
            for (keyword in STRICT_BLOCKED_CLASS_KEYWORDS) {
                if (className.contains(keyword)) {
                    return "cls=${current.javaClass.simpleName}"
                }
            }
            if (includeFallbackClasses) {
                for (keyword in FALLBACK_BLOCKED_CLASS_KEYWORDS) {
                    if (className.contains(keyword)) {
                        return "cls=${current.javaClass.simpleName}"
                    }
                }
            }
            current = current.parent as? View
            depth++
        }
        return null
    }

    private fun isInsideFullSizeWatchPlayer(view: View): Boolean {
        val watchPlayer = findWatchPlayerAncestor(view) ?: return false
        val density = watchPlayer.resources.displayMetrics.density.coerceAtLeast(1f)
        val minHeightPx = (MIN_WATCH_PLAYER_HEIGHT_DP * density).toInt()
        val height = watchPlayer.height
        return height == 0 || height >= minHeightPx
    }

    private fun isInsideMiniWatchPlayer(view: View): Boolean {
        val watchPlayer = findWatchPlayerAncestor(view) ?: return false
        val density = watchPlayer.resources.displayMetrics.density.coerceAtLeast(1f)
        val minHeightPx = (MIN_WATCH_PLAYER_HEIGHT_DP * density).toInt()
        val height = watchPlayer.height
        return height in 1 until minHeightPx
    }

    private fun findWatchPlayerAncestor(view: View): View? {
        var current: View? = view
        var depth = 0
        while (current != null && depth < MAX_ANCESTOR_DEPTH) {
            val idName = resolveIdName(current)
            if (idName == "watch_player") {
                return current
            }
            current = current.parent as? View
            depth++
        }
        return null
    }

    private fun summarizeAncestors(view: View): String {
        val parts = ArrayList<String>(10)
        var current: View? = view
        var depth = 0
        while (current != null && depth < 12) {
            val idName = resolveIdName(current)
            val simpleName = current.javaClass.simpleName
            val label = if (idName.isNotEmpty()) "$simpleName#$idName" else simpleName
            parts.add(label)
            current = current.parent as? View
            depth++
        }
        return parts.joinToString(" -> ")
    }

    private fun resolveIdName(view: View): String {
        val id = view.id
        if (id == View.NO_ID || id == 0) return ""
        resourceIdNameCache[id]?.let { return it }
        val resolved = runCatching { view.resources.getResourceEntryName(id) }.getOrDefault("")
        resourceIdNameCache[id] = resolved
        return resolved
    }

    private tailrec fun Context.findActivityOrNull(): Activity? =
        when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext?.findActivityOrNull()
            else -> null
        }
}
