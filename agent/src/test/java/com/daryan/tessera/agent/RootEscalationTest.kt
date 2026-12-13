// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The root escalation rule, pinned. Every tool that can start or save an app as root uses it;
 * getting it wrong means an agent starts a root session because a tile was already saved that
 * way, or asks for approval when the user explicitly asked for the normal identity.
 */
class RootEscalationTest {
    @Test fun `an explicit request wins over what is saved`() {
        assertTrue(escalationRequested(explicitRoot = true, savedRoot = false))
        assertFalse(escalationRequested(explicitRoot = false, savedRoot = true))
    }

    @Test fun `without an explicit argument a saved root identity still asks`() {
        assertTrue(escalationRequested(explicitRoot = null, savedRoot = true))
        assertFalse(escalationRequested(explicitRoot = null, savedRoot = false))
    }

    @Test fun `a root request stays an escalation even when the tile is already root`() {
        assertTrue(escalationRequested(explicitRoot = true, savedRoot = true))
    }

    @Test fun `"not root" is never an escalation, saved or not`() {
        assertFalse(escalationRequested(explicitRoot = false, savedRoot = false))
    }
}
