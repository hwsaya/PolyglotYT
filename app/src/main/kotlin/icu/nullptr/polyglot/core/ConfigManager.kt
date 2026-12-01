package icu.nullptr.polyglot.core

import android.content.Context
import com.tencent.mmkv.MMKV
import icu.nullptr.polyglot.settings.PromptDefaults
import java.io.File
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class ConfigManager(context: Context, directory: File) {
    var enabled: Boolean by Pref("enabled", true)
    var provider: String by Pref("translator_provider", PROVIDER_GOOGLE)
    var targetLanguage: String by Pref("target_language", "zh-Hans")
    var skipLanguages: String by Pref("skip_languages", "")
    var subtitleMode: String by Pref("bilingual_order", SUBTITLE_ORIGINAL_FIRST)
    var bilingualStyleEnabled: Boolean by Pref("bilingual_style_enabled", false)
    var requestTimeoutMs: Int by Pref("request_timeout_ms", 30000)
    var maxRetries: Int by Pref("max_retries", 1)
    var microsoftEndpoint: String by Pref(
        "microsoft_endpoint",
        "https://api.cognitive.microsofttranslator.com/translate",
    )
    var microsoftApiKey: String by Pref("microsoft_api_key", "")
    var microsoftRegion: String by Pref("microsoft_region", "")
    var openAiEndpoint: String by Pref(
        "openai_endpoint",
        "https://api.openai.com/v1/chat/completions",
    )
    var openAiApiKey: String by Pref("openai_api_key", "")
    var openAiModel: String by Pref("openai_model", "gpt-4o-mini")
    var openAiTranslationMode: String by Pref("openai_translation_mode", TRANSLATION_MODE_BATCH_CONTEXT)
    // Empty = omit temperature field from request (follow model default).
    var openAiTemperature: String by Pref("openai_temperature", "")
    // JSON array storing up to 3 quick presets.
    var openAiPresetsJson: String by Pref("openai_presets_json", "")
    var glossaryEnabled: Boolean by Pref("glossary_enabled", false)
    var glossaryText: String by Pref("glossary_text", "")
    // 0 = unlimited; > 0 = daily total token budget limit.
    var dailyTokenBudget: Long by Pref("daily_token_budget", 0L)
    var probeLines: Int by Pref("probe_lines", 3)
    var debounceMs: Long by Pref("debounce_ms", 3000L)
    var batchSize: Int by Pref("batch_size", 15)
    var prefetchChunks: Int by Pref("prefetch_chunks", 1)
    var localCacheEnabled: Boolean by Pref("local_cache_enabled", true)
    var debugLogEnabled: Boolean by Pref("debug_log_enabled", false)
    var openAiSystemPrompt: String by Pref("openai_system_prompt", PromptDefaults.SYSTEM)
    var openAiUserPrompt: String by Pref("openai_user_prompt", PromptDefaults.USER)
    var openAiBatchPrompt: String by Pref("openai_batch_prompt", PromptDefaults.BATCH)
    // "default": send nothing extra; "off" / "on": merge the matching JSON object below into the request.
    var openAiThinking: String by Pref("openai_thinking", THINKING_DEFAULT)
    var openAiThinkingOffParams: String by Pref(
        "openai_thinking_off_params",
        "{\"reasoning_effort\": \"none\"}",
    )
    var openAiThinkingOnParams: String by Pref(
        "openai_thinking_on_params",
        "{\"reasoning_effort\": \"medium\"}",
    )

    private inner class Pref<T>(
        private val key: String,
        private val defaultValue: T,
    ) : ReadWriteProperty<ConfigManager, T> {
        @Suppress("UNCHECKED_CAST")
        override fun getValue(thisRef: ConfigManager, property: KProperty<*>): T {
            return when (defaultValue) {
                is String -> kv.getString(key, defaultValue) as T
                is Int -> kv.getInt(key, defaultValue) as T
                is Long -> kv.getLong(key, defaultValue) as T
                is Float -> kv.getFloat(key, defaultValue) as T
                is Boolean -> kv.getBoolean(key, defaultValue) as T
                else -> throw IllegalArgumentException("Unsupported type")
            }
        }

        override fun setValue(thisRef: ConfigManager, property: KProperty<*>, value: T) {
            when (value) {
                is String -> kv.putString(key, value)
                is Int -> kv.putInt(key, value)
                is Long -> kv.putLong(key, value)
                is Float -> kv.putFloat(key, value)
                is Boolean -> kv.putBoolean(key, value)
                else -> throw IllegalArgumentException("Unsupported type")
            }
        }
    }

    private val kv: MMKV

    init {
        MMKV.initialize(context, directory.absolutePath)
        kv = MMKV.defaultMMKV()
    }

    companion object {
        const val PROVIDER_GOOGLE = "google"
        const val PROVIDER_MICROSOFT = "microsoft"
        const val PROVIDER_OPENAI = "openai"
        const val SUBTITLE_ORIGINAL_FIRST = "original_first"
        const val SUBTITLE_TRANSLATION_FIRST = "translation_first"
        const val SUBTITLE_TRANSLATION_ONLY = "translation_only"
        const val TRANSLATION_MODE_BATCH_CONTEXT = "batch_context"
        const val TRANSLATION_MODE_SINGLE_LINE = "single_line"
        const val THINKING_DEFAULT = "default"
        const val THINKING_OFF = "off"
        const val THINKING_ON = "on"
    }
}
