// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.x11

/** What the phone's Back button does in an app's window (#40). */
enum class BackAction(val label: String, val detail: String) {
    KEYBOARD("Show the keyboard", "Opens the phone's keyboard; Back closes it again"),
    ESCAPE("Esc", "Closes menus, dialogs and popups in most apps"),
    BROWSER_BACK("Back key", "A keyboard's Back key: goes back in browsers, file managers and Steam"),
}

/** Each app's [BackAction]; the keyboard unless it has its own. */
object X11Back {
    private const val PREFS = "x11_back"

    private fun prefs(c: android.content.Context) = c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)

    fun forApp(c: android.content.Context, appId: String): BackAction =
        BackAction.entries.firstOrNull { it.name == prefs(c).getString(appId, null) } ?: BackAction.KEYBOARD

    fun set(c: android.content.Context, appId: String, action: BackAction) = prefs(c).edit().apply {
        if (action == BackAction.KEYBOARD) remove(appId) else putString(appId, action.name)
    }.apply()
}
