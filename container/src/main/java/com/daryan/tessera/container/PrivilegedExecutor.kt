// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context

/**
 * A seam over the thing that runs a script with more than the app's own identity.
 *
 * The concrete backend is [Privilege], which picks su or Shizuku at runtime. The seam exists so
 * callers (agent tools, settings helpers, anything else that wants a privileged shell) can be exercised in
 * tests without a root shell or a running Shizuku, and so a different backend could be dropped
 * in later without touching every call site. Production code keeps using [Privilege] through the
 * default parameter; tests pass a fake that scripts the [Privilege.ExecResult] values the seam
 * must carry unchanged.
 *
 * The signatures, defaults and return types mirror [Privilege] exactly: this is a seam, not a
 * redesign, so swapping the implementation is a no-op for callers.
 */
interface PrivilegedExecutor {
    /** Runs [script] and reports why it failed, if it did. See [Privilege.execResult]. */
    suspend fun execResult(
        context: Context,
        su: String?,
        script: String,
        timeoutMs: Long = 120_000,
    ): Privilege.ExecResult

    /** Legacy exit-or-nothing variant. See [Privilege.exec]. */
    suspend fun exec(
        context: Context,
        su: String?,
        script: String,
        timeoutMs: Long = 120_000,
    ): Privilege.Exec?
}
