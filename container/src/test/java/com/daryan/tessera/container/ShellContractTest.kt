// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import com.daryan.tessera.core.PermissionManifest

/**
 * The Kotlin half of a launch sets environment variables and paths that the guest shell reads.
 * Nothing in the compiler notices a rename on either side, so the contract is pinned here: the
 * asset must keep consuming the names [guestEnv] produces and the paths Tessera mounts.
 */
class ShellContractTest {
    private fun asset(path: String): String {
        val candidates = listOf(File("../app/src/main/assets/$path"), File("src/main/assets/$path"))
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("asset not found from ${File(".").absolutePath}: $path")
    }

    @Test fun `the chroot entry script reads the start folder Kotlin passes`() {
        val enter = asset("chroot/enter.sh")
        assertTrue("enter.sh should cd into \$TESSERA_CWD", enter.contains("\$TESSERA_CWD"))
    }

    @Test fun `the agent mount the scripts use is the one ContainerPaths names`() {
        val enter = asset("chroot/enter.sh")
        assertTrue(enter.contains(ContainerPaths.AGENT_GUEST))
        // The session credential is a bind made by Kotlin, never named by the scripts: if it
        // ever appears here, a token has leaked into a file the guest can read.
        assertTrue("session credential must not be named in enter.sh", !enter.contains("tessera-session"))
    }

    @Test fun `every environment variable the entry script expects is one the guest env sets`() {
        val enter = asset("chroot/enter.sh")
        val consumed = Regex("[$]" + "TESSERA_[A-Z_]+").findAll(enter).map { it.value.removePrefix("$") }.toSet()
        val produced = guestEnv(
            // cwd is set so the environment contains TESSERA_CWD, the one variable enter.sh reads.
            PermissionManifest(id = "test.app", name = "Test", exec = listOf("/bin/true"), gui = false, cwd = "/home/user"),
            Session(id = "s1"),
        ).keys
        // Anything the shell reads from the environment must be set by Kotlin; the script also
        // uses TESSERA_* as heredoc tags, so only names the guest env knows count.
        consumed.forEach { name -> assertTrue("$name is read by enter.sh but never set", name in produced) }
    }

    @Test fun `the guest prepare helper lives at the mount the scripts call`() {
        val enter = asset("chroot/enter.sh")
        assertTrue(enter.contains("${ContainerPaths.AGENT_GUEST}/tessera-prepare"))
    }
}
