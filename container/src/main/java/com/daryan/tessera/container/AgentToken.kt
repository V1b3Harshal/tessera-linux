// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import java.security.SecureRandom

/**
 * Session-scoped bridge credentials: `"<sessionId>:<48 lowercase hex>"`.
 *
 * The session id is carried in the token itself so the server can derive the caller's session
 * from what the guest presents, rather than from any `session` field in the request (which a
 * hostile guest can set to another session's id to borrow its approval scope).
 */
object AgentToken {
    private val SESSION_ID = Regex("[A-Za-z0-9_-]{1,64}")
    private const val SECRET_HEX_LEN = 48
    private val random = SecureRandom()

    /** Fresh credential for [sessionId]; throws if [sessionId] is not a legal session id. */
    fun issue(sessionId: String): String {
        require(SESSION_ID.matches(sessionId)) { "invalid session id: $sessionId" }
        // 24 random bytes → 48 lowercase hex chars (192 bits).
        val bytes = ByteArray(SECRET_HEX_LEN / 2).also { random.nextBytes(it) }
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "$sessionId:$hex"
    }

    /** The session id a token belongs to, or null if [token] is not a well-formed credential. */
    fun sessionOf(token: String): String? {
        val colon = token.indexOf(':')
        if (colon <= 0 || colon != token.lastIndexOf(':')) return null
        val id = token.substring(0, colon)
        val secret = token.substring(colon + 1)
        if (!SESSION_ID.matches(id)) return null
        if (secret.length != SECRET_HEX_LEN) return null
        for (c in secret) if (c !in '0'..'9' && c !in 'a'..'f') return null
        return id
    }

    /**
     * Equal-length, constant-time-ish compare. Length mismatch or either side malformed is a
     * fast no, before any byte compare: callers only hand us trusted stored and presented
     * token-shaped strings.
     */
    fun matches(presented: String, stored: String): Boolean {
        if (presented.length != stored.length) return false
        if (presented.length == 0) return false
        var diff = 0
        for (i in presented.indices) {
            diff = diff or (presented[i].code xor stored[i].code)
        }
        return diff == 0
    }
}
