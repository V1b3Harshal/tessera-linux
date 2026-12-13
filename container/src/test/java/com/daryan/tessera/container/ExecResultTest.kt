// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecResultTest {
    @Test fun `a zero exit is successful and keeps its streams`() {
        val result: Privilege.ExecResult = Privilege.ExecResult.Exit(0, "done", "warning")
        assertTrue(result.ok)
        assertEquals("done", result.out)
        assertEquals("warning", result.err)
        assertNull(result.failureText)
    }

    @Test fun `a nonzero exit includes its code and stderr in the failure`() {
        val result: Privilege.ExecResult = Privilege.ExecResult.Exit(7, "partial", "permission denied\n")
        assertFalse(result.ok)
        assertEquals("partial", result.out)
        assertEquals("permission denied\n", result.err)
        assertEquals("exit code 7: permission denied", result.failureText)
    }

    @Test fun `transport failures have no command output and distinct text`() {
        val start: Privilege.ExecResult = Privilege.ExecResult.StartFailed("su missing")
        assertFalse(start.ok)
        assertEquals("", start.out)
        assertEquals("su missing", start.err)
        assertEquals("failed to start: su missing", start.failureText)
        assertEquals("timed out", Privilege.ExecResult.TimedOut.err)
        assertEquals("timed out", Privilege.ExecResult.TimedOut.failureText)
        assertEquals("no root or Shizuku backend", Privilege.ExecResult.NoBackend.err)
        assertEquals("no root or Shizuku backend", Privilege.ExecResult.NoBackend.failureText)
    }
}
