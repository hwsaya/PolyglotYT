package icu.nullptr.polyglot.translate

data class TranslationRequest(
    val texts: List<String>,
    val sourceLanguage: String,
    val targetLanguage: String,
    val context: String,
    val timeoutMs: Int,
    val contextBefore: List<String> = emptyList(),
    val contextAfter: List<String> = emptyList(),
    val generation: Long = UNTRACKED_GENERATION,
) {
    companion object {
        const val UNTRACKED_GENERATION = -1L
    }
}
