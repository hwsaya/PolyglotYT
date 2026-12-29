package icu.nullptr.polyglot.captions

import android.os.Handler
import android.os.Looper
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.TranslationManager
import icu.nullptr.polyglot.util.DegradeNotifier
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logV
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.abs

object TranslationScheduler {
    private const val TAG = "TranslationScheduler"
    private const val AUTO_LANGUAGE = "auto"
    private const val SAME_VIDEO_OVERLAP_THRESHOLD = 0.70
    private const val EARLY_UNLOCK_MIN_ELAPSED_MS = 1_500L
    private const val CONTEXT_LINES_BEFORE = 2
    private const val CONTEXT_LINES_AFTER = 1
    private const val SOFT_CUT_MIN_LINES = 4
    private const val SOFT_CUT_LOOKBACK_LINES = 3
    private const val SOFT_CUT_PAUSE_GAP_MS = 700L
    private const val MAX_CHUNK_DURATION_MS = 90_000L
    private const val BASE_COOLDOWN_MS = 8_000L
    private const val MAX_COOLDOWN_MS = 30_000L
    private const val LOCAL_FALLBACK_WINDOW_RADIUS = 40
    private const val SEEK_FORWARD_THRESHOLD_MS = 10_000L
    private const val SEEK_BACKWARD_THRESHOLD_MS = 5_000L
    private const val SEEK_BURST_WINDOW_MS = 1_000L
    private const val SEEK_BURST_MIN_DISTINCT_CUES = 4
    private const val SEEK_SETTLE_DELAY_MS = 600L
    private const val SEEK_NORMAL_ADVANCE_MAX_MS = 5_000L
    private const val MIN_DETECTION_SAMPLE_CHARS = 8
    private const val MAX_DETECTION_SAMPLE_CHARS = 500
    private const val DETECTION_LOOKAHEAD_CUES = 5
    private const val POST_DETECT_MIN_LENGTH = 10
    private const val POST_DETECT_JACCARD_THRESHOLD = 0.8
    private const val POST_DETECT_REQUIRED_HITS = 2
    private const val MAX_CACHED_TRACK_TIMELINES = 6
    private const val INITIAL_TRACK_GRACE_MS = 3_000L
    private val skipLanguagesSplitRegex = Regex("[,;，、\\s]+")
    private val stripPunctAndSpaceRegex = Regex("[\\p{P}\\p{S}\\s]+")
    private val wordSplitRegex = Regex("[\\p{P}\\p{S}\\s]+")
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var sessionGeneration = 0L

    data class MatchedCue(
        val index: Int,
        val cue: CaptionCue,
    )

    @Volatile
    private var sessionRef: CaptionSession? = null

    @Volatile
    private var refreshCallback: ((original: String, source: String, cueIndices: Set<Int>) -> Unit)? = null

    private var timelineCues: List<CaptionCue> = emptyList()
    private var timelineTextSet: Set<String> = emptySet()
    private var timelineIndexedAtMs: Long = 0L
    private var timelineOwnerConfirmed: Boolean = false
    private var cachedTimelineVideoId: String? = null
    private var awaitingTimelineVideoId: String? = null
    private var awaitingTimelineTrackKey: String? = null
    private val cachedTimelines = LinkedHashMap<String, List<CaptionCue>>()
    private var chunks: List<SubtitleChunk> = emptyList()
    private var cueIndexByText: Map<String, List<Int>> = emptyMap()
    private var playbackMs: Long = CaptionCue.UNKNOWN_TIME_MS
    private var firstRenderMs: Long = 0L
    private var probeDispatched: Boolean = false
    private var probeEndCueIndex: Int = -1
    private var warmupUnlocked: Boolean = false
    private var debounceRunnable: Runnable? = null
    private var hasObservedRender: Boolean = false
    private var lastRenderedCueIndex: Int = -1
    private var lastRenderedStartMs: Long = -1L
    private var activeWindowStartChunk: Int = -1
    private var activeWindowEndChunk: Int = -1
    private var isSeeking: Boolean = false
    private var pendingSeekCueIndex: Int = -1
    private var seekSettleRunnable: Runnable? = null
    private val recentRenderEvents = ArrayDeque<Pair<Long, Int>>()
    private var sameLanguageHitCount: Int = 0

    @Volatile
    private var isInBackground: Boolean = false

    @Volatile
    private var captionsDisabled: Boolean = false

    private enum class ChunkState {
        IDLE,
        IN_FLIGHT,
        DONE,
        COOLDOWN,
    }

    private class SubtitleChunk(
        val index: Int,
        val cues: List<CaptionCue>,
        val contextBefore: List<String>,
        val contextAfter: List<String>,
        val startMs: Long,
        val endMs: Long,
    ) {
        var state: ChunkState = ChunkState.IDLE
        var retryAfterMs: Long = 0L
        var failureCount: Int = 0
    }

    fun currentPlaybackMs(): Long = synchronized(lock) { playbackMs }

    fun hasTimeline(): Boolean = synchronized(lock) { chunks.isNotEmpty() }

