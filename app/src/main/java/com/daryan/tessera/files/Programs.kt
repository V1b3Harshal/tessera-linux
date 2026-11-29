// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.files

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
