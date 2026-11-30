package icu.nullptr.polyglot.translate.providers

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.PromptDefaults
import icu.nullptr.polyglot.translate.TokenUsageTracker
import icu.nullptr.polyglot.translate.TranslationManager
import icu.nullptr.polyglot.translate.TranslationRequest
import icu.nullptr.polyglot.translate.TranslationResult
import icu.nullptr.polyglot.translate.Translator
import java.net.HttpURLConnection
import java.net.URL

object OpenAICompatibleTranslator : Translator {
    const val DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions"
    const val DEFAULT_MODEL = "gpt-4o-mini"
    val THINK_BLOCK = Regex("^<think>[\\s\\S]*?</think>")
    private const val CONNECT_TIMEOUT_MS = 10_000

    private const val BATCH_FORMAT_RULES =
        "Reply ONLY with a JSON object mapping each line number to its translation, e.g. {\"1\":\"...\"}. No markdown or explanations."

    override fun translate(request: TranslationRequest): TranslationResult {
        if (request.texts.size > 1) {
            return TranslationResult(texts = translateBatch(request))
        }
        return TranslationResult(
            texts = request.texts.map { text ->
                if (text.isBlank()) text else translateOne(text, request)
            },
        )
    }

    private fun translateBatch(request: TranslationRequest): List<String> {
        val body = buildBatchRequestBody(request)
        val response = executePost(body, request)
        return parseBatchTranslation(response, request.texts.size)
    }

    private fun translateOne(text: String, request: TranslationRequest): String {
        val body = buildRequestBody(text, request)
        val response = executePost(body, request)
        return parseTranslation(response, lineCount = 1)
    }

    private fun executePost(body: String, request: TranslationRequest): String {
        val apiKey = module.config.openAiApiKey
        require(apiKey.isNotBlank()) { "OpenAI-compatible API key is not configured" }

        val readTimeoutMs = request.timeoutMs.coerceAtLeast(TranslationManager.MIN_TIMEOUT_MS)
        val connection = URL(module.config.openAiEndpoint.ifBlank { DEFAULT_ENDPOINT })
            .openConnection() as HttpURLConnection

        TranslationManager.registerActiveConnection(request.generation, connection)
        return try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS.coerceAtMost(readTimeoutMs)
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $apiKey")

            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            connection.readBodyOrThrow()
        } finally {
            TranslationManager.unregisterActiveConnection(connection)
            runCatching { connection.disconnect() }
        }
    }

    private fun buildBatchRequestBody(request: TranslationRequest): String {
        val prompt = buildString {
            append(
                module.config.openAiBatchPrompt
                    .ifBlank { PromptDefaults.BATCH }
                    .replace("{{to}}", request.targetLanguage)
                    .trim(),
            )
            append('\n')
            append(BATCH_FORMAT_RULES)
            append("\n\n")
            if (request.contextBefore.isNotEmpty()) {
                append("[Prev - ref only]\n")
                request.contextBefore.forEach { append(it).append('\n') }
                append('\n')
            }
            append("[Translate]\n")
            request.texts.forEachIndexed { index, line ->
                append(index + 1).append(": ").append(line).append('\n')
            }
            if (request.contextAfter.isNotEmpty()) {
                append("\n[Next - ref only]\n")
                request.contextAfter.forEach { append(it).append('\n') }
            }
        }.trimEnd()

        return buildChatCompletionJson(
            systemPrompt = module.config.openAiSystemPrompt.ifBlank { PromptDefaults.SYSTEM },
            userPrompt = prompt,
        )
    }

    private fun buildRequestBody(text: String, request: TranslationRequest): String {
        val systemPrompt = module.config.openAiSystemPrompt.ifBlank { PromptDefaults.SYSTEM }
        val template = module.config.openAiUserPrompt.ifBlank { PromptDefaults.USER }
        val contextBlock = buildContextBlock(request)
        val withContext = when {
            template.contains("{{context}}") -> template.replace("{{context}}", contextBlock)
            contextBlock.isEmpty() -> template
            else -> "$contextBlock\n\n$template"
        }
        val userPrompt = withContext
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
            addProperty("temperature", 1.0)
            add("messages", messages)
            applyThinkingParams()
        }.toString()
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

    private fun parseBatchTranslation(body: String, expected: Int): List<String> {
        val content = parseTranslation(body, lineCount = expected)
        val start = content.indexOf('{')
        val end = content.lastIndexOf('}')
        require(start >= 0 && end > start) { "Batch translation response contains no JSON object" }

        val json = JsonParser.parseString(content.substring(start, end + 1)).asJsonObject
        val result = List(expected) { index ->
            val element = json.get((index + 1).toString())
            if (element != null && element.isJsonPrimitive) element.asString.trim() else ""
        }
        require(result.any { it.isNotBlank() }) { "Batch translation response is empty" }
        return result
    }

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

    private fun HttpURLConnection.readBodyOrThrow(): String {
        if (responseCode in 200..299) {
            return inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }

        val errorBody = errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        throw IllegalStateException("OpenAI-compatible translate failed: HTTP $responseCode $responseMessage $errorBody")
    }
}
