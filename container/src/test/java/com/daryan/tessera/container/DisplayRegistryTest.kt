// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DisplayRegistryTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun entry(dir: File, id: String, display: Int, vnc: Int) =
        File(dir, id).writeText("0 $display $vnc 10 11 0\n")

    @Test fun `reads entries by id with their display and vnc port`() {
        val dir = tmp.newFolder("displays")
        entry(dir, "d1-100", 90, 5900)
        entry(dir, "d2-200", 91, 5901)
        val registry = DisplayServer.Registry(dir)
        assertEquals(2, registry.all().size)
        assertEquals(5901, registry.resolve("d2-200")?.vnc)
        assertEquals(91, registry.resolve("d2-200")?.display)
        assertEquals(5900, registry.resolve("d1-100")?.vnc)
    }

    @Test fun `a newer record owns a port an old leftover also claims`() {
        val dir = tmp.newFolder("displays")
        entry(dir, "d1-100", 0, 5900)
        entry(dir, "d2-200", 0, 5900)
        val registry = DisplayServer.Registry(dir)
        assertEquals(listOf("d2-200"), registry.all().map { it.id })
        assertNull(registry.resolve("d1-100"))
    }

    @Test fun `ignores malformed and foreign files`() {
        val dir = tmp.newFolder("displays")
        entry(dir, "d1-100", 90, 5900)
        File(dir, "d2-200").writeText("not numbers")
        File(dir, "d3-300").writeText("6082 92")
        File(dir, ".lock").writeText("")
        File(dir, "notes.txt").writeText("6083 93 5903 1 2 3")
        val registry = DisplayServer.Registry(dir)
        assertEquals(listOf("d1-100"), registry.all().map { it.id })
        assertNull(registry.resolve("d2-200"))
        assertTrue(registry.resolve("nope") == null)
    }
}
