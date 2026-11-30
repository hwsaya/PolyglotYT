package icu.nullptr.polyglot.translate

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import icu.nullptr.polyglot.core.ConfigManager
import icu.nullptr.polyglot.module
import icu.nullptr.polyglot.settings.GlossaryManager
import icu.nullptr.polyglot.settings.PromptDefaults
import icu.nullptr.polyglot.util.logD
import icu.nullptr.polyglot.util.logW
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

object TranslationCache {
    private const val TAG = "TranslationCache"
    private const val DB_NAME = "translation_cache.db"
    private const val TABLE = "translations"
    private const val MAX_ENTRIES = 10_000
    private const val PRUNE_TARGET = 9_000
    private const val PRUNE_CHECK_INTERVAL = 100

    private val whitespaceRegex = Regex("\\s+")
    // Strips trailing non-question punctuation while strictly preserving '?' / '？' to keep question tone accurate.
    private val trailingNonQuestionPunct = Regex("[.,!;:\\u2026。，！；：]+$")

    private val lock = Any()
    private val writeCounter = AtomicInteger(0)

    @Volatile
    private var dbFile: File? = null

    @Volatile
    private var db: SQLiteDatabase? = null

    data class CacheStats(
        val entryCount: Long,
        val sizeBytes: Long,
    )

    fun init(cacheDir: File) {
        synchronized(lock) {
            if (db != null) return
            runCatching {
                cacheDir.mkdirs()
                val file = File(cacheDir, DB_NAME)
                dbFile = file
                val database = SQLiteDatabase.openOrCreateDatabase(file, null)
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS $TABLE (
                        cache_key TEXT PRIMARY KEY,
                        translated TEXT NOT NULL,
                        updated_at INTEGER NOT NULL,
                        last_used_at INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS idx_translations_last_used ON $TABLE(last_used_at)",
                )
                db = database
                logD(TAG, "Initialized SQLite translation cache at ${file.name}")
            }.onFailure { e ->
                logW(TAG, "Unable to initialize SQLite translation cache", e)
            }
        }
    }

