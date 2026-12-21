// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.SocketTimeoutException

/**
 * The guest-side assistant daemon (`assistant-daemon.py`): runs a configured agent command
 * inside the Linux container and streams stdout/stderr back over `/run/tessera/assistant.sock`
 * (newline-delimited JSON). The app owns profiles, settings and triggers; the daemon owns
 * process execution, timeouts, output caps and adapter discovery.
 */
internal object AssistantDaemon {
    const val SCRIPT = "assistant-daemon.py"
    const val SOCKET = "assistant.sock"
    const val PID = "assistant.pid"
    const val SESSION = "assistant-daemon"
    private const val LOG_PATH = "/tmp/tessera-assistant.log"
    private const val MAX_LINE_CHARS = 8 * 1024 * 1024
    private const val GUEST_PATH = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    private val ensureLock = Mutex()

    fun socketFile(bridge: AgentBridge) = java.io.File(bridge.guestDir, SOCKET)

    /** Sends one request and returns its `result` object; throws with the daemon's own error. */
    suspend fun request(
        bridge: AgentBridge,
        payload: JSONObject,
        timeoutMs: Int,
        onEvent: ((JSONObject) -> Unit)? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val socket = android.net.LocalSocket()
        try {
            socket.connect(
                android.net.LocalSocketAddress(
                    socketFile(bridge).absolutePath,
                    android.net.LocalSocketAddress.Namespace.FILESYSTEM,
                ),
            )
            socket.soTimeout = timeoutMs.coerceIn(1_000, Int.MAX_VALUE)
            val out: OutputStream = socket.outputStream
            out.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            while (true) {
                val line = readBoundedLine(reader)
                    ?: throw IOException("the assistant daemon closed the connection before replying")
                val message = runCatching { JSONObject(line) }.getOrElse {
                    throw IOException("the assistant daemon sent an unreadable reply")
                }
                when (val event = message.optString("event")) {
                    "", "done" -> {
                        if (!message.optBoolean("ok", false)) {
                            val reason = message.optString("error").trim().take(2_000)
                            throw IllegalStateException(reason.ifBlank { "the assistant daemon refused the request" })
                        }
                        return@withContext message.optJSONObject("result") ?: JSONObject()
                    }
                    else -> {
                        onEvent?.invoke(message.put("event", event))
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            JSONObject()
        } catch (_: SocketTimeoutException) {
            throw IllegalStateException("the assistant daemon did not answer within ${timeoutMs / 1000}s")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readBoundedLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        var count = 0
        while (true) {
            val c = reader.read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString()
            count++
            if (count > MAX_LINE_CHARS) throw IOException("the assistant daemon reply exceeded the bound")
            line.append(c.toChar())
        }
    }

    /** Ensures a live daemon, returning its status; stale sockets are cleaned by a fresh start. */
    suspend fun ensure(bridge: AgentBridge): JSONObject = ensureLock.withLock {
        bridge.copyShim()
        if (socketFile(bridge).exists()) {
            val alive = runCatching {
                request(bridge, JSONObject().put("id", 1).put("op", "status"), 2_500)
            }.getOrNull()
            if (alive != null) return@withLock alive
            runCatching { socketFile(bridge).delete() }
        }
        val result = runGuest(bridge, startScript(bridge.context.applicationInfo.uid))
        if (!result.ok) {
            throw IllegalStateException(
                result.err.ifBlank { result.text }.trim()
                    .ifBlank { "the guest assistant daemon did not start" },
            )
        }
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            delay(100)
            if (!socketFile(bridge).exists()) continue
            val alive = runCatching {
                request(bridge, JSONObject().put("id", 1).put("op", "status"), 2_500)
            }.getOrNull()
            if (alive != null) return@withLock alive
        }
        val log = runCatching {
            runGuest(bridge, "$GUEST_PATH\ntail -n 6 $LOG_PATH 2>/dev/null").text.trim()
        }.getOrNull().orEmpty()
        throw IllegalStateException(
            "the guest assistant daemon did not answer" +
                if (log.isNotBlank()) ": $log" else "; see $LOG_PATH",
        )
    }

    suspend fun status(bridge: AgentBridge): JSONObject = ensure(bridge)

    suspend fun adapters(bridge: AgentBridge): List<AssistantAdapter> {
        ensure(bridge)
        val result = request(
            bridge,
            JSONObject().put("id", 2).put("op", "adapters"),
            15_000,
        )
        val array = result.optJSONArray("adapters") ?: return emptyList()
        val out = LinkedHashMap<String, AssistantAdapter>()
        for (i in 0 until minOf(array.length(), 128)) {
            val item = array.optJSONObject(i) ?: continue
            val adapter = runCatching { parseAssistantAdapter(item) }.getOrNull() ?: continue
            if (out.size < 64) out.putIfAbsent(adapter.id, adapter)
        }
        return out.values.toList()
    }

    suspend fun cancel(bridge: AgentBridge, runId: String): Boolean {
        val result = runCatching {
            request(
                bridge,
                JSONObject().put("id", 3).put("op", "cancel").put("runId", runId),
                5_000,
            )
        }.getOrNull() ?: return false
        return result.optBoolean("cancelled", false)
    }

    suspend fun runGuest(bridge: AgentBridge, script: String) =
        bridge.guest(script)

    private fun startScript(appUid: Int) = """
        $GUEST_PATH
        DIR=/run/tessera
        [ -f "${'$'}DIR/$SCRIPT" ] || { echo "$SCRIPT is missing from ${'$'}DIR; call tessera.repair" >&2; exit 1; }
        command -v python3 >/dev/null 2>&1 || { echo "Python 3 is missing in the Linux guest; run tessera.repair packages=true" >&2; exit 1; }
        pkill -TERM -f "[a]ssistant-daemon.py" 2>/dev/null
        sleep 0.15
        pkill -KILL -f "[a]ssistant-daemon.py" 2>/dev/null
        rm -f "${'$'}DIR/$SOCKET" "${'$'}DIR/$PID"
        export TESSERA_ASSISTANT_UID=$appUid
        nohup python3 "${'$'}DIR/$SCRIPT" >$LOG_PATH 2>&1 </dev/null &
        echo ASSISTANT_STARTED
    """.trimIndent()
}
