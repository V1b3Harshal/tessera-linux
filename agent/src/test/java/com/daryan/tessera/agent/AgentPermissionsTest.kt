// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentPermissionsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.root, "agent-permissions.properties")

    @Test fun `a tool nobody answered for asks`() {
        assertEquals(ToolAccess.ASK, AgentPermissions(file()).access("shell.device"))
    }

    @Test fun `a decision survives a restart`() {
        AgentPermissions(file()).setAccess("shell.device", ToolAccess.ALLOW)
        assertEquals(ToolAccess.ALLOW, AgentPermissions(file()).access("shell.device"))
    }

    @Test fun `denying one tool beats allowing all of them`() {
        val permissions = AgentPermissions(file())
        permissions.setAll(listOf("shell.device", "apps.launch"), ToolAccess.ALLOW)
        permissions.setAccess("shell.device", ToolAccess.DENY)
        assertEquals(ToolAccess.DENY, permissions.access("shell.device"))
        assertEquals(ToolAccess.ALLOW, permissions.access("apps.launch"))
    }

    @Test fun `a session grant is remembered but never written`() {
        val permissions = AgentPermissions(file())
        permissions.grantSession("apps.launch")
        assertTrue(permissions.isGrantedForSession("apps.launch"))
        // A new process has no session grant: "this session" means this process.
        assertFalse(AgentPermissions(file()).isGrantedForSession("apps.launch"))
    }

    @Test fun `clearing the session forgets its grants and keeps the saved answers`() {
        val permissions = AgentPermissions(file())
        permissions.setAccess("shell.device", ToolAccess.ALLOW)
        permissions.grantSession("apps.launch")
        permissions.clearSession()
        assertFalse(permissions.isGrantedForSession("apps.launch"))
        assertEquals(ToolAccess.ALLOW, permissions.access("shell.device"))
    }

    @Test fun `resetting forgets everything`() {
        val permissions = AgentPermissions(file())
        permissions.setAccess("shell.device", ToolAccess.ALLOW)
        permissions.grantSession("apps.launch")
        permissions.reset()
        assertEquals(ToolAccess.ASK, permissions.access("shell.device"))
        assertFalse(permissions.isGrantedForSession("apps.launch"))
    }

    @Test fun `an unreadable policy file reads as ask, not as allow`() {
        file().writeText("this is not a properties file\u0000")
        assertEquals(ToolAccess.ASK, AgentPermissions(file()).access("shell.device"))
    }

    @Test fun `an unknown access value asks`() {
        file().writeText("tool.shell.device=maybe\n")
        assertEquals(ToolAccess.ASK, AgentPermissions(file()).access("shell.device"))
    }
}
