package icu.nullptr.polyglot.captions

import icu.nullptr.polyglot.util.logD
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.net.URLDecoder
import java.util.Locale

object CaptionLanguageState {
    private const val TAG = "CaptionLanguageState"
    private const val AUTO_LANGUAGE = "auto"
    private const val DISABLE_CAPTIONS_OPTION = "DISABLE_CAPTIONS_OPTION"
    private const val AUTO_TRANSLATE_CAPTIONS_OPTION = "AUTO_TRANSLATE_CAPTIONS_OPTION"
    private const val MAX_DETECTION_ATTEMPTS = 3
    private val languagePattern = Regex("^[A-Za-z]{2,3}([_-][A-Za-z0-9]{2,8}){0,3}$")

    @Volatile
    private var trackLanguage = AUTO_LANGUAGE

    @Volatile
    private var trackOriginLanguage: String? = null

    @Volatile
    private var trackVideoId: String? = null

    @Volatile
    private var detectedLanguage: String? = null

    @Volatile
    private var detectionDone: Boolean = false

    @Volatile
    private var detectionAttempts: Int = 0

    private var lastTrackIdentity: Int = 0

    data class TrackUpdate(
        val languageChanged: Boolean,
        val captionsDisabled: Boolean,
        val resolvedFromAuto: Boolean = false,
        val videoChanged: Boolean = false,
        val videoId: String? = null,
        val trackKey: String? = null,
    )

    fun currentSourceLanguage(): String {
        val track = trackLanguage
        if (track.isNotBlank() && track != AUTO_LANGUAGE) {
            return track
        }
        val detected = detectedLanguage
        if (!detected.isNullOrBlank()) {
            return detected
        }
        return AUTO_LANGUAGE
    }

    fun currentOriginLanguage(): String? = trackOriginLanguage

    fun currentTrackKey(): String? {
        val track = trackLanguage
        if (track.isBlank() || track == AUTO_LANGUAGE) return null
        return buildTrackKey(trackVideoId, track, trackOriginLanguage)
    }

    fun isDetectionDone(): Boolean = detectionDone

    fun setDetectedLanguage(code: String) {
        val normalized = normalizeLanguageCode(code) ?: return
        if (detectedLanguage != normalized) {
            logD(TAG, "Detected subtitle language from text: $normalized")
        }
        detectedLanguage = normalized
        detectionDone = true
    }

    fun recordDetectionMiss() {
        val next = detectionAttempts + 1
        detectionAttempts = next
        if (next >= MAX_DETECTION_ATTEMPTS) {
            detectionDone = true
        }
    }

    fun resetDetected() {
        detectedLanguage = null
        detectionDone = false
        detectionAttempts = 0
    }

