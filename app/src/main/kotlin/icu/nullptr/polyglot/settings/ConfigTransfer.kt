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
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.translate.providers.OpenAICompatibleTranslator
import icu.nullptr.polyglot.util.logI
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class OpenAiPreset(
    val id: String,
    val name: String,
    val endpoint: String,
    val apiKey: String,
    val model: String,
    val thinking: String,
    val thinkingOffParams: String,
    val thinkingOnParams: String,
    val temperature: String,
    val legacySlot: Int = -1,
)

object ConfigTransfer {
    const val MAX_PRESET_COUNT = 20
    private const val TAG = "ConfigTransfer"
    private const val SCHEMA_VERSION = 1
    private val prettyGson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val fileTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun loadPresets(): List<OpenAiPreset> {
        val raw = module.config.openAiPresetsJson
        if (raw.isBlank()) return emptyList()
        val parsed = ArrayList<OpenAiPreset>()
        val seenIds = HashSet<String>()
        runCatching {
            val array = JsonParser.parseString(raw).asJsonArray
            for ((index, el) in array.withIndex()) {
                if (parsed.size >= MAX_PRESET_COUNT) break
                if (!el.isJsonObject) continue
                val obj = el.asJsonObject
                val legacySlot = obj.optInt("slot", -1)
                val rawId = obj.optString("id").trim()
                val baseId = when {
                    rawId.isNotEmpty() -> rawId
                    legacySlot >= 0 -> "legacy_slot_$legacySlot"
                    else -> "legacy_idx_$index"
                }
                var uniqueId = baseId
                var suffix = 1
                while (!seenIds.add(uniqueId)) {
                    uniqueId = "${baseId}_${suffix++}"
                }
                val model = obj.optString("model")
                val name = obj.optString("name").trim().ifEmpty {
                    model.trim().ifEmpty { "Preset ${parsed.size + 1}" }
                }
                parsed.add(
                    OpenAiPreset(
                        id = uniqueId,
                        name = name,
                        endpoint = obj.optString("endpoint"),
                        apiKey = obj.optString("apiKey"),
                        model = model,
                        thinking = obj.optString("thinking"),
                        thinkingOffParams = obj.optString("thinkingOffParams"),
                        thinkingOnParams = obj.optString("thinkingOnParams"),
                        temperature = obj.optString("temperature"),
                        legacySlot = legacySlot,
                    ),
                )
            }
        }
        return parsed
    }

    fun addPresetFromCurrent(customName: String): OpenAiPreset? {
        val presets = loadPresets().toMutableList()
        if (presets.size >= MAX_PRESET_COUNT) return null
        val cfg = module.config
        val label = customName.trim().ifEmpty {
            cfg.openAiModel.trim().ifEmpty { "Preset ${presets.size + 1}" }
        }
        val created = OpenAiPreset(
            id = UUID.randomUUID().toString(),
            name = label,
            endpoint = cfg.openAiEndpoint,
            apiKey = cfg.openAiApiKey,
            model = cfg.openAiModel,
            thinking = cfg.openAiThinking,
            thinkingOffParams = cfg.openAiThinkingOffParams,
            thinkingOnParams = cfg.openAiThinkingOnParams,
            temperature = cfg.openAiTemperature,
        )
        presets.add(created)
        persistPresets(presets)
        logI(TAG, "Added OpenAI preset: id=${created.id}, name=$label, model=${cfg.openAiModel}")
        return created
    }

    fun overwritePresetWithCurrent(id: String, customName: String? = null): OpenAiPreset? {
        val presets = loadPresets().toMutableList()
        val index = presets.indexOfFirst { it.id == id }
        if (index < 0) return null
        val existing = presets[index]
        val cfg = module.config
        val label = customName?.trim()?.ifEmpty { null } ?: existing.name
        val updated = existing.copy(
            name = label,
            endpoint = cfg.openAiEndpoint,
            apiKey = cfg.openAiApiKey,
            model = cfg.openAiModel,
            thinking = cfg.openAiThinking,
            thinkingOffParams = cfg.openAiThinkingOffParams,
            thinkingOnParams = cfg.openAiThinkingOnParams,
            temperature = cfg.openAiTemperature,
        )
        presets[index] = updated
        persistPresets(presets)
        logI(TAG, "Overwrote OpenAI preset: id=$id, name=$label, model=${cfg.openAiModel}")
        return updated
    }

