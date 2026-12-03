package icu.nullptr.polyglot.translate

import icu.nullptr.polyglot.captions.CaptionCue
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.providers.BatchAlignmentException
import icu.nullptr.polyglot.translate.providers.MicrosoftTranslator
import icu.nullptr.polyglot.translate.providers.OpenAICompatibleTranslator
import icu.nullptr.polyglot.translate.providers.YouTubeCommentTranslator
import icu.nullptr.polyglot.util.AlignDiag
import icu.nullptr.polyglot.util.DegradeNotifier
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logW
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object TranslationManager {
    const val TAG = "TranslationManager"
    const val MIN_TIMEOUT_MS = 5_000
    const val BASE_RETRY_DELAY_MS = 750L

    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val activeConnections = ConcurrentHashMap<HttpURLConnection, Long>()
    private val currentGeneration = AtomicLong(0L)

    private val urgentExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Urgent"))
    private val prefetchExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Prefetch"))
    private val cancelExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Cancel"))

    fun supportsBatching(): Boolean = translator() === OpenAICompatibleTranslator

    fun cancelAll(newGeneration: Long) {
        currentGeneration.set(newGeneration)
        inFlight.clear()
        val toAbort = ArrayList<HttpURLConnection>()
        val iterator = activeConnections.entries.iterator()
        while (iterator.hasNext()) {
            val (connection, gen) = iterator.next()
            if (gen != TranslationRequest.UNTRACKED_GENERATION && gen < newGeneration) {
                iterator.remove()
                toAbort.add(connection)
            }
        }
        if (toAbort.isNotEmpty()) {
            logD(TAG, "Aborted ${toAbort.size} active HTTP connection(s) for gen<$newGeneration")
            runCatching {
                cancelExecutor.execute {
                    for (connection in toAbort) {
                        runCatching { connection.disconnect() }
                    }
                }
            }
        }
    }

    fun isGenerationActive(generation: Long): Boolean =
        generation == TranslationRequest.UNTRACKED_GENERATION || generation == currentGeneration.get()

    fun registerActiveConnection(generation: Long, connection: HttpURLConnection) {
        if (!isGenerationActive(generation)) {
            runCatching { connection.disconnect() }
            throw IllegalStateException("Translation cancelled")
        }
        activeConnections[connection] = generation
    }

    fun unregisterActiveConnection(connection: HttpURLConnection) {
        activeConnections.remove(connection)
    }

    fun translateBatchAsync(
        texts: List<String>,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        contextBefore: List<String>,
        contextAfter: List<String>,
        generation: Long,
        urgent: Boolean,
        onTranslated: (original: String, translated: String) -> Unit,
        onComplete: (succeeded: Boolean) -> Unit,
    ): Boolean =
        submitTranslationJob(
            texts = texts,
            context = context,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            generation = generation,
            urgent = urgent,
            onTranslated = onTranslated,
            onComplete = onComplete,
            failureLabel = "Batch translation",
        ) { normalizedSource, uncached ->
            var alignmentRejected = false
            var primarySource = "batch"
            val results: List<String>? = try {
                executeWithRetry(generation) {
                    translateBatchOnce(
                        texts = uncached,
                        context = context,
                        sourceLanguage = normalizedSource,
                        targetLanguage = targetLanguage,
                        contextBefore = contextBefore,
                        contextAfter = contextAfter,
                        generation = generation,
                    )
                }
            } catch (e: BatchAlignmentException) {
                logW(TAG, "Batch alignment rejected ($context, lines=${uncached.size}): ${e.message}")
                if ((contextBefore.isNotEmpty() || contextAfter.isNotEmpty()) &&
                    isGenerationActive(generation) &&
                    !TokenUsageTracker.isDailyBudgetExceeded()
                ) {
                    AlignDiag.warn {
                        "batch_alignment_fallback action=retry_no_context lines=${uncached.size} context=$context"
                    }
                    runCatching {
                        primarySource = "batch_no_ctx_retry"
                        translateBatchOnce(
                            texts = uncached,
                            context = context,
                            sourceLanguage = normalizedSource,
                            targetLanguage = targetLanguage,
                            contextBefore = emptyList(),
                            contextAfter = emptyList(),
                            generation = generation,
                        )
                    }.onFailure { retryError ->
                        logW(
                            TAG,
                            "No-context batch retry failed ($context, lines=${uncached.size}), falling back to single-line",
                            retryError,
                        )
                        alignmentRejected = true
                    }.getOrNull()
                } else {
                    AlignDiag.warn {
                        "batch_alignment_fallback action=single_line_direct lines=${uncached.size} context=$context"
                    }
                    alignmentRejected = true
                    null
                }
            }

            if (!isGenerationActive(generation)) return@submitTranslationJob false

            val missed = ArrayList<String>()
            val stillMissed = ArrayList<String>()

            if (results != null) {
                uncached.forEachIndexed { index, original ->
                    val translated = results.getOrNull(index).orEmpty()
                    if (translated.isNotBlank()) {
                        logAlignedResult(
                            source = primarySource,
                            index = index + 1,
                            original = original,
                            translated = translated,
                            fromCache = false,
                        )
                        TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                        onTranslated(original, translated)
                    } else {
                        missed.add(original)
                    }
                }
            } else if (alignmentRejected) {
                stillMissed.addAll(uncached)
            } else {
                return@submitTranslationJob false
            }

            if (!alignmentRejected &&
                missed.size >= 2 &&
                isGenerationActive(generation) &&
                !TokenUsageTracker.isDailyBudgetExceeded()
            ) {
                runCatching {
                    val retryResults = translateBatchOnce(
                        texts = missed,
                        context = context,
                        sourceLanguage = normalizedSource,
                        targetLanguage = targetLanguage,
                        contextBefore = emptyList(),
                        contextAfter = emptyList(),
                        generation = generation,
                    )
                    if (isGenerationActive(generation)) {
                        missed.forEachIndexed { idx, original ->
                            val translated = retryResults.getOrNull(idx).orEmpty()
                            if (translated.isNotBlank()) {
                                logAlignedResult(
                                    source = "mini_batch_retry",
                                    index = idx + 1,
                                    original = original,
                                    translated = translated,
                                    fromCache = false,
                                )
                                TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                                onTranslated(original, translated)
                            } else {
                                stillMissed.add(original)
                            }
                        }
                        val recovered = missed.size - stillMissed.size
                        logD(TAG, "Mini-batch retry recovered $recovered/${missed.size} missed line(s) ($context)")
                    }
                }.onFailure { e ->
                    logW(TAG, "Missed-line mini-batch retry failed, lines=${missed.size}", e)
                    stillMissed.addAll(missed)
                }
            } else if (!alignmentRejected && missed.size == 1) {
                stillMissed.addAll(missed)
            }

            var fallbackSucceeded = true
            if (stillMissed.isNotEmpty() && isGenerationActive(generation) &&
                !TokenUsageTracker.isDailyBudgetExceeded()
            ) {
                DegradeNotifier.notifyFallbackToSingleLine(stillMissed.size)
                var consecutiveFailures = 0
                for ((idx, original) in stillMissed.withIndex()) {
                    if (!isGenerationActive(generation) || TokenUsageTracker.isDailyBudgetExceeded()) break
                    val translated = runCatching {
                        translateOnce(
                            text = original,
                            context = context,
                            sourceLanguage = normalizedSource,
                            targetLanguage = targetLanguage,
                            timeoutMs = module.config.requestTimeoutMs.coerceAtLeast(MIN_TIMEOUT_MS),
                            generation = generation,
                        )
                    }.onFailure { e ->
                        consecutiveFailures++
                        if (isGenerationActive(generation)) {
                            logW(TAG, "Single-line fallback failed, length=${original.length}", e)
                        }
                    }.getOrNull()
                    if (!translated.isNullOrBlank()) {
                        consecutiveFailures = 0
                        logAlignedResult(
                            source = "single_fallback",
                            index = idx + 1,
                            original = original,
                            translated = translated,
                            fromCache = false,
                        )
                        TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                        if (isGenerationActive(generation)) {
                            onTranslated(original, translated)
                        }
                    } else if (consecutiveFailures >= 2) {
                        fallbackSucceeded = false
                        break
                    }
                }
            }
            if (alignmentRejected) fallbackSucceeded else true
        }

    fun translateSliceIndividuallyAsync(
        texts: List<String>,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        generation: Long,
        urgent: Boolean,
        onTranslated: (original: String, translated: String) -> Unit,
        onComplete: (succeeded: Boolean) -> Unit,
    ): Boolean =
        submitTranslationJob(
            texts = texts,
            context = context,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            generation = generation,
            urgent = urgent,
            onTranslated = onTranslated,
            onComplete = onComplete,
            failureLabel = "Slice translation",
        ) { normalizedSource, uncached ->
            var succeeded = true
            var consecutiveFailures = 0
            for ((idx, original) in uncached.withIndex()) {
                if (!isGenerationActive(generation)) {
                    succeeded = false
                    break
                }
                if (TokenUsageTracker.isDailyBudgetExceeded()) {
                    DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
                    break
                }
                val translated = runCatching {
                    executeWithRetry(generation) {
                        translateOnce(
                            text = original,
                            context = context,
                            sourceLanguage = normalizedSource,
                            targetLanguage = targetLanguage,
                            timeoutMs = module.config.requestTimeoutMs.coerceAtLeast(MIN_TIMEOUT_MS),
                            generation = generation,
                        )
                    }
                }.onFailure { e ->
                    consecutiveFailures++
                    if (isGenerationActive(generation)) {
                        logW(TAG, "Caption translation failed, length=${original.length}", e)
                    }
                }.getOrNull()
                if (!translated.isNullOrBlank()) {
                    consecutiveFailures = 0
                    logAlignedResult(
                        source = "single_slice",
                        index = idx + 1,
                        original = original,
                        translated = translated,
                        fromCache = false,
                    )
                    TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                    if (isGenerationActive(generation)) {
                        onTranslated(original, translated)
                    }
                } else if (consecutiveFailures >= 2) {
                    succeeded = false
                    break
                }
            }
            succeeded
        }

    fun translateForConnectivityTest(
        text: String,
        context: String,
        sourceLanguage: String,
        timeoutMs: Int,
    ): String =
        translateOnce(
            text = CaptionCue.normalize(text),
            context = context,
            sourceLanguage = normalizedSourceLanguage(sourceLanguage),
            targetLanguage = module.config.targetLanguage,
            timeoutMs = timeoutMs.coerceAtLeast(MIN_TIMEOUT_MS),
            generation = TranslationRequest.UNTRACKED_GENERATION,
        )

    private fun submitTranslationJob(
        texts: List<String>,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        generation: Long,
        urgent: Boolean,
        onTranslated: (original: String, translated: String) -> Unit,
        onComplete: (succeeded: Boolean) -> Unit,
        failureLabel: String,
        translateUncached: (normalizedSource: String, uncached: List<String>) -> Boolean,
    ): Boolean {
        val normalizedSource = normalizedSourceLanguage(sourceLanguage)
        val keys = LinkedHashMap<String, String>(texts.size)
        for (text in texts) {
            val original = CaptionCue.normalize(text)
            if (original.isNotEmpty() && original !in keys) {
                keys[original] = requestKey(original, normalizedSource, targetLanguage)
            }
        }
        val claimed = keys.keys.filter { inFlight.add(keys.getValue(it)) }
        if (claimed.isEmpty()) {
            onComplete(true)
            return true
        }
        val executor = if (urgent) urgentExecutor else prefetchExecutor
        return try {
            executor.execute {
                var succeeded = false
                try {
                    if (!isGenerationActive(generation)) return@execute
                    val cached = TranslationCache.getBatch(normalizedSource, targetLanguage, claimed)
                    if (cached.isNotEmpty()) {
                        TokenUsageTracker.recordCacheHits(cached.size)
                        logD(TAG, "Cache hit: ${cached.size}/${claimed.size} lines ($context)")
                    }
                    var cacheIdx = 0
                    for ((original, translated) in cached) {
                        if (!isGenerationActive(generation)) return@execute
                        cacheIdx++
                        logAlignedResult(
                            source = "cache",
                            index = cacheIdx,
                            original = original,
                            translated = translated,
                            fromCache = true,
                        )
                        onTranslated(original, translated)
                    }
                    val uncached = claimed.filter { it !in cached }
                    if (uncached.isEmpty()) {
                        succeeded = true
                        return@execute
                    }
                    if (!isGenerationActive(generation)) return@execute
                    if (TokenUsageTracker.isDailyBudgetExceeded()) {
                        DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
                        logD(TAG, "Daily token budget exceeded; skipped API request ($context)")
                        succeeded = true
                        return@execute
                    }
                    succeeded = translateUncached(normalizedSource, uncached)
                } catch (e: Throwable) {
                    if (isGenerationActive(generation)) {
                        logW(TAG, "$failureLabel failed, lines=${claimed.size}", e)
                    }
                } finally {
                    claimed.forEach { inFlight.remove(keys.getValue(it)) }
                    onComplete(succeeded)
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            claimed.forEach { inFlight.remove(keys.getValue(it)) }
            false
        }
    }

    private fun logAlignedResult(
        source: String,
        index: Int,
        original: String,
        translated: String,
        fromCache: Boolean,
    ) {
        AlignDiag.log {
            val model = module.config.openAiModel.trim().ifEmpty { module.config.provider }
            "result source=$source model=$model idx=$index fromCache=$fromCache " +
                "orig=${AlignDiag.textSummary(original)} trans=${AlignDiag.textSummary(translated)}"
        }
    }

    private fun <T> executeWithRetry(generation: Long, block: () -> T): T {
        var attempt = 0
        var lastError: Throwable? = null
        val maxRetries = module.config.maxRetries.coerceAtLeast(0)
        while (attempt <= maxRetries) {
            if (!isGenerationActive(generation)) {
                throw IllegalStateException("Translation cancelled")
            }
            try {
                return block()
            } catch (e: BatchAlignmentException) {
                throw e
            } catch (error: Throwable) {
                lastError = error
                if (attempt < maxRetries && isGenerationActive(generation)) {
                    Thread.sleep(retryDelayMs(attempt))
                }
            }
            attempt++
        }
        throw lastError ?: IllegalStateException("Translation cancelled")
    }

    private fun translateBatchOnce(
        texts: List<String>,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        contextBefore: List<String>,
        contextAfter: List<String>,
        generation: Long,
    ): List<String> {
        val request = TranslationRequest(
            texts = texts,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            context = context,
            timeoutMs = module.config.requestTimeoutMs.coerceAtLeast(MIN_TIMEOUT_MS),
            contextBefore = contextBefore,
            contextAfter = contextAfter,
            generation = generation,
        )
        return translator().translate(request).texts
    }

    private fun translateOnce(
        text: String,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        timeoutMs: Int,
        generation: Long,
    ): String {
        if (text.isBlank()) return ""
        val request = TranslationRequest(
            texts = listOf(text),
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            context = context,
            timeoutMs = timeoutMs,
            generation = generation,
        )
        return translator().translate(request).texts.firstOrNull().orEmpty()
    }

    private fun translator(): Translator =
        when (module.config.provider.lowercase(Locale.ROOT)) {
            "openai", "openai-compatible", "custom" -> OpenAICompatibleTranslator
            "microsoft" -> MicrosoftTranslator
            else -> YouTubeCommentTranslator
        }

    private fun retryDelayMs(attempt: Int): Long =
        BASE_RETRY_DELAY_MS * (attempt + 1)

    private fun requestKey(text: String, sourceLanguage: String, targetLanguage: String): String =
        listOf(
            module.config.provider,
            sourceLanguage,
            targetLanguage,
            text,
        ).joinToString(separator = "\n")

    private fun normalizedSourceLanguage(language: String): String =
        language.trim().ifEmpty { "auto" }

    private class ThreadFactory(private val role: String) : java.util.concurrent.ThreadFactory {
        private val counter = AtomicInteger(0)
        override fun newThread(runnable: Runnable): Thread =
            Thread(runnable, "PolyglotYT-$role-${counter.incrementAndGet()}").apply {
                isDaemon = true
            }
    }
}
