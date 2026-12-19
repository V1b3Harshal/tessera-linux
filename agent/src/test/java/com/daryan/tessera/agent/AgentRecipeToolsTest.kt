// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Pins the shell recipes' parsing and command building: every write in AgentRecipeTools verifies
 * its result against these parsers, so a format change has to fail here before it can let a
 * write report success it did not achieve.
 */
class AgentRecipeToolsTest {
    @Test fun `wifi status parses the connected line`() {
        val sample = """
            Wifi is enabled
            Wifi scanning is only available when wifi is enabled
            ==== ClientModeManager instance: ConcreteClientModeManager{id=201661593 iface=wlan0 role=ROLE_CLIENT_PRIMARY} ====
            Wifi is connected to "Airtel_Abhinav"
            WifiInfo: SSID: "Airtel_Abhinav", BSSID: 0e:36:23:dc:72:f9, IP: /192.168.1.16, RSSI: -50, Link speed: 51Mbps, Frequency: 2437MHz
        """.trimIndent()
        val status = parseWifiStatus(sample)!!
        assertTrue(status.enabled)
        assertEquals("Airtel_Abhinav", status.connected)
        assertEquals("192.168.1.16", status.ip)
        assertEquals(-50, status.rssi)
        assertEquals(51, status.linkSpeedMbps)
        assertEquals(2437, status.frequencyMhz)
    }

    @Test fun `wifi disabled has no connection`() {
        val status = parseWifiStatus("Wifi is disabled\nWifi scanning is only available when wifi is enabled")!!
        assertFalse(status.enabled)
        assertNull(status.connected)
    }

    @Test fun `wifi status without a state line is rejected`() {
        assertNull(parseWifiStatus("ClientModeManager: idle"))
    }

    @Test fun `saved wifi networks merge transition security types by id`() {
        val sample = """
            Network Id      SSID                         Security type
            0            Airtel_Abhinav                   wpa2-psk
            0            Airtel_Abhinav                   wpa3-sae^
            1            AndroidAP_6694                   wpa2-psk
            2            Tweaks 69                        open
            2            Tweaks 69                        owe^
        """.trimIndent()
        val networks = parseWifiNetworks(sample)
        assertEquals(3, networks.size)
        assertEquals(WifiNetworkEntry(0, "Airtel_Abhinav", listOf("wpa2-psk", "wpa3-sae")), networks[0])
        assertEquals(listOf("open", "owe"), networks[2].security)
        assertEquals("Tweaks 69", networks[2].ssid)
    }

    @Test fun `wifi connect command quotes an ssid and passphrase`() {
        val command = buildWifiConnectCommand("Cafe's Wi-Fi", "wpa2", "p@ss word", hidden = true, autojoin = false)
        assertEquals("cmd wifi connect-network 'Cafe'\\''s Wi-Fi' wpa2 'p@ss word' -h -d", command)
    }

    @Test fun `open networks need no passphrase and emit no password word`() {
        assertEquals("cmd wifi connect-network Guest open", buildWifiConnectCommand("Guest", "open", "", false, true))
    }

    @Test fun `secured networks require a password`() {
        assertThrows(IllegalArgumentException::class.java) { buildWifiConnectCommand("Cafe", "wpa2", "", false, true) }
        assertThrows(IllegalArgumentException::class.java) { buildWifiConnectCommand("Cafe", "bogus", "x", false, true) }
        assertThrows(IllegalArgumentException::class.java) { buildWifiConnectCommand("Cafe\n", "open", "", false, true) }
    }

    @Test fun `firewall parsers read chain airplane and package bits`() {
        assertEquals(true, parseChain3("chain:enabled"))
        assertEquals(false, parseChain3("chain:disabled"))
        assertNull(parseChain3("unknown"))
        assertEquals(true, parseAirplane("enabled"))
        assertEquals(false, parseAirplane("disabled"))
        assertEquals(false, parsePackageNetworking("com.example.app:deny", "com.example.app"))
        assertEquals(true, parsePackageNetworking("com.example.app:allow", "com.example.app"))
        assertNull(parsePackageNetworking("com.other:allow", "com.example.app"))
    }

    @Test fun `night mode parser handles all uimode outputs`() {
        assertEquals("yes", parseNightMode("Night mode: yes"))
        assertEquals("custom_schedule", parseNightMode("Night mode: custom_schedule"))
        assertNull(parseNightMode("usage: cmd uimode night yes|no"))
    }

