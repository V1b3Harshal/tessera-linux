// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

/**
 * What a stop request does to a session, decided from the session as it is right now.
 *
 * Stopping is the one lifecycle action a user, a notification, the agent and the system's
 * onTrimMemory all reach at once, and the rules that keep that safe - the request for a launch
 * that hasn't registered yet is remembered, a session already ending is left to finish, a shell
 * isn't asked to flush - were three `if`s inside [SessionManager.stop], reachable only through a
 * device. Here they are a value a test can call.
 */
internal sealed interface StopDecision {
    /** The launch hasn't registered its session yet; apply this when it does. */
    data object Deferred : StopDecision

    /** Nothing to do: it has ended, or the first request is already ending it. */
    data object AlreadyEnding : StopDecision

    /**
     * End [session] now. [wait] is whether its program gets the grace period to flush first;
     * false means kill the tree straight away.
     */
    data class End(val session: RunningSession, val wait: Boolean) : StopDecision
}

internal fun stopDecision(session: RunningSession?, force: Boolean): StopDecision = when {
    session == null -> StopDecision.Deferred
    !session.running -> StopDecision.AlreadyEnding
    // Already stopping: the first request's grace period will finish it, not this one.
    session.endedBy != null -> StopDecision.AlreadyEnding
    // A shell has nothing to flush, and waiting the grace on Stop is what made it feel stuck.
    force || session.terminal != null -> StopDecision.End(session, wait = false)
    else -> StopDecision.End(session, wait = true)
}
