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
import kotlin.math.roundToInt

object TranslationManager {
    const val TAG = "TranslationManager"
    const val MIN_TIMEOUT_MS = 5_000
    const val BASE_RETRY_DELAY_MS = 750L

    private const val ADAPTIVE_STAGE_MAX = 2
    private const val STAGE1_RATIO = 0.65
    private const val STAGE1_MIN = 5
    private const val STAGE1_MAX = 12
    private const val STAGE2_RATIO = 0.40
    private const val STAGE2_MIN = 4
    private const val STAGE2_MAX = 6
    private const val SUB_BATCH_CONTEXT_BEFORE = 2
    private const val MINI_BATCH_SINGLE_THRESHOLD = 3
    private const val RECOVERY_SUCCESS_STREAK = 4

    private data class AdaptiveSnapshot(
        val stage: Int,
        val cap: Int,
        val epoch: Int,
    )

    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val activeConnections = ConcurrentHashMap<HttpURLConnection, Long>()
    private val currentGeneration = AtomicLong(0L)

    private val adaptiveLock = Any()
    private var adaptiveGeneration = -1L
    private var adaptiveStage = 0
    private var adaptiveCap = 0
    private var adaptiveEpoch = 0
    private var adaptiveSuccessStreak = 0

    private val urgentExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Urgent"))
    private val prefetchExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Prefetch"))
    private val cancelExecutor = Executors.newSingleThreadExecutor(ThreadFactory("Cancel"))

    fun supportsBatching(): Boolean = translator() === OpenAICompatibleTranslator

