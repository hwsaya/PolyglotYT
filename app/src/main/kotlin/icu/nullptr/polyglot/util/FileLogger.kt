package icu.nullptr.polyglot.util

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import icu.nullptr.polyglot.module
import java.io.File
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opt-in local debug log collector with bounded file size and zero-permission export to Download/.
 */
object FileLogger {
    private const val LOG_FILE_NAME = "polyglot.log"
    private const val MAX_LOG_BYTES = 2L * 1024L * 1024L
    private const val KEEP_LOG_BYTES = 1L * 1024L * 1024L

    private val lock = Any()
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }
    private val exportNameFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }
    private val bearerRegex = Regex("Bearer\\s+[A-Za-z0-9._\\-]+", RegexOption.IGNORE_CASE)
    private val apiKeyRegex = Regex("\\bsk-[A-Za-z0-9_\\-]{10,}\\b")

    @Volatile
    private var logFile: File? = null

    data class LogStats(
        val exists: Boolean,
        val sizeBytes: Long,
    )

    fun init(logDir: File) {
        synchronized(lock) {
            runCatching {
                logDir.mkdirs()
                logFile = File(logDir, LOG_FILE_NAME)
            }
        }
    }

    fun append(level: Int, tag: String, message: String, tr: Throwable? = null) {
        val enabled = runCatching { module.config.debugLogEnabled }.getOrDefault(false)
        if (!enabled) return
        val file = logFile ?: return

        val timestamp = timeFormat.get()?.format(Date()).orEmpty()
        val levelChar = when (level) {
            Log.VERBOSE -> 'V'
            Log.DEBUG -> 'D'
            Log.INFO -> 'I'
            Log.WARN -> 'W'
            Log.ERROR -> 'E'
            else -> 'D'
        }
        val sanitized = sanitize(message)
        val line = buildString {
            append(timestamp)
            append(' ')
            append(levelChar)
            append('/')
            append(tag)
            append(": ")
            append(sanitized)
            append('\n')
            if (tr != null) {
                val sw = StringWriter()
                tr.printStackTrace(PrintWriter(sw))
                append(sanitize(sw.toString()))
                if (!endsWith('\n')) append('\n')
            }
        }

        synchronized(lock) {
            runCatching {
                file.parentFile?.mkdirs()
                file.appendText(line, Charsets.UTF_8)
                if (file.length() > MAX_LOG_BYTES) {
                    trimLogLocked(file)
                }
            }
        }
    }

    fun stats(): LogStats {
        synchronized(lock) {
            val file = logFile ?: return LogStats(exists = false, sizeBytes = 0L)
            return if (file.exists() && file.length() > 0L) {
                LogStats(exists = true, sizeBytes = file.length())
            } else {
                LogStats(exists = false, sizeBytes = 0L)
            }
        }
    }

    fun clear(): Boolean {
        synchronized(lock) {
            val file = logFile ?: return false
            return runCatching {
                if (file.exists()) file.delete() else false
            }.getOrDefault(false)
        }
    }

    /**
     * Exports the current log file into public Download/ via MediaStore (Android 10+, no storage permission needed).
     * Returns the display path (e.g. "Download/PolyglotYT_log_20261130_100500.txt").
     */
    fun exportToDownloads(context: Context): Result<String> {
        val snapshotBytes = synchronized(lock) {
            val file = logFile
            if (file == null || !file.exists() || file.length() == 0L) {
                return Result.failure(IllegalStateException("No debug log to export"))
            }
            runCatching { file.readBytes() }.getOrElse { return Result.failure(it) }
        }

        val fileName = "PolyglotYT_log_${exportNameFormat.get()?.format(Date()) ?: System.currentTimeMillis()}.txt"

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert returned null")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        out.write(snapshotBytes)
                    } ?: throw IllegalStateException("Unable to open MediaStore output stream")

                    val completed = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(uri, completed, null, null)
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                    throw e
                }
                "Download/$fileName"
            } else {
                @Suppress("DEPRECATION")
                val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val target = if (downloadsDir != null && (downloadsDir.exists() || downloadsDir.mkdirs())) {
                    File(downloadsDir, fileName)
                } else {
                    File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, fileName)
                }
                target.writeBytes(snapshotBytes)
                target.absolutePath
            }
        }
    }

    private fun trimLogLocked(file: File) {
        val length = file.length()
        if (length <= KEEP_LOG_BYTES) return
        val startOffset = (length - KEEP_LOG_BYTES).coerceAtLeast(0L)
        val tail = RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            // Skip partial first line for clean UTF-8 boundary
            raf.readLine()
            val remaining = (length - raf.filePointer).coerceAtLeast(0L).toInt()
            ByteArray(remaining).also { raf.readFully(it) }
        }
        file.writeBytes(tail)
    }

    private fun sanitize(input: String): String =
        input
            .replace(bearerRegex, "Bearer ***")
            .replace(apiKeyRegex, "sk-***")
}
