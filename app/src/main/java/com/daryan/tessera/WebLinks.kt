// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.daryan.tessera.container.PermissionManifest

/**
 * Pages open in the phone's own browser. Tessera has no browser of its own: one saved address
 * and a loopback UI are the same thing to Android, and a browser the user already trusts beats
 * a second one inside this app.
 */
object WebLinks {
    /** [url] with a scheme, so "127.0.0.1:3000" is a page and not a file path. */
    fun normalized(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return HOME
        val hasScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(trimmed)
        return if (hasScheme) trimmed else "http://$trimmed"
    }

    /** Opens [url] in whatever browser the phone has. False when nothing took it. */
    fun open(context: Context, url: String): Boolean =
        start(context, Intent(Intent.ACTION_VIEW, Uri.parse(normalized(url))))

    /** Opens the phone's browser at home, for a tile that only wanted a tab. */
    fun openHome(context: Context): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
        return start(context, home) || open(context, HOME)
    }

    /** A running app's loopback UI: the port plus the path its manifest declares. */
    fun loopback(app: PermissionManifest, port: Int): String {
        val path = app.web?.path?.takeIf { it.isNotBlank() } ?: "/"
        return "http://127.0.0.1:$port" + if (path.startsWith("/")) path else "/$path"
    }

    private fun start(context: Context, intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    const val HOME = "https://www.google.com"
}
