// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

/**
 * Where the pieces Android starts on its own — a media notification's button, a dismissed Linux
 * notification — reach the session graph. They are built from a class name at broadcast time, so
 * they can't take the sessions in their constructor; the app sets these once when it starts.
 */
object SessionBridge {
    /** A media notification's button: "play", "pause", "previous" or "next". */
    @Volatile
    var mediaCommand: ((sessionId: String, command: String) -> Unit)? = null

    /** A Linux app's notification was swiped away. */
    @Volatile
    var notificationDismissed: ((sessionId: String, id: Int) -> Unit)? = null
}
