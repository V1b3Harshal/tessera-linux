// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

/**
 * What one connection may do next, decided from the line it just sent.
 *
 * The rules were four `if`s inside the socket loop, where a race between two clients was only
 * observable on a phone with the bridge on. Here they are a value a test can call: the first
 * line must be `hello` carrying a token that resolves to a session, the session comes from the
 * token and never from the request, a second `hello` on the same connection is refused, and a
 * request that names a different session is refused rather than run.
 *
 * A refused handshake closes the connection: the token file is the only credential, so letting a
 * half-admitted connection keep sending lines would mean the retry rules matter more than the
 * check itself.
 *
 * The class is deliberately not thread-safe: one connection reads its lines on one thread, and
 * that is the property that makes "the session captured at hello" sound.
 */
internal class BridgeAdmission(private val tokenSession: (String) -> String?) {
    private var session: String? = null

    sealed interface Step {
        /** Run the request as [session]. */
        data class Ready(val session: String) : Step

        /** Answer with [code] and [message]; [close] when the connection cannot recover. */
        data class Refused(val code: Int, val message: String, val close: Boolean = false) : Step
    }

    /**
     * [hello] is whether the line's method is `hello`; [token] and [declared] are read from it.
     * An empty [declared] means the request named no session at all.
     */
    fun offer(hello: Boolean, token: String, declared: String?): Step {
        val current = session
        if (current == null) {
            if (!hello) return Step.Refused(-32001, "Not authenticated", close = true)
            val resolved = tokenSession(token)
                ?: return Step.Refused(-32001, "Not authenticated", close = true)
            // The token decides; a hello that names a different session is not a retry, it is a
            // request to be someone else, so the connection ends here rather than staying open.
            if (declared != null && declared != resolved) {
                return Step.Refused(-32002, "session mismatch", close = true)
            }
            session = resolved
            return Step.Ready(resolved)
        }
        if (hello) return Step.Refused(-32600, "Already authenticated")
        if (declared != null && declared != current) return Step.Refused(-32002, "session mismatch")
        return Step.Ready(current)
    }
}
