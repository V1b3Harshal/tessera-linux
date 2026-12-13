// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises privileged execution without starting a root shell or binding Shizuku.
 * Android Context is named but never used because this is a plain JVM fake.
 */
class FakePrivilegedExecutorTest {
    private data class Call(val su: String?, val script: String, val timeoutMs: Long)

    private class FakePrivilegedExecutor(
        private val results: List<Privilege.ExecResult>,
    ) : PrivilegedExecutor {
        val calls = mutableListOf<Call>()
        private var next = 0

        override suspend fun execResult(
            context: android.content.Context,
            su: String?,
            script: String,
            timeoutMs: Long,
        ): Privilege.ExecResult {
            calls += Call(su, script, timeoutMs)
            return results[next++]
        }

        override suspend fun exec(
            context: android.content.Context,
            su: String?,
            script: String,
            timeoutMs: Long,
        ): Privilege.Exec? = when (val result = execResult(context, su, script, timeoutMs)) {
            is Privilege.ExecResult.Exit -> Privilege.Exec(result.code, result.out, result.err)
            Privilege.ExecResult.TimedOut -> Privilege.Exec(124, "", result.failureText.orEmpty())
            is Privilege.ExecResult.StartFailed, Privilege.ExecResult.NoBackend -> null
        }
    }

    /** The fake never dereferences this JVM-only stand-in. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> absent(): T = null as T

    private val context: android.content.Context = absent()

    @Test fun `the seam carries every result kind through unchanged`() = runBlocking {
        val exit = Privilege.ExecResult.Exit(0, "out", "err")
        val startFailed = Privilege.ExecResult.StartFailed("su missing")
        val fake = FakePrivilegedExecutor(
            listOf(exit, startFailed, Privilege.ExecResult.TimedOut, Privilege.ExecResult.NoBackend),
        )

        assertSame(exit, fake.execResult(context, "su", "id"))
        assertSame(startFailed, fake.execResult(context, "su", "id"))
        assertSame(Privilege.ExecResult.TimedOut, fake.execResult(context, "su", "id"))
        assertSame(Privilege.ExecResult.NoBackend, fake.execResult(context, "su", "id"))
    }

    @Test fun `the fake records calls and interface defaults`() = runBlocking {
        val fake = FakePrivilegedExecutor(
            listOf(
                Privilege.ExecResult.Exit(0, "", ""),
                Privilege.ExecResult.Exit(0, "", ""),
                Privilege.ExecResult.Exit(0, "", ""),
            ),
        )

        fake.execResult(context, "/sbin/su", "settings get global x", 5_000)
        fake.execResult(context, null, "id")
        fake.exec(context, null, "id")

        assertEquals(Call("/sbin/su", "settings get global x", 5_000), fake.calls[0])
        assertEquals(120_000L, fake.calls[1].timeoutMs)
        assertEquals(120_000L, fake.calls[2].timeoutMs)
    }

    @Test fun `a fake stands in wherever the real executor is expected`() = runBlocking {
        val executor: PrivilegedExecutor = FakePrivilegedExecutor(
            listOf(Privilege.ExecResult.Exit(0, "ok", "")),
        )

        val result = executor.execResult(context, null, "id")

        assertTrue(result.ok)
        assertEquals("ok", result.out)
        assertNull(result.failureText)
    }
}
