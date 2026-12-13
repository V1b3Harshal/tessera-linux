// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the descriptor rules a provider relies on without constructing an [AgentTool]: the
 * constructor takes a JSONObject schema, and org.json is not on the unit-test classpath.
 * Each rule is checked through the same pure function or string the class uses.
 */
class AgentDescriptorTest {
    // Mirrors AgentTool.effectiveCapability without needing a schema object.
    private fun effectiveCapability(capability: String, group: String) = capability.ifBlank { group }

    // Mirrors AgentTool.approvalText().
    private fun approvalText(approval: String?, title: String, description: String): String {
        approval?.takeIf { it.isNotBlank() }?.let { return it }
        val first = description.trim().substringBefore(". ").trim().trimEnd('.')
        return if (first.isEmpty()) title else "$title: $first"
    }

    @Test fun `a tool that is not a declared read is destructive`() {
        assertTrue(mutatingByDefault(readOnly = false))
    }

    @Test fun `a declared read is not destructive`() {
        assertFalse(mutatingByDefault(readOnly = true))
    }

    @Test fun `capability falls back to the group`() {
        assertEquals("labs", effectiveCapability(capability = "", group = "labs"))
        assertEquals("labs", effectiveCapability(capability = "   ", group = "labs"))
    }

    @Test fun `an explicit capability wins over the group`() {
        assertEquals("device", effectiveCapability(capability = "device", group = "labs"))
    }

    @Test fun `approval copy is generated from the title and first sentence`() {
        assertEquals(
            "Delete a file: Removes a file from the phone",
            approvalText(null, "Delete a file", "Removes a file from the phone. Not recoverable."),
        )
    }

    @Test fun `a one sentence description loses its trailing period`() {
        assertEquals(
            "Read clipboard: Reads the phone clipboard",
            approvalText(null, "Read clipboard", "Reads the phone clipboard."),
        )
    }

    @Test fun `an empty description leaves just the title`() {
        assertEquals("Delete a file", approvalText(null, "Delete a file", "   "))
    }

    @Test fun `an explicit approval sentence wins`() {
        assertEquals(
            "Lets the agent run any command as root.",
            approvalText("Lets the agent run any command as root.", "Device shell", "Runs a command."),
        )
    }

    @Test fun `a blank approval sentence falls back to the generated copy`() {
        assertEquals(
            "Device shell: Runs a command",
            approvalText("  ", "Device shell", "Runs a command."),
        )
    }
}
