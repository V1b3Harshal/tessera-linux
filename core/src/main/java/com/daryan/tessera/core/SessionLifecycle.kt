// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

enum class SessionLifecycle {
    STARTING,
    RUNNING,
    STOPPING,
    ENDED;

    fun canGoTo(next: SessionLifecycle): Boolean = when (this) {
        STARTING -> next == RUNNING || next == STOPPING || next == ENDED
        RUNNING -> next == STOPPING || next == ENDED
        STOPPING -> next == ENDED
        ENDED -> next == ENDED
    }

    fun goTo(next: SessionLifecycle): SessionLifecycle {
        check(canGoTo(next)) { "Illegal session lifecycle transition: $this -> $next" }
        return next
    }

    /**
     * [next] when the transition is legal, this otherwise. A session can be stopped while it is
     * still starting, so the update that would have ended it normally may already be too late.
     */
    fun advance(next: SessionLifecycle): SessionLifecycle = if (canGoTo(next)) next else this
}