    fun onTimelineObserved(
        cues: List<CaptionCue>,
        session: CaptionSession,
        onTranslated: (original: String, source: String, cueIndices: Set<Int>) -> Unit,
    ) {
        if (cues.isEmpty()) return
        val sorted = cues
            .filter { it.normalizedText().isNotEmpty() }
            .sortedWith(compareBy<CaptionCue>({ it.startMs }, { it.windowId }))
        if (sorted.isEmpty()) return
        val incomingTexts = sorted.mapTo(HashSet(sorted.size * 2)) { it.normalizedText() }
        synchronized(lock) {
            sessionRef = session
            refreshCallback = onTranslated
            captionsDisabled = false
            val isSameVideoReload = timelineTextSet.isNotEmpty() &&
                overlapRatio(incomingTexts, timelineTextSet) >= SAME_VIDEO_OVERLAP_THRESHOLD
            if (isSameVideoReload) {
                session.observeNewCues(sorted)
                logV(TAG, "Ignored same-video timeline reload, cues=${sorted.size}")
                return
            }
            resetSessionLocked(clearSession = true, clearTimelineCache = false, preserveAwaitingTrack = true)
            indexTimelineLocked(sorted, incomingTexts, session)
            val pendingVideoId = awaitingTimelineVideoId
            val pendingTrackKey = awaitingTimelineTrackKey
            awaitingTimelineVideoId = null
            awaitingTimelineTrackKey = null
            if (pendingVideoId != null && pendingTrackKey != null) {
                cacheTimelineLocked(pendingVideoId, pendingTrackKey, sorted)
                timelineOwnerConfirmed = true
            } else {
                timelineOwnerConfirmed = false
            }
            logD(
                TAG,
                "Indexed new timeline: cues=${sorted.size}, chunks=${chunks.size}, gen=$sessionGeneration, " +
                    "cached=${if (timelineOwnerConfirmed) pendingTrackKey else "pending"}",
            )
        }
    }

    fun onOverlayObserved(
        cues: List<CaptionCue>,
        session: CaptionSession,
        onTranslated: (original: String, source: String, cueIndices: Set<Int>) -> Unit,
    ): Int {
        if (cues.isEmpty() || !module.config.enabled || isInBackground || captionsDisabled) return 0
        if (CaptionLanguageState.currentSourceLanguage() == AUTO_LANGUAGE &&
            !CaptionLanguageState.isDetectionDone()
        ) {
            val sampleTexts = cues.map { it.normalizedText() }
            tryDetectLanguageFromSamples(sampleTexts)
        }
        val sourceLanguage = CaptionLanguageState.currentSourceLanguage()
        if (shouldSkipByLanguage(sourceLanguage, CaptionLanguageState.currentOriginLanguage())) return 0
        val toTranslate: List<CaptionCue>
        val generation: Long
        val newCueCount: Int
        synchronized(lock) {
            sessionRef = session
            refreshCallback = onTranslated
            if (chunks.isNotEmpty()) return 0
            val newlyObserved = session.observeNewCues(cues)
            newCueCount = newlyObserved.size
            val translatable = newlyObserved.filterNot { SubtitleFilter.shouldSkip(it.normalizedText()) }
            if (translatable.isEmpty()) return newCueCount
            val now = System.currentTimeMillis()
            if (firstRenderMs == 0L) {
                firstRenderMs = now
                scheduleDebounceUnlockLocked(generation = sessionGeneration)
            }
            generation = sessionGeneration
            toTranslate = if (warmupUnlocked) {
                translatable
            } else {
                val probeLimit = effectiveProbeLines()
                if (!probeDispatched && probeLimit > 0) {
                    probeDispatched = true
                    translatable.take(probeLimit)
                } else {
                    emptyList()
                }
            }
        }
        if (toTranslate.isNotEmpty()) {
            dispatchCueSlice(
                cues = toTranslate,
                contextBefore = emptyList(),
                contextAfter = emptyList(),
                source = "overlay",
                generation = generation,
                urgent = true,
                useBatch = false,
                onFinished = {},
            )
        }
        return newCueCount
    }

