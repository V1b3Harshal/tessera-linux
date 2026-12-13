// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import com.daryan.tessera.core.SessionLifecycle

class SessionLifecycleTest {
    @Test fun `every lifecycle pair has the expected result`() {
        val legal = setOf(
            SessionLifecycle.STARTING to SessionLifecycle.RUNNING,
            SessionLifecycle.STARTING to SessionLifecycle.STOPPING,
            SessionLifecycle.STARTING to SessionLifecycle.ENDED,
            SessionLifecycle.RUNNING to SessionLifecycle.STOPPING,
            SessionLifecycle.RUNNING to SessionLifecycle.ENDED,
            SessionLifecycle.STOPPING to SessionLifecycle.ENDED,
            SessionLifecycle.ENDED to SessionLifecycle.ENDED,
        )

        SessionLifecycle.entries.forEach { current ->
            SessionLifecycle.entries.forEach { next ->
                if (current to next in legal) {
                    assertTrue(current.canGoTo(next))
                    assertEquals(next, current.goTo(next))
                } else {
                    assertFalse(current.canGoTo(next))
                    try {
                        current.goTo(next)
                        fail("Expected $current -> $next to be illegal")
                    } catch (_: IllegalStateException) {
                    }
                }
            }
        }
    }
}
