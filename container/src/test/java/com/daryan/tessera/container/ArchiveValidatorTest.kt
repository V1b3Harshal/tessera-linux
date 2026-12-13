// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import com.daryan.tessera.core.ArchiveValidator
import com.daryan.tessera.core.UnsafeArchiveException

class ArchiveValidatorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun header(
        name: String,
        size: Long = 0,
        type: Char = '0',
        mode: String = "0000644",
        link: String = "",
    ): ByteArray {
        val h = ByteArray(512)
        fun put(text: String, offset: Int) {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            bytes.copyInto(h, offset, 0, minOf(bytes.size, 100))
        }
        put(name, 0)
        put(mode, 100)
        put("0000000", 108)
        put("0000000", 116)
        put(size.toString(8).padStart(11, '0'), 124)
        put("00000000000", 136)
        h[156] = type.code.toByte()
        put(link, 157)
        put("ustar", 257)
        // The validator does not check the checksum, but a real header has one.
        h.fill(' '.code.toByte(), 148, 156)
        put(sum(h).toString(8).padStart(6, '0'), 148)
        return h
    }

    private fun sum(h: ByteArray): Int = h.sumOf { it.toInt() and 0xff }

    private fun block(data: ByteArray): ByteArray {
        val pad = (512 - data.size % 512) % 512
        return data + ByteArray(pad)
    }

    private fun archive(vararg entries: Pair<ByteArray, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        entries.forEach { (h, data) -> out.write(h); out.write(block(data)) }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun paxRecord(key: String, value: String): ByteArray {
        val body = "$key=$value\n"
        var length = body.length + 2
        while (length != body.length + 1 + length.toString().length) length = body.length + 1 + length.toString().length
        return "$length $body".toByteArray()
    }

    private var sequence = 0

    private fun validated(bytes: ByteArray) {
        val file = tmp.newFile("ok-${sequence++}.tar.gz")
        GZIPOutputStream(file.outputStream()).use { it.write(bytes) }
        ArchiveValidator.validate(file)
    }

    private fun rejects(bytes: ByteArray) {
        val file = tmp.newFile("bad-${sequence++}.tar.gz")
        GZIPOutputStream(file.outputStream()).use { it.write(bytes) }
        val error = assertThrows(UnsafeArchiveException::class.java) { ArchiveValidator.validate(file) }
        assertTrue(error.message!!.isNotBlank())
    }

    @Test fun `a normal system archive passes`() {
        validated(
            archive(
                header("rootfs/", type = '5') to ByteArray(0),
                header("rootfs/etc/") to ByteArray(0),
                header("rootfs/etc/hostname") to "tessera\n".toByteArray(),
                header("rootfs/usr/bin/env", mode = "0000755") to "#!/bin/sh\n".toByteArray(),
                header("rootfs/bin", type = '2', link = "usr/bin") to ByteArray(0),
                header("rootfs/usr/bin/sh", type = '1', link = "usr/bin/dash") to ByteArray(0),
            ),
        )
    }

    @Test fun `absolute paths are refused`() = rejects(archive(header("/etc/shadow") to ByteArray(0)))

    @Test fun `parent traversal is refused`() =
        rejects(archive(header("rootfs/../../etc/shadow") to ByteArray(0)))

    @Test fun `a symlink out of the archive is refused`() =
        rejects(archive(header("rootfs/link", type = '2', link = "../../etc/shadow") to ByteArray(0)))

    @Test fun `devices and fifos are refused`() {
        rejects(archive(header("rootfs/dev/null", type = '3') to ByteArray(0)))
        rejects(archive(header("rootfs/run/pipe", type = '6') to ByteArray(0)))
    }

    @Test fun `setuid entries are refused`() =
        rejects(archive(header("rootfs/usr/bin/passwd", mode = "0004755") to ByteArray(0)))

    @Test fun `a pax path override cannot smuggle an absolute path`() {
        val pax = paxRecord("path", "/etc/shadow")
        rejects(archive(header("PaxHeader", size = pax.size.toLong(), type = 'x') to pax, header("x") to ByteArray(0)))
    }

    @Test fun `a truncated header is refused`() {
        val file = tmp.newFile("truncated.tar.gz")
        GZIPOutputStream(file.outputStream()).use { it.write(ByteArray(100)) }
        assertThrows(UnsafeArchiveException::class.java) { ArchiveValidator.validate(file) }
    }

    @Test fun `declared size is bounded`() {
        val bytes = archive(header("rootfs/big", size = 4096) to ByteArray(4096))
        val file = tmp.newFile("big.tar.gz")
        GZIPOutputStream(file.outputStream()).use { it.write(bytes) }
        assertThrows(UnsafeArchiveException::class.java) {
            ArchiveValidator.validate(file, ArchiveValidator.Limits(maxTotalBytes = 1024))
        }
    }

    @Test fun `entry count is bounded`() {
        val bytes = archive(header("a") to ByteArray(0), header("b") to ByteArray(0), header("c") to ByteArray(0))
        val file = tmp.newFile("many.tar.gz")
        GZIPOutputStream(file.outputStream()).use { it.write(bytes) }
        assertThrows(UnsafeArchiveException::class.java) {
            ArchiveValidator.validate(file, ArchiveValidator.Limits(maxEntries = 2))
        }
    }

    @Test fun `a resolved path stays inside its root`() {
        val root = tmp.newFolder("root")
        val inside = ArchiveValidator.resolveInside(root, "a/b")
        assertTrue(inside.path.startsWith(root.canonicalPath))
        assertThrows(IllegalStateException::class.java) { ArchiveValidator.resolveInside(root, "../out") }
    }
}