    fun onRenderedText(
        normalizedText: String,
        session: CaptionSession,
        onTranslated: (original: String, source: String, cueIndices: Set<Int>) -> Unit,
    ): MatchedCue? {
        if (normalizedText.isEmpty() || !module.config.enabled || isInBackground || captionsDisabled) return null
        if (CaptionLanguageState.currentSourceLanguage() == AUTO_LANGUAGE &&
            !CaptionLanguageState.isDetectionDone()
        ) {
            val sampleTexts = collectTimelineSampleTexts(normalizedText)
            tryDetectLanguageFromSamples(sampleTexts)
        }
        val sourceLanguage = CaptionLanguageState.currentSourceLanguage()
        if (shouldSkipByLanguage(sourceLanguage, CaptionLanguageState.currentOriginLanguage())) return null
        var probeSlice: List<CaptionCue>? = null
        var probeBefore: List<String> = emptyList()
        var probeAfter: List<String> = emptyList()
        var probeGeneration = 0L
        val chunksToDispatch = ArrayList<Pair<SubtitleChunk, Boolean>>()
        var dispatchGeneration = 0L
        var matchedCue: MatchedCue? = null
        synchronized(lock) {
            sessionRef = session
            refreshCallback = onTranslated
            if (chunks.isEmpty()) return null
            if (isSeeking && (cueIndexByText[normalizedText]?.size ?: 0) > 1) {
                return null
            }
            val cueIndex = findCueIndexLocked(normalizedText, playbackMs)
            if (cueIndex < 0) return null
            val cue = timelineCues[cueIndex]
            matchedCue = MatchedCue(index = cueIndex, cue = cue)
            val now = System.currentTimeMillis()
            val isSameCue = hasObservedRender && cueIndex == lastRenderedCueIndex
            var isTimeJump = false
            var isBurst = false
            var isNormalAdvance = false
            if (!isSameCue) {
                val distinctBurstCues = recordBurstEventLocked(now, cueIndex)
                isBurst = distinctBurstCues >= SEEK_BURST_MIN_DISTINCT_CUES
                if (hasObservedRender && lastRenderedStartMs >= 0L && cue.startMs >= 0L) {
                    val deltaMs = cue.startMs - lastRenderedStartMs
                    isTimeJump = deltaMs > SEEK_FORWARD_THRESHOLD_MS || deltaMs < -SEEK_BACKWARD_THRESHOLD_MS
                    isNormalAdvance = deltaMs in 0L..SEEK_NORMAL_ADVANCE_MAX_MS && !isBurst
                }
            }
            if (cue.startMs >= 0L) {
                playbackMs = cue.startMs
                lastRenderedStartMs = cue.startMs
            }
            lastRenderedCueIndex = cueIndex
            hasObservedRender = true
            if (isSeeking || isTimeJump || isBurst) {
                pendingSeekCueIndex = cueIndex
                if (!isSeeking) {
                    isSeeking = true
                    scheduleSeekSettleLocked(generation = sessionGeneration)
                    logD(
                        TAG,
                        "Seek detected (jump=$isTimeJump, burst=$isBurst, cue=$cueIndex, ms=${cue.startMs}); " +
                            "waiting ${SEEK_SETTLE_DELAY_MS}ms to settle",
                    )
                } else if (!isSameCue && !isNormalAdvance) {
                    scheduleSeekSettleLocked(generation = sessionGeneration)
                }
                return matchedCue
            }
            if (firstRenderMs == 0L) {
                firstRenderMs = now
                scheduleDebounceUnlockLocked(generation = sessionGeneration)
            }
            val probeLimit = effectiveProbeLines()
            if (!probeDispatched && probeLimit > 0) {
                probeDispatched = true
                val endExclusive = minOf(cueIndex + probeLimit, timelineCues.size)
                probeEndCueIndex = endExclusive - 1
                val slice = timelineCues.subList(cueIndex, endExclusive)
                    .filter { session.translationFor(it.text) == null && !SubtitleFilter.shouldSkip(it.normalizedText()) }
                if (slice.isNotEmpty()) {
                    probeSlice = slice
                    probeBefore = timelineCues
                        .subList(maxOf(0, cueIndex - CONTEXT_LINES_BEFORE), cueIndex)
                        .map { it.text }
                    probeAfter = timelineCues
                        .subList(endExclusive, minOf(timelineCues.size, endExclusive + CONTEXT_LINES_AFTER))
                        .map { it.text }
                    probeGeneration = sessionGeneration
                }
            }
            val debounceMs = module.config.debounceMs.coerceAtLeast(0L)
            if (!warmupUnlocked) {
                val elapsed = now - firstRenderMs
                val reachedProbeEnd = probeEndCueIndex >= 0 && cueIndex >= probeEndCueIndex
                if (debounceMs == 0L || elapsed >= debounceMs ||
                    (reachedProbeEnd && elapsed >= EARLY_UNLOCK_MIN_ELAPSED_MS)
                ) {
                    warmupUnlocked = true
                    cancelDebounceLocked()
                }
            }
            if (warmupUnlocked) {
                val currentChunkIdx = findChunkIndexForCueLocked(cueIndex)
                if (currentChunkIdx >= 0) {
                    dispatchGeneration = sessionGeneration
                    collectWindowChunksLocked(currentChunkIdx, now, chunksToDispatch)
                }
            }
        }
        probeSlice?.let { slice ->
            val useBatch = isBatchContextActive() && slice.size > 1
            dispatchCueSlice(
                cues = slice,
                contextBefore = probeBefore,
                contextAfter = probeAfter,
                source = "probe",
                generation = probeGeneration,
                urgent = true,
                useBatch = useBatch,
                onFinished = {},
            )
        }
        for ((chunk, urgent) in chunksToDispatch) {
            dispatchChunk(chunk, dispatchGeneration, urgent)
        }
        return matchedCue
    }

    fun onConfigChanged() {
        synchronized(lock) {
            cancelDebounceLocked()
            cancelSeekSettleLocked()
            clearSeekTrackingLocked()
            activeWindowStartChunk = -1
            activeWindowEndChunk = -1
            sessionGeneration++
            TranslationManager.cancelAll(sessionGeneration)
            val savedCues = timelineCues
            val session = sessionRef
            session?.clear()
            firstRenderMs = 0L
            probeDispatched = false
            probeEndCueIndex = -1
            warmupUnlocked = false
            if (savedCues.isNotEmpty()) {
                session?.observeNewCues(savedCues)
                rebuildChunksLocked(savedCues)
            }
            logD(TAG, "Hot-reloaded translation session after config change, gen=$sessionGeneration, chunks=${chunks.size}")
        }
    }

