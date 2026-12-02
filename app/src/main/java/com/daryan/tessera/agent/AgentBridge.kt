// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.util.Log
import com.daryan.tessera.LauncherContainer
import com.daryan.tessera.LauncherViewModel
import com.daryan.tessera.BackendMode
import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.container.PermissionManifest
import com.daryan.tessera.container.Privilege
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tessera's hands for agents: a Unix socket in the app's private storage, bound into every
 * container at [ContainerPaths.AGENT_GUEST], speaking newline-delimited JSON-RPC.
 *
 * A harness inside the container runs `tessera-mcp` (shipped beside the socket), which turns
 * the registry into an MCP stdio server. Nothing polls: a call is one socket round trip, and
 * the app executes it in-process with the rights the user already granted.
 *
 * The socket lives under the app's data directory, so other Android apps cannot reach it;
 * callers also prove they read the token file. Root and adb callers could reach it anyway,
 * which is the same trust boundary as [com.daryan.tessera.ui.labs.LabTriggerProvider].
 */
class AgentBridge(
    val context: Context,
    val container: LauncherContainer,
) {
    val dir: File = container.paths.agentDir
    val socketFile: File = File(dir, SOCKET_NAME)
    val registry = AgentRegistry()

    /** The user's yes/no policy for tools that change the phone. */
    val permissions = AgentPermissions(File(dir, "agent-permissions.json"))

    /**
     * Destructive calls waiting on the user. App-scoped, so a prompt shows in whichever screen
     * is in front and answering it does not depend on the launcher being alive.
     */
    val approvals = AgentApprovals(context, permissions)

    /**
     * Launches an app with the UI's full pipeline (drives, USB, phone adb). The view model sets
     * it while it exists; the fallback below handles the common PRoot and chroot cases.
     */
    @Volatile
    var launchHook: (suspend (PermissionManifest) -> JSONObject)? = null

    private val clients = CopyOnWriteArrayList<Client>()
    private val running = AtomicBoolean(false)
    private var server: LocalServerSocket? = null
    private var serverSocket: LocalSocket? = null
    private var acceptThread: Thread? = null

    /** Read once per call by [Privilege][com.daryan.tessera.container.Privilege]. */
    val su: String? get() = HostProbe.SU_PATHS.firstOrNull { File(it).exists() }

    fun start() {
        if (!enabled(context)) return
        if (!running.compareAndSet(false, true)) return
        dir.mkdirs()
        ensureUserFiles()
        writeToken()
        registerAgentTools(this)
        registerAgentLabTools(this)
        registerAgentSetupTools(this)
        copyShim()
        recordChangelog()
        startServer()
        Log.i(TAG, "agent bridge on ${socketFile.absolutePath}, ${registry.size} tools, revision ${registry.revision()}")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { server?.close() }
        runCatching { serverSocket?.close() }
        server = null
        serverSocket = null
        clients.forEach { it.close() }
        clients.clear()
        socketFile.delete()
    }

    /** Tells connected harnesses that the tool list changed, so MCP clients reload it. */
    fun toolsChanged() {
        val params = JSONObject().put("revision", registry.revision()).put("tools", registry.size)
        clients.forEach { it.notify("notifications/tools/list_changed", params) }
    }

    suspend fun launch(manifest: PermissionManifest): JSONObject {
        launchHook?.let { return it(manifest) }
        return withContext(Dispatchers.Main) {
            val prefs = context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
            val mode = runCatching {
                BackendMode.valueOf(prefs.getString("backend_mode", null)!!)
            }.getOrDefault(BackendMode.PROOT)
            val probe = withContext(Dispatchers.IO) { HostProbe(container.paths).probe() }
            val backend = when (mode) {
                BackendMode.PROOT -> container.proot()
                BackendMode.CHROOT -> probe.su?.let { container.chroot(it) }
                BackendMode.DROIDSPACES -> null
            } ?: throw IllegalStateException(
                "This phone's ${mode.label} backend is not ready; open Tessera and start an app once, then retry",
            )
            val session = container.sessions.launch(manifest, backend)
            JSONObject()
                .put("session", session.session.id)
                .put("pid", session.pid)
                .put("app", manifest.name)
                .put("backend", session.backend)
        }
    }

    /** The app's catalogue as agents see it: bundled, store-installed, system and shortcuts. */
    fun apps(): List<PermissionManifest> {
        val shortcuts = container.shortcuts.shortcuts.value.map { it.toManifest(container.diagnostics.dir) }
        val bundled = container.bundledApps
        val user = container.registry.userApps.value
        val system = container.systemApps.apps.value
        return (bundled + user.filterNot { u -> bundled.any { it.id == u.id } } + shortcuts + system)
            .distinctBy { it.id }
    }

    fun applyOverrides(app: PermissionManifest): PermissionManifest =
        container.exec.apply(container.permissions.apply(app))

    // ---- protocol -------------------------------------------------------------------------

    private fun startServer() {
        runCatching { socketFile.delete() }
        // A filesystem socket, not Android's default abstract namespace: the container reaches it
        // through the /run/tessera bind mount, so its netns and path translation don't matter.
        val bound = LocalSocket()
        bound.bind(
            LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM),
        )
        val local = LocalServerSocket(bound.fileDescriptor)
        serverSocket = bound
        server = local
        acceptThread = Thread({
            while (running.get()) {
                val socket = runCatching { local.accept() }.getOrNull() ?: break
                if (!running.get()) {
                    runCatching { socket.close() }
                    break
                }
                val client = Client(socket)
                clients += client
                client.start()
            }
        }, "tessera-agent-accept").apply {
            isDaemon = true
            start()
        }
    }

    private suspend fun dispatch(request: JSONObject, session: String?): JSONObject {
        val id = request.opt("id")
        val method = request.optString("method")
        return try {
            when (method) {
                "hello" -> ok(id, hello())
                "ping" -> ok(id, JSONObject().put("ok", true).put("revision", registry.revision()))
                "tools/list" -> ok(id, registry.manifest(disabledTools()))
                "tools/call" -> {
                    val params = request.optJSONObject("params") ?: JSONObject()
                    val name = params.optString("name")
                    val arguments = params.optJSONObject("arguments") ?: JSONObject()
                    if (name in disabledTools()) {
                        return error(id, -32602, "$name is turned off in Tessera's agent config")
                    }
                    val tool = registry.get(name)
                        ?: return error(id, -32601, "Unknown tool $name")
                    if (tool.destructive) {
                        approvalProblem(tool, arguments, session)?.let { return error(id, -32000, it) }
                    }
                    val result = tool.handler(arguments, AgentCall(context, session, name))
                    ok(id, JSONObject().put("result", jsonOf(result)).put("isError", false))
                }
                "resources/list" -> ok(id, JSONObject().put("resources", resources()))
                "resources/read" -> {
                    val uri = request.optJSONObject("params")?.optString("uri").orEmpty()
                    val text = readResource(uri, session)
                    ok(
                        id,
                        JSONObject().put(
                            "contents",
                            JSONArray().put(JSONObject().put("uri", uri).put("mimeType", "application/json").put("text", text)),
                        ),
                    )
                }
                "prompts/list" -> ok(id, JSONObject().put("prompts", AgentPrompts.list()))
                "prompts/get" -> {
                    val params = request.optJSONObject("params") ?: JSONObject()
                    val name = params.optString("name")
                    val prompt = AgentPrompts.get(name, params.optJSONObject("arguments") ?: JSONObject())
                        ?: return error(id, -32602, "Unknown prompt $name")
                    ok(id, prompt)
                }
                else -> error(id, -32601, "Unknown method $method")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "tool failed: $method", t)
            error(id, -32000, t.message ?: t.toString())
        }
    }

    /**
     * Whether this destructive call may run, or the reason it may not. Read-only tools never
     * come here. The user's policy wins over the tool's own `destructive` hint: a tool they set
     * to Allow runs without a prompt, one they set to Deny never runs, and Ask waits for the UI.
     */
    private suspend fun approvalProblem(tool: AgentTool, arguments: JSONObject, session: String?): String? {
        when (permissions.access(tool.name)) {
            ToolAccess.DENY -> return "${tool.name} is blocked in Tessera → Agent permissions"
            ToolAccess.ALLOW -> return null
            ToolAccess.ASK -> Unit
        }
        if (permissions.isGrantedForSession(tool.name)) return null
        val request = ApprovalRequest(
            id = APPROVALS.incrementAndGet().toLong(),
            tool = tool.name,
            title = tool.title,
            description = tool.description,
            // JSONObject escapes "/" as "\/"; a path reads better as it was written.
            arguments = arguments.toString(2).replace("\\/", "/"),
            sessionId = session,
        )
        approvals.ask(request)
        val decision = try {
            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { request.answer.await() }
        } finally {
            approvals.done(request)
        }
        return when (decision) {
            ApprovalDecision.ONCE -> null
            ApprovalDecision.SESSION -> {
                permissions.grantSession(tool.name)
                null
            }
            ApprovalDecision.ALWAYS -> {
                permissions.setAccess(tool.name, ToolAccess.ALLOW)
                null
            }
            ApprovalDecision.DENY, null -> "The user did not allow ${tool.name}"
        }
    }

    private fun hello(): JSONObject = JSONObject()
        .put("protocol", PROTOCOL)
        .put("revision", registry.revision())
        .put("version", versionName())
        .put("guestDir", ContainerPaths.AGENT_GUEST)
        .put("tools", registry.toolsJson(disabledTools()))
        .put("resources", resources())
        .put("instructions", registry.instructions(disabled = disabledTools()))
        .put("config", config())
        .put("state", stateText().take(MAX_STATE))

    private fun resources(): JSONArray = JSONArray().apply {
        put(resource("tessera://state", "Phone state", "How this phone and its Linux system are set up right now."))
        put(resource("tessera://capabilities", "Capabilities", "Every tool this Tessera build exposes, with its schema."))
        put(resource("tessera://changelog", "Changelog", "Tools added or changed, newest first, since earlier runs."))
        put(resource("tessera://apps", "Apps", "Launchable Linux apps and shortcuts, with their permissions."))
        put(resource("tessera://info", "Info", "Tessera version, Android version, privilege and backend."))
        put(resource("tessera://doctor", "Doctor", "The live setup check: bridge, guest, displays, harnesses, Android killers."))
    }

    private fun resource(uri: String, name: String, description: String) = JSONObject()
        .put("uri", uri)
        .put("name", name)
        .put("description", description)
        .put("mimeType", "application/json")

    private suspend fun readResource(uri: String, session: String?): String = when (uri) {
        "tessera://state" -> stateText()
        "tessera://capabilities" -> registry.manifest().toString(2)
        "tessera://changelog" -> changelog().toString(2)
        "tessera://apps" -> callForResource("apps.list", JSONObject(), session)
        "tessera://info" -> callForResource("tessera.info", JSONObject(), session)
        "tessera://doctor" -> callForResource("tessera.doctor", JSONObject(), session)
        else -> throw IllegalArgumentException("Unknown resource $uri")
    }

    private suspend fun callForResource(name: String, args: JSONObject, session: String?): String {
        val tool = registry.get(name) ?: throw IllegalArgumentException("Unknown tool $name")
        return jsonOf(tool.handler(args, AgentCall(context, session, name))).toString()
    }

    fun stateText(): String {
        val file = container.diagnostics.stateFile
        val read = runCatching { file.readText() }
        val text = read.getOrNull()
        if (!text.isNullOrBlank()) {
            // Setup writes the snapshot when it opens; the bridge can be updated after that.
            // Patch the live fields so `tessera.state` never contradicts `tessera.info`
            // (bug report, BUG-6). A snapshot we can't parse is returned untouched.
            val live = runCatching {
                JSONObject(text).apply {
                    put("version", versionName())
                    put("versionCode", versionCode())
                    put("revision", registry.revision())
                    put(
                        "bridge",
                        JSONObject()
                            .put("enabled", enabled(context))
                            .put("tools", registry.size)
                            .put("revision", registry.revision()),
                    )
                }.toString(2)
            }.getOrNull()
            return live ?: text
        }
        val reason = when {
            !enabled(context) -> "Diagnostics are off in Setup"
            read.isFailure -> "Couldn't read the snapshot: ${read.exceptionOrNull()?.message ?: "unknown error"}"
            else -> "No state snapshot yet"
        }
        return JSONObject()
            .put("ok", false)
            .put("error", reason)
            .put("detail", "Open Tessera → Setup; it refreshes diagnostics on open. Or tap Refresh diagnostics.")
            .put("path", file.absolutePath)
            .toString(2)
    }

    /** The user's agent settings, editable from Setup or from inside Linux at [ContainerPaths.AGENT_GUEST]. */
    fun config(): JSONObject = runCatching {
        JSONObject(File(dir, CONFIG).readText())
    }.getOrDefault(JSONObject())

    private fun disabledTools(): Set<String> = runCatching {
        val array = config().optJSONArray("disabledTools") ?: JSONArray()
        (0 until array.length()).map { array.getString(it) }.toSet()
    }.getOrDefault(emptySet())

    /** Text the user wrote into one of the agent files, with template comments removed. */
    fun userText(name: String): String = runCatching {
        File(dir, name).readText()
            .replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
            .trim()
    }.getOrDefault("")

    private fun ensureUserFiles() {
        runCatching {
            // User rules moved into each harness's own settings; drop the old Tessera copy.
            File(dir, "instructions.md").delete()
            File(dir, CONFIG).takeIf { !it.exists() }?.writeText(
                """
                {
                  "disabledTools": []
                }
                """.trimIndent() + "\n",
            )
            // The per-harness toggles are gone; keep the rest of the user's switches.
            val config = config()
            if (config.has("harnesses")) {
                config.remove("harnesses")
                File(dir, CONFIG).writeText(config.toString(2) + "\n")
            }
            File(dir, SKILL).takeIf { !it.exists() }?.writeText(
                """
                <!-- Extra notes for the generated Tessera skill. Agents and you can edit this;
                     it is appended to ~/.agents/skills/tessera/SKILL.md on install. -->
                """.trimIndent() + "\n",
            )
        }.onFailure { Log.w(TAG, "couldn't write agent config", it) }
    }

    fun changelog(): JSONArray = runCatching {
        JSONArray(File(dir, CHANGELOG).readText())
    }.getOrDefault(JSONArray())

    private fun recordChangelog() {
        runCatching {
            val file = File(dir, CHANGELOG)
            val entries = runCatching { JSONArray(file.readText()) }.getOrDefault(JSONArray())
            val revision = registry.revision()
            val version = versionName()
            val last = entries.optJSONObject(entries.length() - 1)
            if (last?.optString("revision") == revision && last.optString("version") == version) return
            entries.put(
                JSONObject()
                    .put("at", System.currentTimeMillis())
                    .put("version", version)
                    .put("revision", revision)
                    .put("tools", JSONArray(registry.all().map { it.name })),
            )
            val keep = (0 until entries.length()).toList().takeLast(20)
            val trimmed = JSONArray().also { out -> keep.forEach { out.put(entries.get(it)) } }
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(trimmed.toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(trimmed.toString(2))
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "couldn't record changelog", it) }
    }

    private fun copyShim() {
        runCatching {
            val target = File(dir, SHIM)
            val fresh = context.assets.open("agent/$SHIM").use { input -> input.readBytes() }
            if (!target.exists() || !target.readBytes().contentEquals(fresh)) {
                target.writeBytes(fresh)
            }
            target.setExecutable(true, false)
            target.setReadable(true, false)
            // The guest repair copies this over the harness's wrapper; /run/tessera is the
            // one folder both sides see.
            runCatching {
                val wrapper = File(dir, "camoufox-mcp-server.mjs")
                val fresh = context.assets.open("agent/camoufox-mcp-server.mjs").use { it.readBytes() }
                if (!wrapper.exists() || !wrapper.readBytes().contentEquals(fresh)) wrapper.writeBytes(fresh)
                wrapper.setReadable(true, false)
            }
            File(dir, "revision").writeText(registry.revision())
        }.onFailure { Log.w(TAG, "couldn't install $SHIM", it) }
    }

    /** Re-applies the files the guest runs; [registerAgentSetupTools]' repair calls this. */
    fun repairFiles() {
        dir.mkdirs()
        ensureUserFiles()
        writeToken()
        copyShim()
    }

    private fun writeToken() {
        runCatching {
            val file = File(dir, TOKEN)
            if (file.exists()) {
                file.setReadable(false, false)
                file.setReadable(true, true)
                return
            }
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            file.writeText(bytes.joinToString("") { "%02x".format(it) })
            file.setReadable(false, false)
            file.setReadable(true, true)
        }
    }

    private fun token(): String = runCatching { File(dir, TOKEN).readText().trim() }.getOrDefault("")

    internal fun versionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    internal fun versionCode(): Long = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    }.getOrDefault(0L)

    private fun ok(id: Any?, result: JSONObject): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

    private fun error(id: Any?, code: Int, message: String): JSONObject =
        JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))

    /** One harness connection: reads requests, answers on the same socket, can be notified. */
    private inner class Client(private val socket: LocalSocket) {
        private val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
        private val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
        private val writeLock = Any()
        private val alive = AtomicBoolean(true)
        private val pending = AtomicInteger()
        private var authenticated = false
        private var session: String? = null

        fun start() = Thread({ loop() }, "tessera-agent-client").apply {
            isDaemon = true
            start()
        }

        private fun loop() {
            try {
                while (alive.get()) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val request = runCatching { JSONObject(line) }.getOrElse {
                        send(error(null, -32700, "Invalid JSON"))
                        continue
                    }
                    session = request.optString("session").takeIf { it.isNotBlank() }
                    if (!authenticated) {
                        if (request.optString("method") != "hello" || request.optString("token") != token()) {
                            send(error(request.opt("id"), -32001, "Not authenticated"))
                            break
                        }
                        authenticated = true
                    }
                    // A slow tool must not hold up the next request on this connection.
                    pending.incrementAndGet()
                    container.scope.launch(Dispatchers.IO) {
                        val response = dispatch(request, session)
                        send(response)
                        pending.decrementAndGet()
                    }
                }
            } catch (t: Throwable) {
                if (alive.get()) Log.d(TAG, "client ended: ${t.message}")
            } finally {
                close()
            }
        }

        fun notify(method: String, params: JSONObject) {
            send(JSONObject().put("jsonrpc", "2.0").put("method", method).put("params", params))
        }

        private fun send(message: JSONObject) {
            if (!alive.get()) return
            synchronized(writeLock) {
                runCatching {
                    writer.write(message.toString())
                    writer.write("\n")
                    writer.flush()
                }.onFailure { close() }
            }
        }

        fun close() {
            if (!alive.compareAndSet(true, false)) return
            clients.remove(this)
            runCatching { reader.close() }
            runCatching { writer.close() }
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val TAG = "TesseraAgent"
        private const val SOCKET_NAME = "agent.sock"
        private const val SHIM = "tessera-mcp"
        private const val TOKEN = "token"
        private const val CHANGELOG = "changelog.json"
        private const val CONFIG = "config.json"
        private const val SKILL = "skill.md"
        private const val PROTOCOL = 1
        private const val MAX_STATE = 24_000
        private const val KEY_ENABLED = "agent_enabled"

        /** How long an approval prompt waits before the call is refused. */
        private const val APPROVAL_TIMEOUT_MS = 180_000L
        private val APPROVALS = AtomicInteger(4200)

        /** The master switch in Setup; on by default, since the socket is app-private. */
        fun enabled(context: Context): Boolean =
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true)

        fun setEnabled(context: Context, on: Boolean) {
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply()
        }
    }
}
