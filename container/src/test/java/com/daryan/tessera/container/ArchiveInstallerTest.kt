// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * The gate every archive passes before root or PRoot unpacks it. The important failures are the
 * quiet ones: a digest that does not match, or an entry that escapes, must be a reason and not
 * an empty "fine" that lets the extraction proceed.
 */
class ArchiveInstallerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun header(name: String, type: Char = '0', link: String = ""): ByteArray {
        val h = ByteArray(512)
        fun put(text: String, offset: Int) {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            bytes.copyInto(h, offset, 0, minOf(bytes.size, 100))
        }
        put(name, 0)
        put("0000644", 100)
        put("0000000", 108)
        put("0000000", 116)
        put("00000000000", 124)
        put("00000000000", 136)
        h[156] = type.code.toByte()
        put(link, 157)
        put("ustar", 257)
        h.fill(' '.code.toByte(), 148, 156)
        put(h.sumOf { it.toInt() and 0xff }.toString(8).padStart(6, '0'), 148)
        return h
    }

    private fun archive(name: String, type: Char = '0', link: String = ""): File {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz ->
            gz.write(header(name, type, link))
            gz.write(ByteArray(1024))
        }
        return tmp.newFile().apply { writeBytes(out.toByteArray()) }
    }

    @Test fun `a clean archive passes`() {
        assertNull(ArchiveInstaller.plain.check(archive("usr/bin/env")))
    }

    @Test fun `an entry that escapes the target is refused with its name`() {
        val reason = ArchiveInstaller.plain.check(archive("../../etc/shadow"))
        assertNotNull(reason)
        assertTrue(reason.orEmpty().contains("etc/shadow") || reason.orEmpty().contains("escape"))
    }

    @Test fun `a symlink that points outside is refused`() {
        assertNotNull(ArchiveInstaller.plain.check(archive("usr/lib/link", type = '2', link = "../../../etc")))
    }

    @Test fun `a digest mismatch is refused even when the archive is safe`() {
        val installer = ArchiveInstaller(digestMatches = { _, _ -> false })
        assertNotNull(installer.check(archive("usr/bin/env"), digest = "sha256:00"))
    }

    @Test fun `a matching digest leaves a safe archive alone`() {
        var asked: String? = null
        val installer = ArchiveInstaller(digestMatches = { _, digest -> asked = digest; true })
        assertNull(installer.check(archive("usr/bin/env"), digest = "sha256:ab"))
        assertTrue(asked == "sha256:ab")
    }

    @Test fun `a missing archive is a reason, not a crash`() {
        assertNotNull(ArchiveInstaller.plain.check(File(tmp.root, "nope.tar.gz")))
    }

    @Test fun `a file that is not a tar is a reason`() {
        val junk = tmp.newFile().apply { writeText("this is not an archive") }
        assertNotNull(ArchiveInstaller.plain.check(junk))
    }
}
