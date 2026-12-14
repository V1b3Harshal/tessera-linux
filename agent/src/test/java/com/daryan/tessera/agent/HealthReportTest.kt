// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The report the Health check screen and `tessera.doctor` both read. */
class HealthReportTest {
    private fun check(id: String, state: HealthCheck.State, fix: String? = null) =
        HealthCheck(id, id.replaceFirstChar { it.uppercase() }, state, "detail of $id", fix)

    @Test
    fun `a report with no failures is healthy, warnings and all`() {
        val report = HealthReport(
            listOf(
                check("a", HealthCheck.State.OK),
                check("b", HealthCheck.State.WARN, "tessera.repair"),
            ),
        )
        assertTrue(report.healthy)
        assertEquals(0, report.failed)
        assertEquals(1, report.warned)
        assertEquals("0 failed, 1 warnings, 1 ok", report.summary)
    }

    @Test
    fun `one failure unhealthies the report and is counted`() {
        val report = HealthReport(
            listOf(
                check("a", HealthCheck.State.FAIL, "tessera.repair"),
                check("b", HealthCheck.State.FAIL),
                check("c", HealthCheck.State.OK),
            ),
        )
        assertFalse(report.healthy)
        assertEquals(2, report.failed)
        assertEquals("2 failed, 0 warnings, 1 ok", report.summary)
    }

    @Test
    fun `the JSON an agent reads keeps the shape it always had`() {
        val json = HealthReport(
            listOf(
                check("bridge.shim", HealthCheck.State.FAIL, "tessera.repair"),
                check("bridge.token", HealthCheck.State.OK),
            ),
        ).toJson()
        assertFalse(json.getBoolean("ok"))
        assertEquals("1 failed, 0 warnings, 1 ok", json.getString("summary"))
        val checks = json.getJSONArray("checks")
        assertEquals(2, checks.length())
        assertEquals("fail", checks.getJSONObject(0).getString("state"))
        assertEquals("tessera.repair", checks.getJSONObject(0).getString("fix"))
        // A check with nothing to fix carries no fix key at all, rather than a null.
        assertEquals("ok", checks.getJSONObject(1).getString("state"))
        assertFalse(checks.getJSONObject(1).has("fix"))
    }
}
