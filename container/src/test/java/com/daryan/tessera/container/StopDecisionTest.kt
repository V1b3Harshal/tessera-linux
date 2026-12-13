// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import com.termux.terminal.TerminalSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.core.SessionLifecycle

/**
 * Stopping a session, decided without a phone: the same request arrives from the card's Stop, the
 * notification's action, the agent and onTrimMemory, sometimes twice, sometimes before the launch
 * has registered anything.
 */
class StopDecisionTest {
    private fun session(
        exitCode: Int? = null,
        endedBy: EndReason? = null,
        shell: Boolean = false,
        phase: SessionLifecycle = SessionLifecycle.RUNNING,
    ) = RunningSession(
        session = Session("s1"),
        app = PermissionManifest(id = "test", name = "Test", exec = listOf("test")),
        backend = "proot",
        pid = 4242,
        terminal = if (shell) TerminalSession("bash", "/tmp", arrayOf(), arrayOf(), 200, null) else null,
        exitCode = exitCode,
        endedBy = endedBy,
        phase = phase,
    )

    @Test fun `a stop for a launch that hasn't registered is remembered`() {
        assertEquals(StopDecision.Deferred, stopDecision(null, force = false))
        assertEquals(StopDecision.Deferred, stopDecision(null, force = true))
    }

    @Test fun `a session that already ended is not stopped again`() {
        assertEquals(StopDecision.AlreadyEnding, stopDecision(session(exitCode = 0), force = false))
        assertEquals(
            "a second Stop after the program exited does nothing",
            StopDecision.AlreadyEnding,
            stopDecision(session(exitCode = 1, endedBy = EndReason.STOPPED), force = true),
        )
    }

    @Test fun `a second stop while the first grace period runs is left to finish`() {
        val stopping = session(endedBy = EndReason.STOPPED, phase = SessionLifecycle.STOPPING)
        assertEquals(StopDecision.AlreadyEnding, stopDecision(stopping, force = false))
        // Even Stop-then-Force does not restart the clock: the first request owns the ending.
        assertEquals(StopDecision.AlreadyEnding, stopDecision(stopping, force = true))
    }

    @Test fun `a running program is asked before it is killed`() {
        val running = session()
        val end = stopDecision(running, force = false) as StopDecision.End
        assertTrue("a GUI app gets the grace period to flush", end.wait)
        assertSame("the decision carries the session it was read from", running, end.session)
    }

    @Test fun `force skips the grace period`() {
        val end = stopDecision(session(), force = true) as StopDecision.End
        assertTrue(!end.wait)
    }

    @Test fun `a shell ends immediately`() {
        val end = stopDecision(session(shell = true), force = false) as StopDecision.End
        assertTrue("a shell has nothing to flush", !end.wait)
    }
}