    fun inspectCaptionTrack(track: Any?, source: String): TrackUpdate {
        val info = CaptionTrackInfo.from(track)
        if (info != null && info.isDisableOption) {
            logD(TAG, "Detected YouTube captions disabled from $source")
            return TrackUpdate(languageChanged = false, captionsDisabled = true)
        }
        if (info != null && info.isPseudoOption) {
            return TrackUpdate(languageChanged = false, captionsDisabled = false)
        }
        val identity = if (track == null) 0 else System.identityHashCode(track)
        val isNewTrack = identity != 0 && identity != lastTrackIdentity
        if (isNewTrack) {
            lastTrackIdentity = identity
        }
        val prevVideoId = trackVideoId
        val newVideoId = info?.urlVideoId
        val videoChanged = prevVideoId != null && newVideoId != null && prevVideoId != newVideoId
        if (newVideoId != null) {
            trackVideoId = newVideoId
        } else if (isNewTrack) {
            trackVideoId = null
        }
        val language = info?.languageCode
        if (language == null) {
            if (isNewTrack) {
                val previous = trackLanguage
                trackLanguage = AUTO_LANGUAGE
                trackOriginLanguage = null
                resetDetected()
                if (previous != AUTO_LANGUAGE || videoChanged) {
                    logD(TAG, "New caption track has no language metadata: $previous -> $AUTO_LANGUAGE from $source")
                    return TrackUpdate(
                        languageChanged = previous != AUTO_LANGUAGE,
                        captionsDisabled = false,
                        videoChanged = videoChanged,
                        videoId = newVideoId,
                    )
                }
            }
            return TrackUpdate(
                languageChanged = false,
                captionsDisabled = false,
                videoChanged = videoChanged,
                videoId = newVideoId,
            )
        }
        val previous = trackLanguage
        val prevOrigin = trackOriginLanguage
        val newOrigin = info.originLanguage
        val trackKey = buildTrackKey(newVideoId, language, newOrigin)
        if (previous == language && prevOrigin == newOrigin && !videoChanged) {
            return TrackUpdate(
                languageChanged = false,
                captionsDisabled = false,
                videoChanged = false,
                videoId = newVideoId,
                trackKey = trackKey,
            )
        }
        trackLanguage = language
        trackOriginLanguage = newOrigin
        if (previous != language || videoChanged) {
            resetDetected()
        }
        val urlDetail = buildString {
            if (info.urlLang != null || info.urlTlang != null || newVideoId != null) {
                append(" [url lang=").append(info.urlLang ?: "-")
                append(", tlang=").append(info.urlTlang ?: "-")
                if (newVideoId != null) {
                    append(", v=").append(newVideoId)
                }
                append(']')
            }
        }
        logD(TAG, "Detected YouTube caption language: $previous -> $language$urlDetail from $source")
        return TrackUpdate(
            languageChanged = previous != language,
            captionsDisabled = false,
            resolvedFromAuto = previous == AUTO_LANGUAGE && language != AUTO_LANGUAGE,
            videoChanged = videoChanged,
            videoId = newVideoId,
            trackKey = trackKey,
        )
    }

    private fun buildTrackKey(videoId: String?, language: String, originLanguage: String?): String? {
        if (videoId.isNullOrBlank()) return null
        return "$videoId|$language|${originLanguage.orEmpty()}"
    }

    private data class TimedTextUrlInfo(
        val lang: String?,
        val tlang: String?,
        val videoId: String?,
    )

    private data class CaptionTrackInfo(
        val languageCode: String?,
        val originLanguage: String?,
        val urlLang: String?,
        val urlTlang: String?,
        val urlVideoId: String?,
        val isDisableOption: Boolean,
        val isPseudoOption: Boolean,
    ) {
        companion object {
            fun from(track: Any?): CaptionTrackInfo? {
                if (track == null) return null
                val strings = track.instanceStringValues()
                if (strings.isEmpty()) return null
                val isDisableOption = strings.any { it == DISABLE_CAPTIONS_OPTION }
                val isPseudoOption = isDisableOption || strings.any { it == AUTO_TRANSLATE_CAPTIONS_OPTION }
                val directLanguage = strings.firstNotNullOfOrNull { normalizeLanguageCode(it) }
                val vssLanguage = strings.firstNotNullOfOrNull { languageFromVssId(it) }
                val urlInfo = strings.firstNotNullOfOrNull { timedTextUrlInfo(it) }
                val urlLang = urlInfo?.lang
                val urlTlang = urlInfo?.tlang
                val urlLanguage = urlTlang ?: urlLang
                return CaptionTrackInfo(
                    languageCode = directLanguage ?: vssLanguage ?: urlLanguage,
                    originLanguage = urlLang,
                    urlLang = urlLang,
                    urlTlang = urlTlang,
                    urlVideoId = urlInfo?.videoId,
                    isDisableOption = isDisableOption,
                    isPseudoOption = isPseudoOption,
                )
            }
        }
    }

