// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.files

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** An executable on the guest's PATH, offered as a launcher shortcut. */
data class Program(
    val name: String,
    val path: String,
) {
    /** The command a shortcut runs: the path, quoted for bash. */
    val command: String get() = shellQuote(path)
}

/** [value] as one bash word, so paths with spaces or quotes survive. */
fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

/**
 * Lists every executable the guest can run. It reads the PATH of a login and an interactive
 * shell, so a tool installed by curl, npm, bun, brew, pnpm or anything else is found without
 * Tessera knowing the installer by name. Lines are name and path, tab-separated. Tests are bash
 * builtins: a stat per file took tens of seconds in a chroot.
 */
internal val PROGRAM_SCAN = """
    dirs=$(bash -lc 'printf "%s\n" "${'$'}PATH"' 2>/dev/null)
    extra=$(bash -ic 'printf "%s\n" "${'$'}PATH"' 2>/dev/null | grep -m1 '^/')
    [ -n "${'$'}extra" ] && dirs="${'$'}dirs:${'$'}extra"
    printf '%s\n' "${'$'}dirs" | tr ':' '\n' | awk '!seen[${'$'}0]++' | while IFS= read -r d; do
      [ -d "${'$'}d" ] || continue
      for f in "${'$'}d"/*; do
        [ -f "${'$'}f" ] && [ -x "${'$'}f" ] || continue
        p=$(readlink -f "${'$'}f" 2>/dev/null || printf '%s' "${'$'}f")
        printf '%s\t%s\n' "${'$'}{f##*/}" "${'$'}p"
      done
    done
""".trimIndent()

/**
 * Drops Tessera's own bridge and an agent's helper binaries from what Setup offers as tiles:
 * neither is an app the user starts. Both stay runnable from a terminal.
 */
internal fun offerable(programs: List<Program>): List<Program> =
    programs.filterNot { it.path.startsWith("/run/tessera/") || it.path == "/usr/local/bin/tessera-mcp" }
        .filterNot { com.daryan.tessera.Shortcut.isAdvancedProgram(it.name) }

/**
 * Remembers which paths were on PATH, so programs an install added can be offered once. The
 * first scan is a baseline: a fresh container has a thousand executables, and offering them all
 * would be noise.
 */class ProgramStore(private val file: File) {
    /** Whether a baseline was taken, so [fresh] can tell installs from the system's own tools. */
    fun hasSnapshot(): Boolean = file.isFile

    private fun known(): Set<String> = runCatching {
        val array = JSONObject(file.readText()).optJSONArray("paths") ?: return@runCatching emptySet()
        (0 until array.length()).mapTo(mutableSetOf()) { array.getString(it) }
    }.getOrDefault(emptySet())

    /** Programs not seen before; the snapshot is updated either way. */
    fun fresh(programs: List<Program>): List<Program> {
        val visible = offerable(programs)
        val before = known()
        val baseline = before.isEmpty()
        save(visible)
        return if (baseline) emptyList() else visible.filter { it.path !in before }
    }

    fun save(programs: List<Program>) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(JSONObject().put("paths", JSONArray(programs.map { it.path })).toString())
        }
    }
}