    @Test fun `force dark parser keeps key values and drops unset markers`() {
        val parsed = parseForceDark("prop=true\nglobal=null\nsecure_hwui=1\n")
        assertEquals("true", parsed["prop"])
        assertNull(parsed["global"])
        assertEquals("1", parsed["secure_hwui"])
    }

    @Test fun `marked sections and display parser read wm and brightness`() {
        val text = """
            @@size
            Physical size: 1272x2772
            Override size: 1080x2400
            @@density
            Physical density: 450
            Override density: 420
            @@brightness
            51.20928
            @@nits
            120.44542
            @@min
            null
            @@peak
            120.0
        """.trimIndent()
        val info = parseDisplayInfo(parseMarkedSections(text))
        assertEquals("1272x2772", info.physicalSize)
        assertEquals("1080x2400", info.overrideSize)
        assertEquals(450, info.physicalDensity)
        assertEquals(420, info.overrideDensity)
        assertEquals(51.20928, info.brightnessPercent!!, 0.0001)
        assertEquals(120.44542, info.brightnessNits!!, 0.0001)
        assertNull(info.minRefreshRate)
        assertEquals("120.0", info.peakRefreshRate)
    }

    @Test fun `battery parser maps status health and charging sources`() {
        val sample = """
            Current Battery Service state:
              AC powered: false
              USB powered: true
              Wireless powered: false
              status: 2
              health: 2
              present: true
              level: 85
              scale: 100
              voltage: 4298
              temperature: 229
        """.trimIndent()
        val battery = parseBattery(sample)
        assertEquals(85, battery.level)
        assertEquals(100, battery.scale)
        assertEquals("charging", battery.status)
        assertEquals("good", battery.health)
        assertEquals(22.9, battery.temperatureC!!, 0.0001)
        assertEquals(4298, battery.voltageMv)
        assertEquals(true, battery.usbPowered)
        assertEquals(false, battery.acPowered)
        assertEquals(85, battery.toJson().getInt("percent"))
    }

    @Test fun `app ops parser separates uid modes from per-op lines`() {
        val sample = """
            Uid mode: COARSE_LOCATION: ignore
            FINE_LOCATION: ignore
            CAMERA: allow; time=+2s3ms ago
            No operations.
        """.trimIndent()
        val snapshot = parseAppOps(sample)
        assertEquals("ignore", snapshot.uidModes["COARSE_LOCATION"])
        assertEquals("ignore", snapshot.ops["FINE_LOCATION"])
        assertEquals("allow", snapshot.ops["CAMERA"])
        assertFalse(snapshot.ops.containsKey("No"))
    }

    @Test fun `standby bucket parses numeric and named answers`() {
        assertEquals(StandbyBucket(20, "working_set"), parseStandbyBucket("20"))
        assertEquals(StandbyBucket(10, "active"), parseStandbyBucket("active\n"))
        assertEquals(StandbyBucket(5, "exempted"), parseStandbyBucket("5"))
        assertEquals(StandbyBucket(20, "working_set"), parseStandbyBucket("working"))
        assertNull(parseStandbyBucket("not-a-bucket"))
    }

    @Test fun `device idle whitelist matches the package column`() {
        val list = "system-excidle,com.example.app,10123\nuser,com.other.app,10124\n"
        assertTrue(parseDeviceIdleWhitelist(list, "com.example.app"))
        assertFalse(parseDeviceIdleWhitelist(list, "com.missing.app"))
    }

    @Test fun `package and path validators reject shell and traversal inputs`() {
        assertEquals("com.example.app_2", requirePackageName("com.example.app_2"))
        assertThrows(IllegalArgumentException::class.java) { requirePackageName("com.example;rm -rf") }
        assertThrows(IllegalArgumentException::class.java) { requirePackageName("") }

        assertEquals("/data/local/tmp/a b", privilegedPath("/data/local/tmp/a b"))
        assertThrows(IllegalArgumentException::class.java) { privilegedPath("relative/path") }
        assertThrows(IllegalArgumentException::class.java) { privilegedPath("/data/../etc/passwd") }
        assertThrows(IllegalArgumentException::class.java) { privilegedPath("/data/\nrm") }
        assertThrows(IllegalArgumentException::class.java) { privilegedPath("/", allowRoot = false) }
        assertThrows(IllegalArgumentException::class.java) { requireOpName("CAMERA; reboot") }
        assertThrows(IllegalArgumentException::class.java) { validateUser(100) }
    }

