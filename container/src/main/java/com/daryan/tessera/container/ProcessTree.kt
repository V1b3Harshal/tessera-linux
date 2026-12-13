// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import java.io.File

/**
 * Killing a session means killing everything under it. PRoot is a ptrace tracer: SIGKILL on it
 * doesn't take its tracees along, they're orphaned and keep running (holding locks, like a
 * Firefox profile). So collect the whole tree from /proc first, then kill every process in it.
 */
object ProcessTree {
    private const val SIGTERM = 15
    private const val SIGKILL = 9

    private val SERVE = "serve".toByteArray()
    private val SERVICE = "--service".toByteArray()
    private val DISPLAY_MARKER = "$SESSION_ENV=${DisplayServer.SESSION}".toByteArray()

    /** [root] and every process descended from it, deepest first. */
    fun descendants(root: Int, proc: File = File("/proc")): List<Int> = descendants(root, parentMap(proc))

    private fun descendants(root: Int, parents: Map<Int, Int>): List<Int> {
        val children = parents.entries.groupBy({ it.value }, { it.key })
        val out = mutableListOf<Int>()
        fun walk(pid: Int) {
            children[pid].orEmpty().forEach(::walk)
            out += pid
        }
        walk(root)
        return out
    }

    fun killTree(root: Int) {
        if (root <= 0) return
        val proc = File("/proc")
        val parents = parentMap(proc)
        val spared = serviceTrees(parents, proc)
        descendants(root, parents).forEach {
            if (it !in spared) android.os.Process.sendSignal(it, SIGKILL)
        }
    }

    /** Asks the tree to end first, so a program can flush and clean up. See [SessionManager]. */
    fun terminateTree(root: Int) {
        if (root <= 0) return
        val proc = File("/proc")
        val parents = parentMap(proc)
        val spared = serviceTrees(parents, proc)
        descendants(root, parents).forEach {
            if (it !in spared) android.os.Process.sendSignal(it, SIGTERM)
        }
    }

    /**
     * Processes of this app left over from an earlier run: anything with our uid that isn't us
     * or one of our children. Sessions don't survive the process that started them, so these
     * are orphans by definition. Background services do survive (see [serviceTrees]): chroot
     * runs guest users as our uid, so a harness's server is ours too.
     */
    fun leftovers(selfPid: Int, uid: Int, proc: File = File("/proc")): List<Int> {
        val parents = parentMap(proc)
        val ours = descendantsOf(selfPid, parents)
        val services = serviceTrees(parents, proc)
        return parents.keys.filter { pid ->
            pid !in ours && pid != selfPid && pid !in services && ownerUid(File(proc, "$pid")) == uid
        }
    }

    fun killLeftovers(selfPid: Int, uid: Int) = leftovers(selfPid, uid).forEach { android.os.Process.sendSignal(it, SIGKILL) }

