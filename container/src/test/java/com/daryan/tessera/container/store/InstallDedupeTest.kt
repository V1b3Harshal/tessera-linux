// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class InstallDedupeTest {
    @Test fun `order does not make two requests different`() {
        assertEquals(normalizedPackages(listOf("vim", "git")), normalizedPackages(listOf("git", "vim")))
    }

    @Test fun `whitespace and empty entries are ignored`() {
        assertEquals(listOf("vim"), normalizedPackages(listOf(" vim ", "", "   ")))
    }

    @Test fun `a repeated package is one install`() {
        assertEquals(listOf("vim"), normalizedPackages(listOf("vim", "vim")))
    }

    @Test fun `different packages stay different`() {
        assertFalse(normalizedPackages(listOf("vim")) == normalizedPackages(listOf("git")))
    }

    @Test fun `the result is sorted, so the key is stable for the journal`() {
        assertEquals(listOf("a", "b", "c"), normalizedPackages(listOf("c", "a", "b")))
    }
}
