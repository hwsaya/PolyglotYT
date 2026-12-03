package icu.nullptr.polyglot.translate.providers

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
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
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL

class BatchAlignmentException(message: String) : IllegalStateException(message)

object OpenAICompatibleTranslator : Translator {
    const val DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions"
    const val DEFAULT_MODEL = "gpt-4o-mini"
    val THINK_BLOCK = Regex("^<think>[\\s\\S]*?</think>")
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val MIN_DUP_CHECK_CHARS = 6
    private const val TRANS_OVERLAP_THRESHOLD = 0.70
    private const val ORIG_OVERLAP_MAX_FOR_DUP = 0.35
    private val lineKeyRegex = Regex("^\\s*(?:(?:line|item|no\\.?|#)\\s*[_:-]?\\s*)?(\\d+)\\s*[.):：]?\\s*$", RegexOption.IGNORE_CASE)
    private val stripPunctSpaceRegex = Regex("[\\p{P}\\p{S}\\s]+")
    private val wordSplitRegex = Regex("[\\p{P}\\p{S}\\s]+")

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
            originalTexts = request.texts,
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

    private const val BATCH_STATIC_RULES =
        "Translate ONLY numbered lines in [Translate] with strict 1-to-1 line alignment. " +
            "Never translate or borrow from [Prev]. " +
            "Translate ONLY the content present in each line: never pull words or phrases from the next line into the current line, " +
            "never merge lines, and never omit content from the current line. " +
            "If a line ends mid-sentence, leave its translation naturally open at the same point. " +
            "Reply ONLY with a JSON object {\"1\":\"...\",...} with non-empty values for every key; no markdown."

