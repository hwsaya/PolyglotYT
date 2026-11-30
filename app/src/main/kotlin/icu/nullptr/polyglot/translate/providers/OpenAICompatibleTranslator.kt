package icu.nullptr.polyglot.translate.providers

import com.google.gson.JsonArray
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
import icu.nullptr.polyglot.util.DegradeNotifier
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
        return parseBatchTranslation(response, request.texts.size)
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

    private fun buildBatchRequestBody(request: TranslationRequest, glossary: List<GlossaryEntry>): String {
        val prompt = buildString {
            append(
                module.config.openAiBatchPrompt
                    .ifBlank { PromptDefaults.BATCH }
                    .replace("{{to}}", request.targetLanguage)
                    .trim(),
            )
            append('\n')
            append(BATCH_FORMAT_RULES)
            if (glossary.isNotEmpty()) {
                append("\n\n[Glossary - use these exact translations]\n")
                glossary.forEach { append(it.source).append(" -> ").append(it.target).append('\n') }
            }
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
