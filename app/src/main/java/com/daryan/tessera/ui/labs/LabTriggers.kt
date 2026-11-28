// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.os.Process
import com.daryan.tessera.container.HostProbe
import java.io.File

/**
 * Who may run a Labs batch without opening the app, and which shell runs it.
 *
 * The shell, root and Tessera itself are the callers that make sense: an agent uses `adb shell
 * content call` (or a root terminal) and the UI uses the same code. Broadcasts can't tell them
 * apart — Android only reports a sender's uid when the sender opts in with
 * `BroadcastOptions.setShareIdentityEnabled`, which `am broadcast` never does — so the entry
 * point is a [android.content.ContentProvider] call, where the binder reports the real caller.
 */
internal object LabTriggers {
    /** The su binary this phone has, if any. Shizuku is used when this is null. */
    fun su(): String? = HostProbe.SU_PATHS.firstOrNull { File(it).exists() }

    /** Root, adb's shell, or this app. */
    fun allowed(uid: Int): Boolean =
        uid == 0 || uid == Process.SHELL_UID || uid == Process.myUid()
}
