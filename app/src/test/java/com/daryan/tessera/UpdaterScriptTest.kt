// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The updater is a shell script shipped in assets and run inside Linux, so a typo in it
 * cannot be found by the compiler or by a JVM test that calls it: bash has to read it.
 */
class UpdaterScriptTest {
    private val script: File = listOf(
        File("src/main/assets/updater/tessera-update.sh"),
        File("app/src/main/assets/updater/tessera-update.sh"),
    ).firstOrNull { it.isFile } ?: error("the updater script is missing from assets")

    private val text: String = script.readText()

    @Test
    fun `bash reads the whole updater`() {
        val bash = listOf(File("/bin/bash"), File("/usr/bin/bash")).firstOrNull { it.canExecute() }
        assumeTrue("no bash on this machine", bash != null)
        val process = ProcessBuilder(bash!!.path, "-n", script.path)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("bash -n reported: $output", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("bash -n reported: $output", 0, process.exitValue())
    }

    @Test
    fun `every stage the pass claims is in it`() {
        // Named steps, so the one place a stage can vanish from is noticed here.
        listOf(
            "apt-get update",
            "full-upgrade",
            "dpkg --configure -a",
            "autoremove --purge",
            "autoclean",
            "dpkg-old",
            "reboot-required",
            "needrestart",
            "--check",
            "restart_service",
            "stale_processes",
            "flock",
            "stale_services",
        ).forEach { needle ->
            assertTrue("the updater no longer mentions $needle", text.contains(needle))
        }
    }

    @Test
    fun `nothing waits on a terminal that is not there`() {
        // Every read is guarded: opened without a tty (the app can), the pass must not hang.
        val reads = Regex("""IFS= read -r (\w+) \|\| """).findAll(text).map { it.groupValues[1] }.toSet()
        assertTrue("a read has no fallback: $reads", reads.containsAll(setOf("answer", "extra")))
        assertTrue("--yes must not reach a prompt", text.contains("[ \"\$YES\" = 1 ]"))
    }

    @Test
    fun `a process is only ours when it is rooted in this filesystem`() {
        // The path a process's root reads as is not the answer: inside a chroot the
        // phone's own root reads as "/" too, which listed adbd as a Linux program.
        assertTrue("the filter compares roots by path", !text.contains("readlink -f \"/proc/\$pid/root\""))
        assertTrue("the filter stats the magic link itself", text.contains("stat -L -c '%d:%i' /"))
        listOf("/system/*", "/apex/*").forEach { prefix ->
            assertTrue("the filter does not skip $prefix", text.contains(prefix))
        }
    }

    @Test
    fun `no per-program commands are baked in`() {
        // Cachy-Update knows pacman, not what the user installed with it; the generic
        // steps are the ones that scale. Anything named here would be one user's setup
        // shipped to everyone, and stale the day that program renames its updater.
        listOf("hermes", "opencode upgrade", "npm update", "pipx upgrade", "rustup update", "brew upgrade")
            .forEach { needle ->
                assertTrue("the updater still hardcodes '$needle'", !text.contains(needle))
            }
    }

    @Test
    fun `a restart means the container, not a reboot it cannot do`() {
        // There is no init to reboot: offering one would be a promise the script cannot keep.
        assertTrue("the updater tries to reboot something", !text.contains("systemctl reboot"))
        assertTrue("the updater reboots the phone", !text.contains("svc power reboot"))
        assertTrue("the updater does not restart services", text.contains("systemctl restart"))
    }

    @Test
    fun `the restart it cannot do itself is asked for where the app sees it`() {
        // A chroot has no init and no way to close the app's windows, so the pass writes a
        // marker and LauncherViewModel offers the restart; the name is the whole contract.
        assertTrue("the updater does not leave a restart request", text.contains("/run/tessera/restart-needed"))
        // The request outlives the pass that made it: only a replacement this run made
        // re-asks, so a check or a later quiet pass neither clears nor repeats it.
        assertTrue("the request is not tied to this pass", text.contains("PASS_START"))
        assertTrue("the marker is cleared without a restart", !text.contains("rm -f /run/tessera/restart-needed"))
    }

    @Test
    fun `the script is plain LF text`() {
        assertTrue("the asset has CRLF line endings", !text.contains("\r\n"))
        assertTrue(text.startsWith("#!/bin/bash"))
    }
}