    fun onCaptionTrackChanged(
        languageChanged: Boolean,
        disabled: Boolean,
        resolvedFromAuto: Boolean = false,
        videoChanged: Boolean = false,
        videoId: String? = null,
        trackKey: String? = null,
    ): Boolean {
        return synchronized(lock) {
            if (disabled) {
                captionsDisabled = true
                cancelActiveWorkLocked()
                logD(TAG, "Captions disabled by user; cancelled pending translations")
                return@synchronized false
            }
            captionsDisabled = false
            val videoSwitched = videoChanged ||
                (videoId != null && cachedTimelineVideoId != null && videoId != cachedTimelineVideoId)
            if (videoSwitched) {
                cachedTimelines.clear()
                cachedTimelineVideoId = videoId
            }
            val effectiveKey = if (videoId != null) trackKey else null
            val now = System.currentTimeMillis()
            val hasFreshUnclaimedTimeline = timelineCues.isNotEmpty() &&
                !timelineOwnerConfirmed &&
                (now - timelineIndexedAtMs) <= INITIAL_TRACK_GRACE_MS
            val sourceLanguage = CaptionLanguageState.currentSourceLanguage()
            val originLanguage = CaptionLanguageState.currentOriginLanguage()
            val shouldSkip = shouldSkipByLanguage(sourceLanguage, originLanguage)
            if (videoSwitched && !languageChanged) {
                if (hasFreshUnclaimedTimeline) {
                    if (shouldSkip) {
                        resetSessionLocked(clearSession = true, clearTimelineCache = true)
                        logD(TAG, "Video changed with skipped caption language ($sourceLanguage); reset translation session")
                        return@synchronized true
                    }
                    if (videoId != null && effectiveKey != null) {
                        cacheTimelineLocked(videoId, effectiveKey, timelineCues)
                        timelineOwnerConfirmed = true
                    }
                    logD(TAG, "Video changed with fresh timeline (${effectiveKey ?: sourceLanguage}); preserved translation session")
                    return@synchronized false
                }
                resetSessionLocked(clearSession = true, clearTimelineCache = true)
                if (!shouldSkip && videoId != null && effectiveKey != null) {
                    cachedTimelineVideoId = videoId
                    awaitingTimelineVideoId = videoId
                    awaitingTimelineTrackKey = effectiveKey
                }
                logD(TAG, "Video changed with same caption language; reset translation session")
                return@synchronized true
            }
            if (!languageChanged) {
                if (videoId != null && effectiveKey != null && !shouldSkip) {
                    if (hasFreshUnclaimedTimeline) {
                        cacheTimelineLocked(videoId, effectiveKey, timelineCues)
                        timelineOwnerConfirmed = true
                    } else if (timelineCues.isEmpty()) {
                        awaitingTimelineVideoId = videoId
                        awaitingTimelineTrackKey = effectiveKey
                    }
                }
                return@synchronized false
            }
            if (resolvedFromAuto || hasFreshUnclaimedTimeline) {
                if (shouldSkip) {
                    resetSessionLocked(clearSession = true, clearTimelineCache = videoSwitched)
                    logD(TAG, "Caption language resolved to skipped ($sourceLanguage); reset translation session")
                    return@synchronized true
                }
                if (videoId != null && effectiveKey != null) {
                    if (timelineCues.isNotEmpty() && (!timelineOwnerConfirmed || resolvedFromAuto)) {
                        cacheTimelineLocked(videoId, effectiveKey, timelineCues)
                        timelineOwnerConfirmed = true
                    } else if (timelineCues.isEmpty()) {
                        awaitingTimelineVideoId = videoId
                        awaitingTimelineTrackKey = effectiveKey
                    }
                }
                val reason = when {
                    resolvedFromAuto -> "from auto"
                    videoSwitched -> "for new video"
                    else -> "for track"
                }
                logD(TAG, "Caption language resolved $reason ($sourceLanguage); preserved translation session")
                return@synchronized false
            }
            val cached = if (!videoSwitched && videoId != null && effectiveKey != null && videoId == cachedTimelineVideoId) {
                cachedTimelines[effectiveKey]
            } else {
                null
            }
            resetSessionLocked(clearSession = true, clearTimelineCache = videoSwitched)
            if (cached != null && !shouldSkip) {
                val incomingTexts = cached.mapTo(HashSet(cached.size * 2)) { it.normalizedText() }
                indexTimelineLocked(cached, incomingTexts, sessionRef)
                timelineOwnerConfirmed = true
                logD(
                    TAG,
                    "Caption language changed; restored cached timeline ($effectiveKey, cues=${cached.size}, chunks=${chunks.size}, gen=$sessionGeneration)",
                )
                return@synchronized true
            }
            if (!shouldSkip && videoId != null && effectiveKey != null) {
                cachedTimelineVideoId = videoId
                awaitingTimelineVideoId = videoId
                awaitingTimelineTrackKey = effectiveKey
            }
            logD(TAG, "Caption language changed; reset translation session")
            true
        }
    }

    fun onEnabledChanged(enabled: Boolean) {
        synchronized(lock) {
            if (!enabled) {
                cancelActiveWorkLocked()
                logD(TAG, "Module disabled; cancelled active translations")
            }
        }
    }

    fun onAppBackgroundChanged(inBackground: Boolean) {
        isInBackground = inBackground
        if (inBackground) {
            synchronized(lock) {
                cancelActiveWorkLocked()
                logD(TAG, "App entered background; cancelled active translations")
            }
        }
    }

    fun onPlayerModeChanged(allowed: Boolean) {
        if (!allowed) {
            synchronized(lock) {
                cancelActiveWorkLocked()
                logD(TAG, "Player left allowed watch mode; cancelled active translations")
            }
        }
    }

    private fun indexTimelineLocked(
        sorted: List<CaptionCue>,
        incomingTexts: Set<String>,
        session: CaptionSession?,
    ) {
        session?.observeNewCues(sorted)
        timelineCues = sorted
        timelineTextSet = incomingTexts
        timelineIndexedAtMs = System.currentTimeMillis()
        rebuildChunksLocked(sorted)
    }

    private fun cacheTimelineLocked(videoId: String, trackKey: String, cues: List<CaptionCue>) {
        if (cachedTimelineVideoId != null && cachedTimelineVideoId != videoId) {
            cachedTimelines.clear()
        }
        cachedTimelineVideoId = videoId
        cachedTimelines.remove(trackKey)
        cachedTimelines[trackKey] = cues
        while (cachedTimelines.size > MAX_CACHED_TRACK_TIMELINES) {
            val oldestKey = cachedTimelines.keys.firstOrNull() ?: break
            cachedTimelines.remove(oldestKey)
        }
    }

    private fun collectTimelineSampleTexts(normalizedText: String): List<String> {
        val result = ArrayList<String>(DETECTION_LOOKAHEAD_CUES + 1)
        result.add(normalizedText)
        synchronized(lock) {
            if (timelineCues.isEmpty()) return result
            val cueIndex = findCueIndexLocked(normalizedText, playbackMs)
            if (cueIndex < 0) return result
            val endExclusive = minOf(cueIndex + 1 + DETECTION_LOOKAHEAD_CUES, timelineCues.size)
            for (idx in (cueIndex + 1) until endExclusive) {
                result.add(timelineCues[idx].normalizedText())
            }
        }
        return result
    }

