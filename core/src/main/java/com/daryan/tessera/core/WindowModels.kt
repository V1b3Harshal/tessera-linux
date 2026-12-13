// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import kotlinx.serialization.Serializable

/** One of a GUI app's X windows, as [WINDOW_WATCHER] reports it. */
@Serializable
data class XWindow(
    val id: Long,
    val title: String = "",
    /** A window of its own (it gets its own Android task), not a dialog of another. */
    val main: Boolean = true,
    /** The second part of its WM_CLASS ("Firefox-esr"), to tell which app it belongs to. */
    @kotlinx.serialization.SerialName("class") val windowClass: String = "",
    /** Minimized. */
    val hidden: Boolean = false,
    val maximized: Boolean = false,
    /** The workspace it's on; -1 on all of them. */
    val desktop: Int = 0,
) {
    /** Shown on [workspace]. */
    fun on(workspace: Int) = desktop == -1 || desktop == workspace
}

@Serializable
data class XWindows(
    val active: Long = 0,
    val windows: List<XWindow> = emptyList(),
    /** The X screen's size in its pixels, [width, height]; empty until reported. */
    val screen: List<Int> = emptyList(),
    /** The workspace shown, of [workspaces]; a desktop's (an app has the one). */
    val workspace: Int = 0,
    val workspaces: Int = 1,
) {
    val main get() = windows.filter { it.main }
}
