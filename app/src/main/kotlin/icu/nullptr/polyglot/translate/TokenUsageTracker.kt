package icu.nullptr.polyglot.translate

import com.google.gson.JsonObject
import com.tencent.mmkv.MMKV
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.util.logI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tracks real API token usage (from OpenAI-compatible response `usage` objects)
 * and local SQLite cache hit counts across both Today and All-Time windows.
 */
object TokenUsageTracker {
    private const val TAG = "TokenUsage"
    private const val MMKV_ID = "polyglot_token_stats"

    private const val KEY_TODAY_DATE = "today_date"
    private const val KEY_TODAY_REQUESTS = "today_requests"
    private const val KEY_TODAY_PROMPT = "today_prompt"
    private const val KEY_TODAY_COMPLETION = "today_completion"
    private const val KEY_TODAY_TOTAL = "today_total"
    private const val KEY_TODAY_CACHED = "today_cached"
    private const val KEY_TODAY_CACHE_HITS = "today_cache_hits"

    private const val KEY_TOTAL_REQUESTS = "total_requests"
    private const val KEY_TOTAL_PROMPT = "total_prompt"
    private const val KEY_TOTAL_COMPLETION = "total_completion"
    private const val KEY_TOTAL_TOTAL = "total_total"
    private const val KEY_TOTAL_CACHED = "total_cached"
    private const val KEY_TOTAL_CACHE_HITS = "total_cache_hits"

