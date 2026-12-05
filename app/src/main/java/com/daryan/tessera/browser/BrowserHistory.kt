// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.browser

import android.content.Context
import org.json.JSONArray

/** Pages the browser loaded, newest first, kept on the phone for the address bar's history. */
object BrowserHistory {
    private const val PREFS = "browser"
    private const val KEY = "history"
    private const val LIMIT = 60

    fun list(context: Context): List<String> = runCatching {
        val array = JSONArray(prefs(context).getString(KEY, "[]"))
        (0 until array.length()).map { array.getString(it) }
    }.getOrDefault(emptyList())

    /** Adds [url] unless it is nothing a person would return to, or the newest entry already. */
    fun record(context: Context, url: String) {
        val clean = url.trim()
        if (clean.isBlank() || clean == "about:blank") return
        if (clean.startsWith("data:") || clean.startsWith("javascript:") || clean.startsWith("chrome-error:")) return
        val entries = list(context)
        if (entries.firstOrNull() == clean) return
        val next = (listOf(clean) + entries.filterNot { it == clean }).take(LIMIT)
        prefs(context).edit().putString(KEY, JSONArray(next).toString()).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
