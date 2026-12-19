// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.container.Privilege

/**
 * Runs a shell script with whichever privileged identity this phone has, turns a non-zero exit
 * into a readable tool failure, and names the identity that actually ran it. Shared by the
 * adaptive UI, macro and app tools; the recipe file keeps its own copy so it stays untouched.
 */
internal class PrivilegedShell(private val bridge: AgentBridge) {
    /** The identity a privileged exec would use right now: `su:uid0`, `shizuku:uid0`, `shizuku:uid2000` or `none`. */
    val identity: String
        get() = when {
            bridge.su != null -> "su:uid0"
            else -> when (Privilege.status(bridge.context, bridge.su).shizuku) {
                Privilege.ShizukuState.Root -> "shizuku:uid0"
                Privilege.ShizukuState.Shell -> "shizuku:uid2000"
                else -> "none"
            }
        }

    suspend fun exec(script: String, timeoutMs: Long = 20_000): Privilege.ExecResult.Exit {
        val result = Privilege.execResult(bridge.context, bridge.su, script, timeoutMs)
        if (result is Privilege.ExecResult.Exit) {
            if (result.code == 0) return result
            throw IllegalStateException(
                "command exited ${result.code}: " +
                    (result.err.trim().ifEmpty { result.out.trim() }).take(600),
            )
        }
        throw IllegalStateException(Privilege.failureMessage(result, timeoutMs) ?: "command failed")
    }

    suspend fun out(script: String, timeoutMs: Long = 20_000): String = exec(script, timeoutMs).out
}
