// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.daryan.tessera.core.shellQuote

/**
 * Finds the loopback ports a running session is listening on, so a harness's web UI can be
 * opened without hardcoding its port. Ports are random per run (`opencode serve --port 0`,
 * Hermes's gateway), and the app and its guest share the phone's network namespace.
 */
object WebPorts {
    /**
     * Listening ports of [sessionId]'s processes, plus [rootPid]'s tree when given.
     *
     * Chroot sessions run under su's SELinux domain, where the app cannot see their /proc
     * entries; pass [su] and the search runs as root. PRoot sessions are the app's own children.
     */
    suspend fun forSession(sessionId: String, rootPid: Int? = null, su: String? = null): List<Int> =
        withContext(Dispatchers.IO) {
            if (su != null) {
                val asRoot = runCatching { rootPorts(su, sessionId) }.getOrDefault(emptyList())
                if (asRoot.isNotEmpty()) return@withContext asRoot
            }
            ownPorts(sessionId, rootPid)
        }

    /** su when [backend]'s sessions run outside the app's /proc view, else null. */
    fun suFor(backend: String): String? =
        if (backend == "PRoot") null else HostProbe.SU_PATHS.firstOrNull { File(it).exists() }

    private fun ownPorts(sessionId: String, rootPid: Int?): List<Int> {
        val pids = LinkedHashSet<Int>()
        pids += ProcessTree.inSession(sessionId)
        rootPid?.let { pids += ProcessTree.descendants(it) }
        if (pids.isEmpty()) return emptyList()
        val inodes = pids.flatMapTo(HashSet()) { socketInodes(it) }
        if (inodes.isEmpty()) return emptyList()
        return listeners().filter { it.second in inodes }.map { it.first }.distinct().sorted()
    }

    /** The same search through su, for sessions the app's own /proc view hides. */
    private fun rootPorts(su: String, sessionId: String): List<Int> {
        val script = """
            p0=
            inodes=
            for p in /proc/[0-9]*; do
              [ -r "${'$'}p/environ" ] || continue
              tr '\0' '\n' < "${'$'}p/environ" 2>/dev/null | grep -qxF ${shellQuote("LAUNCHER_SESSION=$sessionId")} || continue
              [ -n "${'$'}p0" ] || p0=${'$'}p
              for f in "${'$'}p"/fd/*; do
                l=${'$'}(readlink "${'$'}f" 2>/dev/null) || continue
                case "${'$'}l" in
                  socket:\[*\]) i=${'$'}{l#socket:[}; inodes="${'$'}inodes ${'$'}{i%]}" ;;
                esac
              done
            done
            [ -n "${'$'}p0" ] || exit 0
            for t in "${'$'}p0/net/tcp" "${'$'}p0/net/tcp6"; do
              [ -r "${'$'}t" ] || continue
              awk 'NR>1 && ${'$'}4=="0A" {print ${'$'}10, ${'$'}2}' "${'$'}t"
            done | while read ino addr; do
              for i in ${'$'}inodes; do
                if [ "${'$'}i" = "${'$'}ino" ]; then echo "${'$'}{addr##*:}"; break; fi
              done
            done | sort -u
        """.trimIndent()
        val process = ProcessBuilder(su).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use {
            it.write(script)
            it.write("\n")
        }
        val output = process.inputStream.bufferedReader().readText()
        val code = if (process.waitFor(10, TimeUnit.SECONDS)) process.exitValue() else {
            process.destroy()
            -1
        }
        android.util.Log.d("WebPorts", "su $sessionId exit=$code out=[$output]")
        return output.lineSequence().mapNotNull { it.trim().toIntOrNull(16) }.distinct().sorted().toList()
    }

    /** Socket inodes held by [pid], from /proc/<pid>/fd. */
    private fun socketInodes(pid: Int): List<Long> =
        File("/proc/$pid/fd").listFiles()?.mapNotNull { fd ->
            runCatching { Files.readSymbolicLink(fd.toPath()).toString() }.getOrNull()
                ?.removePrefix("socket:[")?.removeSuffix("]")?.toLongOrNull()
        }.orEmpty()

    /** (port, inode) for every TCP socket in LISTEN state, IPv4 and IPv6. */
    private fun listeners(): List<Pair<Int, Long>> {
        val out = mutableListOf<Pair<Int, Long>>()
        for (name in listOf("tcp", "tcp6")) {
            runCatching { File("/proc/net/$name").readLines() }.getOrDefault(emptyList())
                .drop(1)
                .forEach { line ->
                    val parts = line.trim().split(Regex("\\s+"))
                    if (parts.size < 10 || parts[3] != "0A") return@forEach
                    val port = parts[1].substringAfterLast(':').toIntOrNull(16) ?: return@forEach
                    val inode = parts[9].toLongOrNull() ?: return@forEach
                    out += port to inode
                }
        }
        return out
    }
}