    @Test fun `stat parser reads the pipe-delimited fields`() {
        val stat = parseStat("directory|20480|771|shell|shell|1797635789")
        assertNotNull(stat)
        assertEquals("directory", stat!!.type)
        assertEquals(20480, stat.size)
        assertEquals("771", stat.permissions)
        assertEquals("shell", stat.owner)
        assertEquals("shell", stat.group)
        assertEquals(1797635789, stat.mtime)
        assertNull(parseStat("garbage"))
    }

    @Test fun `privileged read decodes text truncates and flags binary`() {
        val text = "hello world".toByteArray()
        val decoded = decodePrivilegedRead(Base64.getEncoder().encodeToString(text), 5)
        assertEquals("hello", decoded.text)
        assertTrue(decoded.truncated)
        assertFalse(decoded.binary)

        val binary = byteArrayOf(1, 0, 2, 3)
        val bin = decodePrivilegedRead(Base64.getEncoder().encodeToString(binary), 10)
        assertTrue(bin.binary)
        assertTrue(bin.bytes.contentEquals(binary))
        assertEquals("", bin.text)
    }

    @Test fun `am start builds quoted typed extras and validates inputs`() {
        val extras = JSONObject()
            .put("android.intent.extra.TEXT", "two words's")
            .put("flag", true)
            .put("count", 3)
        val command = buildAmStart(
            action = "android.settings.SETTINGS",
            component = "com.android.settings/.Settings",
            data = "package:com.example.app",
            extras = extras,
            user = 0,
        )
        assertTrue(command.startsWith("am start --user 0 -a android.settings.SETTINGS -n com.android.settings/.Settings -d package:com.example.app "))
        assertTrue(command.contains("--es android.intent.extra.TEXT 'two words'\\''s'"))
        assertTrue(command.contains("--ez flag true"))
        assertTrue(command.contains("--ei count 3"))
        assertThrows(IllegalArgumentException::class.java) {
            buildAmStart(null, null, null, JSONObject(), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildAmStart(null, "not a component", null, JSONObject(), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            buildAmStart("bad action", null, null, JSONObject(), 0)
        }
    }

    @Test fun `am broadcast requires an action and am errors fail the call`() {
        val command = buildAmBroadcast("android.intent.action.VIEW", null, "https://example.com/a b", JSONObject(), 10)
        assertEquals("am broadcast --user 10 -a android.intent.action.VIEW -d 'https://example.com/a b'", command)
        assertThrows(IllegalStateException::class.java) {
            checkAmOutput("Starting: Intent { act=x }\nError type 3\nError: Activity class does not exist.")
        }
        checkAmOutput("Starting: Intent { act=x }\nStatus: ok")
    }

    @Test fun `saved wifi binder lines dedupe preferring the keyed copy and sort by ssid`() {
        val lines = listOf(
            "Zeta\u001f\u001fWPA2",
            "alpha\u001f\u001fWPA2",
            "alpha\u001fsecret123\u001fWPA2",
            "OpenNet\u001f\u001fOpen",
            "malformed-line",
            "\u001fghost\u001fWPA2",
        )
        val entries = parseSavedWifiEntries(lines)
        assertEquals(listOf("alpha", "OpenNet", "Zeta"), entries.map { it.ssid })
        assertEquals("secret123", entries.first().password)
        assertEquals("Open", entries[1].security)
        assertEquals("", entries[2].password)
    }

    @Test fun `package uid parser reads pm output and rejects other packages`() {
        val text = "package:com.example.app uid:10501\npackage:com.other uid:10502\n"
        assertEquals(10501, parsePackageUid(text, "com.example.app"))
        assertEquals(10502, parsePackageUid(text, "com.other"))
        assertNull(parsePackageUid(text, "com.absent"))
        assertNull(parsePackageUid("package:com.example.app\n", "com.example.app"))
    }

    @Test fun `firewall rule parser maps allow default and deny`() {
        assertEquals(true, parseFirewallRule(FIREWALL_RULE_DENY))
        assertEquals(false, parseFirewallRule(FIREWALL_RULE_ALLOW))
        assertEquals(false, parseFirewallRule(0))
        assertNull(parseFirewallRule(9))
    }

    @Test fun `rate formatter keeps whole numbers intact`() {
        assertEquals("60", formatRate(60.0))
        assertEquals("59.94", formatRate(59.94))
    }
}