    private fun tryDetectLanguageFromSamples(candidates: List<String>) {
        val sampleBuilder = StringBuilder()
        for (line in candidates) {
            if (SubtitleFilter.shouldSkip(line)) continue
            if (sampleBuilder.isNotEmpty()) sampleBuilder.append(' ')
            sampleBuilder.append(line)
            if (sampleBuilder.length >= MAX_DETECTION_SAMPLE_CHARS) break
        }
        val sample = sampleBuilder.toString().take(MAX_DETECTION_SAMPLE_CHARS)
        val nonWhitespaceChars = sample.count { !it.isWhitespace() }
        if (nonWhitespaceChars < MIN_DETECTION_SAMPLE_CHARS) {
            return
        }
        val detected = LanguageDetector.detectFromText(sample)
        if (detected != null) {
            CaptionLanguageState.setDetectedLanguage(detected)
        } else {
            CaptionLanguageState.recordDetectionMiss()
        }
    }

    private fun checkSameLanguageResult(original: String, translated: String, source: String) {
        val origLang = LanguageDetector.detectFromText(original)
        val transLang = LanguageDetector.detectFromText(translated)
        val candidateLang = when {
            origLang != null && transLang != null && isSameLanguage(origLang, transLang) -> origLang
            original.trim().length >= POST_DETECT_MIN_LENGTH && isNearlyIdenticalText(original, translated) ->
                module.config.targetLanguage
            else -> null
        } ?: return
        var shouldLock = false
        synchronized(lock) {
            if (CaptionLanguageState.currentSourceLanguage() != AUTO_LANGUAGE) return
            sameLanguageHitCount++
            if (sameLanguageHitCount >= POST_DETECT_REQUIRED_HITS) {
                shouldLock = true
            }
        }
        if (shouldLock) {
            CaptionLanguageState.setDetectedLanguage(candidateLang)
            logD(
                TAG,
                "Post-translation fallback detected same language ($candidateLang) from $source " +
                    "after $POST_DETECT_REQUIRED_HITS hits",
            )
        }
    }

    private fun isNearlyIdenticalText(original: String, translated: String): Boolean {
        val normOrig = original.lowercase(Locale.ROOT).replace(stripPunctAndSpaceRegex, "")
        val normTrans = translated.lowercase(Locale.ROOT).replace(stripPunctAndSpaceRegex, "")
        if (normOrig.isEmpty() || normTrans.isEmpty()) return false
        if (normOrig == normTrans) return true
        val origWords = original.lowercase(Locale.ROOT)
            .split(wordSplitRegex)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val transWords = translated.lowercase(Locale.ROOT)
            .split(wordSplitRegex)
            .filterTo(HashSet()) { it.isNotEmpty() }
        if (origWords.isEmpty() || transWords.isEmpty()) return false
        var intersection = 0
        for (w in origWords) {
            if (w in transWords) intersection++
        }
        val union = origWords.size + transWords.size - intersection
        if (union <= 0) return false
        return intersection.toDouble() / union.toDouble() >= POST_DETECT_JACCARD_THRESHOLD
    }

    private fun scheduleSeekSettleLocked(generation: Long) {
        cancelSeekSettleLocked()
        val runnable = Runnable {
            val chunksToDispatch = ArrayList<Pair<SubtitleChunk, Boolean>>()
            var dispatchGeneration = 0L
            synchronized(lock) {
                if (generation != sessionGeneration || !module.config.enabled || isInBackground || captionsDisabled) {
                    return@Runnable
                }
                isSeeking = false
                seekSettleRunnable = null
                recentRenderEvents.clear()
                val targetCueIdx = pendingSeekCueIndex.takeIf { it in timelineCues.indices } ?: -1
                pendingSeekCueIndex = -1
                if (chunks.isEmpty()) return@Runnable
                val targetChunkIdx = if (targetCueIdx >= 0) {
                    findChunkIndexForCueLocked(targetCueIdx)
                } else {
                    findChunkIndexForPlaybackLocked(playbackMs)
                }
                if (targetChunkIdx < 0) return@Runnable
                if (!warmupUnlocked) {
                    warmupUnlocked = true
                    cancelDebounceLocked()
                }
                val targetChunk = chunks[targetChunkIdx]
                val inActiveWindow = activeWindowStartChunk >= 0 &&
                    targetChunkIdx in activeWindowStartChunk..activeWindowEndChunk
                val shouldCancelOld = targetChunk.state != ChunkState.DONE && !inActiveWindow
                if (shouldCancelOld) {
                    cancelActiveWorkLocked()
                }
                dispatchGeneration = sessionGeneration
                collectWindowChunksLocked(targetChunkIdx, System.currentTimeMillis(), chunksToDispatch)
                logD(
                    TAG,
                    "Seek settled at chunk #$targetChunkIdx (state=${targetChunk.state}, " +
                        "inWindow=$inActiveWindow, cancelledOld=$shouldCancelOld, " +
                        "dispatched=${chunksToDispatch.size}, gen=$dispatchGeneration)",
                )
            }
            for ((chunk, urgent) in chunksToDispatch) {
                dispatchChunk(chunk, dispatchGeneration, urgent)
            }
        }
        seekSettleRunnable = runnable
        mainHandler.postDelayed(runnable, SEEK_SETTLE_DELAY_MS)
    }

    private fun cancelSeekSettleLocked() {
        seekSettleRunnable?.let { mainHandler.removeCallbacks(it) }
        seekSettleRunnable = null
    }

    private fun clearSeekTrackingLocked() {
        hasObservedRender = false
        lastRenderedCueIndex = -1
        lastRenderedStartMs = -1L
        isSeeking = false
        pendingSeekCueIndex = -1
        recentRenderEvents.clear()
    }

    private fun recordBurstEventLocked(now: Long, cueIndex: Int): Int {
        val cutoff = now - SEEK_BURST_WINDOW_MS
        while (recentRenderEvents.isNotEmpty() && recentRenderEvents.peekFirst()!!.first < cutoff) {
            recentRenderEvents.removeFirst()
        }
        recentRenderEvents.addLast(now to cueIndex)
        val seen = HashSet<Int>(recentRenderEvents.size * 2)
        for (event in recentRenderEvents) {
            seen.add(event.second)
        }
        return seen.size
    }

