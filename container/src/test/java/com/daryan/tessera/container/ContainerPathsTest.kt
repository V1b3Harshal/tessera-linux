// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ContainerPathsTest {
    private fun paths(root: File) = ContainerPaths(
        nativeLibDir = File(root, "lib"),
        filesDir = File(root, "files"),
        cacheDir = File(root, "cache"),
        prootRootfs = File(root, "proot"),
        chrootRootfs = File(root, "chroot"),
    )

    @Test fun `a finished job deletes only its own session cache`() {
        val root = kotlin.io.path.createTempDirectory("tessera-paths").toFile()
        try {
            val p = paths(root)
            val job = Session("q1")
            val live = Session("s1")

            p.sessionTmp(job).mkdirs()
            p.sessionShm(job).mkdirs()
            p.x11SocketDir(live).mkdirs()
            File(p.sessionTmp(live), "app-file").writeText("still running")

            p.deleteSessionCache(job)

            assertFalse(p.sessionDir(job).exists())
            assertTrue(p.x11SocketDir(live).isDirectory)
            assertTrue(File(p.sessionTmp(live), "app-file").isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `a live session's cache survives even when the job used the same cache root`() {
        val root = kotlin.io.path.createTempDirectory("tessera-paths").toFile()
        try {
            val p = paths(root)
            val job = Session("q2")
            p.sessionTmp(job).mkdirs()
            p.sessionShm(job).mkdirs()
            File(p.sessionsDir, "s7/tmp").mkdirs()

            p.deleteSessionCache(job)

            assertTrue(p.sessionsDir.isDirectory)
            assertTrue(File(p.sessionsDir, "s7/tmp").isDirectory)
            assertTrue(p.sessionTmp(job).parentFile?.parentFile == p.sessionsDir)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `preparing an agent session creates its folder and a token naming it`() {
        val root = kotlin.io.path.createTempDirectory("tessera-paths").toFile()
        try {
            val p = paths(root)
            val s = Session("s1")

            val dir = p.prepareAgentSession(s)

            assertEquals(p.agentSessionDir(s), dir)
            assertTrue(dir.isDirectory)
            val token = p.agentSessionToken("s1").readText()
            assertEquals("s1", AgentToken.sessionOf(token))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `two sessions get different folders and tokens`() {
        val root = kotlin.io.path.createTempDirectory("tessera-paths").toFile()
        try {
            val p = paths(root)
            val a = Session("s1")
            val b = Session("s2")

            p.prepareAgentSession(a)
            p.prepareAgentSession(b)

            assertNotEquals(p.agentSessionDir(a), p.agentSessionDir(b))
            assertNotEquals(p.agentSessionToken("s1").readText(), p.agentSessionToken("s2").readText())
            assertFalse(p.agentSessionDir(a).absolutePath.startsWith(p.agentSessionDir(b).absolutePath + "/"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `preparing the same session again rotates its token`() {
        val root = kotlin.io.path.createTempDirectory("tessera-paths").toFile()
        try {
            val p = paths(root)
            val s = Session("s1")

            p.prepareAgentSession(s)
            val first = p.agentSessionToken("s1").readText()
            p.prepareAgentSession(s)

            assertNotEquals(first, p.agentSessionToken("s1").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `a session folder gets only its token, never policy or helpers`() {
        val root = kotlin.io.path.createTempDirectory("tessera-paths").toFile()
        try {
            val p = paths(root)
            p.agentDir.mkdirs()
            File(p.agentDir, "tessera-mcp").writeText("#!/usr/bin/env python3\n")
            File(p.agentDir, "config.json").writeText("{}")
            File(p.agentDir, "skill.md").writeText("notes")
            File(p.agentDir, "token").writeText("global")
            val s = Session("s1")

            val dir = p.prepareAgentSession(s)

            assertTrue(File(dir, "token").isFile)
            assertFalse(File(dir, "config.json").exists())
            assertFalse(File(dir, "skill.md").exists())
            assertFalse(File(dir, "tessera-mcp").exists())
            assertNotEquals("global", File(dir, "token").readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
