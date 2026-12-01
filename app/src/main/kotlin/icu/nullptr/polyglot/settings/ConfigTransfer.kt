package icu.nullptr.polyglot.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import icu.nullptr.polyglot.captions.TranslationScheduler
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.util.logI
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class OpenAiPreset(
    val slot: Int,
    val name: String,
    val endpoint: String,
    val apiKey: String,
    val model: String,
    val thinking: String,
    val thinkingOffParams: String,
    val thinkingOnParams: String,
    val temperature: String,
)

/**
 * Handles JSON configuration backup/restore (including glossary, budget, bilingual style, and presets)
 * and 3-slot OpenAI quick presets.
 */
object ConfigTransfer {
    const val PRESET_SLOT_COUNT = 3
    private const val TAG = "ConfigTransfer"
    private const val SCHEMA_VERSION = 1

    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val fileTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun loadPresets(): List<OpenAiPreset?> {
        val result = MutableList<OpenAiPreset?>(PRESET_SLOT_COUNT) { null }
        val raw = module.config.openAiPresetsJson
        if (raw.isBlank()) return result
        runCatching {
            val array = JsonParser.parseString(raw).asJsonArray
            for (el in array) {
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val slot = obj.optInt("slot", -1)
                if (slot !in 0 until PRESET_SLOT_COUNT) continue
                result[slot] = OpenAiPreset(
                    slot = slot,
                    name = obj.optString("name"),
                    endpoint = obj.optString("endpoint"),
                    apiKey = obj.optString("apiKey"),
                    model = obj.optString("model"),
                    thinking = obj.optString("thinking"),
                    thinkingOffParams = obj.optString("thinkingOffParams"),
                    thinkingOnParams = obj.optString("thinkingOnParams"),
                    temperature = obj.optString("temperature"),
                )
            }
        }
        return result
    }

    fun saveCurrentToSlot(slot: Int, customName: String) {
        if (slot !in 0 until PRESET_SLOT_COUNT) return
        val cfg = module.config
        val presets = loadPresets().toMutableList()
        val label = customName.trim().ifEmpty { cfg.openAiModel.ifBlank { "Preset ${slot + 1}" } }
        presets[slot] = OpenAiPreset(
            slot = slot,
            name = label,
            endpoint = cfg.openAiEndpoint,
            apiKey = cfg.openAiApiKey,
            model = cfg.openAiModel,
            thinking = cfg.openAiThinking,
            thinkingOffParams = cfg.openAiThinkingOffParams,
            thinkingOnParams = cfg.openAiThinkingOnParams,
            temperature = cfg.openAiTemperature,
        )
        persistPresets(presets)
        logI(TAG, "Saved OpenAI preset slot ${slot + 1}: name=$label, model=${cfg.openAiModel}")
    }

    fun applySlot(slot: Int): OpenAiPreset? {
        val preset = loadPresets().getOrNull(slot) ?: return null
        val cfg = module.config
        cfg.openAiEndpoint = preset.endpoint
        if (preset.apiKey.isNotBlank()) {
            cfg.openAiApiKey = preset.apiKey
        }
        cfg.openAiModel = preset.model
        if (preset.thinking.isNotBlank()) {
            cfg.openAiThinking = preset.thinking
        }
        cfg.openAiThinkingOffParams = preset.thinkingOffParams
        cfg.openAiThinkingOnParams = preset.thinkingOnParams
        cfg.openAiTemperature = preset.temperature
        TranslationScheduler.onConfigChanged()
        logI(TAG, "Applied OpenAI preset slot ${slot + 1}: name=${preset.name}, model=${preset.model}")
        return preset
    }

    fun clearSlot(slot: Int) {
        if (slot !in 0 until PRESET_SLOT_COUNT) return
        val presets = loadPresets().toMutableList()
        presets[slot] = null
        persistPresets(presets)
        logI(TAG, "Cleared OpenAI preset slot ${slot + 1}")
    }

    private fun persistPresets(presets: List<OpenAiPreset?>) {
        val array = JsonArray()
        for (preset in presets) {
            if (preset == null) continue
            array.add(
                JsonObject().apply {
                    addProperty("slot", preset.slot)
                    addProperty("name", preset.name)
                    addProperty("endpoint", preset.endpoint)
                    addProperty("apiKey", preset.apiKey)
                    addProperty("model", preset.model)
                    addProperty("thinking", preset.thinking)
                    addProperty("thinkingOffParams", preset.thinkingOffParams)
                    addProperty("thinkingOnParams", preset.thinkingOnParams)
                    addProperty("temperature", preset.temperature)
                },
            )
        }
        module.config.openAiPresetsJson = array.toString()
    }

