package icu.nullptr.polyglot.util

import android.content.Context
import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.TokenUsageTracker
import java.util.concurrent.ConcurrentHashMap

object DegradeNotifier {
    private const val TAG = "DegradeNotifier"
    private const val COOLDOWN_MS = 30_000L

    private val lastLoggedByType = ConcurrentHashMap<String, Long>()

    fun init(@Suppress("UNUSED_PARAMETER") context: Context) = Unit

    fun notifyFallbackToSingleLine(missedCount: Int) {
        val message = runCatching {
            module.res.getString(R.string.degrade_batch_fallback_single, missedCount)
        }.getOrNull() ?: return
        logRateLimited("fallback_single", message)
    }

    fun notifyChunkCooldown(delaySeconds: Long) {
        val message = runCatching {
            module.res.getString(R.string.degrade_network_cooldown, delaySeconds)
        }.getOrNull() ?: return
        logRateLimited("chunk_cooldown", message)
    }

    fun notifyApiKeyMissing() {
        val message = runCatching {
            module.res.getString(R.string.degrade_api_key_missing)
        }.getOrNull() ?: return
        logRateLimited("api_key_missing", message)
    }

    fun notifyDailyBudgetExceeded(budget: Long) {
        val message = runCatching {
            module.res.getString(
                R.string.degrade_daily_budget_exceeded,
                TokenUsageTracker.formatCompact(budget),
            )
        }.getOrNull() ?: return
        logRateLimited("daily_budget", message)
    }

    fun notifyInvalidLanguageCodes(dropped: String) {
        val message = runCatching {
            module.res.getString(R.string.skip_languages_invalid_dropped, dropped)
        }.getOrNull() ?: return
        logW(TAG, message)
    }

    private fun logRateLimited(type: String, message: String) {
        val now = System.currentTimeMillis()
        val prev = lastLoggedByType[type] ?: 0L
        if (now - prev < COOLDOWN_MS) return
        lastLoggedByType[type] = now
        logW(TAG, message)
    }
}
