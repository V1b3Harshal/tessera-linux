// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolTest {
    @Test fun `a tool without a classification is destructive`() {
        assertTrue(mutatingByDefault(readOnly = false))
    }

    @Test fun `a declared read is not destructive`() {
        assertFalse(mutatingByDefault(readOnly = true))
    }
}
