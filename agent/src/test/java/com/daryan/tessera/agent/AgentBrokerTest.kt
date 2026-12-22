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
 * The broker's refusal rules, on the plain JVM. dispatch() needs org.json and a live bridge,
 * so these cover the pure companion functions it calls at the same points.
 */
class AgentBrokerTest {
    @Test fun `bridge and broker agree on the api version`() {
        assertEquals(AgentBroker.API_VERSION, AgentBridge.API_VERSION)
    }

    @Test fun `api 1 passes`() {
        assertTrue(AgentBroker.apiCompatible(1))
        assertNull(AgentBroker.apiMismatch(1))
        assertNull(AgentBroker.preflightError("tools/call", 1, "files.read", false))
    }

    @Test fun `api 0 fails and names the version`() {
        assertFalse(AgentBroker.apiCompatible(0))
        val message = AgentBroker.preflightError("ping", 0, null, false)
        assertNotNull(message)
        assertTrue(message!!.contains("Agent API 0"))
    }

    @Test fun `api 2 fails and names the version`() {
        assertFalse(AgentBroker.apiCompatible(2))
        val message = AgentBroker.preflightError("tools/call", 2, "files.read", false)
        assertNotNull(message)
        assertTrue(message!!.contains("Agent API 2"))
        assertTrue(message.contains("update Tessera"))
    }

    @Test fun `no api field is treated as v1`() {
        assertNull(AgentBroker.preflightError("hello", null, null, false))
    }

    @Test fun `a disabled tool is refused by name`() {
        val message = AgentBroker.preflightError("tools/call", null, "apps.launch", true)
        assertEquals("apps.launch is turned off in Tessera's agent config", message)
    }

    @Test fun `unknown methods are not preflight's job`() {
        assertNull(AgentBroker.preflightError("no/such/method", null, null, false))
        assertNull(AgentBroker.preflightError("no/such/method", 1, null, true))
    }

    @Test fun `a successful tool result is not flagged as an error`() {
        val result = AgentBroker.toolResult(mapOf("ok" to true))
        assertFalse(result.getBoolean("isError"))
        assertTrue(result.getJSONObject("result").getBoolean("ok"))
    }

    @Test fun `a tool failure is a result with isError not a protocol error`() {
        val result = AgentBroker.toolError("device.cmd is unavailable on this phone: no backend")
        assertTrue(result.getBoolean("isError"))
        assertTrue(result.getString("result").contains("device.cmd"))
        assertFalse(result.has("error"))
    }

    private fun tool(sensitive: Boolean): AgentTool = AgentTool(
        name = "test.tool",
        group = "test",
        title = "Test",
        description = "Test tool",
        input = org.json.JSONObject(),
        sensitive = sensitive,
    ) { _, _ -> null }

    @Test fun `approval arguments redact secret fields for sensitive tools`() {
        val args = org.json.JSONObject()
            .put("provider", "voice-a")
            .put(
                "keys",
                org.json.JSONArray().put(
                    org.json.JSONObject()
                        .put("provider", "voice-a")
                        .put("key", "sk-live-secret-1234")
                        .put("label", "Primary"),
                ),
            )
            .put("apiKey", "another-secret")
            .put("nested", org.json.JSONObject().put("token", "tok-123").put("visible", "ok"))
        val shown = approvalArguments(tool(sensitive = true), args)
        assertFalse(shown.contains("sk-live-secret-1234"))
        assertFalse(shown.contains("another-secret"))
        assertFalse(shown.contains("tok-123"))
        assertTrue(shown.contains("voice-a"))
        assertTrue(shown.contains("Primary"))
        assertTrue(shown.contains("ok"))
        assertTrue(shown.contains("[redacted]"))
        // The original arguments must not be mutated.
        assertEquals("sk-live-secret-1234", args.getJSONArray("keys").getJSONObject(0).getString("key"))
    }

    @Test fun `approval arguments stay literal for non-sensitive tools`() {
        val args = org.json.JSONObject().put("token", "not-marked-sensitive")
        val shown = approvalArguments(tool(sensitive = false), args)
        assertTrue(shown.contains("not-marked-sensitive"))
    }
}
