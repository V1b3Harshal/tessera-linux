// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.container.GuestShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * The guest side of the optional browser: a Node helper (`browser-bridge.mjs`) that owns one
 * headless Chromium over `--remote-debugging-pipe` and exposes a loopback JSON-line control
 * socket. The helper picks a free port and a fresh token at start and writes both to
 * `/run/tessera/browser.json`, which the app reads from its private guest folder.
 *
 * The helper runs detached in its own one-shot shell session ([SESSION]), so it outlives the
 * shell that started it and is reaped by the app's startup sweep after a restart. Commands are
 * serialized by the helper; replies are bounded so a page cannot make the bridge buffer forever.
 */
internal object BrowserServer {
    const val SESSION = "browser-server"
    const val SCRIPT = "browser-bridge.mjs"
    const val REGISTRY = "browser.json"
    const val MAX_LINE_BYTES = 24 * 1024 * 1024
    const val PROBE_TIMEOUT_MS = 3_000
    private const val GUEST_PATH = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    data class Registry(
        val port: Int,
        val token: String,
        val pid: Int,
        val chromePid: Int?,
        val startedAt: String,
    )

    /** Pure parser so a truncated or hostile registry file is refused instead of half-used. */
    internal fun parseRegistry(text: String): Registry? {
        if (text.length > 8192) return null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val port = json.optInt("port", 0)
        val token = json.optString("token").trim()
        val pid = json.optInt("pid", 0)
        if (port !in 1..65535 || pid <= 1) return null
        if (token.length !in 32..128 || !token.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val chrome = json.optInt("chromePid", 0).takeIf { it > 1 }
        return Registry(port, token, pid, chrome, json.optString("startedAt").take(40))
    }

    fun registryFile(bridge: AgentBridge): File = File(bridge.guestDir, REGISTRY)

    fun readRegistry(bridge: AgentBridge): Registry? {
        val file = registryFile(bridge)
        if (!file.isFile || file.length() > 8192) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return parseRegistry(text)
    }

    suspend fun runGuest(bridge: AgentBridge, script: String): GuestShell.Result {
        val (backend, root) = bridge.backend()
        return GuestShell.startOneShot(
            backend, bridge.container.paths, SESSION, root = root, network = true,
        ).use { it.run(script) }
    }

    /** One authenticated request over loopback; errors carry the helper's own message. */
    suspend fun call(
        bridge: AgentBridge,
        cmd: String,
        args: JSONObject = JSONObject(),
        timeoutMs: Int = 15_000,
    ): JSONObject {
        val registry = readRegistry(bridge)
            ?: throw IllegalStateException("No browser helper is running; call browser.start")
        val line = JSONObject()
            .put("token", registry.token)
            .put("cmd", cmd)
            .put("args", args)
            .toString()
        val response = withContext(Dispatchers.IO) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", registry.port), 2_500)
                    socket.soTimeout = timeoutMs.coerceAtLeast(1_000) + 1_500
                    socket.tcpNoDelay = true
                    val out = socket.getOutputStream()
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    readLineBounded(BufferedInputStream(socket.getInputStream()))
                }
            } catch (_: SocketTimeoutException) {
                throw IllegalStateException("The browser helper did not answer within ${timeoutMs / 1000}s")
            } catch (e: IOException) {
                registryFile(bridge).delete()
                throw IllegalStateException(
                    "The browser helper is not answering (${e.message ?: "connection failed"}); call browser.start to restart it",
                )
            }
        }
        val json = runCatching { JSONObject(response) }.getOrElse {
            throw IllegalStateException("The browser helper returned an unreadable reply")
        }
        if (!json.optBoolean("ok", false)) {
            val message = json.optString("error").trim().take(1000)
            throw IllegalStateException(message.ifBlank { "The browser helper refused the request" })
        }
        return json.optJSONObject("result") ?: JSONObject()
    }

    private fun readLineBounded(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("connection closed before a reply arrived")
            if (b == '\n'.code) break
            if (out.size() >= MAX_LINE_BYTES) {
                throw IOException("reply exceeded ${MAX_LINE_BYTES / (1024 * 1024)} MiB")
            }
            out.write(b)
        }
        return String(out.toByteArray(), Charsets.UTF_8).trim()
    }

    /**
     * Ensures the helper answers. A stale registry (the app's startup sweep or a crash killed
     * the helper) is removed and a fresh helper is started through one guest shell.
     */
    suspend fun ensureHelper(bridge: AgentBridge): JSONObject {
        if (readRegistry(bridge) != null) {
            val probe = runCatching { call(bridge, "status", JSONObject(), PROBE_TIMEOUT_MS) }
            if (probe.isSuccess) return probe.getOrThrow()
            registryFile(bridge).delete()
        }
        return startHelper(bridge)
    }

    private suspend fun startHelper(bridge: AgentBridge): JSONObject {
        val result = runGuest(bridge, START_SCRIPT)
        if (!result.ok) {
            throw IllegalStateException(
                result.err.ifBlank { result.text }.trim().ifBlank { "The browser helper did not start" },
            )
        }
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (readRegistry(bridge) != null) {
                val probe = runCatching { call(bridge, "status", JSONObject(), PROBE_TIMEOUT_MS) }
                if (probe.isSuccess) return probe.getOrThrow()
            }
            delay(100)
        }
        val log = runCatching {
            runGuest(bridge, "$GUEST_PATH\ntail -n 4 /tmp/tessera-browser.log 2>/dev/null").text.trim()
        }.getOrNull().orEmpty()
        throw IllegalStateException(
            "The browser helper did not answer" + if (log.isNotBlank()) ": $log" else "; see /tmp/tessera-browser.log",
        )
    }

    /** Starts Chromium if the helper is up; returns live status. */
    suspend fun start(bridge: AgentBridge): JSONObject {
        ensureHelper(bridge)
        call(bridge, "start", JSONObject(), 30_000)
        return status(bridge)
    }

    suspend fun page(bridge: AgentBridge, cmd: String, args: JSONObject, timeoutMs: Int): JSONObject {
        ensureHelper(bridge)
        return call(bridge, cmd, args, timeoutMs)
    }

    suspend fun close(bridge: AgentBridge): JSONObject {
        val registry = readRegistry(bridge)
        val hadHelper = registry != null
        var graceful = false
        if (hadHelper) {
            graceful = runCatching { call(bridge, "close", JSONObject(), 8_000) }.isSuccess
        }
        registryFile(bridge).delete()
        if (hadHelper && !graceful) runCatching { runGuest(bridge, STOP_SCRIPT) }
        return JSONObject().put("closed", true).put("wasRunning", hadHelper)
    }

    suspend fun status(bridge: AgentBridge): JSONObject {
        val probe = probeEnvironment(bridge)
        val registry = readRegistry(bridge)
        var live: JSONObject? = null
        if (registry != null) {
            live = runCatching { call(bridge, "status", JSONObject(), PROBE_TIMEOUT_MS) }.getOrNull()
            if (live == null) registryFile(bridge).delete()
        }
        return statusJson(
            bridge,
            probe = probe,
            live = live,
            stale = registry != null && live == null,
        )
    }

    private data class Probe(val chromium: Boolean, val version: String?, val node: Boolean)

    private fun statusJson(
        bridge: AgentBridge,
        probe: Probe,
        live: JSONObject?,
        stale: Boolean,
    ): JSONObject {
        val helperFile = File(bridge.guestDir, SCRIPT)
        val liveVersion = live?.optText("browserVersion")
        val out = JSONObject()
            .put("installed", probe.chromium)
            .put("version", probe.version ?: liveVersion ?: JSONObject.NULL)
            .put("node", probe.node)
            .put("helper", helperFile.isFile)
            .put("running", live != null)
            .put("ready", live?.optBoolean("browserRunning", false) ?: false)
            .put("browserVersion", liveVersion ?: JSONObject.NULL)
            .put("url", live?.optText("url") ?: JSONObject.NULL)
            .put("title", live?.optText("title") ?: JSONObject.NULL)
            .put("helperPid", live?.optInt("helperPid", 0)?.takeIf { it > 0 } ?: JSONObject.NULL)
            .put("staleRegistryCleaned", stale)
        if (live != null) {
            out.put("startedAt", live.optText("startedAt") ?: "")
            out.put("idleTimeoutSec", live.optInt("idleTimeoutSec", 0))
        }
        if (!probe.chromium || !probe.node) {
            out.put(
                "fix",
                buildList {
                    if (!probe.chromium) add("Chromium")
                    if (!probe.node) add("Node.js")
                }.joinToString(" and ") + " missing in the Linux guest; call browser.install",
            )
        }
        return out
    }

    /** org.json's `optString` turns JSON null into "null"; a missing page field is absent. */
    private fun JSONObject.optText(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }
    }

    /** Whether Chromium and Node are present in the guest, and Chromium's version line. */
    private suspend fun probeEnvironment(bridge: AgentBridge): Probe {
        val result = runGuest(bridge, PROBE_SCRIPT)
        if (!result.ok) return Probe(chromium = false, version = null, node = false)
        var chromium = false
        var version: String? = null
        var node = false
        for (line in result.text.lineSequence()) {
            val clean = line.trim()
            when {
                clean == "installed=1" -> chromium = true
                clean == "node=1" -> node = true
                clean.startsWith("version=") -> version = clean.removePrefix("version=").trim().takeIf { it.isNotBlank() }
            }
        }
        return Probe(chromium, version, node)
    }

    suspend fun install(bridge: AgentBridge): JSONObject {
        val result = runGuest(bridge, INSTALL_SCRIPT)
        if (!result.ok) {
            throw IllegalStateException(
                result.err.ifBlank { result.text }.trim().ifBlank { "Chromium installation failed" },
            )
        }
        val lines = result.text.lines().map { it.trim() }.filter { it.isNotBlank() }
        val already = lines.any { it == "ALREADY_INSTALLED" }
        val version = lines.firstOrNull { it.contains("Chromium", ignoreCase = true) }
        val nodeVersion = lines.firstOrNull { Regex("^v\\d+\\.\\d+").containsMatchIn(it) }
        return JSONObject()
            .put("installed", true)
            .put("already", already)
            .put("version", version ?: JSONObject.NULL)
            .put("node", nodeVersion ?: JSONObject.NULL)
    }

    private val START_SCRIPT = """
        $GUEST_PATH
        DIR=/run/tessera
        if [ ! -f "${'$'}DIR/$SCRIPT" ]; then
          echo "$SCRIPT is missing from ${'$'}DIR; call tessera.repair" >&2
          exit 1
        fi
        command -v node >/dev/null 2>&1 || { echo "Node.js is missing in the Linux guest; call browser.install" >&2; exit 1; }
        command -v chromium >/dev/null 2>&1 || { echo "Chromium is not installed in the Linux guest; call browser.install" >&2; exit 1; }
        if [ -f "${'$'}DIR/$REGISTRY" ]; then
          pid=${'$'}(sed -n 's/.*"pid":\([0-9][0-9]*\).*/\1/p' "${'$'}DIR/$REGISTRY" | head -n 1)
          [ -n "${'$'}pid" ] && kill -TERM "${'$'}pid" 2>/dev/null
        fi
        pkill -TERM -f "[b]rowser-bridge.mjs" 2>/dev/null
        pkill -TERM -f "[c]hromium.*${'$'}DIR/browser-profile" 2>/dev/null
        sleep 0.2
        pkill -KILL -f "[b]rowser-bridge.mjs" 2>/dev/null
        pkill -KILL -f "[c]hromium.*${'$'}DIR/browser-profile" 2>/dev/null
        rm -f "${'$'}DIR/$REGISTRY"
        nohup node "${'$'}DIR/$SCRIPT" >/tmp/tessera-browser.log 2>&1 </dev/null &
        echo BROWSER_STARTED
    """.trimIndent()

    private val STOP_SCRIPT = """
        $GUEST_PATH
        DIR=/run/tessera
        if [ -f "${'$'}DIR/$REGISTRY" ]; then
          pid=${'$'}(sed -n 's/.*"pid":\([0-9][0-9]*\).*/\1/p' "${'$'}DIR/$REGISTRY" | head -n 1)
          [ -n "${'$'}pid" ] && kill -TERM "${'$'}pid" 2>/dev/null
        fi
        pkill -TERM -f "[b]rowser-bridge.mjs" 2>/dev/null
        pkill -TERM -f "[c]hromium.*${'$'}DIR/browser-profile" 2>/dev/null
        sleep 0.4
        pkill -KILL -f "[b]rowser-bridge.mjs" 2>/dev/null
        pkill -KILL -f "[c]hromium.*${'$'}DIR/browser-profile" 2>/dev/null
        rm -f "${'$'}DIR/$REGISTRY" "${'$'}DIR/browser-profile/SingletonLock" "${'$'}DIR/browser-profile/SingletonSocket" "${'$'}DIR/browser-profile/SingletonCookie"
        echo BROWSER_STOPPED
    """.trimIndent()

    private val PROBE_SCRIPT = """
        $GUEST_PATH
        if command -v chromium >/dev/null 2>&1; then
          echo "installed=1"
          v=${'$'}(chromium --version 2>/dev/null | head -n 1)
          echo "version=${'$'}v"
        else
          echo "installed=0"
        fi
        if command -v node >/dev/null 2>&1; then echo "node=1"; else echo "node=0"; fi
    """.trimIndent()

    private val INSTALL_SCRIPT = """
        $GUEST_PATH
        need_chromium=0
        need_node=0
        command -v chromium >/dev/null 2>&1 || need_chromium=1
        command -v node >/dev/null 2>&1 || need_node=1
        if [ "${'$'}need_chromium" = 0 ] && [ "${'$'}need_node" = 0 ]; then
          echo "ALREADY_INSTALLED"
          (chromium --version 2>/dev/null || true) | head -n 1
          (node --version 2>/dev/null || true) | head -n 1
          exit 0
        fi
        packages=""
        [ "${'$'}need_chromium" = 1 ] && packages="chromium"
        [ "${'$'}need_node" = 1 ] && packages="${'$'}{packages:+${'$'}packages }nodejs"
        export DEBIAN_FRONTEND=noninteractive
        : >/tmp/tessera-browser-apt.log
        if ! timeout 600 apt-get update -qq >/tmp/tessera-browser-apt.log 2>&1; then
          echo "apt-get update failed:" >&2
          tail -n 8 /tmp/tessera-browser-apt.log >&2
          exit 1
        fi
        if ! timeout 900 apt-get install -y --no-install-recommends ${'$'}packages >>/tmp/tessera-browser-apt.log 2>&1; then
          echo "apt-get install ${'$'}packages failed:" >&2
          tail -n 12 /tmp/tessera-browser-apt.log >&2
          exit 1
        fi
        command -v chromium >/dev/null 2>&1 || { echo "apt-get finished but chromium is still missing" >&2; exit 1; }
        command -v node >/dev/null 2>&1 || { echo "apt-get finished but node is still missing" >&2; exit 1; }
        echo "INSTALLED"
        (chromium --version 2>/dev/null || true) | head -n 1
        (node --version 2>/dev/null || true) | head -n 1
    """.trimIndent()
}
