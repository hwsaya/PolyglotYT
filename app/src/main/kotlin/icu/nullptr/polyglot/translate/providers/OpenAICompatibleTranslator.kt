package icu.nullptr.polyglot.translate.providers

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.GlossaryEntry
import icu.nullptr.polyglot.settings.GlossaryManager
import icu.nullptr.polyglot.settings.PromptDefaults
import icu.nullptr.polyglot.translate.TokenUsageTracker
import icu.nullptr.polyglot.translate.TranslationManager
import icu.nullptr.polyglot.translate.TranslationRequest
import icu.nullptr.polyglot.translate.TranslationResult
import icu.nullptr.polyglot.translate.Translator
import icu.nullptr.polyglot.translate.readResponseBodyOrThrow
import icu.nullptr.polyglot.translate.useTracked
import icu.nullptr.polyglot.util.AlignDiag
import icu.nullptr.polyglot.util.DegradeNotifier
import java.net.HttpURLConnection
import java.net.URL

class BatchAlignmentException(message: String) : IllegalStateException(message)

object OpenAICompatibleTranslator : Translator {
    const val DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions"
    const val DEFAULT_MODEL = "gpt-4o-mini"
    val THINK_BLOCK = Regex("^<think>[\\s\\S]*?</think>")
    private const val CONNECT_TIMEOUT_MS = 10_000
    private val lineKeyRegex = Regex("^\\s*(?:(?:line|item|no\\.?|#)\\s*[_:-]?\\s*)?(\\d+)\\s*[.):：]?\\s*$", RegexOption.IGNORE_CASE)

    override fun translate(request: TranslationRequest): TranslationResult {
        val matchedGlossary = GlossaryManager.matchForTexts(request.texts)
        if (request.texts.size > 1) {
            val raw = translateBatch(request, matchedGlossary)
            val polished = raw.map { line ->
                if (line.isBlank()) line else GlossaryManager.applyPostFallback(line, matchedGlossary)
            }
            return TranslationResult(texts = polished)
        }
        return TranslationResult(
            texts = request.texts.map { text ->
                if (text.isBlank()) text
                else GlossaryManager.applyPostFallback(translateOne(text, request, matchedGlossary), matchedGlossary)
            },
        )
    }

    private fun translateBatch(request: TranslationRequest, glossary: List<GlossaryEntry>): List<String> {
        val body = buildBatchRequestBody(request, glossary)
        val response = executePost(body, request)
        return parseBatchTranslation(
            body = response,
            expected = request.texts.size,
            contextBeforeCount = request.contextBefore.size,
            contextAfterCount = request.contextAfter.size,
        )
    }

    private fun translateOne(text: String, request: TranslationRequest, glossary: List<GlossaryEntry>): String {
        val body = buildRequestBody(text, request, glossary)
        val response = executePost(body, request)
        return parseTranslation(response, lineCount = 1)
    }

    private fun executePost(body: String, request: TranslationRequest): String {
        val apiKey = module.config.openAiApiKey
        if (apiKey.isBlank()) {
            DegradeNotifier.notifyApiKeyMissing()
            throw IllegalArgumentException("OpenAI-compatible API key is not configured")
        }
        val readTimeoutMs = request.timeoutMs.coerceAtLeast(TranslationManager.MIN_TIMEOUT_MS)
        val connection = URL(module.config.openAiEndpoint.ifBlank { DEFAULT_ENDPOINT })
            .openConnection() as HttpURLConnection
        return connection.useTracked(request.generation) { conn ->
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = CONNECT_TIMEOUT_MS.coerceAtMost(readTimeoutMs)
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.readResponseBodyOrThrow("OpenAI-compatible translate")
        }
    }

    private fun batchFormatRules(lineCount: Int): String =
        "Translate ONLY the $lineCount numbered lines inside [Translate]. " +
            "NEVER translate, number, or include lines from [Prev context - DO NOT translate or number] or [Next context - DO NOT translate or number]. " +
            "Reply ONLY with a JSON object containing EXACTLY $lineCount numeric keys from \"1\" to \"$lineCount\", " +
            "mapping each line number 1-to-1 to its translation, e.g. {\"1\":\"...\"}. " +
            "Do NOT merge adjacent lines, do NOT skip or shift any line number, and output no markdown or explanations."

