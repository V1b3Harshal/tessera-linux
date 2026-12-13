// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

class UnsafeArchiveException(message: String, val entry: String? = null) : IOException(message)

object ArchiveValidator {
    data class Limits(
        val maxEntries: Int = 200_000,
        val maxTotalBytes: Long = 64L * 1024 * 1024 * 1024,
        val maxPathBytes: Int = 4096,
    )

    private const val BLOCK = 512

    fun validate(file: File, limits: Limits = Limits()) {
        require(limits.maxEntries >= 0 && limits.maxTotalBytes >= 0 && limits.maxPathBytes > 0)
        BufferedInputStream(file.inputStream(), 1 shl 16).use { buffered ->
            val sniffed = PushbackInputStream(buffered, 2)
            val magic = ByteArray(2)
            val count = sniffed.read(magic)
            if (count > 0) sniffed.unread(magic, 0, count)
            val input = if (count == 2 && magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte()) {
                GZIPInputStream(sniffed, 1 shl 16)
            } else {
                sniffed
            }
            input.use { validateTar(it, limits) }
        }
    }

    fun resolveInside(root: File, path: String): File {
        val base = root.canonicalFile
        val child = File(base, path).canonicalFile
        if (child != base && !child.path.startsWith(base.path + File.separator)) {
            throw IllegalStateException("Path escapes ${root.path}: $path")
        }
        return child
    }

