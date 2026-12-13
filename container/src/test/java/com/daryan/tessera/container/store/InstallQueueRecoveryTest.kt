// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container.store

import com.daryan.tessera.container.ContainerPaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the queue does with a journal written by a process that died mid-install.
 *
 * The journal's own round trip is covered by [InstallJournalTest]; this is the wiring: the file
 * reaches the queue, every recovered job comes back as finished rather than as something that
 * might still be running, ids continue instead of restarting at 1, and reading the journal never
 * rewrites it — a phone that dies twice in a row must not lose the record it kept.
 */
class InstallQueueRecoveryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    // The rule creates the folder when it runs, which is after this class is constructed.
    private val root get() = temporaryFolder.root
    private val paths get() = ContainerPaths(
        nativeLibDir = File(root, "lib"),
        filesDir = File(root, "files"),
        cacheDir = File(root, "cache"),
        prootRootfs = File(root, "files/rootfs"),
        chrootRootfs = File(root, "chroot"),
    )
    private val journalFile get() = File(root, "files/install-journal.json")

    private fun queue() = InstallQueue(CoroutineScope(Job()), paths, InstallJournal(journalFile))

    private fun writeJournal(vararg records: JournalRecord) {
        InstallJournal(journalFile).save(records.toList())
    }

    @Test fun `a recovered job is finished, never still running`() {
        writeJournal(
            JournalRecord(1, "Editor", listOf("vim"), "INSTALL", running = true, log = "Get:1 vim"),
            JournalRecord(2, "Browser", listOf("firefox"), "INSTALL", queuedAt = 20),
        )

        val jobs = queue().jobs.value

        assertEquals(listOf(1, 2), jobs.map { it.id })
        assertEquals(listOf("Editor", "Browser"), jobs.map { it.title })
        // Running or queued before the crash, both are over now: nothing resumes on its own.
        for (job in jobs) {
            assertTrue("${job.title} should read as interrupted", job.state is JobState.Failed)
            assertFalse("${job.title} must not look active", job.active)
            assertEquals("Interrupted when Tessera restarted", (job.state as JobState.Failed).message)
        }
        // What it printed survives, so the user can see where it stopped.
        assertEquals("Get:1 vim", jobs.first().log)
        assertEquals(listOf("firefox"), jobs.last().packages)
    }

    @Test fun `recovery keeps what the record held`() {
        val record = JournalRecord(
            id = 7,
            title = "Flatpak app",
            packages = listOf("flatpak", "helper"),
            action = "REMOVE",
            iconFile = "icon.png",
            script = "flatpak install app",
            flatpakApp = "org.example.App",
            optional = listOf("helper"),
            fallback = true,
            queuedAt = 1234,
            log = "removing",
        )
        writeJournal(record)

        val job = queue().jobs.value.single()

        assertEquals(QueueAction.REMOVE, job.action)
        assertEquals("flatpak install app", job.script)
        assertEquals("org.example.App", job.flatpakApp)
        assertEquals(setOf("helper"), job.optional)
        assertTrue(job.fallback)
        assertEquals(1234L, job.queuedAt)
        assertEquals("removing", job.log)
    }

    @Test fun `a second start reads the same journal and changes nothing`() {
        writeJournal(JournalRecord(1, "Editor", listOf("vim"), "INSTALL", running = true))
        val before = journalFile.readText()

        repeat(3) { queue() }

        assertEquals("recovery must not rewrite the record it read", before, journalFile.readText())
        assertEquals(1, queue().jobs.value.size)
        assertFalse("no stray temporary file", File(root, "files/install-journal.json.tmp").exists())
    }

    @Test fun `a journal the app cannot read is an empty queue, not a crash`() {
        journalFile.parentFile?.mkdirs()
        journalFile.writeText("{not json")

        assertTrue(queue().jobs.value.isEmpty())
    }

    @Test fun `no journal at all is a first run`() {
        assertTrue(queue().jobs.value.isEmpty())
        assertFalse("reading must not create the file", journalFile.exists())
    }
}
