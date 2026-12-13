// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.daryan.tessera.core.shellQuote

class ShellQuoteTest {
    private val safe = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789@%+=:,./_-"

    @Test fun `a plain path stays unquoted`() {
        assertEquals("/data/local/tmp/file.txt", shellQuote("/data/local/tmp/file.txt"))
    }

    @Test fun `a path with a space is single quoted`() {
        assertEquals("'/data/local/tmp/my file'", shellQuote("/data/local/tmp/my file"))
    }

    @Test fun `an apostrophe is escaped outside the quotes`() {
        // Close the quote, emit the apostrophe alone, reopen: the one character single quotes
        // cannot hold.
        assertEquals("'/tmp/it'\\''s'", shellQuote("/tmp/it's"))
    }

    @Test fun `an empty string is quoted`() {
        // Without quotes the empty word disappears before the command sees it.
        assertEquals("''", shellQuote(""))
    }

    @Test fun `command substitution stays inside single quotes`() {
        assertEquals("'$(id)'", shellQuote("$(id)"))
    }

    @Test fun `a newline stays inside the quotes`() {
        assertEquals("'first\nsecond'", shellQuote("first\nsecond"))
    }

    @Test fun `a leading dash and a glob stay together as one word`() {
        assertEquals("'-*.txt'", shellQuote("-*.txt"))
    }

    @Test fun `a backslash is quoted rather than interpreted`() {
        assertEquals("'one\\two'", shellQuote("one\\two"))
    }

    @Test fun `a value made only of safe characters is unchanged`() {
        assertEquals(safe, shellQuote(safe))
    }

    @Test fun `every unsafe word becomes one self-contained word`() {
        val inputs = listOf("", "plain", "-x/y", " ", "'", "''", "'both'", "a\\'b", "$(id)\n", "-*", "café")
        for (input in inputs) {
            val output = shellQuote(input)
            if (input.isNotEmpty() && input.all { it in safe }) {
                assertEquals(input, output)
                continue
            }
            assertTrue(output, output.length >= 2 && output.first() == '\'' && output.last() == '\'')
            // Inside the quotes only the escaped apostrophe may appear, and removing its quotes
            // must give back the original word.
            val spans = output.substring(1, output.lastIndex).split("""'\''""")
            assertTrue(output, spans.none { '\'' in it })
            assertEquals(input, spans.joinToString("'"))
        }
    }
}
