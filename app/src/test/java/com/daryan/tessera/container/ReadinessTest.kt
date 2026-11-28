// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadinessTest {
    private val at = 1_800_000_000_000L

    private fun input(
        installed: Boolean = true,
        network: Boolean? = true,
        agentEnabled: Boolean = true,
        tools: Int = 29,
        snapshotError: String? = null,
        agents: List<AgentSummary> = emptyList(),
        provider: String? = null,
    ) = ReadinessInput(
        at = at,
        version = "0.10.0",
        versionCode = 21,
        revision = "rev-7",
        manufacturer = "Motorola",
        model = "Edge 70 Pro",
        androidRelease = "17",
        sdk = 37,
        abi = "arm64-v8a",
        fingerprint = "fingerprint",
        backend = "Chroot (root)",
        linuxInstalled = installed,
        linuxDetail = if (installed) "Debian at /data/local/linux/debian" else "Not installed.",
        su = "/system/bin/su",
        shizuku = "not installed",
        agentEnabled = agentEnabled,
        toolCount = tools,
        network = network,
        snapshotError = snapshotError,
        agents = agents,
        optionalProvider = provider,
    )

    private fun agent(
        installed: Boolean = true,
        connected: Boolean = true,
        verified: Boolean = true,
        error: String? = null,
    ) = AgentSummary(
        id = "hermes", name = "Hermes Agent", installed = installed, version = "0.23.5",
        path = "/home/user/.local/bin/hermes", detected = installed, connected = connected,
        verified = verified, error = error,
    )

    @Test fun `a working setup is ready and its json has the audit's fields`() {
        val snapshot = Readiness.build(input(agents = listOf(agent())))
        assertTrue(snapshot.ok)
        val json = snapshot.toJson()
        for (field in listOf(
            "\"ok\"", "\"timestamp\"", "\"version\"", "\"versionCode\"", "\"revision\"",
            "\"android\"", "\"backend\"", "\"engine\"", "\"privilege\"", "\"bridge\"",
            "\"checks\"", "\"state\"", "\"detail\"",
        )) {
            assertTrue("missing $field in $json", field in json)
        }
        assertTrue(json, "\"timestamp\":\"2027-" in json)
        assertTrue(json, "Chroot (root)" in json)
        assertTrue(json, "rev-7" in json)
        assertTrue(json, "\"tools\":29" in json)
    }

    @Test fun `a missing Linux system fails readiness with the reason`() {
        val snapshot = Readiness.build(input(installed = false))
        assertFalse(snapshot.ok)
        val linux = snapshot.checks.first { it.id == "linux" }
        assertEquals(CheckState.FAIL, linux.state)
        assertTrue(linux.detail, "Not installed" in linux.detail)
        assertEquals(CheckState.FAIL, snapshot.checks.first { it.id == "terminal" }.state)
    }

    @Test fun `optional agents and providers warn without failing readiness`() {
        val snapshot = Readiness.build(
            input(
                agents = listOf(agent(installed = false, connected = false, verified = false)),
                provider = "hermes doctor exited 1; an optional provider (OpenRouter) may not be configured.",
            ),
        )
        assertTrue(snapshot.ok)
        val hermes = snapshot.checks.first { it.id == "agent-hermes" }
        assertTrue(hermes.optional)
        assertEquals(CheckState.WARN, hermes.state)
        assertEquals(CheckState.WARN, snapshot.checks.first { it.id == "optional-provider" }.state)
    }

    @Test fun `an installed agent that isn't connected warns`() {
        val snapshot = Readiness.build(input(agents = listOf(agent(connected = false, verified = false))))
        val hermes = snapshot.checks.first { it.id == "agent-hermes" }
        assertEquals(CheckState.WARN, hermes.state)
        assertTrue(hermes.detail, "not connected" in hermes.detail)
    }

    @Test fun `a failed snapshot write is reported in the snapshot itself`() {
        val snapshot = Readiness.build(input(snapshotError = "Permission denied"))
        val check = snapshot.checks.first { it.id == "state-snapshot" }
        assertEquals(CheckState.FAIL, check.state)
        assertTrue(check.detail, "Permission denied" in check.detail)
        assertFalse(snapshot.ok)
    }

    @Test fun `an offline phone warns but the bridge can still work`() {
        val snapshot = Readiness.build(input(network = false))
        assertTrue(snapshot.ok)
        assertEquals(CheckState.WARN, snapshot.checks.first { it.id == "network" }.state)
    }

    @Test fun `a bridge with no tools fails`() {
        val snapshot = Readiness.build(input(tools = 0))
        assertFalse(snapshot.ok)
        assertEquals(CheckState.FAIL, snapshot.checks.first { it.id == "bridge" }.state)
    }
}
