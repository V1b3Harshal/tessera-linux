// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The debloat plan an agent (or the user) writes, as [Debloat] reads it. */
class LabDebloatParseTest {
    @Test
    fun `a bare package is uninstalled for this user`() {
        assertEquals(
            listOf(Debloat.Spec("com.vendor.bloat", Debloat.Action.UNINSTALL)),
            Debloat.parse("com.vendor.bloat"),
        )
    }

    @Test
    fun `an action and a package are one line`() {
        assertEquals(
            listOf(
                Debloat.Spec("com.vendor.bloat", Debloat.Action.DISABLE),
                Debloat.Spec("com.vendor.other", Debloat.Action.RESTORE),
            ),
            Debloat.parse("disable com.vendor.bloat\nRESTORE   com.vendor.other"),
        )
    }

    @Test
    fun `comments and blank lines are not packages`() {
        assertEquals(
            listOf(Debloat.Spec("com.vendor.bloat", Debloat.Action.UNINSTALL)),
            Debloat.parse("# what this list does\n\n// and why\ncom.vendor.bloat\n"),
        )
    }

    @Test
    fun `an action with no package is dropped, not run on nothing`() {
        assertTrue(Debloat.parse("disable\nuninstall\n").isEmpty())
    }

    @Test
    fun `a JSON array is the same plan`() {
        assertEquals(
            listOf(
                Debloat.Spec("com.vendor.bloat", Debloat.Action.DISABLE),
                Debloat.Spec("com.vendor.string", Debloat.Action.UNINSTALL),
            ),
            Debloat.parse("""[{"package":"com.vendor.bloat","action":"disable"},"com.vendor.string"]"""),
        )
    }

    @Test
    fun `a JSON entry without a package is left out`() {
        assertEquals(
            listOf(Debloat.Spec("com.vendor.kept", Debloat.Action.UNINSTALL)),
            Debloat.parse("""[{"action":"disable"},{"pkg":"com.vendor.kept"}]"""),
        )
    }
}