    fun get(
        sourceLanguage: String,
        targetLanguage: String,
        normalizedText: String,
    ): String? {
        if (!module.config.localCacheEnabled || normalizedText.isBlank()) return null
        val key = buildKey(sourceLanguage, targetLanguage, normalizedText)

        synchronized(lock) {
            val database = db ?: return null
            return runCatching {
                database.query(
                    TABLE,
                    arrayOf("translated"),
                    "cache_key = ?",
                    arrayOf(key),
                    null,
                    null,
                    null,
                    "1",
                ).use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    val translated = cursor.getString(0)
                    val values = ContentValues(1).apply {
                        put("last_used_at", System.currentTimeMillis())
                    }
                    database.update(TABLE, values, "cache_key = ?", arrayOf(key))
                    translated
                }
            }.onFailure { e ->
                logW(TAG, "Failed reading translation cache", e)
            }.getOrNull()
        }
    }

    fun getBatch(
        sourceLanguage: String,
        targetLanguage: String,
        normalizedTexts: List<String>,
    ): Map<String, String> {
        if (!module.config.localCacheEnabled || normalizedTexts.isEmpty()) return emptyMap()
        val keyToTexts = LinkedHashMap<String, MutableList<String>>(normalizedTexts.size)
        for (text in normalizedTexts) {
            if (text.isNotBlank()) {
                val key = buildKey(sourceLanguage, targetLanguage, text)
                keyToTexts.getOrPut(key) { ArrayList(1) }.add(text)
            }
        }
        if (keyToTexts.isEmpty()) return emptyMap()

        val result = LinkedHashMap<String, String>()
        val hitKeys = ArrayList<String>()
        synchronized(lock) {
            val database = db ?: return emptyMap()
            val now = System.currentTimeMillis()
            runCatching {
                for ((key, originals) in keyToTexts) {
                    database.query(
                        TABLE,
                        arrayOf("translated"),
                        "cache_key = ?",
                        arrayOf(key),
                        null,
                        null,
                        null,
                        "1",
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            val translated = cursor.getString(0)
                            hitKeys.add(key)
                            for (original in originals) {
                                result[original] = translated
                            }
                        }
                    }
                }
                if (hitKeys.isNotEmpty()) {
                    database.beginTransaction()
                    try {
                        val values = ContentValues(1).apply { put("last_used_at", now) }
                        for (key in hitKeys) {
                            database.update(TABLE, values, "cache_key = ?", arrayOf(key))
                        }
                        database.setTransactionSuccessful()
                    } finally {
                        database.endTransaction()
                    }
                }
            }.onFailure { e ->
                logW(TAG, "Failed batch reading translation cache", e)
            }
        }
        return result
    }

    fun put(
        sourceLanguage: String,
        targetLanguage: String,
        normalizedText: String,
        translated: String,
    ) {
        if (!module.config.localCacheEnabled) return
        if (normalizedText.isBlank() || translated.isBlank()) return
        val key = buildKey(sourceLanguage, targetLanguage, normalizedText)
        val now = System.currentTimeMillis()

        synchronized(lock) {
            val database = db ?: return
            runCatching {
                val values = ContentValues(4).apply {
                    put("cache_key", key)
                    put("translated", translated)
                    put("updated_at", now)
                    put("last_used_at", now)
                }
                database.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                if (writeCounter.incrementAndGet() % PRUNE_CHECK_INTERVAL == 0) {
                    pruneLocked(database)
                }
            }.onFailure { e ->
                logW(TAG, "Failed writing translation cache", e)
            }
        }
    }

    fun stats(): CacheStats {
        synchronized(lock) {
            val database = db ?: return CacheStats(0L, 0L)
            return runCatching {
                val count = database.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else 0L
                }
                val size = dbFile?.takeIf { it.exists() }?.length() ?: 0L
                CacheStats(count, size)
            }.getOrDefault(CacheStats(0L, 0L))
        }
    }

    fun clear(): Int {
        synchronized(lock) {
            val database = db ?: return 0
            return runCatching {
                val deleted = database.delete(TABLE, null, null)
                runCatching { database.execSQL("VACUUM") }
                deleted
            }.onFailure { e ->
                logW(TAG, "Failed clearing translation cache", e)
            }.getOrDefault(0)
        }
    }

    private fun pruneLocked(database: SQLiteDatabase) {
        val count = database.rawQuery("SELECT COUNT(*) FROM $TABLE", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        if (count <= MAX_ENTRIES) return
        val toDelete = (count - PRUNE_TARGET).coerceAtLeast(1L)
        database.execSQL(
            """
            DELETE FROM $TABLE WHERE cache_key IN (
                SELECT cache_key FROM $TABLE ORDER BY last_used_at ASC LIMIT $toDelete
            )
            """.trimIndent(),
        )
        logD(TAG, "Pruned $toDelete old translation cache entries")
    }

    /**
     * Normalizes text solely for cache-key lookup: lowercase, collapse whitespace,
     * strip trailing non-question punctuation while keeping '?' / '？' intact.
     */
    internal fun normalizeForCacheKey(text: String): String {
        val collapsed = text.trim().replace(whitespaceRegex, " ").lowercase(Locale.ROOT)
        return collapsed.replace(trailingNonQuestionPunct, "").trim()
    }

    /**
     * Includes provider, model, translation mode, active prompts, temperature, and active glossary
     * in the cache key so changing any of them automatically invalidates old cached translations.
     */
    private fun buildKey(
        sourceLanguage: String,
        targetLanguage: String,
        normalizedText: String,
    ): String {
        val cfg = module.config
        val provider = cfg.provider.lowercase(Locale.ROOT)
        val openAiFingerprint = if (provider == ConfigManager.PROVIDER_OPENAI) {
            val mode = cfg.openAiTranslationMode
            val systemPrompt = cfg.openAiSystemPrompt.ifBlank { PromptDefaults.SYSTEM }.trim()
            val activePrompt = if (mode == ConfigManager.TRANSLATION_MODE_BATCH_CONTEXT) {
                cfg.openAiBatchPrompt.ifBlank { PromptDefaults.BATCH }.trim()
            } else {
                cfg.openAiUserPrompt.ifBlank { PromptDefaults.USER }.trim()
            }
            val temperature = cfg.openAiTemperature.trim()
            val glossary = GlossaryManager.fingerprintSource()
            listOf(
                cfg.openAiModel.trim(),
                mode,
                temperature,
                sha256("$systemPrompt\n$activePrompt\n$glossary").take(16),
            ).joinToString("|")
        } else {
            ""
        }
        val keyText = normalizeForCacheKey(normalizedText)
        val raw = listOf(
            provider,
            openAiFingerprint,
            sourceLanguage.trim().ifEmpty { "auto" }.lowercase(Locale.ROOT),
            targetLanguage.trim().lowercase(Locale.ROOT),
            keyText,
        ).joinToString("\n")
        return sha256(raw)
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val value = b.toInt() and 0xFF
            hex.append(HEX_CHARS[value ushr 4])
            hex.append(HEX_CHARS[value and 0x0F])
        }
        return hex.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
