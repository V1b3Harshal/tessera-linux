// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptsTest {
    @Test fun `every prompt has a name, a description and text that names real tools`() {
        val prompts = AgentPrompts.all()
        assertTrue(prompts.size >= 6)
        prompts.forEach { prompt ->
            assertTrue(prompt.name.isNotBlank())
            assertTrue(prompt.description.isNotBlank())
            assertTrue(prompt.text(emptyMap()).isNotBlank())
        }
        val setup = prompts.first { it.name == "setup-harness" }.text(mapOf("harness" to "opencode"))
        assertTrue("opencode" in setup)
        assertTrue("tessera.doctor" in setup)
        assertTrue("tessera.repair" in setup)
        assertTrue("device.profile" in setup)
        assertTrue("apps.mcpfy" in setup)
        assertTrue("/run/tessera/tessera-mcp" in setup)
        assertTrue("voice.status" in setup)
        assertTrue("automation.status" in setup)
        assertTrue("browser.status" in setup)
        assertTrue("assistant.ask" in setup)
        assertTrue("Node.js" in setup)
        assertTrue("Chromium" in setup)
        assertTrue("~/.agents/skills/tessera/SKILL.md" in setup)
        assertTrue("tessera.update_mcp" in setup)
        assertTrue("new harness session" in setup)
    }

    @Test fun `the repair prompt names every layer's checks and fixes`() {
        val text = AgentPrompts.all().first { it.name == "fix-my-setup" }.text(emptyMap())
        for (check in listOf(
            "harness.skill", "guest.node", "guest.chromium", "voice.tts", "voice.recognition",
            "voice.microphone", "android.notifications", "android.overlay",
        )) {
            assertTrue(check in text)
        }
        assertTrue("browser.install" in text)
        assertTrue("packages=true" in text)
        assertTrue("Setup > Permissions" in text)
    }

    @Test fun `app card prompt names the package and capability-card verbs`() {
        val text = AgentPrompts.all().first { it.name == "scan-an-app" }.text(mapOf("package" to "com.example.app"))
        assertTrue("com.example.app" in text)
        assertTrue("apps.mcpfy" in text)
        assertTrue("app.query" in text)
        assertTrue("app.launch" in text)
        assertTrue("app.macro.run" in text)
        assertTrue("tessera://app/com.example.app" in text)
    }

    @Test fun `device prompt names the phone surface tools`() {
        val text = AgentPrompts.all().first { it.name == "drive-the-phone" }.text(mapOf("task" to "turn on DND"))
        assertTrue("turn on DND" in text)
        assertTrue("device.profile" in text)
        assertTrue("device.ui" in text)
        assertTrue("device.cmd" in text)
        assertTrue("comms." in text)
        assertTrue("clock." in text)
    }

    @Test fun `a prompt names the app the caller asked for`() {
        val text = AgentPrompts.all().first { it.name == "give-me-a-screen" }.text(mapOf("app" to "xterm"))
        assertTrue("xterm" in text)
        assertTrue("display.start" in text)
        assertTrue("display.open" in text)
        assertTrue("AVNC" in text)
        assertTrue("display.input" in text)
    }

    @Test fun `the page prompt points at the phone browser, the guest browser and camoufox`() {
        val text = AgentPrompts.all().first { it.name == "show-a-page" }.text(emptyMap())
        assertTrue("web.open" in text)
        assertTrue("browser.status" in text)
        assertTrue("browser.install" in text)
        assertTrue("browser.snapshot" in text)
        assertTrue("browser.close" in text)
        assertTrue("camoufox" in text)
    }

    @Test fun `the browser prompt names every browser tool and the approval split`() {
        val text = AgentPrompts.all().first { it.name == "drive-a-browser" }.text(emptyMap())
        for (tool in listOf(
            "browser.status", "browser.install", "browser.start", "browser.goto", "browser.snapshot",
            "browser.click", "browser.type", "browser.press", "browser.wait_for", "browser.eval",
            "browser.screenshot", "browser.close",
        )) {
            assertTrue(tool in text)
        }
        assertTrue("untrusted" in text)
        assertTrue("approval" in text)
    }

    @Test fun `the automation prompt names status, macro, rule and event tools`() {
        val text = AgentPrompts.all().first { it.name == "automate-notifications" }.text(emptyMap())
        assertTrue("automation.status" in text)
        assertTrue("device.macro.save" in text)
        assertTrue("automation.rules.save" in text)
        assertTrue("automation.events" in text)
        assertTrue("cooldownSec" in text)
    }

    @Test fun `prompt names are unique`() {
        val names = AgentPrompts.all().map { it.name }
        assertTrue(names.size == names.toSet().size)
    }
}
