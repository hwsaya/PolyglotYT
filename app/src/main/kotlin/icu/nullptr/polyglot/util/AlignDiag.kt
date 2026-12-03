package icu.nullptr.polyglot.util

import icu.nullptr.polyglot.module

object AlignDiag {
    @PublishedApi
    internal const val TAG = "AlignDiag"
    private const val PREFIX_MAX_LEN = 24
    private val whitespaceRegex = Regex("\\s+")

    fun isEnabled(): Boolean =
        runCatching { module.config.debugLogEnabled }.getOrDefault(false)

    inline fun log(message: () -> String) {
        if (!isEnabled()) return
        logD(TAG, message())
    }

    inline fun warn(message: () -> String) {
        if (!isEnabled()) return
        logW(TAG, message())
    }

    fun textSummary(text: String?): String {
        val raw = text.orEmpty()
        if (raw.isEmpty()) return "h=0 len=0 \"\""
        val hash = Integer.toHexString(raw.hashCode())
        val compact = raw.replace(whitespaceRegex, " ").trim()
        val prefix = if (compact.length > PREFIX_MAX_LEN) {
            compact.take(PREFIX_MAX_LEN) + "..."
        } else {
            compact
        }
        return "h=$hash len=${raw.length} \"$prefix\""
    }
}
