// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.container.HostStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import com.daryan.tessera.core.BackendMode

/**
 * The mode-follows-the-system rule, without a phone: it is the rule that decides whether a
 * reinstalled app finds the Linux it had before, or demands another download.
 */
class HostStateTest {
    private val saved = mutableListOf<Pair<BackendMode, Boolean>>()
    private val paths = ContainerPaths(
        nativeLibDir = File("/lib"),
        filesDir = File("/files"),
        cacheDir = File("/cache"),
        prootRootfs = File("/files/rootfs"),
        chrootRootfs = File("/data/local/tessera/rootfs"),
    )

    private fun state(initial: BackendMode = BackendMode.PROOT, chosen: Boolean = false) =
        HostState(initial, chosen) { mode, user -> saved += mode to user }

    private fun found(proot: Boolean = false, chroot: Boolean? = null, su: String? = "/system/bin/su") =
        HostStatus(prootBinary = true, prootRootfs = proot, chrootRootfs = chroot, su = su, phantomProcessLimit = true)

    @Test fun `a fresh app starts on PRoot and knows nothing until it probes`() {
        val host = state()
        assertEquals(BackendMode.PROOT, host.mode.value)
        assertNull("no probe, no status", host.status.value)
    }

    @Test fun `finding a chroot system moves a PRoot app to it`() {
        val host = state()
        host.observed(found(proot = false, chroot = true))

        assertEquals(BackendMode.CHROOT, host.mode.value)
        assertEquals("the move is persisted, and not as the user's pick", listOf(BackendMode.CHROOT to false), saved)
        assertFalse(host.chosen)
    }

    @Test fun `finding PRoot installed moves a chroot app back to it`() {
        val host = state(initial = BackendMode.CHROOT)
        host.observed(found(proot = true, chroot = false))

        assertEquals(BackendMode.PROOT, host.mode.value)
    }

    @Test fun `a mode the user picked survives both engines being found`() {
        val host = state(initial = BackendMode.PROOT, chosen = true)
        host.observed(found(proot = true, chroot = true))

        assertEquals(BackendMode.PROOT, host.mode.value)
        assertTrue("a pick is not an observation", saved.isEmpty())
    }

    @Test fun `a system removed behind the app's back does not change a picked mode`() {
        val host = state(initial = BackendMode.CHROOT, chosen = true)
        host.observed(found(proot = true, chroot = null, su = null))

        assertEquals("the user decided; the probe just reports", BackendMode.CHROOT, host.mode.value)
        assertNull(host.status.value?.chrootRootfs)
    }

    @Test fun `choosing a mode records it as the user's`() {
        val host = state()
        host.choose(BackendMode.CHROOT)

        assertEquals(BackendMode.CHROOT, host.mode.value)
        assertTrue(host.chosen)
        assertEquals(listOf(BackendMode.CHROOT to true), saved)
        // And a later probe finding only PRoot leaves it alone.
        host.observed(found(proot = true, chroot = false))
        assertEquals(BackendMode.CHROOT, host.mode.value)
    }

    @Test fun `probing again forgets the last answer first`() {
        val host = state()
        host.observed(found(proot = true))
        assertEquals(true, host.status.value?.prootRootfs)

        host.beginProbe()

        assertNull(host.status.value)
    }

    @Test fun `the installed check reads the mode's own system`() {
        val host = state(initial = BackendMode.CHROOT)
        host.observed(found(proot = true, chroot = true))

        assertEquals(true to "Debian at /data/local/tessera/rootfs", host.linux(paths))
        host.choose(BackendMode.PROOT)
        assertEquals(true to "Debian at /files/rootfs", host.linux(paths))
        host.observed(found(proot = false, chroot = true))
        assertEquals("PRoot with no system says so, even with chroot installed", false to "Not installed in app storage.", host.linux(paths))
        // Chroot can only be checked through su; without it Setup says so rather than "missing".
        val chrootHost = state(initial = BackendMode.CHROOT, chosen = true)
        chrootHost.observed(found(proot = false, chroot = null, su = null))
        assertEquals(
            false to "Root access not found, so it couldn't be checked.",
            chrootHost.linux(paths),
        )
    }
}
