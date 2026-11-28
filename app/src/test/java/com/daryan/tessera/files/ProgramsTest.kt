// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.files

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgramsTest {
    @Test fun `tessera's bridge and agent helpers are never offered as tiles`() {
        val programs = listOf(
            Program("ls", "/usr/bin/ls"),
            Program("hermes", "/home/user/.local/bin/hermes"),
            Program("hermes-agent", "/home/user/.local/bin/hermes-agent"),
            Program("hermes-acp", "/home/user/.local/bin/hermes-acp"),
            Program("tessera-mcp", "/run/tessera/tessera-mcp"),
            Program("tessera-mcp", "/usr/local/bin/tessera-mcp"),
            Program("ssh-agent", "/usr/bin/ssh-agent"),
            Program("mytool", "/home/user/.local/bin/mytool"),
        )
        assertEquals(
            listOf("ls", "hermes", "ssh-agent", "mytool"),
            offerable(programs).map { it.name },
        )
    }
}