    /**
     * Processes started for session [sessionId], found by the [SESSION_ENV] they inherit, so
     * daemons that detached from the session's tree are found too.
     */
    fun inSession(sessionId: String, proc: File = File("/proc")): List<Int> {
        val marker = "$SESSION_ENV=$sessionId".toByteArray()
        // A harness's server outlives the session that started it; killing it here would break
        // every other terminal connected to it and leave its port record behind.
        val services = serviceTrees(parentMap(proc), proc)
        return proc.listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val env = runCatching { File(dir, "environ").readBytes() }.getOrNull() ?: return@mapNotNull null
            dir.name.toInt().takeIf {
                it !in services && env.split(0).any { entry -> entry.contentEquals(marker) }
            }
        }
    }

    fun killSession(sessionId: String) = inSession(sessionId).forEach { android.os.Process.sendSignal(it, SIGKILL) }

    /**
     * As [killSession], through root, for chroot mode: its sessions run under su's SELinux
     * domain, which hides them from the app's own view of /proc, so they were never found and
     * their daemons (D-Bus, PulseAudio, gvfs) piled up. [sessionId] null: every session's, for
     * what an earlier run of the app left behind. Blocks; call off the main thread.
     */
    fun killSessionAsRoot(su: String, sessionId: String?) = signalSessionAsRoot(su, sessionId, SIGKILL)

    /** Asks a chroot session's processes to end, before [killSessionAsRoot] takes them down. */
    fun terminateSessionAsRoot(su: String, sessionId: String?) = signalSessionAsRoot(su, sessionId, SIGTERM)

    private fun signalSessionAsRoot(su: String, sessionId: String?, signal: Int) {
        runCatching {
            val p = ProcessBuilder(su, "-c", rootKillScript(sessionId, signal)).redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor()
        }
    }

    /** The shell for [killSessionAsRoot]: every process whose environment has the session's marker. */
    internal fun rootKillScript(sessionId: String?, signal: Int = SIGKILL): String {
        // The id ends up inside a single-quoted grep pattern; only ids Tessera generates.
        if (sessionId != null) require(sessionId.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "invalid session id" }
        val marker = if (sessionId == null) "^$SESSION_ENV=" else "^$SESSION_ENV=$sessionId${'$'}"
        // Display servers are not a session: they outlive the shell that started them, and the
        // startup sweep must leave them up so Sessions can still open them (bug report, BUG-4).
        val skip = if (sessionId == null) " && ! grep -qz '^$SESSION_ENV=${DisplayServer.SESSION}'" else ""
        // A harness's managed server (`opencode serve --service`) and the MCP servers under it
        // outlive the terminal that launched them. Killing the server leaves its port record
        // behind, and the next launch then fails with "port already in use" (the bug this
        // fixes). Walk up the parents so the server's children are spared too.
        val service = "svc() { q=${'$'}1; n=0; " +
            "while [ \"${'$'}q\" -gt 1 ] && [ \"${'$'}n\" -lt 30 ]; do " +
            "if cat /proc/${'$'}q/cmdline 2>/dev/null | grep -qz -e '^serve${'$'}' && " +
            "cat /proc/${'$'}q/cmdline 2>/dev/null | grep -qz -e '^--service${'$'}'; then return 0; fi; " +
            "q=${'$'}(sed -n 's/^PPid:[[:space:]]*//p' /proc/${'$'}q/status 2>/dev/null); " +
            "[ -n \"${'$'}q\" ] || return 1; n=${'$'}((n+1)); done; return 1; }; "
        // Through cat: toybox tr reading the environ of a process that has just exited (likely,
        // while killing) never returns, and kept a core busy long after the app was gone.
        // grep -z reads its NUL-separated entries itself: some phones have no tr at all (#5).
        return service +
            "for e in /proc/[0-9]*/environ; do p=${'$'}{e%/environ}; p=${'$'}{p#/proc/}; " +
            "cat ${'$'}e 2>/dev/null | grep -qz '$marker'$skip && ! svc ${'$'}p && " +
            "kill -$signal ${'$'}p 2>/dev/null; done; true"
    }

    /**
     * A harness's own background server, such as `opencode serve --service`: the terminal that
     * started it is only a client, and the server is meant to outlive it.
     */
    internal fun isHarnessService(pid: Int, proc: File = File("/proc")): Boolean {
        val cmdline = runCatching { File(proc, "$pid/cmdline").readBytes() }.getOrNull() ?: return false
        val args = cmdline.split(0)
        return args.any { it.contentEquals(SERVE) } && args.any { it.contentEquals(SERVICE) }
    }

    /**
     * Background services and everything they started: a harness's server with its MCP servers,
     * and display servers in backends that run them as our uid (chroot runs them as root, so
     * there they never match [leftovers] anyway).
     */
    private fun serviceTrees(parents: Map<Int, Int>, proc: File): Set<Int> {
        val roots = parents.keys.filter { pid ->
            isHarnessService(pid, proc) || File(proc, "$pid/environ").let { env ->
                runCatching { env.readBytes() }.getOrNull()
                    ?.split(0)
                    ?.any { it.contentEquals(DISPLAY_MARKER) } == true
            }
        }
        if (roots.isEmpty()) return emptySet()
        val children = parents.entries.groupBy({ it.value }, { it.key })
        val out = mutableSetOf<Int>()
        fun walk(pid: Int) {
            if (out.add(pid)) children[pid].orEmpty().forEach(::walk)
        }
        roots.forEach(::walk)
        return out
    }

    private fun ByteArray.split(sep: Byte): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var start = 0
        for (i in indices) if (this[i] == sep) { out += copyOfRange(start, i); start = i + 1 }
        if (start < size) out += copyOfRange(start, size)
        return out
    }

    private fun descendantsOf(root: Int, parents: Map<Int, Int>): Set<Int> {
        val children = parents.entries.groupBy({ it.value }, { it.key })
        val out = mutableSetOf<Int>()
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            if (out.add(pid)) queue += children[pid].orEmpty()
        }
        return out
    }

    /** pid -> ppid for every process we can see. */
    internal fun parentMap(proc: File): Map<Int, Int> =
        proc.listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val pid = dir.name.toInt()
            parentOf(dir)?.let { pid to it }
        }.toMap()

    /** ppid from /proc/<pid>/stat; the command name may contain spaces, so parse after its ")". */
    internal fun parentOf(dir: File): Int? = runCatching {
        val stat = File(dir, "stat").readText()
        stat.substring(stat.lastIndexOf(')') + 2).split(' ')[1].toInt()
    }.getOrNull()

    private fun ownerUid(dir: File): Int? = runCatching {
        File(dir, "status").readLines().first { it.startsWith("Uid:") }.split(Regex("\\s+"))[1].toInt()
    }.getOrNull()
}
