package icu.nullptr.polyglot.util

import icu.nullptr.polyglot.R
import icu.nullptr.polyglot.module
import java.util.concurrent.CopyOnWriteArrayList

object HookStatus {
    data class Entry(
        val name: String,
        val installed: Int,
        val total: Int,
        val error: String? = null,
        val optional: Boolean = false,
    ) {
        val isHealthy: Boolean get() = installed >= total && error == null
        val isFallback: Boolean get() = !isHealthy && optional
        val isFailure: Boolean get() = !isHealthy && !optional
    }

    private val entries = CopyOnWriteArrayList<Entry>()

    @Volatile
    private var hostVersion: String = ""

    fun reset(youtubeVersion: String) {
        hostVersion = youtubeVersion
        entries.clear()
    }

    fun record(
        name: String,
        installed: Int,
        total: Int,
        error: String? = null,
        optional: Boolean = false,
    ) {
        entries.add(
            Entry(
                name = name,
                installed = installed,
                total = total,
                error = error,
                optional = optional,
            ),
        )
    }

    fun hasFailures(): Boolean = entries.any { it.isFailure }

    fun warningSummary(): String {
        val failed = entries.filter { it.isFailure }
        val detail = failed.joinToString(", ") { "${it.name} (${it.installed}/${it.total})" }
        val version = hostVersion.ifBlank { "unknown" }
        return module.res.getString(R.string.hook_status_warning_summary, version, detail)
    }

    fun detailMessage(): String {
        val version = hostVersion.ifBlank { "unknown" }
        val snapshot = entries.toList()
        val lines = snapshot.joinToString("\n") { entry ->
            val mark = when {
                entry.isHealthy -> "OK"
                entry.isFallback -> "FALLBACK"
                else -> "FAIL"
            }
            val fallbackPart = if (entry.isFallback) {
                " (${module.res.getString(R.string.hook_status_fallback_note)})"
            } else {
                ""
            }
            val errPart = entry.error?.let { " - $it" }.orEmpty()
            "• [$mark] ${entry.name}: ${entry.installed}/${entry.total}$fallbackPart$errPart"
        }
        val hasFail = snapshot.any { it.isFailure }
        val hasFallback = snapshot.any { it.isFallback }
        return when {
            hasFail -> module.res.getString(R.string.hook_status_detail_message, version, lines)
            hasFallback -> module.res.getString(R.string.hook_status_detail_fallback_only, version, lines)
            else -> "YouTube $version\n\n$lines"
        }
    }
}
