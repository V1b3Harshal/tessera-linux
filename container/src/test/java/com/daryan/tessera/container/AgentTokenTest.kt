// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgentTokenTest {
    private val hex = "0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test fun `an issued token names its session and is 48 lowercase hex`() {
        val token = AgentToken.issue("s12")

        assertEquals("s12", AgentToken.sessionOf(token))
        assertTrue(token.matches(Regex("s12:[0-9a-f]{48}")))
    }

    @Test fun `two tokens for one session differ`() {
        assertNotEquals(AgentToken.issue("s1"), AgentToken.issue("s1"))
    }

    @Test fun `a secret of the wrong length is refused`() {
        assertNull(AgentToken.sessionOf("s1:${hex.dropLast(1)}"))
        assertNull(AgentToken.sessionOf("s1:${hex}0"))
        assertNull(AgentToken.sessionOf("s1:"))
    }

    @Test fun `a secret that is not lowercase hex is refused`() {
        assertNull(AgentToken.sessionOf("s1:${hex.dropLast(1)}g"))
        assertNull(AgentToken.sessionOf("s1:${hex.uppercase()}"))
    }

    @Test fun `more than one colon is refused`() {
        assertNull(AgentToken.sessionOf("s1:a:$hex"))
        assertNull(AgentToken.sessionOf("s1::$hex"))
    }

    @Test fun `a missing or illegal session id is refused`() {
        assertNull(AgentToken.sessionOf(":$hex"))
        assertNull(AgentToken.sessionOf("../s1:$hex"))
        assertNull(AgentToken.sessionOf("s 1:$hex"))
        assertNull(AgentToken.sessionOf("${"a".repeat(65)}:$hex"))
        assertNull(AgentToken.sessionOf(hex))
    }

    @Test fun `issue rejects an illegal session id`() {
        for (bad in listOf("", "a/b", "a:b", "..", "a b", "a".repeat(65))) {
            try {
                AgentToken.issue(bad)
                fail("accepted '$bad'")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun `matches accepts only the identical token`() {
        val token = AgentToken.issue("s3")

        assertTrue(AgentToken.matches(token, token))
        assertFalse(AgentToken.matches(token.dropLast(1) + if (token.last() == 'a') 'b' else 'a', token))
        assertFalse(AgentToken.matches(token.dropLast(1), token))
        assertFalse(AgentToken.matches(token + "0", token))
        assertFalse(AgentToken.matches("", ""))
    }
}
