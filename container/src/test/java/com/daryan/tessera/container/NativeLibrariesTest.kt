// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Test
import com.daryan.tessera.core.NativeLibraries

class NativeLibrariesTest {
    @Test fun `missing returns only the absent library`() = withTempDir { dir ->
        dir.resolve("liblauncher.so").writeText("")

        assertEquals(listOf("proot"), NativeLibraries.missing(dir, listOf("launcher", "proot")))
    }

    @Test fun `missing returns every library for an empty directory`() = withTempDir { dir ->
        assertEquals(listOf("launcher", "proot"), NativeLibraries.missing(dir, listOf("launcher", "proot")))
    }

    @Test fun `missing returns empty when every library is present`() = withTempDir { dir ->
        dir.resolve("liblauncher.so").writeText("")
        dir.resolve("libproot.so").writeText("")

        assertEquals(emptyList<String>(), NativeLibraries.missing(dir, listOf("launcher", "proot")))
    }

    private fun withTempDir(block: (java.io.File) -> Unit) {
        val dir = kotlin.io.path.createTempDirectory("tessera-native-libraries").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
