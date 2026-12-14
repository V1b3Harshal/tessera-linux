// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * `shellQuote` is the one place a path or a package id becomes shell text, so the cases here are
 * the ones that would otherwise run as something else.
 */
class ShellQuoteTest {
    @Test
    fun `safe values are left alone`() {
        assertEquals("/root/debian", shellQuote("/root/debian"))
        assertEquals("com.android.settings", shellQuote("com.android.settings"))
        assertEquals("a@b%c+=d:,e./f_-g", shellQuote("a@b%c+=d:,e./f_-g"))
    }

    @Test
    fun `a space, an apostrophe and a substitution are one word`() {
        assertEquals("'my apps'", shellQuote("my apps"))
        assertEquals("'it'\\''s'", shellQuote("it's"))
        assertEquals("'$(reboot)'", shellQuote("$(reboot)"))
        assertEquals("'a;b|c&d'", shellQuote("a;b|c&d"))
        assertEquals("''\\''quoted'\\'''", shellQuote("'quoted'"))
    }

    @Test
    fun `an empty value is a word the shell keeps`() {
        // Bare, an empty argument disappears: `cp $a $b` would copy one argument to another.
        assertEquals("''", shellQuote(""))
    }

    @Test
    fun `a newline or a tab is quoted, never a second command`() {
        assertEquals("'one\ntwo'", shellQuote("one\ntwo"))
        assertEquals("'a\tb'", shellQuote("a\tb"))
    }
}
