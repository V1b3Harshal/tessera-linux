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

    private fun entry(dir: File, id: String, port: Int, display: Int, vnc: Int) =
        File(dir, id).writeText("$port $display $vnc 10 11 12\n")

    @Test fun `reads entries by id and by port`() {
        val dir = tmp.newFolder("displays")
        entry(dir, "d1-100", 6080, 90, 5900)
        entry(dir, "d2-200", 6081, 91, 5901)
        val registry = DisplayServer.Registry(dir)
        assertEquals(2, registry.all().size)
        assertEquals("d2-200", registry.resolve(6081)?.id)
        assertEquals(91, registry.resolve("d2-200")?.display)
        assertEquals(5900, registry.resolve("d1-100")?.vnc)
    }

    @Test fun `ignores malformed and foreign files`() {
        val dir = tmp.newFolder("displays")
        entry(dir, "d1-100", 6080, 90, 5900)
        File(dir, "d2-200").writeText("not numbers")
        File(dir, "d3-300").writeText("6082 92")
        File(dir, ".lock").writeText("")
        File(dir, "notes.txt").writeText("6083 93 5903 1 2 3")
        val registry = DisplayServer.Registry(dir)
        assertEquals(listOf("d1-100"), registry.all().map { it.id })
        assertNull(registry.resolve(6082))
        assertTrue(registry.resolve("nope") == null)
    }
}
