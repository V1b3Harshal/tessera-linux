// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.core.Permissions
import com.daryan.tessera.core.shellQuote

/**
 * What Tessera knows about itself, written where something inside the container can read it.
 *
 * A container cannot see Android's log, `/system`, or the app's own data directory, so an app that
 * dies at startup leaves its only trace in logcat, out of reach of the user and of anything they
 * ask for help. This directory is bound into the Claude Code shortcut at `~/.tessera`, and the
 * same material goes into [report] for pasting into any assistant outside the app.
 *
 * It holds the user's file paths and the names of their apps, so it is written only while
 * [enabled], and never leaves the phone on its own.
 */
class Diagnostics(
    /** Bound into the container read-only by whoever is granted it (the Claude Code shortcut). */
    val dir: File,
    /** Checked on every write, so turning diagnostics off in Setup takes effect at once. */
    private val enabled: () -> Boolean = { true },
) {
    val contextFile: File get() = File(dir, CONTEXT_NAME)
    private val sessionsDir get() = File(dir, "sessions")
    private val failuresDir get() = File(dir, "failures")
    /** Keeps two failures in the same second apart, and in order. */
    private val failureSeq = java.util.concurrent.atomic.AtomicInteger()
    private val lastBeat = ConcurrentHashMap<String, Long>()

    /** App output may contain private data, so logcat follows the diagnostics switch too. */
    fun appOutputLogging(): Boolean = runCatching { enabled() }.getOrDefault(false)

    /** Records recent output as a cheap liveness signal, at most once per session every five seconds. */
    fun beat(sessionId: String, appId: String, output: String) {
        runCatching {
            if (!appOutputLogging()) return
            val now = System.currentTimeMillis()
            val id = sanitized(sessionId)
            var write = false
            lastBeat.compute(id) { _, previous ->
                if (previous == null || now - previous >= BEAT_INTERVAL_MS) {
                    write = true
                    now
                } else previous
            }
            if (!write) return
            background {
                runCatching {
                    if (!enabled()) return@runCatching
                    sessionsDir.mkdirs()
                    File(sessionsDir, "$id.beat").writeText("$appId\n$now\n${output.takeLast(BEAT_OUTPUT_CHARS)}")
                }
            }
        }
    }

    /** Epoch milliseconds from a session's latest heartbeat, or null for absent/malformed data. */
    fun heartbeat(sessionId: String): Long? = runCatching {
        File(sessionsDir, "${sanitized(sessionId)}.beat").useLines { lines -> lines.drop(1).firstOrNull()?.toLongOrNull() }
    }.getOrNull()

    /** Session ids whose latest heartbeat predates [now] by more than [afterMs]. */
    fun hungSessions(now: Long, afterMs: Long): List<String> = runCatching {
        sessionsDir.listFiles { file -> file.isFile && file.name.endsWith(".beat") }.orEmpty()
            .mapNotNull { file ->
                val id = file.name.removeSuffix(".beat")
                id.takeIf { heartbeat(id)?.let { stamp -> now - stamp > afterMs } == true }
            }
            .sorted()
    }.getOrDefault(emptyList())

    private fun sanitized(id: String): String = id.map {
        if (it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_.-") it else '_'
    }.joinToString("")

    /** Copies the architecture notes out of the APK, so the container side has them too. */
    fun install(context: Context) = runCatching {
        dir.mkdirs()
        context.assets.open("claude/$CONTEXT_NAME").use { input ->
            contextFile.outputStream().use { input.copyTo(it) }
        }
    }

    /**
     * Records how a session ended. Keeps the last [KEEP_SESSIONS] and drops the rest: these are
     * for the failure in front of the user, not a history.
     */
    fun recordSession(app: PermissionManifest, session: Session, engine: String, exitCode: Int?, output: String) {
        background {
            runCatching {
                if (!enabled()) return@runCatching
                sessionsDir.mkdirs()
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                // Session id too: the same app failing twice in a second must not overwrite itself.
                File(sessionsDir, "$stamp-${session.id}-${app.id}.log").writeText(
                    buildString {
                        appendLine("app: ${app.name} (${app.id})")
                        appendLine("command: ${app.exec.joinToString(" ") { shellQuote(it) }}")
                        appendLine("engine: $engine")
                        appendLine("windowed: ${app.gui}, display: ${session.display}, gpu: ${session.gpu}")
                        if (session.gpu && session.gpuFixes.isNotEmpty()) {
                            appendLine("graphics fixes: ${session.gpuFixes.joinToString { it.name }}")
                        }
                        appendLine("permissions: ${describe(app.permissions)}")
                        appendLine("exit code: ${exitCode ?: "still running"}")
                        appendLine()
                        appendLine("--- output ---")
                        append(bounded(output).ifBlank { "(the app printed nothing)" })
                    },
                )
                val old = sessionsDir.listFiles()?.sortedBy { it.name }.orEmpty().dropLast(KEEP_SESSIONS)
                old.forEach { it.delete() }
            }
        }
    }

    /**
     * Records anything else that went wrong: an install, a catalog, a crash. Every failure the
     * user sees should land here or in [recordSession], or a report can't explain it.
     */
    fun recordFailure(what: String, message: String, output: String = "") {
        background {
            runCatching {
                if (!enabled()) return@runCatching
                failuresDir.mkdirs()
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val slug = what.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40)
                File(failuresDir, "$stamp-${"%04d".format(failureSeq.incrementAndGet())}-$slug.log").writeText(
                    buildString {
                        appendLine("what: $what")
                        appendLine("error: $message")
                        if (output.isNotBlank()) {
                            appendLine()
                            appendLine("--- output ---")
                            append(bounded(output.trim()))
                        }
                    },
                )
                failuresDir.listFiles()?.sortedBy { it.name }.orEmpty().dropLast(KEEP_SESSIONS).forEach { it.delete() }
            }
        }
    }

    /** Records [error] before the app dies of it, then lets [previous] handle it as before. */
    fun catchCrashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            recordFailure("Tessera crashed (thread ${thread.name})", error.toString(), error.stackTraceToString())
            previous?.uncaughtException(thread, error)
        }
    }

    /** The structured snapshot `tessera.state` returns, and the setup page shows. */
    val stateFile: File get() = File(dir, STATE_JSON)

    /** The phone's setup, for whoever reads it next; off means not written at all. */
    fun writeState(state: String): Result<Unit> = write {
        if (!enabled()) error("Diagnostics are off in Setup")
        dir.mkdirs()
        File(dir, STATE_MD).writeText(state)
    }

    /**
     * Writes the structured snapshot. Returns the precise reason instead of silently leaving an
     * old or missing file, so Setup can show what failed.
     */
    fun writeSnapshot(json: String): Result<Unit> = write {
        if (!enabled()) error("Diagnostics are off in Setup")
        dir.mkdirs()
        stateFile.writeText(json)
    }

    /**
     * Unit tests and worker threads have no looper; treating that as "not main" keeps every
     * write synchronous there, which is what a caller reading the file back expects.
     */
    fun isMainThread(): Boolean = runCatching {
        android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
    }.getOrDefault(false)

    /** Runs [block] off the main thread: inline when already there, queued when on the UI thread. */
    private fun background(block: () -> Unit) {
        if (isMainThread()) executor.execute { runCatching(block) } else runCatching(block)
    }

    private fun write(block: () -> Unit): Result<Unit> {
        if (!isMainThread()) return runCatching(block)
        executor.execute { runCatching(block) }
        return Result.success(Unit)
    }

    fun clear() = runCatching { dir.deleteRecursively() }

    /**
     * Everything an assistant outside the app would need, as one block of Markdown to paste: what
     * Tessera is, how this phone is set up, and what failed and ended recently. Never longer
     * than [MAX_REPORT], so it fits a GitHub issue; the oldest logs give way first.
     */
    fun report(state: String): String {
        val head = buildString {
            appendLine("# Tessera diagnostics")
            appendLine()
            appendLine(
                "I am using Tessera, an Android app that runs Debian desktop apps on a phone, and " +
                    "something is not working. Below is how Tessera works, how my phone is set up, " +
                    "and what failed or ended most recently. Please work out what failed and tell " +
                    "me what to change. Say so plainly if the logs do not show the cause.",
            )
            appendLine()
            appendLine("---")
            appendLine()
            appendLine(state.take(MAX_STATE))
            appendLine()
        }
        // The architecture notes are the same ones the in-container assistant reads.
        val notes = "\n---\n\n" + runCatching { contextFile.readText() }.getOrDefault("(architecture notes unavailable)") + "\n"

        // Failures and sessions on one timeline (file names start with the time); newest first
        // while there is room, then shown oldest first.
        val recent = (newest(failuresDir, REPORT_FAILURES) + newest(sessionsDir, REPORT_SESSIONS))
            .sortedByDescending { it.name }
        var room = MAX_REPORT - head.length - notes.length - 200
        val shown = mutableListOf<String>()
        for (f in recent) {
            val block = "\n### ${f.name}\n\n```\n${shorten(runCatching { f.readText() }.getOrDefault("").trim())}\n```\n"
            if (block.length > room) break
            shown += block
            room -= block.length
        }
        val logs = buildString {
            if (shown.isEmpty()) {
                appendLine("## Recent failures and sessions")
                appendLine()
                appendLine("None recorded yet. Reproduce the problem with diagnostics on, then copy this again.")
            } else {
                appendLine("## Recent failures and sessions, oldest first")
                shown.asReversed().forEach { append(it) }
                if (shown.size < recent.size) appendLine("\n(${recent.size - shown.size} older logs left out to keep this short.)")
            }
        }
        return head + logs + notes
    }

    /**
     * A log cut to [MAX_LOG_IN_REPORT]: its start (what ran, how it ended) and its end (the
     * error, usually), without the middle.
     */
    private fun shorten(log: String): String {
        if (log.length <= MAX_LOG_IN_REPORT) return log
        val head = log.take(MAX_LOG_IN_REPORT / 4)
        val tail = log.takeLast(MAX_LOG_IN_REPORT - head.length)
        return "$head\n[... ${log.length - head.length - tail.length} characters left out ...]\n$tail"
    }

    private fun newest(dir: File, n: Int) = dir.listFiles()?.sortedBy { it.name }?.takeLast(n).orEmpty()

    private fun bounded(output: String): String {
        if (output.length <= MAX_LOG_CHARS) return output
        return "[output truncated to last $MAX_LOG_CHARS characters]\n${output.takeLast(MAX_LOG_CHARS)}"
    }

    private companion object {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "tessera-diagnostics").apply { isDaemon = true }
        }
        const val CONTEXT_NAME = "TESSERA.md"
        const val STATE_JSON = "state.json"
        const val STATE_MD = "state.md"
        const val KEEP_SESSIONS = 20
        const val REPORT_SESSIONS = 3
        const val REPORT_FAILURES = 5
        const val MAX_LOG_IN_REPORT = 6 * 1024
        const val MAX_LOG_CHARS = 64 * 1024
        const val BEAT_INTERVAL_MS = 5_000L
        const val BEAT_OUTPUT_CHARS = 2_048
        /** A GitHub issue takes 65,536 characters; leave the reporter room to write. */
        const val MAX_REPORT = 60_000
        /** The phone's setup lists every launcher app; a few hundred of them mustn't crowd out the logs. */
        const val MAX_STATE = 16 * 1024

        fun describe(p: Permissions) = buildList {
            if (p.network) add("network")
            if (p.display) add("display")
            if (p.audio) add("audio")
            if (p.microphone) add("microphone")
            if (p.root) add("root")
            if (p.adb) add("adb")
            if (p.devices.isNotEmpty()) add("devices=${p.devices.joinToString(",")}")
            p.filesystem.forEach { add("${it.path}->${it.mountAt}${if (it.readOnly) ":ro" else ""}") }
        }.joinToString(", ").ifEmpty { "none" }
    }
}