    /**
     * Serializes configuration to JSON.
     * When [includeSecrets] is false (default), API keys are omitted from both root fields and presets
     * so the exported JSON can be shared safely.
     */
    fun exportJsonString(includeSecrets: Boolean = false): String {
        val cfg = module.config
        val root = JsonObject().apply {
            addProperty("schemaVersion", SCHEMA_VERSION)
            addProperty("enabled", cfg.enabled)
            addProperty("provider", cfg.provider)
            addProperty("targetLanguage", cfg.targetLanguage)
            addProperty("skipLanguages", cfg.skipLanguages)
            addProperty("subtitleMode", cfg.subtitleMode)
            addProperty("bilingualStyleEnabled", cfg.bilingualStyleEnabled)
            addProperty("requestTimeoutMs", cfg.requestTimeoutMs)
            addProperty("maxRetries", cfg.maxRetries)
            addProperty("microsoftEndpoint", cfg.microsoftEndpoint)
            if (includeSecrets) {
                addProperty("microsoftApiKey", cfg.microsoftApiKey)
            }
            addProperty("microsoftRegion", cfg.microsoftRegion)
            addProperty("openAiEndpoint", cfg.openAiEndpoint)
            if (includeSecrets) {
                addProperty("openAiApiKey", cfg.openAiApiKey)
            }
            addProperty("openAiModel", cfg.openAiModel)
            addProperty("openAiTranslationMode", cfg.openAiTranslationMode)
            addProperty("probeLines", cfg.probeLines)
            addProperty("debounceMs", cfg.debounceMs)
            addProperty("batchSize", cfg.batchSize)
            addProperty("prefetchChunks", cfg.prefetchChunks)
            addProperty("localCacheEnabled", cfg.localCacheEnabled)
            addProperty("debugLogEnabled", cfg.debugLogEnabled)
            addProperty("openAiTemperature", cfg.openAiTemperature)
            addProperty("glossaryEnabled", cfg.glossaryEnabled)
            addProperty("glossaryText", cfg.glossaryText)
            addProperty("dailyTokenBudget", cfg.dailyTokenBudget)
            addProperty("openAiSystemPrompt", cfg.openAiSystemPrompt)
            addProperty("openAiUserPrompt", cfg.openAiUserPrompt)
            addProperty("openAiBatchPrompt", cfg.openAiBatchPrompt)
            addProperty("openAiThinking", cfg.openAiThinking)
            addProperty("openAiThinkingOffParams", cfg.openAiThinkingOffParams)
            addProperty("openAiThinkingOnParams", cfg.openAiThinkingOnParams)
            if (cfg.openAiPresetsJson.isNotBlank()) {
                exportPresetsElement(cfg.openAiPresetsJson, includeSecrets)?.let {
                    add("openAiPresets", it)
                }
            }
        }
        return prettyGson.toJson(root)
    }

    private fun exportPresetsElement(raw: String, includeSecrets: Boolean): JsonArray? =
        runCatching {
            val source = JsonParser.parseString(raw).asJsonArray
            if (includeSecrets) return@runCatching source
            JsonArray().apply {
                for (el in source) {
                    if (!el.isJsonObject) continue
                    val copy = el.asJsonObject.deepCopy()
                    copy.remove("apiKey")
                    add(copy)
                }
            }
        }.getOrNull()