    private fun scheduleDebounceUnlockLocked(generation: Long) {
        cancelDebounceLocked()
        val delayMs = module.config.debounceMs.coerceAtLeast(0L)
        if (delayMs == 0L) {
            warmupUnlocked = true
            return
        }
        val runnable = Runnable {
            val chunksToDispatch = ArrayList<Pair<SubtitleChunk, Boolean>>()
            var dispatchGeneration = 0L
            synchronized(lock) {
                if (generation != sessionGeneration || !module.config.enabled || isInBackground || captionsDisabled) {
                    return@Runnable
                }
                warmupUnlocked = true
                debounceRunnable = null
                if (isSeeking) return@Runnable
                if (chunks.isNotEmpty()) {
                    val currentChunkIdx = findChunkIndexForPlaybackLocked(playbackMs)
                    if (currentChunkIdx >= 0) {
                        dispatchGeneration = sessionGeneration
                        collectWindowChunksLocked(currentChunkIdx, System.currentTimeMillis(), chunksToDispatch)
                    }
                }
            }
            for ((chunk, urgent) in chunksToDispatch) {
                dispatchChunk(chunk, dispatchGeneration, urgent)
            }
        }
        debounceRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelDebounceLocked() {
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        debounceRunnable = null
    }

    private fun cancelActiveWorkLocked() {
        cancelDebounceLocked()
        cancelSeekSettleLocked()
        isSeeking = false
        pendingSeekCueIndex = -1
        activeWindowStartChunk = -1
        activeWindowEndChunk = -1
        sessionGeneration++
        TranslationManager.cancelAll(sessionGeneration)
        for (chunk in chunks) {
            if (chunk.state == ChunkState.IN_FLIGHT) {
                chunk.state = ChunkState.IDLE
            }
        }
    }

    private fun resetSessionLocked(
        clearSession: Boolean,
        clearTimelineCache: Boolean = false,
        preserveAwaitingTrack: Boolean = false,
    ) {
        cancelDebounceLocked()
        cancelSeekSettleLocked()
        clearSeekTrackingLocked()
        activeWindowStartChunk = -1
        activeWindowEndChunk = -1
        sameLanguageHitCount = 0
        CaptionLanguageState.resetDetected()
        sessionGeneration++
        TranslationManager.cancelAll(sessionGeneration)
        timelineCues = emptyList()
        timelineTextSet = emptySet()
        timelineIndexedAtMs = 0L
        timelineOwnerConfirmed = false
        if (!preserveAwaitingTrack) {
            awaitingTimelineVideoId = null
            awaitingTimelineTrackKey = null
        }
        if (clearTimelineCache) {
            cachedTimelines.clear()
            cachedTimelineVideoId = null
        }
        chunks = emptyList()
        cueIndexByText = emptyMap()
        playbackMs = CaptionCue.UNKNOWN_TIME_MS
        firstRenderMs = 0L
        probeDispatched = false
        probeEndCueIndex = -1
        warmupUnlocked = false
        if (clearSession) {
            sessionRef?.clear()
        }
    }

    private fun rebuildChunksLocked(sorted: List<CaptionCue>) {
        val batchSize = module.config.batchSize.coerceIn(5, 50)
        val builtChunks = ArrayList<SubtitleChunk>()
        val indexMap = HashMap<String, MutableList<Int>>(sorted.size * 2)
        sorted.forEachIndexed { idx, cue ->
            indexMap.getOrPut(cue.normalizedText()) { ArrayList(1) }.add(idx)
        }
        var start = 0
        var chunkIdx = 0
        while (start < sorted.size) {
            val end = chooseChunkEndLocked(sorted, start, batchSize)
            val before = sorted.subList(maxOf(0, start - CONTEXT_LINES_BEFORE), start).map { it.text }
            val spanStart = if (start == 0) 0L else maxOf(0L, sorted[start].startMs)
            val spanEnd = if (end < sorted.size) maxOf(spanStart, sorted[end].startMs - 1) else Long.MAX_VALUE
            builtChunks.add(
                SubtitleChunk(
                    index = chunkIdx++,
                    cues = sorted.subList(start, end),
                    contextBefore = before,
                    contextAfter = emptyList(),
                    startMs = spanStart,
                    endMs = spanEnd,
                ),
            )
            start = end
        }
        chunks = builtChunks
        cueIndexByText = indexMap
    }

    private fun chooseChunkEndLocked(sorted: List<CaptionCue>, start: Int, batchSize: Int): Int {
        val maxEnd = minOf(start + batchSize, sorted.size)
        if (maxEnd >= sorted.size || maxEnd - start <= SOFT_CUT_MIN_LINES) {
            return maxEnd
        }
        val firstStartMs = sorted[start].startMs
        var durationEnd = maxEnd
        if (firstStartMs >= 0L) {
            for (idx in (start + SOFT_CUT_MIN_LINES) until maxEnd) {
                val cueStart = sorted[idx].startMs
                if (cueStart >= 0L && cueStart - firstStartMs >= MAX_CHUNK_DURATION_MS) {
                    durationEnd = idx
                    break
                }
            }
        }
        val hardEnd = minOf(maxEnd, durationEnd)
        val windowStart = maxOf(start + SOFT_CUT_MIN_LINES, hardEnd - SOFT_CUT_LOOKBACK_LINES)
        for (candidateEnd in hardEnd downTo windowStart) {
            val lastCue = sorted[candidateEnd - 1]
            if (endsWithSentencePunctuation(lastCue.text)) {
                return candidateEnd
            }
            if (candidateEnd < sorted.size) {
                val nextCue = sorted[candidateEnd]
                if (lastCue.endMs >= 0L && nextCue.startMs >= 0L &&
                    nextCue.startMs - lastCue.endMs >= SOFT_CUT_PAUSE_GAP_MS
                ) {
                    return candidateEnd
                }
            }
        }
        return hardEnd
    }

    private fun endsWithSentencePunctuation(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        val last = trimmed.last()
        return last == '.' || last == '?' || last == '!' ||
            last == '。' || last == '？' || last == '！' || last == '…'
    }

    private fun collectWindowChunksLocked(
        currentChunkIdx: Int,
        now: Long,
        out: MutableList<Pair<SubtitleChunk, Boolean>>,
    ) {
        val prefetchCount = if (isBatchContextActive()) {
            module.config.prefetchChunks.coerceIn(0, 3)
        } else {
            module.config.prefetchChunks.coerceIn(0, 1)
        }
        val lastIdx = minOf(currentChunkIdx + prefetchCount, chunks.lastIndex)
        activeWindowStartChunk = currentChunkIdx
        activeWindowEndChunk = lastIdx
        for (idx in currentChunkIdx..lastIdx) {
            val chunk = chunks[idx]
            when (chunk.state) {
                ChunkState.DONE, ChunkState.IN_FLIGHT -> continue
                ChunkState.COOLDOWN -> {
                    if (now < chunk.retryAfterMs) continue
                }
                ChunkState.IDLE -> Unit
            }
            chunk.state = ChunkState.IN_FLIGHT
            out.add(chunk to (idx == currentChunkIdx))
        }
    }

    private fun dispatchChunk(chunk: SubtitleChunk, generation: Long, urgent: Boolean) {
        val session = sessionRef ?: return
        val pending = chunk.cues.filter {
            session.translationFor(it.text) == null && !SubtitleFilter.shouldSkip(it.normalizedText())
        }
        if (pending.isEmpty()) {
            synchronized(lock) {
                if (generation == sessionGeneration) {
                    chunk.state = ChunkState.DONE
                }
            }
            return
        }
        val useBatch = isBatchContextActive() && pending.size > 1
        dispatchCueSlice(
            cues = pending,
            contextBefore = if (useBatch) chunk.contextBefore else emptyList(),
            contextAfter = if (useBatch) chunk.contextAfter else emptyList(),
            source = "chunk#${chunk.index}",
            generation = generation,
            urgent = urgent,
            useBatch = useBatch,
            onFinished = { succeeded ->
                var notifyDelaySec = 0L
                synchronized(lock) {
                    if (generation != sessionGeneration) return@synchronized
                    if (succeeded) {
                        chunk.state = ChunkState.DONE
                        chunk.failureCount = 0
                        chunk.retryAfterMs = 0L
                    } else {
                        chunk.failureCount++
                        val delay = (BASE_COOLDOWN_MS * chunk.failureCount).coerceAtMost(MAX_COOLDOWN_MS)
                        chunk.retryAfterMs = System.currentTimeMillis() + delay
                        chunk.state = ChunkState.COOLDOWN
                        notifyDelaySec = delay / 1000L
                        logD(TAG, "Chunk #${chunk.index} entered cooldown for ${delay}ms (failures=${chunk.failureCount})")
                    }
                }
                if (notifyDelaySec > 0L) {
                    DegradeNotifier.notifyChunkCooldown(notifyDelaySec)
                }
            },
        )
    }

    private fun dispatchCueSlice(
        cues: List<CaptionCue>,
        contextBefore: List<String>,
        contextAfter: List<String>,
        source: String,
        generation: Long,
        urgent: Boolean,
        useBatch: Boolean,
        onFinished: (Boolean) -> Unit,
    ) {
        val session = sessionRef ?: run {
            onFinished(false)
            return
        }
        val sourceLanguage = CaptionLanguageState.currentSourceLanguage()
        val targetLanguage = module.config.targetLanguage
        val texts = cues
            .map { it.normalizedText() }
            .filter { it.isNotEmpty() && !SubtitleFilter.shouldSkip(it) }
            .distinct()
        if (texts.isEmpty()) {
            onFinished(true)
            return
        }
        val onItemTranslated: (String, String) -> Unit = { original, translated ->
            val activeCueIndices: Set<Int>? = synchronized(lock) {
                if (generation != sessionGeneration) {
                    null
                } else {
                    cueIndexByText[CaptionCue.normalize(original)]?.toSet() ?: emptySet()
                }
            }
            if (activeCueIndices != null) {
                if (CaptionLanguageState.currentSourceLanguage() == AUTO_LANGUAGE) {
                    checkSameLanguageResult(original, translated, source)
                }
                session.putTranslation(original, translated)
                refreshCallback?.invoke(original, source, activeCueIndices)
            }
        }
        if (useBatch && TranslationManager.supportsBatching()) {
            val submitted = TranslationManager.translateBatchAsync(
                texts = texts,
                context = "YouTube subtitle $source",
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                contextBefore = contextBefore,
                contextAfter = contextAfter,
                generation = generation,
                urgent = urgent,
                onTranslated = onItemTranslated,
                onComplete = onFinished,
            )
            if (!submitted) {
                onFinished(false)
            }
        } else {
            val submitted = TranslationManager.translateSliceIndividuallyAsync(
                texts = texts,
                context = "YouTube subtitle $source",
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                generation = generation,
                urgent = urgent,
                onTranslated = onItemTranslated,
                onComplete = onFinished,
            )
            if (!submitted) {
                onFinished(false)
            }
        }
    }

    private fun findCueIndexLocked(normalizedText: String, nearMs: Long): Int {
        cueIndexByText[normalizedText]?.let { indices ->
            return closestCueIndexLocked(indices, nearMs)
        }
        if (timelineCues.isEmpty()) return -1
        if (nearMs >= 0L) {
            val anchorIdx = estimateCueIndexByTimeLocked(nearMs)
            val localStart = maxOf(0, anchorIdx - LOCAL_FALLBACK_WINDOW_RADIUS)
            val localEnd = minOf(timelineCues.lastIndex, anchorIdx + LOCAL_FALLBACK_WINDOW_RADIUS)
            val localMatch = findSubstringMatchInRangeLocked(normalizedText, nearMs, localStart, localEnd)
            if (localMatch >= 0) return localMatch
        }
        return findSubstringMatchInRangeLocked(normalizedText, nearMs, 0, timelineCues.lastIndex)
    }

    private fun estimateCueIndexByTimeLocked(nearMs: Long): Int {
        var low = 0
        var high = timelineCues.lastIndex
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timelineCues[mid].startMs < nearMs) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    private fun findSubstringMatchInRangeLocked(
        normalizedText: String,
        nearMs: Long,
        startIdx: Int,
        endIdx: Int,
    ): Int {
        var bestIdx = -1
        var bestDist = Long.MAX_VALUE
        var bestEndsWith = false
        for (i in startIdx..endIdx) {
            val cue = timelineCues[i]
            val cueText = cue.normalizedText()
            if (!cueText.contains(normalizedText)) continue
            val endsWith = cueText.endsWith(normalizedText)
            val dist = if (nearMs >= 0L && cue.startMs >= 0L) {
                abs(cue.startMs - nearMs)
            } else {
                Long.MAX_VALUE / 2
            }
            val isBetter = bestIdx < 0 ||
                dist < bestDist ||
                (dist == bestDist && endsWith && !bestEndsWith)
            if (isBetter) {
                bestIdx = i
                bestDist = dist
                bestEndsWith = endsWith
            }
        }
        return bestIdx
    }

    private fun closestCueIndexLocked(indices: List<Int>, nearMs: Long): Int {
        if (indices.size == 1 || nearMs < 0L) return indices[0]
        var bestIdx = indices[0]
        var bestDist = Long.MAX_VALUE
        for (idx in indices) {
            val start = timelineCues[idx].startMs
            val dist = if (start >= 0L) abs(start - nearMs) else Long.MAX_VALUE / 2
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = idx
            }
        }
        return bestIdx
    }

