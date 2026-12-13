// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The handshake gate. These are companion functions on AgentBridge, so they run without an
 * Android Context: the point is that a shim learns it is incompatible before a tool runs.
 */
class AgentApiTest {
    @Test fun `this build speaks api 1`() {
        assertEquals(1, AgentBridge.API_VERSION)
    }

    @Test fun `the current api is compatible`() {
        assertTrue(AgentBridge.apiCompatible(1))
        assertNull(AgentBridge.apiMismatch(1))
    }

    @Test fun `an api below one is not a version`() {
        assertFalse(AgentBridge.apiCompatible(0))
        assertNotNull(AgentBridge.apiMismatch(0))
        assertFalse(AgentBridge.apiCompatible(-3))
        assertNotNull(AgentBridge.apiMismatch(-3))
    }

    @Test fun `a newer client is refused rather than guessed at`() {
        assertFalse(AgentBridge.apiCompatible(AgentBridge.API_VERSION + 1))
        val reason = AgentBridge.apiMismatch(2)
        assertNotNull(reason)
        // The shim shows this to the user, so it has to say which side is behind.
        assertTrue(reason!!.contains("update Tessera"))
    }
}