    private val lock = Any()
    private val dateFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd", Locale.US)
    }

    data class UsageCounters(
        val requests: Long,
        val promptTokens: Long,
        val completionTokens: Long,
        val totalTokens: Long,
        val cachedPromptTokens: Long,
        val cacheHitLines: Long,
    )

    data class UsageSnapshot(
        val todayDate: String,
        val today: UsageCounters,
        val total: UsageCounters,
    )

    private fun kv(): MMKV? =
        runCatching { MMKV.mmkvWithID(MMKV_ID) }.getOrNull()

    fun isDailyBudgetExceeded(): Boolean {
        val budget = runCatching { module.config.dailyTokenBudget }.getOrDefault(0L)
        if (budget <= 0L) return false
        return snapshot().today.totalTokens >= budget
    }

    fun recordFromResponse(responseRoot: JsonObject, lineCount: Int) {
        val usage = responseRoot.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val prompt = usage.getLongOrZero("prompt_tokens")
        val completion = usage.getLongOrZero("completion_tokens")
        val total = usage.getLongOrZero("total_tokens").let {
            if (it > 0L) it else (prompt + completion)
        }
        val cachedDetails = usage.get("prompt_tokens_details")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.getLongOrZero("cached_tokens")
            ?: 0L
        val deepSeekCached = usage.getLongOrZero("prompt_cache_hit_tokens")
        val cachedPrompt = maxOf(cachedDetails, deepSeekCached)

        if (total <= 0L && prompt <= 0L && completion <= 0L) return
        recordApiUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = total,
            cachedPromptTokens = cachedPrompt,
            lineCount = lineCount,
        )
    }

    fun recordApiUsage(
        promptTokens: Long,
        completionTokens: Long,
        totalTokens: Long,
        cachedPromptTokens: Long,
        lineCount: Int,
    ) {
        synchronized(lock) {
            val store = kv() ?: return
            rolloverTodayLocked(store)

            store.addLong(KEY_TODAY_REQUESTS, 1L)
            store.addLong(KEY_TODAY_PROMPT, promptTokens)
            store.addLong(KEY_TODAY_COMPLETION, completionTokens)
            store.addLong(KEY_TODAY_TOTAL, totalTokens)
            store.addLong(KEY_TODAY_CACHED, cachedPromptTokens)

            store.addLong(KEY_TOTAL_REQUESTS, 1L)
            store.addLong(KEY_TOTAL_PROMPT, promptTokens)
            store.addLong(KEY_TOTAL_COMPLETION, completionTokens)
            store.addLong(KEY_TOTAL_TOTAL, totalTokens)
            store.addLong(KEY_TOTAL_CACHED, cachedPromptTokens)
        }

        logI(
            TAG,
            "API usage: lines=$lineCount, in=$promptTokens (cached=$cachedPromptTokens), " +
                "out=$completionTokens, total=$totalTokens",
        )
    }

    fun recordCacheHits(lines: Int) {
        if (lines <= 0) return
        synchronized(lock) {
            val store = kv() ?: return
            rolloverTodayLocked(store)
            store.addLong(KEY_TODAY_CACHE_HITS, lines.toLong())
            store.addLong(KEY_TOTAL_CACHE_HITS, lines.toLong())
        }
    }

    fun snapshot(): UsageSnapshot {
        synchronized(lock) {
            val todayStr = currentDateString()
            val store = kv() ?: return UsageSnapshot(
                todayDate = todayStr,
                today = UsageCounters(0, 0, 0, 0, 0, 0),
                total = UsageCounters(0, 0, 0, 0, 0, 0),
            )
            rolloverTodayLocked(store)

            return UsageSnapshot(
                todayDate = todayStr,
                today = UsageCounters(
                    requests = store.decodeLong(KEY_TODAY_REQUESTS, 0L),
                    promptTokens = store.decodeLong(KEY_TODAY_PROMPT, 0L),
                    completionTokens = store.decodeLong(KEY_TODAY_COMPLETION, 0L),
                    totalTokens = store.decodeLong(KEY_TODAY_TOTAL, 0L),
                    cachedPromptTokens = store.decodeLong(KEY_TODAY_CACHED, 0L),
                    cacheHitLines = store.decodeLong(KEY_TODAY_CACHE_HITS, 0L),
                ),
                total = UsageCounters(
                    requests = store.decodeLong(KEY_TOTAL_REQUESTS, 0L),
                    promptTokens = store.decodeLong(KEY_TOTAL_PROMPT, 0L),
                    completionTokens = store.decodeLong(KEY_TOTAL_COMPLETION, 0L),
                    totalTokens = store.decodeLong(KEY_TOTAL_TOTAL, 0L),
                    cachedPromptTokens = store.decodeLong(KEY_TOTAL_CACHED, 0L),
                    cacheHitLines = store.decodeLong(KEY_TOTAL_CACHE_HITS, 0L),
                ),
            )
        }
    }

    fun reset() {
        synchronized(lock) {
            kv()?.clearAll()
        }
    }

    fun formatCompact(count: Long): String =
        when {
            count >= 1_000_000L -> String.format(Locale.US, "%.2fM", count / 1_000_000.0)
            count >= 1_000L -> String.format(Locale.US, "%.1fK", count / 1_000.0)
            else -> count.toString()
        }

    private fun rolloverTodayLocked(store: MMKV) {
        val today = currentDateString()
        val saved = store.decodeString(KEY_TODAY_DATE, "")
        if (saved == today) return

        store.encode(KEY_TODAY_DATE, today)
        store.encode(KEY_TODAY_REQUESTS, 0L)
        store.encode(KEY_TODAY_PROMPT, 0L)
        store.encode(KEY_TODAY_COMPLETION, 0L)
        store.encode(KEY_TODAY_TOTAL, 0L)
        store.encode(KEY_TODAY_CACHED, 0L)
        store.encode(KEY_TODAY_CACHE_HITS, 0L)
    }

    private fun currentDateString(): String =
        dateFormat.get()?.format(Date()) ?: "unknown"

    private fun MMKV.addLong(key: String, delta: Long) {
        if (delta == 0L) return
        encode(key, decodeLong(key, 0L) + delta)
    }

    private fun JsonObject.getLongOrZero(member: String): Long =
        runCatching {
            val el = get(member)
            if (el != null && el.isJsonPrimitive) el.asLong else 0L
        }.getOrDefault(0L)
}
