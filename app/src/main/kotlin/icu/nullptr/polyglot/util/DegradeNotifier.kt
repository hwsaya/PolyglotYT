package icu.nullptr.polyglot.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.TokenUsageTracker
import java.util.concurrent.ConcurrentHashMap

/**
 * Rate-limited Toast notifier for runtime feature degradations
 * (batch fallback, network cooldown, missing API key, daily token budget reached)
 * and immediate user-action validation notices.
 */
object DegradeNotifier {
    private const val TAG = "DegradeNotifier"
    private const val COOLDOWN_MS = 30_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastShownByType = ConcurrentHashMap<String, Long>()

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun notifyFallbackToSingleLine(missedCount: Int) {
        val message = runCatching {
            module.res.getString(R.string.degrade_batch_fallback_single, missedCount)
        }.getOrNull() ?: return
        showRateLimited("fallback_single", message)
    }

    fun notifyChunkCooldown(delaySeconds: Long) {
        val message = runCatching {
            module.res.getString(R.string.degrade_network_cooldown, delaySeconds)
        }.getOrNull() ?: return
        showRateLimited("chunk_cooldown", message)
    }

    fun notifyApiKeyMissing() {
        val message = runCatching {
            module.res.getString(R.string.degrade_api_key_missing)
        }.getOrNull() ?: return
        showRateLimited("api_key_missing", message)
    }

    fun notifyDailyBudgetExceeded(budget: Long) {
        val message = runCatching {
            module.res.getString(
                R.string.degrade_daily_budget_exceeded,
                TokenUsageTracker.formatCompact(budget),
            )
        }.getOrNull() ?: return
        showRateLimited("daily_budget", message)
    }

    fun notifyInvalidLanguageCodes(dropped: String) {
        val message = runCatching {
            module.res.getString(R.string.skip_languages_invalid_dropped, dropped)
        }.getOrNull() ?: return
        showImmediate(message)
    }

    private fun showImmediate(message: String) {
        val ctx = appContext ?: return
        mainHandler.post {
            runCatching {
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showRateLimited(type: String, message: String) {
        val now = System.currentTimeMillis()
        val prev = lastShownByType[type] ?: 0L
        if (now - prev < COOLDOWN_MS) return
        lastShownByType[type] = now
        logW(TAG, message)
        showImmediate(message)
    }
}