    fun renamePreset(id: String, newName: String): OpenAiPreset? {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return null
        val presets = loadPresets().toMutableList()
        val index = presets.indexOfFirst { it.id == id }
        if (index < 0) return null
        val updated = presets[index].copy(name = trimmed)
        presets[index] = updated
        persistPresets(presets)
        logI(TAG, "Renamed OpenAI preset: id=$id, name=$trimmed")
        return updated
    }

    fun applyPreset(id: String): OpenAiPreset? {
        val preset = loadPresets().firstOrNull { it.id == id } ?: return null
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
        logI(TAG, "Applied OpenAI preset: id=$id, name=${preset.name}, model=${preset.model}")
        return preset
    }

    fun deletePreset(id: String): OpenAiPreset? {
        val presets = loadPresets().toMutableList()
        val index = presets.indexOfFirst { it.id == id }
        if (index < 0) return null
        val removed = presets.removeAt(index)
        persistPresets(presets)
        logI(TAG, "Deleted OpenAI preset: id=$id, name=${removed.name}")
        return removed
    }

    fun isCurrentPreset(preset: OpenAiPreset): Boolean {
        val cfg = module.config
        val currentKey = cfg.openAiApiKey.trim()
        if (currentKey.isEmpty()) return false
        val presetKey = preset.apiKey.trim()
        if (presetKey.isNotEmpty() && presetKey != currentKey) return false
        return normalizeEndpoint(cfg.openAiEndpoint) == normalizeEndpoint(preset.endpoint) &&
            cfg.openAiModel.trim() == preset.model.trim() &&
            normalizeThinking(cfg.openAiThinking) == normalizeThinking(preset.thinking) &&
            cfg.openAiTemperature.trim() == preset.temperature.trim()
    }

    private fun normalizeEndpoint(raw: String): String =
        raw.trim().ifEmpty { OpenAICompatibleTranslator.DEFAULT_ENDPOINT }.trimEnd('/')

    private fun normalizeThinking(raw: String): String =
        raw.trim().ifEmpty { ConfigManager.THINKING_DEFAULT }

    private fun persistPresets(presets: List<OpenAiPreset>) {
        val array = JsonArray()
        for (preset in presets.take(MAX_PRESET_COUNT)) {
            array.add(
                JsonObject().apply {
                    addProperty("id", preset.id)
                    if (preset.legacySlot >= 0) {
                        addProperty("slot", preset.legacySlot)
                    }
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
            addProperty("subtitleCenterAlignEnabled", cfg.subtitleCenterAlignEnabled)
            addProperty("watchPageOnlyEnabled", cfg.watchPageOnlyEnabled)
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
            root.optBoolOrNull("subtitleCenterAlignEnabled")?.let { cfg.subtitleCenterAlignEnabled = it; applied++ }
            root.optBoolOrNull("watchPageOnlyEnabled")?.let { cfg.watchPageOnlyEnabled = it; applied++ }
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

    private fun mergeImportedPresets(incoming: JsonArray): JsonArray {
        val existing = loadPresets()
        val existingById = existing.associateBy { it.id }
        val existingByLegacySlot = existing.filter { it.legacySlot >= 0 }.associateBy { it.legacySlot }
        val seenIds = HashSet<String>()
        return JsonArray().apply {
            for (el in incoming) {
                if (size() >= MAX_PRESET_COUNT) break
                if (!el.isJsonObject) continue
                val copy = el.asJsonObject.deepCopy()
                val legacySlot = copy.optInt("slot", -1)
                val rawId = copy.optString("id").trim()
                val resolvedId = when {
                    rawId.isNotEmpty() -> rawId
                    legacySlot >= 0 -> "legacy_slot_$legacySlot"
                    else -> UUID.randomUUID().toString()
                }
                var uniqueId = resolvedId
                var suffix = 1
                while (!seenIds.add(uniqueId)) {
                    uniqueId = "${resolvedId}_${suffix++}"
                }
                copy.addProperty("id", uniqueId)
                val incomingKey = copy.optString("apiKey")
                if (incomingKey.isBlank()) {
                    val incomingEndpoint = normalizeEndpoint(copy.optString("endpoint"))
                    val localMatch = existingById[resolvedId]?.takeIf {
                        it.apiKey.isNotBlank() && normalizeEndpoint(it.endpoint) == incomingEndpoint
                    } ?: legacySlot.takeIf { it >= 0 }?.let { slot ->
                        existingByLegacySlot[slot]?.takeIf {
                            it.apiKey.isNotBlank() && normalizeEndpoint(it.endpoint) == incomingEndpoint
                        }
                    }
                    if (localMatch != null) {
                        copy.addProperty("apiKey", localMatch.apiKey)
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