    private fun buildBatchRequestBody(request: TranslationRequest, glossary: List<GlossaryEntry>): String {
        val prompt = buildString {
            append(
                module.config.openAiBatchPrompt
                    .ifBlank { PromptDefaults.BATCH }
                    .replace("{{to}}", request.targetLanguage)
                    .trim(),
            )
            append('\n')
            append(batchFormatRules(request.texts.size))
            if (glossary.isNotEmpty()) {
                append("\n\n[Glossary - use these exact translations]\n")
                glossary.forEach { append(it.source).append(" -> ").append(it.target).append('\n') }
            }
            append("\n\n")
            if (request.contextBefore.isNotEmpty()) {
                append("[Prev context - DO NOT translate or number]\n")
                request.contextBefore.forEach { append(it).append('\n') }
                append('\n')
            }
            append("[Translate]\n")
            request.texts.forEachIndexed { index, line ->
                append(index + 1).append(": ").append(line).append('\n')
            }
            if (request.contextAfter.isNotEmpty()) {
                append("\n[Next context - DO NOT translate or number]\n")
                request.contextAfter.forEach { append(it).append('\n') }
            }
        }.trimEnd()
        return buildChatCompletionJson(
            systemPrompt = module.config.openAiSystemPrompt.ifBlank { PromptDefaults.SYSTEM },
            userPrompt = prompt,
        )
    }

    private fun buildRequestBody(text: String, request: TranslationRequest, glossary: List<GlossaryEntry>): String {
        val systemPrompt = module.config.openAiSystemPrompt.ifBlank { PromptDefaults.SYSTEM }
        val template = module.config.openAiUserPrompt.ifBlank { PromptDefaults.USER }
        val contextBlock = buildContextBlock(request)
        val glossaryBlock = if (glossary.isNotEmpty()) {
            buildString {
                append("[Glossary]\n")
                glossary.forEach { append(it.source).append(" -> ").append(it.target).append('\n') }
            }.trimEnd()
        } else {
            ""
        }
        val withContext = when {
            template.contains("{{context}}") -> template.replace("{{context}}", contextBlock)
            contextBlock.isEmpty() -> template
            else -> "$contextBlock\n\n$template"
        }
        val withGlossary = if (glossaryBlock.isEmpty()) withContext else "$glossaryBlock\n\n$withContext"
        val userPrompt = withGlossary
            .replace("{{to}}", request.targetLanguage)
            .replace("{{origin}}", text)
        return buildChatCompletionJson(systemPrompt = systemPrompt, userPrompt = userPrompt)
    }

