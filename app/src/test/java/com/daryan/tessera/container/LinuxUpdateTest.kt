// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxUpdateTest {
    @Test fun `checking simulates and changes nothing`() {
        val script = LinuxUpdate.checkScript()
        assertTrue(script, "apt-get update" in script)
        assertTrue(script, "apt-get -s" in script)
        assertTrue(script, "DEBIAN_FRONTEND=noninteractive" in script)
        assertFalse(script, "apt-get -y" in script)
    }

    @Test fun `updating keeps configs and never removes packages`() {
        val script = LinuxUpdate.updateScript()
        assertTrue(script, "dpkg --configure -a" in script)
        assertTrue(script, "apt-get update" in script)
        assertTrue(script, "apt-get -y" in script)
        assertTrue(script, "--force-confold" in script)
        assertTrue(script, " upgrade" in script)
        assertFalse(script, "full-upgrade" in script)
        assertFalse(script, "autoremove" in script)
    }

    @Test fun `the count comes from apt's last summary`() {
        assertEquals(0, LinuxUpdate.count("0 upgraded, 0 newly installed, 0 to remove and 0 not upgraded."))
        assertEquals(7, LinuxUpdate.count("The following packages will be upgraded:\n  bash curl\n7 upgraded, 1 newly installed, 0 to remove"))
    }
}