    private fun findChunkIndexForCueLocked(cueIndex: Int): Int {
        if (chunks.isEmpty() || cueIndex < 0) return -1
        var remaining = cueIndex
        for ((index, chunk) in chunks.withIndex()) {
            if (remaining < chunk.cues.size) return index
            remaining -= chunk.cues.size
        }
        return chunks.lastIndex
    }

    private fun findChunkIndexForPlaybackLocked(positionMs: Long): Int {
        if (chunks.isEmpty()) return -1
        val idx = chunks.indexOfFirst { positionMs in it.startMs..it.endMs }
        return if (idx >= 0) idx else 0
    }

    private fun effectiveProbeLines(): Int =
        if (isBatchContextActive()) {
            module.config.probeLines.coerceIn(0, 10)
        } else {
            minOf(module.config.probeLines.coerceIn(0, 5), 3)
        }

    private fun isBatchContextActive(): Boolean =
        module.config.provider == ConfigManager.PROVIDER_OPENAI &&
            module.config.openAiTranslationMode == ConfigManager.TRANSLATION_MODE_BATCH_CONTEXT

    private fun overlapRatio(incoming: Set<String>, existing: Set<String>): Double {
        if (incoming.isEmpty() || existing.isEmpty()) return 0.0
        var matches = 0
        for (text in incoming) {
            if (text in existing) matches++
        }
        return matches.toDouble() / incoming.size.toDouble()
    }

