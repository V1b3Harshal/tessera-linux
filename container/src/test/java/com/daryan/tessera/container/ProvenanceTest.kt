// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProvenanceTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.root, "provenance.jsonl")

    @Test fun `a record survives a round trip`() {
        Provenance.append(file(), ProvenanceRecord(kind = "rootfs", id = "debian", digest = "sha256:abc", source = "registry.example"))
        val loaded = Provenance.load(file())
        assertEquals(1, loaded.size)
        assertEquals("debian", loaded[0].id)
        assertEquals("sha256:abc", loaded[0].digest)
        assertTrue(loaded[0].at > 0)
    }

    @Test fun `the newest record of a kind is the one reported`() {
        Provenance.append(file(), ProvenanceRecord(kind = "rootfs", id = "debian", digest = "sha256:old"))
        Provenance.append(file(), ProvenanceRecord(kind = "theme", id = "Orchis"))
        Provenance.append(file(), ProvenanceRecord(kind = "rootfs", id = "ubuntu", digest = "sha256:new"))
        assertEquals("sha256:new", Provenance.last(file(), "rootfs")?.digest)
        assertEquals(null, Provenance.last(file(), "gpu"))
    }

    @Test fun `an unreadable line is skipped rather than losing the rest`() {
        file().writeText("{\"kind\":\"rootfs\",\"id\":\"debian\"}\nnot json\n")
        assertEquals("debian", Provenance.load(file()).single().id)
    }

    @Test fun `a missing file is empty, not an error`() {
        assertEquals(emptyList<ProvenanceRecord>(), Provenance.load(file()))
    }

    @Test fun `the log stays bounded and keeps the newest entries`() {
        val big = "x".repeat(4096)
        repeat(100) { i -> Provenance.append(file(), ProvenanceRecord(kind = "rootfs", id = "d$i", digest = big)) }
        assertTrue(file().length() <= Provenance.MAX_BYTES + 8 * 1024)
        assertEquals("d99", Provenance.load(file()).last().id)
        assertEquals(false, File(file().parentFile, "${file().name}.tmp").exists())
    }
}
