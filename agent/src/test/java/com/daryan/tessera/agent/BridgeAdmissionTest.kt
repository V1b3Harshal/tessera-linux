// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The four admission rules that used to live inside the socket loop. They decide which session a
 * request runs as, so they are pinned by value instead of by watching a phone with the bridge on.
 */
class BridgeAdmissionTest {
    private var lookups = 0
    private val admission = BridgeAdmission { token ->
        lookups++
        when (token) {
            "token-a" -> "session-a"
            "token-b" -> "session-b"
            else -> null
        }
    }

    private fun ready(hello: Boolean, token: String = "", declared: String? = null): String {
        val step = admission.offer(hello, token, declared)
        assertTrue("expected Ready, got $step", step is BridgeAdmission.Step.Ready)
        return (step as BridgeAdmission.Step.Ready).session
    }

    private fun refused(hello: Boolean, token: String = "", declared: String? = null): BridgeAdmission.Step.Refused {
        val step = admission.offer(hello, token, declared)
        assertTrue("expected Refused, got $step", step is BridgeAdmission.Step.Refused)
        return step as BridgeAdmission.Step.Refused
    }

    @Test fun `the first line must be a hello`() {
        val denied = refused(hello = false, token = "token-a")
        assertEquals(-32001, denied.code)
        assertTrue("nothing can follow on an unauthenticated connection", denied.close)
    }

    @Test fun `a hello with a token nobody issued closes the connection`() {
        val denied = refused(hello = true, token = "made-up")
        assertEquals(-32001, denied.code)
        assertTrue("an unauthenticated connection has nothing to retry on", denied.close)
    }

    @Test fun `a hello with a session token runs as that session`() {
        assertEquals("session-a", ready(hello = true, token = "token-a"))
    }

    @Test fun `a request runs as the token's session whatever it declares`() {
        ready(hello = true, token = "token-a")
        assertEquals("session-a", ready(hello = false))
        assertEquals("session-a", ready(hello = false, declared = "session-a"))
    }

    @Test fun `a request naming another session is refused and the connection stays open`() {
        ready(hello = true, token = "token-a")
        val denied = refused(hello = false, declared = "session-b")
        assertEquals(-32002, denied.code)
        assertTrue("only the session is wrong, not the connection", !denied.close)
        // The refusal does not change what the connection is: the next request still runs as a.
        assertEquals("session-a", ready(hello = false))
    }

    @Test fun `a hello naming another session is a failed handshake, not a retry`() {
        val denied = refused(hello = true, token = "token-a", declared = "session-b")
        assertEquals(-32002, denied.code)
        assertTrue("a hello that names someone else must not leave a usable connection", denied.close)
        // Nothing was admitted: the next line has to authenticate again.
        assertEquals(-32001, refused(hello = false).code)
    }

    @Test fun `a second hello is a replay and is refused`() {
        ready(hello = true, token = "token-a")
        val denied = refused(hello = true, token = "token-b")
        assertEquals(-32600, denied.code)
        assertEquals("the hello cannot switch the session", "session-a", ready(hello = false))
    }

    @Test fun `the token is checked once, at hello`() {
        ready(hello = true, token = "token-a")
        ready(hello = false)
        ready(hello = false)
        assertEquals(1, lookups)
    }
}
