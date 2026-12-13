// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** One thing that was installed, and exactly what it was, for whoever asks later. */
@Serializable
data class ProvenanceRecord(
    /** What was installed: "rootfs", "theme", "gpu". */
    val kind: String,
    /** Which one, e.g. the distro name. */
    val id: String,
    /** The content digest the bytes were checked against, when there is one. */
    val digest: String = "",
    /** Where it came from, with no credentials in it. */
    val source: String = "",
    /** Epoch milliseconds. */
    val at: Long = 0,
)

/**
 * An append-only record of what installed what. The OS install is a tarball from the internet
 * unpacked next to the app's data; without this, "which system is this, and where did it come
 * from" is answered only by a marker file nobody validated. Best effort: a failed write never
 * fails an install.
 */
object Provenance {
    const val MAX_BYTES = 256 * 1024

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun file(paths: ContainerPaths): File = File(paths.filesDir, "provenance.jsonl")

    fun record(paths: ContainerPaths, record: ProvenanceRecord) = append(file(paths), record)

    fun append(file: File, record: ProvenanceRecord) {
        val stamped = if (record.at > 0) record else record.copy(at = System.currentTimeMillis())
        runCatching {
            file.parentFile?.mkdirs()
            // Keep the log bounded by keeping the newest lines, not by refusing to write. Few
            // lines, because one line can be as long as a digest and a URL.
            if (file.length() > MAX_BYTES) {
                val keep = file.readLines().takeLast(40)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(keep.joinToString("\n", postfix = "\n"))
                if (!tmp.renameTo(file)) tmp.delete()
            }
            file.appendText(json.encodeToString(ProvenanceRecord.serializer(), stamped) + "\n")
        }
    }

    fun load(file: File): List<ProvenanceRecord> = runCatching {
        if (!file.isFile) return@runCatching emptyList()
        file.readLines().mapNotNull { line ->
            runCatching { json.decodeFromString(ProvenanceRecord.serializer(), line) }.getOrNull()
        }
    }.getOrDefault(emptyList())

    /** The newest record of [kind], or null when nothing was recorded. */
    fun last(file: File, kind: String): ProvenanceRecord? = load(file).lastOrNull { it.kind == kind }
}