    private fun validateTar(input: InputStream, limits: Limits) {
        var entries = 0
        var total = 0L
        var zeroBlocks = 0
        var longName: String? = null
        var longLink: String? = null
        val globalPax = mutableMapOf<String, String>()
        var localPax = emptyMap<String, String>()
        val header = ByteArray(BLOCK)

        while (true) {
            val got = readBlock(input, header)
            if (got == 0) return
            if (got != BLOCK) unsafe("Truncated tar header")
            if (header.all { it == 0.toByte() }) {
                if (++zeroBlocks == 2) return
                continue
            }
            if (zeroBlocks != 0) unsafe("Non-empty block after tar terminator")

            entries++
            if (entries > limits.maxEntries) unsafe("Archive has more than ${limits.maxEntries} entries")

            val rawName = field(header, 0, 100)
            val prefix = field(header, 345, 155)
            val headerName = if (prefix.isEmpty()) rawName else "$prefix/$rawName"
            val type = header[156].toInt().toChar()
            val headerSize = number(header, 124, 12, headerName, "size")
            val mode = number(header, 100, 8, headerName, "mode")
            if (headerSize < 0 || mode < 0) unsafe("Negative tar value", headerName)

            if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
                val data = readData(input, headerSize, limits.maxPathBytes, headerName)
                when (type) {
                    'L' -> longName = terminated(data)
                    'K' -> longLink = terminated(data)
                    'x' -> localPax = parsePax(data, headerName)
                    'g' -> globalPax.putAll(parsePax(data, headerName))
                }
                continue
            }

            val pax = globalPax + localPax
            val name = pax["path"] ?: longName ?: headerName
            val link = pax["linkpath"] ?: longLink ?: field(header, 157, 100)
            val size = pax["size"]?.let { decimal(it, name, "PAX size") } ?: headerSize
            localPax = emptyMap()
            longName = null
            longLink = null

            validatePath(name, limits)
            if (size < 0) unsafe("Negative entry size", name)
            if (size > limits.maxTotalBytes - total) unsafe("Archive exceeds ${limits.maxTotalBytes} declared bytes", name)
            total += size
            if (mode and 0b110_000_000_000 != 0L) unsafe("Setuid or setgid entry is not allowed", name)

            when (type) {
                '\u0000', '0', '5' -> Unit
                '1', '2' -> validateLink(name, link, limits)
                '3' -> unsafe("Character device is not allowed", name)
                '4' -> unsafe("Block device is not allowed", name)
                '6' -> unsafe("FIFO is not allowed", name)
                'S' -> unsafe("Sparse file is not allowed", name)
                else -> unsafe("Unsupported tar entry type ${type.code}", name)
            }
            skipData(input, size, name)
        }
    }

    private fun validatePath(path: String, limits: Limits): List<String> {
        if (path.isEmpty()) unsafe("Empty archive path", path)
        if ('\u0000' in path) unsafe("NUL in archive path", path)
        if (path.toByteArray(Charsets.UTF_8).size > limits.maxPathBytes) unsafe("Archive path is too long", path)
        if (path.startsWith('/') || DRIVE.matches(path)) unsafe("Absolute archive path", path)
        val parts = mutableListOf<String>()
        for (part in path.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> unsafe("Archive path contains ..", path)
                else -> parts += part
            }
        }
        return parts
    }

    private fun validateLink(name: String, target: String, limits: Limits) {
        if (target.isEmpty()) unsafe("Empty link target", name)
        if ('\u0000' in target) unsafe("NUL in link target", name)
        if (target.toByteArray(Charsets.UTF_8).size > limits.maxPathBytes) unsafe("Link target is too long", name)
        if (target.startsWith('/') || DRIVE.matches(target)) unsafe("Absolute link target", name)
        val resolved = validatePath(name, limits).dropLast(1).toMutableList()
        for (part in target.replace('\\', '/').split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (resolved.isEmpty()) unsafe("Link target escapes the archive", name) else resolved.removeAt(resolved.lastIndex)
                else -> resolved += part
            }
        }
    }

    private fun parsePax(data: ByteArray, entry: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var start = 0
        while (start < data.size) {
            var space = -1
            for (i in start until data.size) {
                if (data[i] == ' '.code.toByte()) { space = i; break }
            }
            if (space <= start) unsafe("Malformed PAX header", entry)
            val length = data.copyOfRange(start, space).toString(Charsets.US_ASCII).toIntOrNull()
                ?: unsafe("Malformed PAX record length", entry)
            if (length <= space - start + 1 || start + length > data.size || data[start + length - 1] != '\n'.code.toByte()) {
                unsafe("Malformed PAX record", entry)
            }
            val record = data.copyOfRange(space + 1, start + length - 1).toString(Charsets.UTF_8)
            val equals = record.indexOf('=')
            if (equals <= 0) unsafe("Malformed PAX record", entry)
            val key = record.substring(0, equals)
            if (key == "path" || key == "linkpath" || key == "size") result[key] = record.substring(equals + 1)
            start += length
        }
        return result
    }

    private fun readData(input: InputStream, size: Long, limit: Int, entry: String): ByteArray {
        if (size < 0 || size > limit.toLong() + BLOCK) unsafe("Tar metadata is too large", entry)
        val data = ByteArray(size.toInt())
        readFully(input, data, entry)
        skipFully(input, padding(size), entry)
        return data
    }

    private fun skipData(input: InputStream, size: Long, entry: String) {
        skipFully(input, size, entry)
        skipFully(input, padding(size), entry)
    }

    private fun padding(size: Long): Long = (BLOCK - size % BLOCK) % BLOCK

    private fun readBlock(input: InputStream, block: ByteArray): Int {
        var count = 0
        while (count < block.size) {
            val read = input.read(block, count, block.size - count)
            if (read < 0) break
            if (read == 0) continue
            count += read
        }
        return count
    }

    private fun readFully(input: InputStream, bytes: ByteArray, entry: String) {
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) unsafe("Truncated tar entry", entry)
            if (read > 0) offset += read
        }
    }

    private fun skipFully(input: InputStream, count: Long, entry: String) {
        var left = count
        val scratch = ByteArray(1 shl 16)
        while (left > 0) {
            val read = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
            if (read < 0) unsafe("Truncated tar entry", entry)
            if (read > 0) left -= read
        }
    }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        val end = (offset until offset + length).firstOrNull { header[it] == 0.toByte() } ?: offset + length
        return header.copyOfRange(offset, end).toString(Charsets.UTF_8).trimEnd(' ')
    }

    private fun terminated(data: ByteArray): String {
        val end = data.indexOfFirst { it == 0.toByte() }.let { if (it < 0) data.size else it }
        return data.copyOfRange(0, end).toString(Charsets.UTF_8).trimEnd('\n')
    }

    private fun number(header: ByteArray, offset: Int, length: Int, entry: String, label: String): Long {
        if (header[offset].toInt() and 0x80 != 0) {
            var value = (header[offset].toInt() and 0x7f).toLong()
            for (i in offset + 1 until offset + length) {
                if (value > (Long.MAX_VALUE ushr 8)) unsafe("Absurd $label", entry)
                value = (value shl 8) or (header[i].toInt() and 0xff).toLong()
            }
            return value
        }
        val text = field(header, offset, length).trim()
        if (text.isEmpty()) return 0
        var value = 0L
        for (char in text) {
            if (char !in '0'..'7' || value > (Long.MAX_VALUE - (char - '0')) / 8) unsafe("Invalid $label", entry)
            value = value * 8 + (char - '0')
        }
        return value
    }

    private fun decimal(text: String, entry: String, label: String): Long {
        if (text.isEmpty() || text.any { it !in '0'..'9' }) unsafe("Invalid $label", entry)
        var value = 0L
        for (char in text) {
            if (value > (Long.MAX_VALUE - (char - '0')) / 10) unsafe("Absurd $label", entry)
            value = value * 10 + (char - '0')
        }
        return value
    }

    private fun unsafe(message: String, entry: String? = null): Nothing =
        throw UnsafeArchiveException(message, entry)

    private val DRIVE = Regex("^[A-Za-z]:([/\\\\]|$).*")
}
