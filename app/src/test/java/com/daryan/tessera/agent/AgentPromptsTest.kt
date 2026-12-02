// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptsTest {
    @Test fun `every prompt has a name, a description and text that names real tools`() {
        val prompts = AgentPrompts.all()
        assertTrue(prompts.size >= 4)
        prompts.forEach { prompt ->
            assertTrue(prompt.name.isNotBlank())
            assertTrue(prompt.description.isNotBlank())
            assertTrue(prompt.text(emptyMap()).isNotBlank())
        }
        val setup = prompts.first { it.name == "setup-harness" }.text(mapOf("harness" to "opencode"))
        assertTrue("opencode" in setup)
        assertTrue("tessera.doctor" in setup)
        assertTrue("tessera.repair" in setup)
        assertTrue("/run/tessera/tessera-mcp" in setup)
    }

    @Test fun `a prompt names the app the caller asked for`() {
        val text = AgentPrompts.all().first { it.name == "give-me-a-screen" }.text(mapOf("app" to "xterm"))
        assertTrue("xterm" in text)
        assertTrue("display.start" in text)
        assertTrue("display.input" in text)
    }

    @Test fun `prompt names are unique`() {
        val names = AgentPrompts.all().map { it.name }
        assertTrue(names.size == names.toSet().size)
    }
}
