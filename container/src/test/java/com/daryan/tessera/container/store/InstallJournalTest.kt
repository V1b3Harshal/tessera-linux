// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class InstallJournalTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun roundTrip() {
        val file = temporaryFolder.newFolder("journal").resolve("install.json")
        val journal = InstallJournal(file)
        val records = listOf(
            JournalRecord(1, "Editor", listOf("vim"), "INSTALL", queuedAt = 10),
            JournalRecord(
                2,
                "Flatpak app",
                listOf("flatpak", "helper"),
                "REMOVE",
                iconFile = "icon.png",
                script = "flatpak install app",
                flatpakApp = "org.example.App",
                optional = listOf("helper"),
                fallback = true,
                queuedAt = 20,
                running = true,
                log = "output",
            ),
        )

        journal.save(records)

        assertEquals(records, journal.load())
    }

    @Test
    fun corruptFileLoadsEmpty() {
        val file = temporaryFolder.newFile("install.json").apply { writeText("{") }

        assertEquals(emptyList<JournalRecord>(), InstallJournal(file).load())
    }

    @Test
    fun missingFileLoadsEmpty() {
        val file = temporaryFolder.root.resolve("missing.json")

        assertEquals(emptyList<JournalRecord>(), InstallJournal(file).load())
    }

    @Test
    fun saveTruncatesLog() {
        val file = temporaryFolder.root.resolve("install.json")
        val journal = InstallJournal(file)
        val log = "x".repeat(InstallJournal.MAX_LOG + 100)

        journal.save(listOf(JournalRecord(1, "App", listOf("app"), "INSTALL", log = log)))

        assertEquals("x".repeat(InstallJournal.MAX_LOG), journal.load().single().log)
    }

    @Test
    fun saveLeavesNoTemporaryFile() {
        val file = temporaryFolder.root.resolve("install.json")

        InstallJournal(file).save(listOf(JournalRecord(1, "App", listOf("app"), "INSTALL")))

        assertFalse(temporaryFolder.root.resolve("install.json.tmp").exists())
    }

    @Test
    fun overwriteKeepsNewestRecordsOnly() {
        val file = temporaryFolder.root.resolve("install.json")
        val journal = InstallJournal(file)
        journal.save(listOf(JournalRecord(1, "Old", listOf("old"), "INSTALL")))
        val newest = listOf(JournalRecord(2, "New", listOf("new"), "REMOVE"))

        journal.save(newest)

        assertEquals(newest, journal.load())
    }
}