    private fun shouldSkipByLanguage(sourceLanguage: String, originLanguage: String?): Boolean {
        val target = module.config.targetLanguage
        val skip = module.config.skipLanguages
        if (isSameLanguage(sourceLanguage, target) || isSkippedLanguage(sourceLanguage, skip)) {
            return true
        }
        if (!originLanguage.isNullOrBlank() &&
            (isSameLanguage(originLanguage, target) || isSkippedLanguage(originLanguage, skip))
        ) {
            return true
        }
        return false
    }

    internal fun isSameLanguage(sourceLanguage: String, targetLanguage: String): Boolean {
        val src = sourceLanguage.trim().lowercase(Locale.ROOT).replace('_', '-')
        val dst = targetLanguage.trim().lowercase(Locale.ROOT).replace('_', '-')
        if (src.isEmpty() || src == AUTO_LANGUAGE || dst.isEmpty()) return false
        if (src == dst) return true
        val srcPrimary = src.substringBefore('-')
        val dstPrimary = dst.substringBefore('-')
        if (srcPrimary != dstPrimary) return false
        if (srcPrimary == "zh") {
            val srcIsHant = src.contains("hant") || src.endsWith("-tw") || src.endsWith("-hk") || src.endsWith("-mo")
            val srcIsHans = src.contains("hans") || src.endsWith("-cn") || src.endsWith("-sg")
            val dstIsHant = dst.contains("hant") || dst.endsWith("-tw") || dst.endsWith("-hk") || dst.endsWith("-mo")
            val dstIsHans = dst.contains("hans") || dst.endsWith("-cn") || dst.endsWith("-sg")
            if ((srcIsHant && dstIsHans) || (srcIsHans && dstIsHant)) {
                return false
            }
        }
        return true
    }

    internal fun isSkippedLanguage(sourceLanguage: String, skipLanguages: String): Boolean {
        if (skipLanguages.isBlank()) return false
        val trimmedSource = sourceLanguage.trim()
        if (trimmedSource.isEmpty() || trimmedSource.equals(AUTO_LANGUAGE, ignoreCase = true)) return false
        val normalizedSource = CaptionLanguageState.normalizeLanguageCode(trimmedSource) ?: return false
        val sourcePrimary = normalizedSource.substringBefore('-')
        for (rawToken in skipLanguages.split(skipLanguagesSplitRegex)) {
            if (rawToken.isBlank()) continue
            val entry = CaptionLanguageState.normalizeLanguageCode(rawToken) ?: continue
            if (entry.equals(normalizedSource, ignoreCase = true)) {
                return true
            }
            if ('-' !in entry && entry.equals(sourcePrimary, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
