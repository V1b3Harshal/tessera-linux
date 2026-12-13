// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.util.Properties

/** What the user has decided about one destructive tool. */
enum class ToolAccess {
    /** Ask every time, unless the tool was allowed for this session. */
    ASK,
    ALLOW,
    DENY;

    companion object {
        fun from(raw: String?): ToolAccess =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ASK
    }
}

/** The answer to one approval prompt. */
enum class ApprovalDecision { ONCE, SESSION, ALWAYS, DENY }

/** A destructive call waiting on the user, and the deferred the bridge is blocked on. */
class ApprovalRequest(
    val id: Long,
    val tool: String,
    val title: String,
    val description: String,
    val arguments: String,
    val sessionId: String?,
) {
    val answer = CompletableDeferred<ApprovalDecision>()
}

/**
 * The user's policy for tools that change the phone. Read-only tools never ask.
 *
 * Three layers, narrowest first: a session grant (gone when the app process is), a per-tool
 * decision, and "allow every destructive tool". Denying one tool beats "allow all", so a person
 * can leave the broad switch on and still block the one thing they do not want touched.
 */
class AgentPermissions(private val file: File) {
    private val lock = Any()
    private val session = linkedSetOf<String>()

    init {
        // The old "allow every destructive tool" flag is now written per tool; drop the leftover.
        if (read().containsKey(KEY_ALLOW_ALL)) update { it.remove(KEY_ALLOW_ALL) }
    }

    fun access(tool: String): ToolAccess = ToolAccess.from(read().getProperty("$TOOL_PREFIX$tool"))

    fun setAccess(tool: String, access: ToolAccess) =
        update { it.setProperty("$TOOL_PREFIX$tool", access.name.lowercase()) }

    /** The same answer for every destructive tool, written out so each row shows it. */
    fun setAll(tools: Collection<String>, access: ToolAccess) = update { properties ->
        tools.forEach { properties.setProperty("$TOOL_PREFIX$it", access.name.lowercase()) }
    }

    fun grantSession(tool: String) {
        synchronized(lock) { session.add(tool) }
    }

    fun isGrantedForSession(tool: String): Boolean = synchronized(lock) { tool in session }

    fun clearSessionGrant(tool: String) {
        synchronized(lock) { session.remove(tool) }
    }

    fun sessionGrants(): Set<String> = synchronized(lock) { session.toSet() }

    fun clearSession() {
        synchronized(lock) { session.clear() }
    }

    /** Forgets every per-tool answer and every session grant. */
    fun reset() {
        update { it.clear() }
        clearSession()
    }

    private fun read(): Properties = Properties().also { properties ->
        runCatching { if (file.exists()) file.inputStream().use(properties::load) }
    }

    private fun update(change: (Properties) -> Unit) {
        synchronized(lock) {
            val properties = read()
            change(properties)
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.outputStream().use { properties.store(it, null) }
                if (!tmp.renameTo(file)) file.outputStream().use { properties.store(it, null) }
            }
        }
    }

    private companion object {
        const val KEY_ALLOW_ALL = "allowAll"
        const val TOOL_PREFIX = "tool."
    }
}
