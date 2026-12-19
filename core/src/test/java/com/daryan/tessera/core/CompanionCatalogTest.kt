// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The generated companion catalogue is the contract the MCP tools read; pin its shape. */
class CompanionCatalogTest {
    @Test fun `all three companions are catalogued`() {
        assertEquals(listOf("shizuku-next", "ashell", "avnc"), CompanionCatalog.apps.map { it.id })
        CompanionCatalog.apps.forEach { app ->
            assertTrue("${app.id} needs a package", app.packageName.isNotBlank())
            assertTrue("${app.id} needs an upstream repo", app.upstream.repo.startsWith("https://"))
        }
    }

    @Test fun `shizuku-next exposes its switches and launch extras`() {
        val app = CompanionCatalog.shizukuNext
        assertNotNull(app)
        app!!
        assertEquals("moe.shizuku.privileged.api", app.packageName)
        assertTrue(app.screens.isNotEmpty())
        val switches = app.switches.associateBy { it.id }
        assertEquals("start-stop", switches.getValue("SERVICE").control)
        assertEquals("watchdog", switches.getValue("WATCHDOG").control)
        assertEquals("setting", switches.getValue("USB_DEBUGGING").control)
        assertEquals("adb_enabled", switches.getValue("USB_DEBUGGING").settingKey)
        assertEquals("global", switches.getValue("USB_DEBUGGING").settingNamespace)
        assertEquals("firewall", switches.getValue("FIREWALL").control)
        assertEquals("setting", switches.getValue("DEVELOPER_OPTIONS").control)
        assertEquals("adb_wifi_enabled", switches.getValue("WIRELESS_DEBUGGING").settingKey)
        // UI-only LabSwitches have no exported control; the catalogue says so rather than guessing.
        assertEquals("ui", switches.getValue("HIDING").control)
        assertTrue(app.launchScreens.any { it.id == "shell" && it.extra == "open_shell" })
        assertTrue(app.launchScreens.any { it.id == "pairing" && it.extra == "show_pairing_dialog" })
        assertEquals("moe.shizuku.privileged.api.START", app.actions["start"])
        assertEquals("moe.shizuku.privileged.api.WATCHDOG_STATUS", app.actions["watchdogStatus"])
    }

    @Test fun `shizuku actions resolve from the catalogue`() {
        assertEquals("moe.shizuku.privileged.api.START", ShizukuNext.action("start", "START"))
        assertEquals("moe.shizuku.privileged.api.WATCHDOG_ON", ShizukuNext.action("watchdogOn", "WATCHDOG_ON"))
        assertTrue(ShizukuNext.launchScreens().map { it.id }.containsAll(listOf("home", "pairing", "shell")))
    }

    @Test fun `ashell screens come from its deeplink constants`() {
        val app = CompanionCatalog.shellApp
        assertNotNull(app)
        app!!
        val screens = app.screens.associateBy { it.id }
        assertEquals("in.hridayan.ashell.ACTION_OPEN_LOGCAT", screens.getValue("logcat").action)
        assertEquals("in.hridayan.ashell.ACTION_OPEN_AI_AGENT", screens.getValue("ai").action)
        assertEquals("in.hridayan.ashell.ACTION_OPEN_PORTS", screens.getValue("ports").action)
        assertTrue(ShellApp.screens().map { it.first }.containsAll(listOf("shell", "logcat", "ai", "ports")))
        assertTrue(app.links.contains("https://ashellyou.com/connect"))
    }

    @Test fun `avnc is the viewer for vnc uris`() {
        val app = CompanionCatalog.avnc
        assertNotNull(app)
        assertEquals("com.gaurav.avnc", app?.packageName)
        assertFalse(app!!.store.isBlank())
    }

    @Test fun `version matching compares the release prefix`() {
        assertTrue(CompanionCatalog.sameVersion("14.0.46-next", "14.0.46"))
        assertTrue(CompanionCatalog.sameVersion("v8.2.0-alpha02", "8.2.0"))
        assertFalse(CompanionCatalog.sameVersion("14.0.45-next", "14.0.46"))
        assertFalse(CompanionCatalog.sameVersion(null, "14.0.46"))
    }
}
