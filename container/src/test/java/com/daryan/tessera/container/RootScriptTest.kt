// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A root script is a string a shell reads as code. These tests pin the two places where a value
 * crosses into it: environment exports (the name is code, the value is data) and the heredoc that
 * writes the phone-adb wrapper as root.
 */
class RootScriptTest {
    @Test fun `an export leaves a safe value unquoted and quotes the rest`() {
        assertEquals("export HOME=/home/user; ", envExports(mapOf("HOME" to "/home/user")))
        assertEquals("export LANG='en GB.UTF-8'; ", envExports(mapOf("LANG" to "en GB.UTF-8")))
    }

    @Test fun `a value cannot end the export and start a command`() {
        val line = envExports(mapOf("PATH" to "/bin; rm -rf /"))
        assertEquals("export PATH='/bin; rm -rf /'; ", line)
    }

    @Test fun `a name that is not a name is refused`() {
        try {
            envExports(mapOf("PATH; touch /data/local/tmp/pwned" to "x"))
            fail("a name carrying shell syntax must not reach the script")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("PATH; touch"))
        }
    }

    @Test fun `a leading digit or a dash in a name is refused`() {
        listOf("1PATH", "-PATH", "PA TH", "PATH=").forEach { name ->
            try {
                envExports(mapOf(name to "x"))
                fail("$name must not be accepted as a variable name")
            } catch (expected: IllegalArgumentException) {
                // The message names the offending key; the assertion above is the point.
            }
        }
    }

    @Test fun `the adb wrapper cannot end its own heredoc`() {
        val lines = PhoneAdb.WRAPPER_SCRIPT.lines().map { it.trimEnd() }
        assertTrue(
            "a line equal to ${PhoneAdb.HEREDOC} would close the heredoc early",
            lines.none { it == PhoneAdb.HEREDOC },
        )
    }
}