    private fun Any.instanceStringValues(): List<String> {
        val values = ArrayList<String>()
        var clazz: Class<*>? = javaClass
        while (clazz != null) {
            for (field in clazz.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type != String::class.java) {
                    continue
                }
                val value = field.getStringOrNull(this)?.trim()
                if (!value.isNullOrEmpty()) {
                    values += value
                }
            }
            clazz = clazz.superclass
        }
        return values
    }

    private fun Field.getStringOrNull(instance: Any): String? =
        runCatching {
            isAccessible = true
            get(instance) as? String
        }.getOrNull()

    internal fun normalizeLanguageCode(value: String): String? {
        val trimmed = value.trim()
        if (trimmed == DISABLE_CAPTIONS_OPTION || trimmed == AUTO_TRANSLATE_CAPTIONS_OPTION) {
            return null
        }
        if (trimmed.length > 24 || !languagePattern.matches(trimmed)) {
            return null
        }
        val parts = trimmed.replace('_', '-')
            .split('-')
            .filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        val primary = when (parts.first().lowercase(Locale.ROOT)) {
            "iw" -> "he"
            "in" -> "id"
            "jw" -> "jv"
            else -> parts.first().lowercase(Locale.ROOT)
        }
        if (primary == "und" || primary == "asr") return null
        if (primary == "zh") {
            return normalizeChinese(parts)
        }
        val normalized = buildList {
            add(primary)
            parts.drop(1).forEach { add(normalizeLanguageSubtag(it)) }
        }
        return normalized.joinToString("-")
    }

    private fun normalizeChinese(parts: List<String>): String {
        val lowered = parts.joinToString("-").lowercase(Locale.ROOT)
        return when {
            lowered.contains("hant") || lowered.endsWith("-tw") ||
                lowered.endsWith("-hk") || lowered.endsWith("-mo") -> "zh-Hant"
            lowered.contains("hans") || lowered.endsWith("-cn") ||
                lowered.endsWith("-sg") -> "zh-Hans"
            else -> "zh"
        }
    }

    private fun normalizeLanguageSubtag(value: String): String =
        when (value.length) {
            2 -> value.uppercase(Locale.ROOT)
            4 -> value.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }
            else -> value.lowercase(Locale.ROOT)
        }

    private fun languageFromVssId(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed == "-") return null
        val candidate = when {
            trimmed.startsWith("a.") -> trimmed.substringAfter("a.")
            trimmed.startsWith(".") -> trimmed.substringAfter(".")
            trimmed.startsWith("t.") -> trimmed.substringAfterLast(".")
            trimmed.startsWith("t") && "." in trimmed -> trimmed.substringAfterLast(".")
            else -> return null
        }
        return normalizeLanguageCode(candidate)
    }

    private fun timedTextUrlInfo(value: String): TimedTextUrlInfo? {
        if (!value.contains("timedtext", ignoreCase = true)) return null
        val query = value.substringAfter('?', missingDelimiterValue = "")
        if (query.isEmpty()) return null
        var tlang: String? = null
        var lang: String? = null
        var videoId: String? = null
        for (pair in query.split('&')) {
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0 || eqIdx >= pair.lastIndex) continue
            val key = pair.substring(0, eqIdx).lowercase(Locale.ROOT)
            if (key != "tlang" && key != "lang" && key != "v") continue
            val rawVal = pair.substring(eqIdx + 1)
            val decoded = runCatching { URLDecoder.decode(rawVal, Charsets.UTF_8.name()) }.getOrDefault(rawVal).trim()
            if (decoded.isEmpty()) continue
            if (key == "v") {
                videoId = decoded
                continue
            }
            val normalized = normalizeLanguageCode(decoded) ?: continue
            if (key == "tlang") {
                tlang = normalized
            } else if (key == "lang") {
                lang = normalized
            }
        }
        if (lang == null && tlang == null && videoId == null) return null
        return TimedTextUrlInfo(lang = lang, tlang = tlang, videoId = videoId)
    }
}
