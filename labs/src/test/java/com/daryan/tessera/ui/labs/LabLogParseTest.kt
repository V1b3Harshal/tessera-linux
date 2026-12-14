// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `logcat -v threadtime` lines as the Log screen reads them. */
class LabLogParseTest {
    @Test
    fun `a threadtime line is split into its parts`() {
        val line = LabLog.parse("12-15 09:33:41.123  1234  5678 I ActivityManager: Start proc 42")
        assertEquals("12-15 09:33:41.123", line.stamp)
        assertEquals('I', line.level)
        assertEquals(1234, line.pid)
        assertEquals("ActivityManager", line.tag)
        assertEquals("Start proc 42", line.message)
        assertFalse(line.crash)
    }

    @Test
    fun `a message with colons keeps all of them`() {
        val line = LabLog.parse("12-15 09:33:41.123  1234  5678 W Foo: http://127.0.0.1:8080/x")
        assertEquals("http://127.0.0.1:8080/x", line.message)
    }

    @Test
    fun `a line logcat did not write is kept whole`() {
        // `logcat` writes a header line and sometimes a wrapped one; neither may be dropped.
        val raw = "--------- beginning of main"
        val line = LabLog.parse(raw)
        assertEquals('I', line.level)
        assertEquals(raw, line.message)
        assertEquals(raw, line.raw)
    }

    @Test
    fun `a crash is marked, an ordinary error is not`() {
        assertTrue(LabLog.parse("12-15 09:33:41.123  1234  5678 E AndroidRuntime: FATAL EXCEPTION: main").crash)
        assertTrue(LabLog.isCrash("Fatal signal 11 (SIGSEGV), code 1"))
        assertTrue(LabLog.isCrash("ANR in com.daryan.tessera"))
        assertFalse(LabLog.isCrash("E ActivityManager: nothing to see"))
    }

    @Test
    fun `every level logcat prints is one character, and unknown ones fall back`() {
        listOf("V", "D", "I", "W", "E", "F", "A", "S").forEach { level ->
            assertEquals(level[0], LabLog.parse("12-15 09:33:41.123  1  2 $level Tag: message").level)
        }
        assertEquals('I', LabLog.parse("not a logcat line").level)
    }
}
