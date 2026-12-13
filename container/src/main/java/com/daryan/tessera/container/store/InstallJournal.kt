// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container.store

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** One unfinished job as it was when the app last wrote the journal. */
@Serializable
data class JournalRecord(
    val id: Int,
    val title: String,
    val packages: List<String>,
    val action: String,
    val iconFile: String? = null,
    val script: String? = null,
    val flatpakApp: String? = null,
    val optional: List<String> = emptyList(),
    val fallback: Boolean = false,
    val queuedAt: Long = 0,
    val running: Boolean = false,
    val log: String = "",
)

@Serializable
private data class Document(
    val version: Int = 1,
    val records: List<JournalRecord> = emptyList(),
)

/** Persists the install queue so a process death leaves a record instead of vanishing work. */
class InstallJournal(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(): List<JournalRecord> = runCatching {
        if (!file.isFile) return@runCatching emptyList()
        json.decodeFromString<Document>(file.readText()).takeIf { it.version == 1 }?.records.orEmpty()
    }.getOrDefault(emptyList())

    fun save(records: List<JournalRecord>) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            val document = Document(records = records.map { it.copy(log = it.log.takeLast(MAX_LOG)) })
            temp.writeText(json.encodeToString(Document.serializer(), document))
            check(temp.renameTo(file)) { "Could not replace install journal" }
        } finally {
            temp.delete()
        }
    }

    fun clear() = runCatching { file.delete() }

    companion object {
        const val MAX_LOG = 8 * 1024
    }
}
