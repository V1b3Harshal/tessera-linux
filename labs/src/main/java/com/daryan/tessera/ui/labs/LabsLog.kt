// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Reading the device's own log, which an app cannot do for itself: `READ_LOGS` has been
 * signature|privileged since Android 4.1, and the shell this app already holds is the way in.
 *
 * A capture polls `logcat -d` rather than holding a `logcat` process open: the shell here is a
 * request/answer backend, and the last few thousand lines are enough to see what a misbehaving app
 * is doing while it does it. Every poll is also appended to a file, so the part that scrolled off
 * the ring is still on disk afterwards.
 */
object LabLog {
    private const val MAX_LINES = 3000
    private const val POLL_MS = 1_500L
    private const val DIRECTORY = "logcat"
    private const val MARK = "#tessera-logcat"

    data class Line(
        val at: Long,
        val level: Char,
        val pid: Int,
        val tag: String,
        val message: String,
        val crash: Boolean = false,
        val id: Long = 0,
        /** The logcat timestamp as printed, which is when the line was written. */
        val stamp: String = "",
        val raw: String = "",
    )

    sealed interface Scope {
        val label: String
        data class App(val packageName: String, override val label: String, val uid: Int) : Scope
        data object Device : Scope {
            override val label = "device"
        }
    }

    data class Session(val file: File, val scope: String, val startedAt: Long, val bytes: Long)

    data class State(
        val running: Boolean = false,
        val scopeLabel: String = "",
        val lines: List<Line> = emptyList(),
        val bytes: Long = 0L,
        val file: File? = null,
        val stoppedBy: String? = null,
    )

    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var outFile: File? = null
    private var written = 0L
    private var lastRaw = ""
    private var lastId = 0L
    private var startedAt = 0L

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun isRunning(): Boolean = job != null

    fun start(context: Context, su: String?, scope: Scope): Boolean {
        if (job != null) return false
        val dir = directory(context)
        runCatching { dir.mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "$stamp-${scope.label}.log")
        val started = System.currentTimeMillis()
        if (!runCatching { file.writeText("$MARK scope=${scope.label} started=$started\n") }.isSuccess) return false

        outFile = file
        startedAt = started
        written = 0
        lastRaw = ""
        lastId = 0
        _state.value = State(running = true, scopeLabel = scope.label, file = file)

        job = work.launch {
            while (isActive) {
                val command = buildString {
                    append("logcat -d -v threadtime -t 1500")
                    if (scope is Scope.App) append(" --uid=${scope.uid}")
                }
                val output = runCatching { Lab.exec(context, su, command, timeoutMs = 20_000)?.out }.getOrNull()
                if (output != null) ingest(output, file)
                delay(POLL_MS)
            }
        }
        return true
    }

    private fun ingest(output: String, file: File) {
        val fresh = output.lineSequence().filter { it.isNotBlank() }.toList()
        val start = fresh.indexOfFirst { it == lastRaw }
        val added = if (lastRaw.isEmpty()) fresh else if (start >= 0) fresh.drop(start + 1) else fresh
        if (added.isEmpty()) return
        lastRaw = fresh.lastOrNull() ?: lastRaw

        val lines = ArrayList<Line>(added.size)
        added.forEach { raw ->
            lines += parse(raw).copy(id = ++lastId)
        }
        written += added.sumOf { it.length + 1L }
        runCatching { file.appendText(added.joinToString("\n", postfix = "\n")) }
        val ring = (_state.value.lines + lines).takeLast(MAX_LINES)
        _state.value = _state.value.copy(lines = ring, bytes = written)
    }

    fun stop(reason: String? = null) {
        val stopped = job ?: return
        job = null
        stopped.cancel()
        _state.value = _state.value.copy(running = false, stoppedBy = reason)
    }

    fun clearStopReason() {
        _state.value = _state.value.copy(stoppedBy = null)
    }

    fun parse(raw: String): Line {
        val match = LINE.matchEntire(raw)
            ?: return Line(System.currentTimeMillis(), 'I', 0, "", raw, crash = isCrash(raw), raw = raw)
        return Line(
            at = System.currentTimeMillis(),
            stamp = "${match.groupValues[1]} ${match.groupValues[2]}",
            level = match.groupValues[5].firstOrNull() ?: 'I',
            pid = match.groupValues[3].toIntOrNull() ?: 0,
            tag = match.groupValues[6].trim(),
            message = match.groupValues[7],
            crash = isCrash(match.groupValues[7]),
            raw = raw,
        )
    }

    private val LINE = Regex(
        "^(\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+(\\d+)\\s+(\\d+)\\s+" +
            "([VDIWEFAS])\\s+(.*?):\\s?(.*)$",
    )

    private val CRASH_MARKERS = listOf(
        "FATAL EXCEPTION", "Fatal signal", "ANR in ", "beginning of crash", "signal 6", "signal 11",
    )

    fun isCrash(message: String): Boolean = CRASH_MARKERS.any { message.contains(it) }

    fun directory(context: Context): File =
        File(context.applicationContext.getExternalFilesDir(null) ?: context.filesDir, DIRECTORY)

    fun sessions(context: Context): List<Session> {
        val files = runCatching { directory(context).listFiles() }.getOrNull() ?: return emptyList()
        return files.filter { it.isFile && it.name.endsWith(".log") }
            .sortedByDescending { it.name }
            .map { file ->
                val head = runCatching { file.bufferedReader().use { it.readLine() } }.getOrNull()
                Session(
                    file = file,
                    scope = head?.substringAfter("scope=", "")?.substringBefore(' ').orEmpty().ifEmpty { "device" },
                    startedAt = head?.substringAfter("started=", "")?.substringBefore(' ')?.toLongOrNull()
                        ?: file.lastModified(),
                    bytes = file.length(),
                )
            }
    }

    fun delete(session: Session): Boolean {
        if (isRunning() && session.file == outFile) return false
        return runCatching { session.file.delete() }.getOrDefault(false)
    }

    fun read(session: Session, limit: Int = MAX_LINES): List<Line> {
        val lines = mutableListOf<Line>()
        runCatching {
            session.file.bufferedReader().use { reader ->
                var first = true
                var id = 0L
                reader.forEachLine { raw ->
                    if (first) {
                        first = false
                        if (raw.startsWith(MARK)) return@forEachLine
                    }
                    lines += parse(raw).copy(id = ++id)
                    if (lines.size > limit) lines.removeAt(0)
                }
            }
        }
        return lines
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "${bytes / 1024} kB"
        else -> "$bytes B"
    }
}
