// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every tool enters the registry through [AgentRegistry.register], so the rules it enforces are
 * the whole registry's classification, not a sample of it. Default-destructive is pinned
 * separately ([AgentPermissionsTest] and the S0-16 tests); this is the shape of a tool that gets
 * in at all.
 */
class AgentRegistryTest {
    private fun tool(
        name: String = "test.echo",
        title: String = "Echo",
        description: String = "Says what it was given.",
        input: JSONObject = objectSchema(JSONObject().put("text", stringProperty("What to say"))),
        readOnly: Boolean = true,
        destructive: Boolean = !readOnly,
    ) = AgentTool(name, "test", title, description, input, readOnly = readOnly, destructive = destructive) { _, _ -> null }

    @Test fun `a well-formed tool is registered`() {
        val registry = AgentRegistry()
        registry.register(tool())
        assertEquals(listOf("test.echo"), registry.all().map { it.name })
    }

    @Test fun `a name an agent cannot call is refused`() {
        val registry = AgentRegistry()
        for (bad in listOf("Echo", "test", "test.", ".echo", "Test.echo", "test.echo!")) {
            assertThrows(IllegalArgumentException::class.java) { registry.register(tool(name = bad)) }
        }
        assertTrue(registry.all().isEmpty())
    }

    @Test fun `copy the approval prompt would show is required`() {
        val registry = AgentRegistry()
        assertThrows(IllegalArgumentException::class.java) { registry.register(tool(title = " ")) }
        assertThrows(IllegalArgumentException::class.java) { registry.register(tool(description = "")) }
    }

    @Test fun `a schema must be the object an MCP client fills in`() {
        val registry = AgentRegistry()
        assertThrows(IllegalArgumentException::class.java) { registry.register(tool(input = JSONObject())) }
        assertThrows(IllegalArgumentException::class.java) {
            registry.register(tool(input = JSONObject().put("type", "array")))
        }
        assertTrue(registry.all().isEmpty())
    }

    @Test fun `a tool cannot both change nothing and change something`() {
        val registry = AgentRegistry()
        assertThrows(IllegalArgumentException::class.java) {
            registry.register(tool(readOnly = true, destructive = true))
        }
        assertTrue(registry.all().isEmpty())
    }

    @Test fun `the generated approval text says what the tool does`() {
        assertEquals("Echo: Says what it was given", tool().approvalText())
        val written = AgentTool(
            "test.echo", "test", "Echo", "Says what it was given.", objectSchema(JSONObject()),
            readOnly = true, approval = "Let the agent speak?", handler = { _, _ -> null },
        )
        assertEquals("Let the agent speak?", written.approvalText())
    }
}
