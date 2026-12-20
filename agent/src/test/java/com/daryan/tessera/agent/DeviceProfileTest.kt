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
 * Requirement evaluation is pure: the registry gate, the broker's call-time check and the
 * unavailable report all read these functions, so the rules are pinned here without a phone.
 */
class DeviceProfileTest {
    private fun profile(
        sdk: Int = 37,
        su: String? = null,
        shizuku: String = "root",
        backend: String? = "Shizuku (root)",
        services: List<String> = listOf("activity", "wifi", "notification"),
        shellPermissions: List<String> = listOf("android.permission.CALL_PHONE"),
        handlers: Map<String, String> = mapOf("dial" to "com.example/.Dial"),
    ) = DeviceProfile(
        generatedAt = 1234,
        cacheKey = "key",
        sdk = sdk,
        release = "17",
        manufacturer = "motorola",
        model = "edge",
        device = "device",
        fingerprint = "fingerprint",
        abi = "arm64-v8a",
        su = su,
        shizuku = shizuku,
        backend = backend,
        services = services,
        features = listOf("android.hardware.audio.output"),
        shellPermissions = shellPermissions,
        packagesHash = "abc123",
        packageCount = 2,
        defaultHandlers = handlers,
    )

    @Test fun `a tool without requirements is always available`() {
        assertNull(requirementProblem(profile(backend = null, shizuku = "stopped"), ToolRequirement.None))
    }

    @Test fun `minSdk older than the phone reports the api levels`() {
        val unmet = requirementProblem(profile(sdk = 33), ToolRequirement(minSdk = 35))
        assertNotNull(unmet)
        assertEquals("minSdk", unmet!!.requirement)
        assertTrue(unmet.reason.contains("35"))
        assertTrue(unmet.reason.contains("33"))
    }

    @Test fun `privilege without a backend points at Shizuku`() {
        val unmet = requirementProblem(
            profile(backend = null, shizuku = "stopped"),
            ToolRequirement(privilege = true),
        )
        assertNotNull(unmet)
        assertEquals("privilege", unmet!!.requirement)
        assertTrue(unmet.reason.contains("not running"))
        assertTrue(unmet.fix.contains("Shizuku"))
    }

    @Test fun `unpermitted Shizuku says Tessera was not allowed`() {
        val unmet = requirementProblem(
            profile(backend = null, shizuku = "needspermission"),
            ToolRequirement(privilege = true),
        )
        assertEquals("privilege", unmet?.requirement)
        assertTrue(unmet!!.reason.contains("not been allowed"))
    }

    @Test fun `root fails on adb-identity Shizuku and names the identity`() {
        val unmet = requirementProblem(
            profile(su = null, shizuku = "shell", backend = "Shizuku (adb)"),
            ToolRequirement(root = true),
        )
        assertNotNull(unmet)
        assertEquals("root", unmet!!.requirement)
        assertTrue(unmet.reason.contains("uid 2000"))
    }

    @Test fun `su satisfies root even when Shizuku is absent`() {
        val p = profile(su = "/system/bin/su", shizuku = "absent", backend = "/system/bin/su")
        assertTrue(p.root)
        assertNull(requirementProblem(p, ToolRequirement(root = true, privilege = true)))
    }

    @Test fun `a shell permission passes when the shell holds it`() {
        assertNull(
            requirementProblem(
                profile(su = null, shizuku = "shell", backend = "Shizuku (adb)"),
                ToolRequirement(privilege = true, shellPermission = "android.permission.CALL_PHONE"),
            ),
        )
    }

    @Test fun `a shell permission fails when the shell lacks it`() {
        val unmet = requirementProblem(
            profile(su = null, shizuku = "shell", backend = "Shizuku (adb)"),
            ToolRequirement(privilege = true, shellPermission = "android.permission.READ_SMS"),
        )
        assertNotNull(unmet)
        assertEquals("shellPermission", unmet!!.requirement)
        assertTrue(unmet.reason.contains("READ_SMS"))
    }

    @Test fun `root satisfies shell permissions the shell package was not granted`() {
        val p = profile(su = "/system/bin/su", backend = "/system/bin/su")
        assertNull(requirementProblem(p, ToolRequirement(shellPermission = "android.permission.READ_SMS")))
    }

