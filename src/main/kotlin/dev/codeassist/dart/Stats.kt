package dev.codeassist.dart

import dev.ide.plugin.PluginRegistration
import java.io.File

/**
 * The plugin's numbers for CodeAssist's opt-in performance report (`PluginRegistration.metrics`, CodeAssist SPI
 * 3.11.0): how long Flutter compiles and reloads take and how much memory the compiler uses. Only metric names,
 * numbers and a few fixed words as tags ever go in; CodeAssist sends them only for users who agreed to share
 * performance data.
 *
 * A CodeAssist older than 3.11.0 has no `metrics`: [from] finds that out once, inside `runCatching` (reading a
 * member the host does not have throws a `LinkageError`), and everything then records nothing.
 *
 * Only the IDE's own process reports: a Run that CodeAssist executes in its separate build process records into
 * that process's metrics, which nothing sends, so `use=run` numbers arrive only for Runs in the IDE's process.
 */
internal fun interface Stats {
    fun record(metric: String, value: Long, tags: Map<String, String>)

    companion object {
        val NONE = Stats { _, _, _ -> }

        /** Where the plugin records; [NONE] until [DartPlugin.register] connects it. */
        @Volatile var current: Stats = NONE

        fun record(metric: String, value: Long, vararg tags: Pair<String, String>) {
            runCatching { current.record(metric, value, tags.toMap()) }
        }

        /** The host's metrics when it has them. The lambda is only created, and its class only loaded, if it does. */
        fun from(reg: PluginRegistration): Stats = runCatching {
            val metrics = reg.metrics
            Stats { metric, value, tags -> runCatching { metrics.record(metric, value, tags) } }
        }.getOrDefault(NONE)
    }
}

/** Reads of this device's and a child process's memory, from `/proc` (absent off Linux: every answer is null). */
internal object Proc {
    /** Process [pid]'s peak resident memory in MB (`VmHWM`), while it is still running. */
    fun peakRssMb(pid: Long?): Long? {
        if (pid == null || pid <= 0) return null
        return statusKb(File("/proc/$pid/status"), "VmHWM:")?.let { it / 1024 }
    }

    /**
     * The id of this process's child whose command line contains [marker], or null. Android's `Process` has no
     * `pid()`, so it is found through `/proc`: only this app's own processes, readable without any hidden API.
     */
    fun childPid(marker: String): Long? {
        val self = runCatching { File("/proc/self/stat").readText().substringBefore(' ').toLong() }.getOrNull() ?: return null
        val dirs = File("/proc").listFiles { f -> f.name.all(Char::isDigit) } ?: return null
        return dirs.mapNotNull { d ->
            runCatching {
                // `pid (comm) state ppid ...`: comm may hold spaces and parentheses, so read after the last `)`.
                val ppid = File(d, "stat").readText().substringAfterLast(')').trim().split(' ')[1].toLong()
                if (ppid == self && marker in File(d, "cmdline").readText()) d.name.toLong() else null
            }.getOrNull()
        }.maxOrNull()
    }

    /** The device's total memory in MB, or null when unknown. */
    val totalRamMb: Long? by lazy { statusKb(File("/proc/meminfo"), "MemTotal:")?.let { it / 1024 } }

    /** A phone with less than 3 GB: background work that could cost the IDE its memory is skipped there. */
    val lowRam: Boolean get() = totalRamMb?.let { it < 3_072 } ?: false

    private fun statusKb(file: File, key: String): Long? = runCatching {
        file.useLines { lines ->
            lines.firstOrNull { it.startsWith(key) }?.removePrefix(key)?.trim()?.substringBefore(' ')?.toLongOrNull()
        }
    }.getOrNull()
}