    /**
     * Copies JSON to clipboard AND saves a backup file to Download/.
     */
    fun exportToClipboardAndDownloads(
        context: Context,
        includeSecrets: Boolean = false,
    ): Result<String> {
        val json = exportJsonString(includeSecrets = includeSecrets)
        runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("PolyglotYT Config", json))
        }
        val suffix = if (includeSecrets) "_full" else ""
        val fileName = "PolyglotYT_config_${fileTimeFormat.get()?.format(Date()) ?: System.currentTimeMillis()}$suffix.json"
        val bytes = json.toByteArray(Charsets.UTF_8)
        return runCatching {
            val savedPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert returned null")
                try {
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("Unable to open MediaStore output stream")
                    val completed = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                    resolver.update(uri, completed, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
                "Download/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val target = if (dir != null && (dir.exists() || dir.mkdirs())) {
                    File(dir, fileName)
                } else {
                    File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, fileName)
                }
                target.writeBytes(bytes)
                target.absolutePath
            }
            logI(TAG, "Exported config (includeSecrets=$includeSecrets) to $savedPath")
            savedPath
        }
    }

    fun readClipboardJsonOrEmpty(context: Context): String {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        return if (text.startsWith("{") && text.endsWith("}")) text else ""
    }

    fun importFromJson(raw: String): Result<Int> =
        runCatching {
            val root = JsonParser.parseString(raw.trim()).asJsonObject
            val cfg = module.config
            var applied = 0
            root.optBoolOrNull("enabled")?.let { cfg.enabled = it; applied++ }
            root.optStringOrNull("provider")?.let { cfg.provider = it; applied++ }
            root.optStringOrNull("targetLanguage")?.let { cfg.targetLanguage = it; applied++ }
            root.optStringOrNull("skipLanguages")?.let { cfg.skipLanguages = it; applied++ }
            root.optStringOrNull("subtitleMode")?.let { cfg.subtitleMode = it; applied++ }
            root.optBoolOrNull("bilingualStyleEnabled")?.let { cfg.bilingualStyleEnabled = it; applied++ }
            root.optIntOrNull("requestTimeoutMs")?.let { cfg.requestTimeoutMs = it; applied++ }
            root.optIntOrNull("maxRetries")?.let { cfg.maxRetries = it; applied++ }
            root.optStringOrNull("microsoftEndpoint")?.let { cfg.microsoftEndpoint = it; applied++ }
            root.optStringOrNull("microsoftApiKey")?.let { cfg.microsoftApiKey = it; applied++ }
            root.optStringOrNull("microsoftRegion")?.let { cfg.microsoftRegion = it; applied++ }
            root.optStringOrNull("openAiEndpoint")?.let { cfg.openAiEndpoint = it; applied++ }
            root.optStringOrNull("openAiApiKey")?.let { cfg.openAiApiKey = it; applied++ }
            root.optStringOrNull("openAiModel")?.let { cfg.openAiModel = it; applied++ }
            root.optStringOrNull("openAiTranslationMode")?.let { cfg.openAiTranslationMode = it; applied++ }
            root.optIntOrNull("probeLines")?.let { cfg.probeLines = it; applied++ }
            root.optLongOrNull("debounceMs")?.let { cfg.debounceMs = it; applied++ }
            root.optIntOrNull("batchSize")?.let { cfg.batchSize = it; applied++ }
            root.optIntOrNull("prefetchChunks")?.let { cfg.prefetchChunks = it; applied++ }
            root.optBoolOrNull("localCacheEnabled")?.let { cfg.localCacheEnabled = it; applied++ }
            root.optBoolOrNull("debugLogEnabled")?.let { cfg.debugLogEnabled = it; applied++ }
            root.optStringOrNull("openAiTemperature")?.let { cfg.openAiTemperature = it; applied++ }
            root.optBoolOrNull("glossaryEnabled")?.let { cfg.glossaryEnabled = it; applied++ }
            root.optStringOrNull("glossaryText")?.let { cfg.glossaryText = it; applied++ }
            root.optLongOrNull("dailyTokenBudget")?.let { cfg.dailyTokenBudget = it.coerceAtLeast(0L); applied++ }
            root.optStringOrNull("openAiSystemPrompt")?.let { cfg.openAiSystemPrompt = it; applied++ }
            root.optStringOrNull("openAiUserPrompt")?.let { cfg.openAiUserPrompt = it; applied++ }
            root.optStringOrNull("openAiBatchPrompt")?.let { cfg.openAiBatchPrompt = it; applied++ }
            root.optStringOrNull("openAiThinking")?.let { cfg.openAiThinking = it; applied++ }
            root.optStringOrNull("openAiThinkingOffParams")?.let { cfg.openAiThinkingOffParams = it; applied++ }
            root.optStringOrNull("openAiThinkingOnParams")?.let { cfg.openAiThinkingOnParams = it; applied++ }
            root.get("openAiPresets")?.takeIf { it.isJsonArray }?.asJsonArray?.let { incomingPresets ->
                cfg.openAiPresetsJson = mergeImportedPresets(incomingPresets).toString()
                applied++
            }
            require(applied > 0) { "No valid configuration fields found" }
            TranslationScheduler.onConfigChanged()
            logI(TAG, "Imported $applied configuration field(s)")
            applied
        }

    /**
     * Preserves local preset API keys when importing a safe-exported JSON that omitted "apiKey"
     * for the same slot and endpoint.
     */
    private fun mergeImportedPresets(incoming: JsonArray): JsonArray {
        val existingBySlot = loadPresets()
        return JsonArray().apply {
            for (el in incoming) {
                if (!el.isJsonObject) continue
                val copy = el.asJsonObject.deepCopy()
                val slot = copy.optInt("slot", -1)
                val incomingKey = copy.optString("apiKey")
                if (incomingKey.isBlank() && slot in 0 until PRESET_SLOT_COUNT) {
                    val local = existingBySlot[slot]
                    if (local != null && local.apiKey.isNotBlank() &&
                        local.endpoint == copy.optString("endpoint")
                    ) {
                        copy.addProperty("apiKey", local.apiKey)
                    }
                }
                add(copy)
            }
        }
    }

    private fun JsonObject.optString(key: String): String = optStringOrNull(key).orEmpty()

    private fun JsonObject.optStringOrNull(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.optInt(key: String, default: Int): Int = optIntOrNull(key) ?: default

    private fun JsonObject.optIntOrNull(key: String): Int? =
        runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asInt }.getOrNull()

    private fun JsonObject.optLongOrNull(key: String): Long? =
        runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asLong }.getOrNull()

    private fun JsonObject.optBoolOrNull(key: String): Boolean? =
        runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean }.getOrNull()
}
