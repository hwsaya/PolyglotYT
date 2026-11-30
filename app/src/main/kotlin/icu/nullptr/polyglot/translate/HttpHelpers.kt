package icu.nullptr.polyglot.translate

import java.net.HttpURLConnection

private const val DEFAULT_ERROR_PREVIEW_LENGTH = 300

/**
 * Registers the connection with [TranslationManager] so [TranslationManager.cancelAll]
 * can actively abort it across all providers, and guarantees unregistration and disconnect.
 */
internal inline fun <T> HttpURLConnection.useTracked(
    generation: Long,
    block: (HttpURLConnection) -> T,
): T {
    TranslationManager.registerActiveConnection(generation, this)
    return try {
        block(this)
    } finally {
        TranslationManager.unregisterActiveConnection(this)
        runCatching { disconnect() }
    }
}

internal fun HttpURLConnection.readResponseBodyOrThrow(
    label: String,
    compactErrorBody: Boolean = false,
): String {
    if (responseCode in 200..299) {
        return inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    val rawError = errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
    val formattedError = if (compactErrorBody) {
        rawError.replace(Regex("\\s+"), " ").take(DEFAULT_ERROR_PREVIEW_LENGTH)
    } else {
        rawError
    }
    throw IllegalStateException("$label failed: HTTP $responseCode $responseMessage $formattedError")
}
