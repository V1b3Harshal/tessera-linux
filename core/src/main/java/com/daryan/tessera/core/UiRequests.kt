// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Small requests from the MCP bridge to the launcher UI: open a tab, show a folder, open a sheet.
 *
 * The launcher collects them while it is composed and applies each to the same state a tap
 * changes. A request made while another screen is in front waits until the launcher is shown,
 * rather than stealing the foreground from the user.
 */
object UiRequests {
    enum class Surface { APPS, FILES, SESSIONS, LABS, SETUP }

    sealed interface Request {
        data class Tab(val surface: Surface) : Request
        data class OpenFolder(val path: String) : Request
        data class Settings(val open: Boolean) : Request
        data class Menu(val open: Boolean) : Request
    }

    private val _requests = MutableStateFlow<Request?>(null)
    val requests = _requests.asStateFlow()

    fun ask(request: Request) {
        _requests.value = request
    }

    fun clear() {
        _requests.value = null
    }

    /** What the launcher last showed; written by the composition, read by `ui.state`. */
    @Volatile
    var visibleTab: String? = null

    @Volatile
    var filesPath: String? = null

    @Volatile
    var filesSelection: Int = 0
}
