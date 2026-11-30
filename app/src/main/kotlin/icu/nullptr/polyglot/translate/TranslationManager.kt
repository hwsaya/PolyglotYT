package icu.nullptr.polyglot.translate

import icu.nullptr.polyglot.captions.CaptionCue
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.providers.MicrosoftTranslator
import icu.nullptr.polyglot.translate.providers.OpenAICompatibleTranslator
import icu.nullptr.polyglot.translate.providers.YouTubeCommentTranslator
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
    private const val MAX_MINI_BATCH_RETRY_LINES = 4

    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val activeConnections = ConcurrentHashMap<HttpURLConnection, Long>()
    private val currentGeneration = AtomicLong(0L)

    // Converged to 2 dedicated threads: 1 for urgent/current chunk & probe, 1 for background prefetch.
    private val urgentExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Urgent"))
    private val prefetchExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Prefetch"))

    fun supportsBatching(): Boolean = translator() === OpenAICompatibleTranslator

    /** Cancels all stale generations and actively disconnects any in-flight HTTP requests. */
    fun cancelAll(newGeneration: Long) {
        currentGeneration.set(newGeneration)
        inFlight.clear()
        val iterator = activeConnections.entries.iterator()
        var aborted = 0
        while (iterator.hasNext()) {
            val (connection, gen) = iterator.next()
            if (gen != TranslationRequest.UNTRACKED_GENERATION && gen < newGeneration) {
                iterator.remove()
                aborted++
                runCatching { connection.disconnect() }
            }
        }
        if (aborted > 0) {
            logD(TAG, "Aborted $aborted active HTTP connection(s) for gen<$newGeneration")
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

                    // 1. Check local SQLite cache first (zero token cost, works even if over daily budget).
                    val cached = TranslationCache.getBatch(normalizedSource, targetLanguage, claimed)
                    if (cached.isNotEmpty()) {
                        TokenUsageTracker.recordCacheHits(cached.size)
                        logD(TAG, "Cache hit: ${cached.size}/${claimed.size} lines ($context)")
                    }
                    for ((original, translated) in cached) {
                        if (!isGenerationActive(generation)) return@execute
                        onTranslated(original, translated)
                    }

                    val uncached = claimed.filter { it !in cached }
                    if (uncached.isEmpty()) {
                        succeeded = true
                        return@execute
                    }

                    if (!isGenerationActive(generation)) return@execute

                    // 2. Enforce daily token budget before making any API call.
                    if (TokenUsageTracker.isDailyBudgetExceeded()) {
                        DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
                        logD(TAG, "Daily token budget exceeded; skipped API batch ($context)")
                        succeeded = true
                        return@execute
                    }

                    // 3. Translate remaining lines in one batch request.
                    val results = translateBatchWithRetry(
                        texts = uncached,
                        context = context,
                        sourceLanguage = normalizedSource,
                        targetLanguage = targetLanguage,
                        contextBefore = contextBefore,
                        contextAfter = contextAfter,
                        generation = generation,
                    )

                    if (!isGenerationActive(generation)) return@execute

                    val missed = ArrayList<String>()
                    uncached.forEachIndexed { index, original ->
                        val translated = results.getOrNull(index).orEmpty()
                        if (translated.isNotBlank()) {
                            TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                            onTranslated(original, translated)
                        } else {
                            missed.add(original)
                        }
                    }

                    // 4. Recover missed lines: mini-batch for 1..4 missed; degrade to single-line for >4 or still missed.
                    val stillMissed = ArrayList<String>()
                    if (missed.isNotEmpty() && missed.size <= MAX_MINI_BATCH_RETRY_LINES &&
                        isGenerationActive(generation) && !TokenUsageTracker.isDailyBudgetExceeded()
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
                                        TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                                        onTranslated(original, translated)
                                    } else {
                                        stillMissed.add(original)
                                    }
                                }
                            }
                        }.onFailure { e ->
                            logW(TAG, "Missed-line mini-batch retry failed, lines=${missed.size}", e)
                            stillMissed.addAll(missed)
                        }
                    } else if (missed.size > MAX_MINI_BATCH_RETRY_LINES) {
                        stillMissed.addAll(missed)
                    }

                    // Degrade to single-line fallback so missed lines are never silently dropped.
                    if (stillMissed.isNotEmpty() && isGenerationActive(generation) &&
                        !TokenUsageTracker.isDailyBudgetExceeded()
                    ) {
                        DegradeNotifier.notifyFallbackToSingleLine(stillMissed.size)
                        var consecutiveFailures = 0
                        for (original in stillMissed) {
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
                                TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                                if (isGenerationActive(generation)) {
                                    onTranslated(original, translated)
                                }
                            } else if (consecutiveFailures >= 2) {
                                break
                            }
                        }
                    }

                    succeeded = true
                } catch (e: Throwable) {
                    if (isGenerationActive(generation)) {
                        logW(TAG, "Batch translation failed, lines=${claimed.size}", e)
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

    fun translateSliceIndividuallyAsync(
        texts: List<String>,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        generation: Long,
        urgent: Boolean,
        onTranslated: (original: String, translated: String) -> Unit,
        onComplete: (succeeded: Boolean) -> Unit,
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
                var succeeded = true
                try {
                    if (!isGenerationActive(generation)) {
                        succeeded = false
                        return@execute
                    }

                    val cached = TranslationCache.getBatch(normalizedSource, targetLanguage, claimed)
                    if (cached.isNotEmpty()) {
                        TokenUsageTracker.recordCacheHits(cached.size)
                        logD(TAG, "Cache hit: ${cached.size}/${claimed.size} lines ($context)")
                    }
                    for ((original, translated) in cached) {
                        if (!isGenerationActive(generation)) return@execute
                        onTranslated(original, translated)
                    }

                    val uncached = claimed.filter { it !in cached }
                    if (uncached.isEmpty()) return@execute

                    if (TokenUsageTracker.isDailyBudgetExceeded()) {
                        DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
                        logD(TAG, "Daily token budget exceeded; skipped API slice ($context)")
                        return@execute
                    }

                    var consecutiveFailures = 0
                    for (original in uncached) {
                        if (!isGenerationActive(generation)) {
                            succeeded = false
                            break
                        }
                        if (TokenUsageTracker.isDailyBudgetExceeded()) {
                            DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
                            break
                        }
                        val translated = runCatching {
                            translateWithRetry(
                                text = original,
                                context = context,
                                sourceLanguage = normalizedSource,
                                targetLanguage = targetLanguage,
                                generation = generation,
                            )
                        }.onFailure { e ->
                            consecutiveFailures++
                            if (isGenerationActive(generation)) {
                                logW(TAG, "Caption translation failed, length=${original.length}", e)
                            }
                        }.getOrNull()

                        if (!translated.isNullOrBlank()) {
                            consecutiveFailures = 0
                            TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                            if (isGenerationActive(generation)) {
                                onTranslated(original, translated)
                            }
                        } else if (consecutiveFailures >= 2) {
                            succeeded = false
                            break
                        }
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

    private fun translateBatchWithRetry(
        texts: List<String>,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        contextBefore: List<String>,
        contextAfter: List<String>,
        generation: Long,
    ): List<String> {
        var attempt = 0
        var lastError: Throwable? = null
        val maxRetries = module.config.maxRetries.coerceAtLeast(0)

        while (attempt <= maxRetries) {
            if (!isGenerationActive(generation)) {
                throw IllegalStateException("Translation cancelled")
            }
            runCatching {
                return translateBatchOnce(
                    texts = texts,
                    context = context,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                    contextBefore = contextBefore,
                    contextAfter = contextAfter,
                    generation = generation,
                )
            }.onFailure { error ->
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

    private fun translateWithRetry(
        text: String,
        context: String,
        sourceLanguage: String,
        targetLanguage: String,
        generation: Long,
    ): String {
        var attempt = 0
        var lastError: Throwable? = null
        val maxRetries = module.config.maxRetries.coerceAtLeast(0)

        while (attempt <= maxRetries) {
            if (!isGenerationActive(generation)) {
                throw IllegalStateException("Translation cancelled")
            }
            runCatching {
                return translateOnce(
                    text = text,
                    context = context,
                    sourceLanguage = sourceLanguage,
                    targetLanguage = targetLanguage,
                    timeoutMs = module.config.requestTimeoutMs.coerceAtLeast(MIN_TIMEOUT_MS),
                    generation = generation,
                )
            }.onFailure { error ->
                lastError = error
                if (attempt < maxRetries && isGenerationActive(generation)) {
                    Thread.sleep(retryDelayMs(attempt))
                }
            }
            attempt++
        }

        throw lastError ?: IllegalStateException("Translation cancelled")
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