    private fun buildChatCompletionJson(systemPrompt: String, userPrompt: String): String {
        val messages = JsonArray().apply {
            add(
                JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", systemPrompt)
                },
            )
            add(
                JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", userPrompt)
                },
            )
        }
        return JsonObject().apply {
            addProperty("model", module.config.openAiModel.ifBlank { DEFAULT_MODEL })
            parseOptionalTemperature()?.let { addProperty("temperature", it) }
            add("messages", messages)
            applyThinkingParams()
        }.toString()
    }

    private fun parseOptionalTemperature(): Double? {
        val raw = module.config.openAiTemperature.trim()
        if (raw.isEmpty()) return null
        val value = raw.toDoubleOrNull() ?: return null
        return value.takeIf { it in 0.0..2.0 }
    }

    private fun buildContextBlock(request: TranslationRequest): String {
        if (request.contextBefore.isEmpty() && request.contextAfter.isEmpty()) return ""
        return buildString {
            append("Reference context (do NOT translate):\n")
            if (request.contextBefore.isNotEmpty()) {
                append("[Prev]\n")
                request.contextBefore.forEach { append(it).append('\n') }
            }
            if (request.contextAfter.isNotEmpty()) {
                append("[Next]\n")
                request.contextAfter.forEach { append(it).append('\n') }
            }
        }.trimEnd()
    }

    private fun JsonObject.applyThinkingParams() {
        val raw = when (module.config.openAiThinking) {
            ConfigManager.THINKING_OFF -> module.config.openAiThinkingOffParams
            ConfigManager.THINKING_ON -> module.config.openAiThinkingOnParams
            else -> return
        }
        if (raw.isBlank()) return
        val extra = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return
        for ((key, value) in extra.entrySet()) {
            add(key, value)
        }
    }

    private fun parseBatchTranslation(
        body: String,
        expected: Int,
        contextBeforeCount: Int,
        contextAfterCount: Int,
    ): List<String> {
        val content = parseTranslation(body, lineCount = expected)
        val objStart = content.indexOf('{')
        val objEnd = content.lastIndexOf('}')
        if (objStart >= 0 && objEnd > objStart) {
            val parsedObj = runCatching {
                JsonParser.parseString(content.substring(objStart, objEnd + 1))
            }.getOrNull()
            if (parsedObj != null && parsedObj.isJsonObject) {
                val result = extractLinesFromElement(
                    obj = parsedObj.asJsonObject,
                    expected = expected,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
                if (result.any { it.isNotBlank() }) return result
            }
        }
        val arrStart = content.indexOf('[')
        val arrEnd = content.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) {
            val parsedArr = runCatching {
                JsonParser.parseString(content.substring(arrStart, arrEnd + 1))
            }.getOrNull()
            if (parsedArr != null && parsedArr.isJsonArray) {
                val result = extractLinesFromArray(
                    array = parsedArr.asJsonArray,
                    expected = expected,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
                if (result.any { it.isNotBlank() }) return result
            }
        }
        throw IllegalArgumentException("Batch translation response contains no valid JSON")
    }

    private fun extractLinesFromElement(
        obj: JsonObject,
        expected: Int,
        contextBeforeCount: Int,
        contextAfterCount: Int,
    ): List<String> {
        val mapped = MutableList(expected) { "" }
        val seenNumericLines = HashSet<Int>()
        val outOfRangeKeys = ArrayList<String>()
        val duplicateKeys = ArrayList<String>()
        val nonNumericKeys = ArrayList<String>()
        var numericKeyCount = 0

        for ((key, value) in obj.entrySet()) {
            val lineNum = extractLineNumber(key)
            if (lineNum == null) {
                nonNumericKeys.add(key)
                continue
            }
            numericKeyCount++
            if (lineNum !in 1..expected) {
                outOfRangeKeys.add(key)
                continue
            }
            if (!seenNumericLines.add(lineNum)) {
                duplicateKeys.add(key)
                continue
            }
            if (value.isJsonPrimitive) {
                val text = value.asString.trim()
                if (text.isNotBlank()) {
                    mapped[lineNum - 1] = text
                }
            }
        }

        if (numericKeyCount == 0 && obj.size() == 1) {
            val nested: JsonElement = obj.entrySet().first().value
            if (nested.isJsonObject) {
                return extractLinesFromElement(
                    obj = nested.asJsonObject,
                    expected = expected,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
            }
            if (nested.isJsonArray) {
                return extractLinesFromArray(
                    array = nested.asJsonArray,
                    expected = expected,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
            }
        }

        val rawKeyCount = obj.size()
        if (outOfRangeKeys.isNotEmpty() || duplicateKeys.isNotEmpty() || numericKeyCount > expected) {
            AlignDiag.warn {
                "batch_parse rejected=true expected=$expected rawKeyCount=$rawKeyCount " +
                    "numericKeyCount=$numericKeyCount outOfRangeKeys=$outOfRangeKeys " +
                    "duplicateKeys=$duplicateKeys nonNumericKeys=$nonNumericKeys " +
                    "ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
            }
            throw BatchAlignmentException(
                "Batch translation alignment mismatch: expected=$expected, " +
                    "numericKeys=$numericKeyCount, outOfRange=$outOfRangeKeys, duplicates=$duplicateKeys",
            )
        }

        AlignDiag.log {
            "batch_parse rejected=false expected=$expected rawKeyCount=$rawKeyCount " +
                "numericKeyCount=$numericKeyCount filled=${mapped.count { it.isNotBlank() }} " +
                "nonNumericKeys=$nonNumericKeys ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
        }
        return mapped
    }

    private fun extractLinesFromArray(
        array: JsonArray,
        expected: Int,
        contextBeforeCount: Int,
        contextAfterCount: Int,
    ): List<String> {
        if (array.size() != expected) {
            AlignDiag.warn {
                "batch_parse_array rejected=true expected=$expected actualSize=${array.size()} " +
                    "ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
            }
            throw BatchAlignmentException(
                "Batch translation array size mismatch: expected=$expected, actual=${array.size()}",
            )
        }
        val mapped = List(expected) { index ->
            val el = array[index]
            if (el != null && el.isJsonPrimitive) el.asString.trim() else ""
        }
        AlignDiag.log {
            "batch_parse_array rejected=false expected=$expected actualSize=${array.size()} " +
                "filled=${mapped.count { it.isNotBlank() }} " +
                "ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
        }
        return mapped
    }

    private fun extractLineNumber(key: String): Int? =
        lineKeyRegex.matchEntire(key)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun parseTranslation(body: String, lineCount: Int): String {
        val root = JsonParser.parseString(body).asJsonObject
        TokenUsageTracker.recordFromResponse(root, lineCount)
        val content = root["choices"]
            .asJsonArray[0]
            .asJsonObject["message"]
            .asJsonObject["content"]
            .asString
        return content.replace(THINK_BLOCK, "").trim()
    }
}
