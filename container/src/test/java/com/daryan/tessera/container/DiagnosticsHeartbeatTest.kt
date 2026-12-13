// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiagnosticsHeartbeatTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun beatWritesFileAndHeartbeatReadsIt() {
        val diagnostics = Diagnostics(temporary.newFolder("diagnostics"))
        val before = System.currentTimeMillis()

        diagnostics.beat("session-1", "app.test", "output")

        assertTrue(File(diagnostics.dir, "sessions/session-1.beat").isFile)
        assertTrue(requireNotNull(diagnostics.heartbeat("session-1")) >= before)
        assertNull(diagnostics.heartbeat("unknown"))
    }

    @Test
    fun hungSessionsReportsOldBeatButNotFreshBeat() {
        val diagnostics = Diagnostics(temporary.newFolder("diagnostics"))
        val sessions = File(diagnostics.dir, "sessions").apply { mkdirs() }
        File(sessions, "old.beat").writeText("app.old\n1000\nold")
        File(sessions, "fresh.beat").writeText("app.fresh\n9000\nfresh")

        assertEquals(listOf("old"), diagnostics.hungSessions(now = 10_000, afterMs = 5_000))
    }

    @Test
    fun unsafeIdsStayInsideSessionsDirectory() {
        val diagnostics = Diagnostics(temporary.newFolder("diagnostics"))

        diagnostics.beat("../outside/path", "app.test", "output")

        val sessions = File(diagnostics.dir, "sessions").canonicalFile
        val files = requireNotNull(sessions.listFiles())
        assertEquals(1, files.size)
        assertTrue(files.single().canonicalPath.startsWith(sessions.path + File.separator))
        assertFalse(File(diagnostics.dir, "outside").exists())
    }
}