    private fun buildBatchRequestBody(request: TranslationRequest, glossary: List<GlossaryEntry>): String {
        val baseSystem = module.config.openAiSystemPrompt.ifBlank { PromptDefaults.SYSTEM }.trim()
        val batchSystemPrompt = "$baseSystem\n$BATCH_STATIC_RULES"
        val lineCount = request.texts.size
        val prompt = buildString {
            append(
                module.config.openAiBatchPrompt
                    .ifBlank { PromptDefaults.BATCH }
                    .replace("{{to}}", request.targetLanguage)
                    .trim(),
            )
            append("\nReturn EXACTLY ").append(lineCount).append(" keys (\"1\"..\"").append(lineCount).append("\").")
            if (glossary.isNotEmpty()) {
                append("\n\n[Glossary]\n")
                glossary.forEach { append(it.source).append(" -> ").append(it.target).append('\n') }
            }
            append("\n\n")
            if (request.contextBefore.isNotEmpty()) {
                append("[Prev - DO NOT translate]\n")
                request.contextBefore.forEach { append(it).append('\n') }
                append('\n')
            }
            append("[Translate]\n")
            request.texts.forEachIndexed { index, line ->
                append(index + 1).append(": ").append(line).append('\n')
            }
            if (request.contextAfter.isNotEmpty()) {
                append("\n[Next - DO NOT translate]\n")
                request.contextAfter.forEach { append(it).append('\n') }
            }
        }.trimEnd()
        return buildChatCompletionJson(
            systemPrompt = batchSystemPrompt,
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

    private val markdownFenceRegex = Regex("^```(?:json)?\\s*([\\s\\S]*?)\\s*```$", RegexOption.IGNORE_CASE)

    private fun parseJsonElement(raw: String): JsonElement? {
        runCatching { JsonParser.parseString(raw) }.getOrNull()?.let { return it }
        return runCatching {
            val reader = JsonReader(StringReader(raw)).apply { isLenient = true }
            JsonParser.parseReader(reader)
        }.getOrNull()
    }

    private fun stripMarkdownFence(content: String): String {
        val trimmed = content.trim()
        return markdownFenceRegex.matchEntire(trimmed)?.groupValues?.getOrNull(1)?.trim() ?: trimmed
    }

    private fun parseBatchTranslation(
        body: String,
        originalTexts: List<String>,
        contextBeforeCount: Int,
        contextAfterCount: Int,
    ): List<String> {
        val expected = originalTexts.size
        val content = stripMarkdownFence(parseTranslation(body, lineCount = expected))
        val objStart = content.indexOf('{')
        val objEnd = content.lastIndexOf('}')
        if (objStart >= 0 && objEnd > objStart) {
            val parsedObj = parseJsonElement(content.substring(objStart, objEnd + 1))
            if (parsedObj != null && parsedObj.isJsonObject) {
                val result = extractLinesFromElement(
                    obj = parsedObj.asJsonObject,
                    originalTexts = originalTexts,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
                if (result.any { it.isNotBlank() }) return result
            }
        }
        val arrStart = content.indexOf('[')
        val arrEnd = content.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) {
            val parsedArr = parseJsonElement(content.substring(arrStart, arrEnd + 1))
            if (parsedArr != null && parsedArr.isJsonArray) {
                val result = extractLinesFromArray(
                    array = parsedArr.asJsonArray,
                    originalTexts = originalTexts,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
                if (result.any { it.isNotBlank() }) return result
            }
        }
        AlignDiag.warn {
            val compact = content.replace(Regex("\\s+"), " ").trim()
            val head = compact.take(120).replace('"', '\'')
            val tail = if (compact.length > 120) compact.takeLast(80).replace('"', '\'') else ""
            "batch_parse_invalid_json expected=$expected contentLen=${content.length} " +
                "ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount " +
                "head=\"$head\" tail=\"$tail\""
        }
        throw IllegalArgumentException("Batch translation response contains no valid JSON")
    }

    private fun extractLinesFromElement(
        obj: JsonObject,
        originalTexts: List<String>,
        contextBeforeCount: Int,
        contextAfterCount: Int,
    ): List<String> {
        val expected = originalTexts.size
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
                    originalTexts = originalTexts,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
            }
            if (nested.isJsonArray) {
                return extractLinesFromArray(
                    array = nested.asJsonArray,
                    originalTexts = originalTexts,
                    contextBeforeCount = contextBeforeCount,
                    contextAfterCount = contextAfterCount,
                )
            }
        }

        val rawKeyCount = obj.size()
        val missingLines = findMissingNonBlankLines(originalTexts, mapped)
        val filledCount = mapped.count { it.isNotBlank() }

        if (outOfRangeKeys.isNotEmpty() || duplicateKeys.isNotEmpty() || numericKeyCount > expected || missingLines.isNotEmpty()) {
            AlignDiag.warn {
                "batch_parse rejected=true expected=$expected rawKeyCount=$rawKeyCount " +
                    "numericKeyCount=$numericKeyCount filled=$filledCount missingLines=$missingLines " +
                    "outOfRangeKeys=$outOfRangeKeys duplicateKeys=$duplicateKeys " +
                    "nonNumericKeys=$nonNumericKeys ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
            }
            throw BatchAlignmentException(
                "Batch translation alignment mismatch: expected=$expected, numericKeys=$numericKeyCount, " +
                    "filled=$filledCount, missing=$missingLines, outOfRange=$outOfRangeKeys, duplicates=$duplicateKeys",
            )
        }

        val suspiciousDupPair = findSuspiciousAdjacentDuplicate(originalTexts, mapped)
        if (suspiciousDupPair != null) {
            AlignDiag.warn {
                "batch_parse rejected=true reason=adjacent_dup pair=${suspiciousDupPair.first}->${suspiciousDupPair.second} " +
                    "expected=$expected filled=$filledCount ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
            }
            throw BatchAlignmentException(
                "Batch translation suspicious adjacent duplicate between lines ${suspiciousDupPair.first} and ${suspiciousDupPair.second}",
            )
        }

        AlignDiag.log {
            "batch_parse rejected=false expected=$expected rawKeyCount=$rawKeyCount " +
                "numericKeyCount=$numericKeyCount filled=$filledCount " +
                "nonNumericKeys=$nonNumericKeys ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
        }
        return mapped
    }

    private fun extractLinesFromArray(
        array: JsonArray,
        originalTexts: List<String>,
        contextBeforeCount: Int,
        contextAfterCount: Int,
    ): List<String> {
        val expected = originalTexts.size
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
        val missingLines = findMissingNonBlankLines(originalTexts, mapped)
        val filledCount = mapped.count { it.isNotBlank() }
        if (missingLines.isNotEmpty()) {
            AlignDiag.warn {
                "batch_parse_array rejected=true expected=$expected filled=$filledCount " +
                    "missingLines=$missingLines ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
            }
            throw BatchAlignmentException(
                "Batch translation array missing lines: expected=$expected, filled=$filledCount, missing=$missingLines",
            )
        }
        val suspiciousDupPair = findSuspiciousAdjacentDuplicate(originalTexts, mapped)
        if (suspiciousDupPair != null) {
            AlignDiag.warn {
                "batch_parse_array rejected=true reason=adjacent_dup pair=${suspiciousDupPair.first}->${suspiciousDupPair.second} " +
                    "expected=$expected filled=$filledCount ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
            }
            throw BatchAlignmentException(
                "Batch translation array suspicious adjacent duplicate between lines ${suspiciousDupPair.first} and ${suspiciousDupPair.second}",
            )
        }
        AlignDiag.log {
            "batch_parse_array rejected=false expected=$expected actualSize=${array.size()} " +
                "filled=$filledCount ctxBefore=$contextBeforeCount ctxAfter=$contextAfterCount"
        }
        return mapped
    }

    private fun findMissingNonBlankLines(originalTexts: List<String>, mapped: List<String>): List<Int> {
        val missing = ArrayList<Int>()
        for (i in originalTexts.indices) {
            if (originalTexts[i].isNotBlank() && mapped.getOrNull(i).isNullOrBlank()) {
                missing.add(i + 1)
            }
        }
        return missing
    }

    private fun findSuspiciousAdjacentDuplicate(
        originalTexts: List<String>,
        mapped: List<String>,
    ): Pair<Int, Int>? {
        for (i in 1 until mapped.size) {
            val prevTrans = stripPunctSpaceRegex.replace(mapped[i - 1], "").lowercase()
            val currTrans = stripPunctSpaceRegex.replace(mapped[i], "").lowercase()
            val minLen = minOf(prevTrans.length, currTrans.length)
            if (minLen < MIN_DUP_CHECK_CHARS) continue
            val isContained = prevTrans.contains(currTrans) || currTrans.contains(prevTrans)
            val transOverlap = if (isContained) 1.0 else bigramOverlapCoeff(prevTrans, currTrans)
            if (transOverlap < TRANS_OVERLAP_THRESHOLD) continue
            val origOverlap = wordOverlapCoeff(originalTexts[i - 1], originalTexts[i])
            if (origOverlap < ORIG_OVERLAP_MAX_FOR_DUP) {
                return i to (i + 1)
            }
        }
        return null
    }

    private fun bigramOverlapCoeff(a: String, b: String): Double {
        if (a.length < 2 || b.length < 2) return 0.0
        val setA = HashSet<String>(a.length)
        for (i in 0 until a.length - 1) setA.add(a.substring(i, i + 2))
        val setB = HashSet<String>(b.length)
        for (i in 0 until b.length - 1) setB.add(b.substring(i, i + 2))
        val minSize = minOf(setA.size, setB.size)
        if (minSize == 0) return 0.0
        var common = 0
        for (gram in setA) {
            if (gram in setB) common++
        }
        return common.toDouble() / minSize.toDouble()
    }

    private fun wordOverlapCoeff(a: String, b: String): Double {
        val wordsA = wordSplitRegex.split(a.lowercase()).filter { it.length >= 2 }.toSet()
        val wordsB = wordSplitRegex.split(b.lowercase()).filter { it.length >= 2 }.toSet()
        val minSize = minOf(wordsA.size, wordsB.size)
        if (minSize == 0) return 0.0
        var common = 0
        for (w in wordsA) {
            if (w in wordsB) common++
        }
        return common.toDouble() / minSize.toDouble()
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
