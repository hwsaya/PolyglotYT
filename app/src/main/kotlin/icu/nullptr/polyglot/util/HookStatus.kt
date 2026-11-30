package icu.nullptr.polyglot.util

import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.module
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Records startup Hook installation status so the settings page can surface a non-blocking
 * warning banner whenever a YouTube update breaks one or more hooks.
 */
object HookStatus {
    data class Entry(
        val name: String,
        val installed: Int,
        val total: Int,
        val error: String? = null,
    ) {
        val isHealthy: Boolean get() = installed >= total && error == null
    }

    private val entries = CopyOnWriteArrayList<Entry>()

    @Volatile
    private var hostVersion: String = ""

    fun reset(youtubeVersion: String) {
        hostVersion = youtubeVersion
        entries.clear()
    }

    fun record(name: String, installed: Int, total: Int, error: String? = null) {
        entries.add(Entry(name = name, installed = installed, total = total, error = error))
    }

    fun hasFailures(): Boolean = entries.any { !it.isHealthy }

    fun warningSummary(): String {
        val failed = entries.filterNot { it.isHealthy }
        val detail = failed.joinToString(", ") { "${it.name} (${it.installed}/${it.total})" }
        val version = hostVersion.ifBlank { "unknown" }
        return module.res.getString(R.string.hook_status_warning_summary, version, detail)
    }

    fun detailMessage(): String {
        val version = hostVersion.ifBlank { "unknown" }
        val lines = entries.joinToString("\n") { entry ->
            val mark = if (entry.isHealthy) "OK" else "FAIL"
            val errPart = entry.error?.let { " - $it" }.orEmpty()
            "• [${mark}] ${entry.name}: ${entry.installed}/${entry.total}$errPart"
        }
        return module.res.getString(R.string.hook_status_detail_message, version, lines)
    }
}