    @Test fun `a cmd service missing from cmd -l is unavailable`() {
        val unmet = requirementProblem(profile(), ToolRequirement(privilege = true, cmdService = "bluetooth_manager"))
        assertNotNull(unmet)
        assertEquals("cmdService", unmet!!.requirement)
        assertTrue(unmet.reason.contains("bluetooth_manager"))
        assertNull(requirementProblem(profile(), ToolRequirement(cmdService = "wifi")))
    }

    @Test fun `an anyOf requirement passes through either cmd connectivity or the binder`() {
        val either = ToolRequirement(
            privilege = true,
            anyOf = listOf(ToolRequirement(cmdService = "connectivity"), ToolRequirement(shizuku = true)),
        )
        // su only, no Shizuku: cmd connectivity carries it.
        assertNull(
            requirementProblem(
                profile(su = "/system/bin/su", shizuku = "absent", backend = "/system/bin/su", services = listOf("connectivity")),
                either,
            ),
        )
        // Shizuku running, no cmd connectivity service: the binder carries it.
        assertNull(requirementProblem(profile(services = listOf("wifi")), either))
        // Neither route: report the alternatives with both fixes.
        val unmet = requirementProblem(
            profile(su = "/system/bin/su", shizuku = "stopped", backend = "/system/bin/su", services = listOf("wifi")),
            either,
        )
        assertNotNull(unmet)
        assertEquals("route", unmet!!.requirement)
        assertTrue(unmet.reason.contains("connectivity"))
        assertTrue(unmet.reason.contains("Shizuku"))
        assertTrue(unmet.fix.contains("Start Shizuku-Next"))
    }

    @Test fun `virtual display requirement reports the probe failure and fix`() {
        val unmet = requirementProblem(
            profile().copy(virtualDisplay = false, virtualDisplayError = "display service refused"),
            ToolRequirement(privilege = true, shizuku = true, virtualDisplay = true),
        )
        assertNotNull(unmet)
        assertEquals("virtualDisplay", unmet!!.requirement)
        assertEquals("display service refused", unmet.reason)
        assertTrue(unmet.fix.contains("Shizuku"))
        assertNull(
            requirementProblem(
                profile().copy(virtualDisplay = true),
                ToolRequirement(privilege = true, shizuku = true, virtualDisplay = true),
            ),
        )
    }

    @Test fun `virtual display flag round trips through profile json`() {
        val original = profile().copy(virtualDisplay = true, virtualDisplayError = null)
        val parsed = DeviceProfile.parse(original.toJson().toString())
        assertEquals(original, parsed)
        val failed = profile().copy(virtualDisplay = false, virtualDisplayError = "binder died")
        assertEquals(failed, DeviceProfile.parse(failed.toJson().toString()))
    }

    @Test fun `profile json round trips`() {
        val original = profile(su = "/system/bin/su", backend = "/system/bin/su")
        val parsed = DeviceProfile.parse(original.toJson().toString())
        assertEquals(original, parsed)
    }

    @Test fun `profile json round trips without a privileged backend`() {
        val original = profile(
            su = null, shizuku = "stopped", backend = null,
            services = emptyList(), shellPermissions = emptyList(), handlers = emptyMap(),
        )
        val parsed = DeviceProfile.parse(original.toJson().toString())
        assertEquals(original, parsed)
        assertFalse(parsed!!.privileged)
        assertFalse(parsed.root)
    }

    @Test fun `a broken profile file parses to null instead of throwing`() {
        assertNull(DeviceProfile.parse("not json"))
    }

    @Test fun `the cache key follows the privilege identity`() {
        val stopped = profileCacheKey("fp", 37, null, "stopped")
        val running = profileCacheKey("fp", 37, null, "root")
        val rooted = profileCacheKey("fp", 37, "/system/bin/su", "stopped")
        assertTrue(stopped != running)
        assertTrue(running != rooted)
        assertEquals(running, profileCacheKey("fp", 37, null, "root"))
    }

    @Test fun `unavailable tools serialize by name with reason and fix`() {
        val json = unavailableJson(
            mapOf(
                "device.cmd" to Unmet("privilege", "no backend", "start Shizuku"),
                "wifi.scan" to Unmet("cmdService", "cmd wifi missing", "no fix"),
            ),
        )
        assertEquals("no backend", json.getJSONObject("device.cmd").getString("reason"))
        assertEquals("start Shizuku", json.getJSONObject("device.cmd").getString("fix"))
        assertEquals(setOf("device.cmd", "wifi.scan"), json.keys().asSequence().toSet())
    }
}
