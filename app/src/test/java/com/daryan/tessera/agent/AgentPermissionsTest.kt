// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class AgentPermissionsTest {
    private lateinit var file: File
    private lateinit var permissions: AgentPermissions

    @Before fun setUp() {
        file = File.createTempFile("agent-permissions", ".json").apply { delete() }
        permissions = AgentPermissions(file)
    }

    @After fun tearDown() {
        file.delete()
        File(file.parentFile, "${file.name}.tmp").delete()
    }

    @Test fun `a tool nobody decided about asks`() {
        assertEquals(ToolAccess.ASK, permissions.access("shell.device"))
        assertTrue(permissions.sessionGrants().isEmpty())
    }

    @Test fun `a per-tool decision survives a new store`() {
        permissions.setAccess("shell.device", ToolAccess.DENY)
        val reopened = AgentPermissions(file)
        assertEquals(ToolAccess.DENY, reopened.access("shell.device"))
        assertEquals(ToolAccess.ASK, reopened.access("labs.power"))
    }

    @Test fun `one answer for every tool is written per tool`() {
        permissions.setAll(listOf("shell.device", "labs.power"), ToolAccess.ALLOW)
        val reopened = AgentPermissions(file)
        assertEquals(ToolAccess.ALLOW, reopened.access("shell.device"))
        assertEquals(ToolAccess.ALLOW, reopened.access("labs.power"))
        reopened.setAccess("labs.power", ToolAccess.DENY)
        assertEquals(ToolAccess.ALLOW, reopened.access("shell.device"))
        assertEquals(ToolAccess.DENY, reopened.access("labs.power"))
    }

    @Test fun `session grants are not written to disk`() {
        permissions.grantSession("labs.power")
        assertTrue(permissions.isGrantedForSession("labs.power"))
        assertFalse(AgentPermissions(file).isGrantedForSession("labs.power"))
        permissions.clearSession()
        assertFalse(permissions.isGrantedForSession("labs.power"))
    }

    @Test fun `reset puts everything back to ask`() {
        permissions.setAll(listOf("labs.power"), ToolAccess.ALLOW)
        permissions.grantSession("shell.device")
        permissions.reset()
        assertEquals(ToolAccess.ASK, permissions.access("labs.power"))
        assertTrue(permissions.sessionGrants().isEmpty())
    }
}