    fun cancelAll(newGeneration: Long) {
        currentGeneration.set(newGeneration)
        synchronized(adaptiveLock) {
            adaptiveGeneration = newGeneration
            adaptiveStage = 0
            adaptiveCap = 0
            adaptiveEpoch = 0
            adaptiveSuccessStreak = 0
        }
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

    private fun currentAdaptiveSnapshot(generation: Long, configured: Int): AdaptiveSnapshot =
        synchronized(adaptiveLock) {
            if (adaptiveGeneration != generation) {
                adaptiveGeneration = generation
                adaptiveStage = 0
                adaptiveCap = 0
                adaptiveEpoch = 0
                adaptiveSuccessStreak = 0
            }
            val effectiveCap = if (adaptiveCap > 0) minOf(configured, adaptiveCap) else configured
            AdaptiveSnapshot(stage = adaptiveStage, cap = effectiveCap, epoch = adaptiveEpoch)
        }

    private fun advanceAdaptiveCap(generation: Long, issuedEpoch: Int, failedLines: Int): Int =
        synchronized(adaptiveLock) {
            val configured = module.config.batchSize.coerceIn(5, 50)
            if (!isGenerationActive(generation)) {
                return if (adaptiveCap > 0) minOf(configured, adaptiveCap) else configured
            }
            if (adaptiveGeneration != generation) {
                adaptiveGeneration = generation
                adaptiveStage = 0
                adaptiveCap = 0
                adaptiveEpoch = 0
                adaptiveSuccessStreak = 0
            }
            adaptiveSuccessStreak = 0
            val currentCap = if (adaptiveCap > 0) minOf(configured, adaptiveCap) else configured
            if (adaptiveEpoch != issuedEpoch) {
                return currentCap
            }
            val stage2Cap = batchCapForStage(configured, ADAPTIVE_STAGE_MAX)
            var nextStage = adaptiveStage
            var nextCap = currentCap

            if (adaptiveStage < ADAPTIVE_STAGE_MAX) {
                var matchedStage = -1
                for (candidateStage in (adaptiveStage + 1)..ADAPTIVE_STAGE_MAX) {
                    val candidateCap = batchCapForStage(configured, candidateStage)
                    if (candidateCap < failedLines && candidateCap < currentCap) {
                        matchedStage = candidateStage
                        nextStage = candidateStage
                        nextCap = candidateCap
                        break
                    }
                }
                if (matchedStage < 0) {
                    nextStage = ADAPTIVE_STAGE_MAX
                    val belowFailed = (failedLines - 1).coerceAtLeast(STAGE2_MIN)
                    nextCap = minOf(currentCap, stage2Cap, belowFailed)
                }
            } else if (failedLines < currentCap && currentCap > STAGE2_MIN) {
                nextCap = minOf(currentCap, (failedLines - 1).coerceAtLeast(STAGE2_MIN))
            }

            if (nextStage != adaptiveStage || nextCap != currentCap) {
                adaptiveStage = nextStage
                adaptiveCap = nextCap
                adaptiveEpoch++
                logD(
                    TAG,
                    "Adaptive batch cap stepped down: gen=$generation stage=$adaptiveStage cap=$nextCap " +
                        "(failedLines=$failedLines configured=$configured)",
                )
                AlignDiag.warn {
                    "adaptive_batch_cap gen=$generation stage=$adaptiveStage cap=$nextCap " +
                        "failedLines=$failedLines configured=$configured"
                }
            }
            nextCap
        }

    private fun recordPrimaryBatchSuccess(
        generation: Long,
        issuedEpoch: Int,
        sliceSize: Int,
        context: String,
    ) {
        if (isProbeContext(context)) return
        synchronized(adaptiveLock) {
            if (adaptiveGeneration != generation || adaptiveEpoch != issuedEpoch || adaptiveCap <= 0) {
                return
            }
            val configured = module.config.batchSize.coerceIn(5, 50)
            val currentCap = minOf(configured, adaptiveCap)
            if (sliceSize < currentCap) return
            val stage1Cap = batchCapForStage(configured, 1)
            val stage2Cap = batchCapForStage(configured, ADAPTIVE_STAGE_MAX)
            if (currentCap >= stage1Cap) return

            adaptiveSuccessStreak++
            if (adaptiveSuccessStreak < RECOVERY_SUCCESS_STREAK) return

            val targetCap = if (currentCap < stage2Cap) stage2Cap else stage1Cap
            val targetStage = if (targetCap <= stage2Cap) ADAPTIVE_STAGE_MAX else 1
            adaptiveCap = targetCap
            adaptiveStage = targetStage
            adaptiveEpoch++
            adaptiveSuccessStreak = 0
            logD(
                TAG,
                "Adaptive batch cap stepped up: gen=$generation stage=$adaptiveStage cap=$targetCap " +
                    "(configured=$configured)",
            )
            AlignDiag.warn {
                "adaptive_batch_cap_recovered gen=$generation stage=$adaptiveStage cap=$targetCap " +
                    "configured=$configured"
            }
        }
    }

    private fun isProbeContext(context: String): Boolean =
        context == "probe" || context.endsWith(" probe")

    private fun batchCapForStage(configured: Int, stage: Int): Int {
        val stage1 = (configured * STAGE1_RATIO).roundToInt().coerceIn(STAGE1_MIN, STAGE1_MAX)
        val stage2 = (configured * STAGE2_RATIO).roundToInt().coerceIn(STAGE2_MIN, STAGE2_MAX)
        return when {
            stage <= 0 -> configured
            stage == 1 -> minOf(configured, stage1)
            else -> minOf(configured, stage1, stage2)
        }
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
            val configuredBatchSize = module.config.batchSize.coerceIn(5, 50)
            val normalizedAll = texts.map { CaptionCue.normalize(it) }.filter { it.isNotEmpty() }
            var allSubBatchesSucceeded = true
            var cursor = 0

            while (cursor < uncached.size) {
                if (!isGenerationActive(generation)) return@submitTranslationJob false
                if (TokenUsageTracker.isDailyBudgetExceeded()) {
                    DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
                    return@submitTranslationJob false
                }
                val snapshot = currentAdaptiveSnapshot(generation, configuredBatchSize)
                val effectiveCap = snapshot.cap
                val end = minOf(cursor + effectiveCap, uncached.size)
                val slice = uncached.subList(cursor, end)
                val sliceContextBefore = resolveSubBatchContextBefore(
                    cursor = cursor,
                    slice = slice,
                    normalizedAll = normalizedAll,
                    uncached = uncached,
                    initialContextBefore = contextBefore,
                )

                val sliceSucceeded = translateBatchSlice(
                    slice = slice,
                    sliceContextBefore = sliceContextBefore,
                    context = context,
                    normalizedSource = normalizedSource,
                    targetLanguage = targetLanguage,
                    generation = generation,
                    issuedStage = snapshot.stage,
                    issuedEpoch = snapshot.epoch,
                    onTranslated = onTranslated,
                )
                if (!sliceSucceeded) {
                    allSubBatchesSucceeded = false
                }
                cursor = end
            }
            allSubBatchesSucceeded
        }

    private fun resolveSubBatchContextBefore(
        cursor: Int,
        slice: List<String>,
        normalizedAll: List<String>,
        uncached: List<String>,
        initialContextBefore: List<String>,
    ): List<String> {
        if (cursor == 0) return initialContextBefore
        val firstLine = slice.firstOrNull() ?: return emptyList()
        val idxInAll = normalizedAll.indexOf(firstLine)
        if (idxInAll > 0) {
            val from = maxOf(0, idxInAll - SUB_BATCH_CONTEXT_BEFORE)
            return normalizedAll.subList(from, idxInAll)
        }
        val from = maxOf(0, cursor - SUB_BATCH_CONTEXT_BEFORE)
        return uncached.subList(from, cursor)
    }

    private fun translateBatchSlice(
        slice: List<String>,
        sliceContextBefore: List<String>,
        context: String,
        normalizedSource: String,
        targetLanguage: String,
        generation: Long,
        issuedStage: Int,
        issuedEpoch: Int,
        onTranslated: (original: String, translated: String) -> Unit,
    ): Boolean {
        val useSingleDirectly = slice.size == 1 ||
            (!isProbeContext(context) && slice.size <= MINI_BATCH_SINGLE_THRESHOLD)
        if (useSingleDirectly) {
            return translateFallbackLinesIndividually(
                lines = slice,
                context = context,
                normalizedSource = normalizedSource,
                targetLanguage = targetLanguage,
                generation = generation,
                notifyDegrade = false,
                onTranslated = onTranslated,
            )
        }

        var splitRecoveryCap = slice.size - 1
        val primaryResult: List<String>? = try {
            executeWithRetry(generation) {
                translateBatchOnce(
                    texts = slice,
                    context = context,
                    sourceLanguage = normalizedSource,
                    targetLanguage = targetLanguage,
                    contextBefore = sliceContextBefore,
                    contextAfter = emptyList(),
                    generation = generation,
                )
            }
        } catch (e: BatchAlignmentException) {
            logW(TAG, "Batch alignment rejected ($context, lines=${slice.size}, stage=$issuedStage): ${e.message}")
            val steppedCap = advanceAdaptiveCap(generation, issuedEpoch, slice.size)
            splitRecoveryCap = minOf(steppedCap, slice.size - 1)
            null
        }

        if (!isGenerationActive(generation)) return false

        if (primaryResult != null) {
            recordPrimaryBatchSuccess(
                generation = generation,
                issuedEpoch = issuedEpoch,
                sliceSize = slice.size,
                context = context,
            )
            slice.forEachIndexed { index, original ->
                val translated = primaryResult.getOrNull(index).orEmpty()
                if (translated.isNotBlank()) {
                    logAlignedResult(
                        source = "batch",
                        index = index + 1,
                        original = original,
                        translated = translated,
                        fromCache = false,
                    )
                    TranslationCache.put(normalizedSource, targetLanguage, original, translated)
                    onTranslated(original, translated)
                }
            }
            return true
        }

        if (TokenUsageTracker.isDailyBudgetExceeded()) {
            DegradeNotifier.notifyDailyBudgetExceeded(module.config.dailyTokenBudget)
            return false
        }

        val stillMissed = ArrayList<String>()
        if (slice.size > splitRecoveryCap) {
            AlignDiag.warn {
                "batch_alignment_fallback action=split_sub_batches lines=${slice.size} cap=$splitRecoveryCap context=$context"
            }
            var subStart = 0
            while (subStart < slice.size) {
                if (!isGenerationActive(generation) || TokenUsageTracker.isDailyBudgetExceeded()) {
                    return false
                }
                val subEnd = minOf(subStart + splitRecoveryCap, slice.size)
                val subSlice = slice.subList(subStart, subEnd)
                val subContextBefore = if (subStart == 0) {
                    sliceContextBefore
                } else {
                    slice.subList(maxOf(0, subStart - SUB_BATCH_CONTEXT_BEFORE), subStart)
                }
                if (subSlice.size <= MINI_BATCH_SINGLE_THRESHOLD) {
                    stillMissed.addAll(subSlice)
                } else {
                    val recovered = runCatching {
                        translateBatchOnce(
                            texts = subSlice,
                            context = context,
                            sourceLanguage = normalizedSource,
                            targetLanguage = targetLanguage,
                            contextBefore = subContextBefore,
                            contextAfter = emptyList(),
                            generation = generation,
                        )
                    }.onFailure { retryError ->
                        logW(
                            TAG,
                            "Alignment recovery sub-batch failed ($context, lines=${subSlice.size}), falling back to single-line",
                            retryError,
                        )
                    }.getOrNull()
                    if (recovered != null && isGenerationActive(generation)) {
                        subSlice.forEachIndexed { idx, original ->
                            val translated = recovered.getOrNull(idx).orEmpty()
                            if (translated.isNotBlank()) {
                                logAlignedResult(
                                    source = "batch_split_retry",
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
                    } else {
                        stillMissed.addAll(subSlice)
                    }
                }
                subStart = subEnd
            }
        } else if (sliceContextBefore.isNotEmpty() && slice.size > STAGE2_MIN) {
            AlignDiag.warn {
                "batch_alignment_fallback action=retry_no_context lines=${slice.size} context=$context"
            }
            val recovered = runCatching {
                translateBatchOnce(
                    texts = slice,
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
                    "No-context alignment retry failed ($context, lines=${slice.size}), falling back to single-line",
                    retryError,
                )
            }.getOrNull()
            if (recovered != null && isGenerationActive(generation)) {
                slice.forEachIndexed { idx, original ->
                    val translated = recovered.getOrNull(idx).orEmpty()
                    if (translated.isNotBlank()) {
                        logAlignedResult(
                            source = "batch_no_ctx_retry",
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
            } else {
                stillMissed.addAll(slice)
            }
        } else {
            AlignDiag.warn {
                "batch_alignment_fallback action=single_line_direct lines=${slice.size} context=$context"
            }
            stillMissed.addAll(slice)
        }

        if (stillMissed.isEmpty()) return true
        return translateFallbackLinesIndividually(
            lines = stillMissed,
            context = context,
            normalizedSource = normalizedSource,
            targetLanguage = targetLanguage,
            generation = generation,
            notifyDegrade = true,
            onTranslated = onTranslated,
        )
    }

    private fun translateFallbackLinesIndividually(
        lines: List<String>,
        context: String,
        normalizedSource: String,
        targetLanguage: String,
        generation: Long,
        notifyDegrade: Boolean = true,
        onTranslated: (original: String, translated: String) -> Unit,
    ): Boolean {
        if (!isGenerationActive(generation) || TokenUsageTracker.isDailyBudgetExceeded()) return false
        if (notifyDegrade) {
            DegradeNotifier.notifyFallbackToSingleLine(lines.size)
        }
        var allSucceeded = true
        var consecutiveFailures = 0
        for ((idx, original) in lines.withIndex()) {
            if (!isGenerationActive(generation) || TokenUsageTracker.isDailyBudgetExceeded()) {
                return false
            }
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
            } else {
                allSucceeded = false
                if (consecutiveFailures >= 2) {
                    return false
                }
            }
        }
        return allSucceeded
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
                    val delayMs = retryDelayMs(attempt)
                    val errName = error.javaClass.simpleName
                    val errMsg = error.message?.replace(Regex("\\s+"), " ")?.take(120).orEmpty()
                    logW(TAG, "Translation attempt ${attempt + 1}/$maxRetries failed ($errName: $errMsg), retrying in ${delayMs}ms")
                    AlignDiag.warn {
                        "retry_attempt attempt=${attempt + 1}/$maxRetries delayMs=$delayMs error=$errName msg=\"$errMsg\""
                    }
                    Thread.sleep(delayMs)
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
