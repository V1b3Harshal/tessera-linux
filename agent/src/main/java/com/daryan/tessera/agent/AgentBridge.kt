// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.util.Log
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.container.AgentToken
import com.daryan.tessera.container.ContainerHost
import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.container.HostProbe
import com.daryan.tessera.container.Session
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.Privilege
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * Tessera's hands for agents: a Unix socket in the app's private storage, speaking
 * newline-delimited JSON-RPC. Each container gets only its own session's folder at
 * [ContainerPaths.AGENT_GUEST] ([ContainerPaths.agentSessionDir]); the caller's session is
 * derived from the token it presents.
 *
 * A harness inside the container runs `tessera-mcp` (shipped beside the socket), which turns
 * the registry into an MCP stdio server. Nothing polls: a call is one socket round trip, and
 * the app executes it in-process with the rights the user already granted.
 *
 * The socket lives under the app's data directory, so other Android apps cannot reach it;
 * callers also prove they read the token file. Root callers could reach it anyway,
 * which is the same trust boundary as the agent's own listener.
 *
 * This class is the listener: socket, client threads, token authentication and admission.
 * What a request means is [AgentBroker]'s job.
 */
class AgentBridge(
    val context: Context,
    val container: ContainerHost,
) {
    /** Host-only: tool policy, user instructions and the global token. */
    val dir: File = container.paths.agentDir
    /** Guest view, mounted at [ContainerPaths.AGENT_GUEST]: socket, shim and registry. */
    val guestDir: File = container.paths.agentGuestDir
    val socketFile: File = File(guestDir, SOCKET_NAME)
    val registry = AgentRegistry()

    /** The user's yes/no policy for tools that change the phone. */
    val permissions = AgentPermissions(File(dir, "agent-permissions.json"))

    /** What this phone offers: probed facts and tool requirements gated against them. */
    val profile = DeviceProfileStore(this)

    @Volatile
    private var profileScope: CoroutineScope? = null

    /**
     * Destructive calls waiting on the user. App-scoped, so a prompt shows in whichever screen
     * is in front and answering it does not depend on the launcher being alive.
     */
    val approvals = AgentApprovals(context, container, permissions)

    /** Agent questions and confirmations waiting on the user, shown by AssistantPromptActivity. */
    val assistantPrompts = AssistantPrompts(context)

    /** Shared assistant profiles, settings and trigger routes; edited by the UI and MCP tools. */
    val assistantStore = AssistantStore(File(dir, "assistant.json"))

    /** The assistant runtime the app's assistant screen uses: store, guest daemon and voice. */
    val assistant: AssistantRuntime by lazy { AssistantRuntime(this) }

    /** point_out marks drawn over the live screen without blocking touches. */
    internal val assistantOverlay = AssistantOverlay(context)

    /** Text-to-speech and speech recognition for the voice tools. */
    internal val voice = AgentVoice(context)

    /** Notification rules: captured notifications and the saved macros they run. */
    internal val automation = AgentAutomation(this)

    /**
     * Launches an app with the UI's full pipeline (drives, USB). The view model sets
     * it while it exists; the fallback below handles the common PRoot and chroot cases.
     */
    @Volatile
    var launchHook: (suspend (PermissionManifest) -> JSONObject)? = null

    /** Request handling; declared after [registry], [permissions] and [approvals], which it reads. */
    internal val broker = AgentBroker(this)

    private val clients = CopyOnWriteArrayList<Client>()
    private val running = AtomicBoolean(false)

    /** Requests being handled across every connection; see [MAX_IN_FLIGHT]. */
    private val inFlight = AtomicInteger()
    private var server: LocalServerSocket? = null
    private var serverSocket: LocalSocket? = null
    private var acceptThread: Thread? = null

    /** Read once per call by [Privilege][com.daryan.tessera.container.Privilege]. */
    val su: String? get() = HostProbe.SU_PATHS.firstOrNull { File(it).exists() }

    /** The backend the launcher last chose: PRoot unless Setup switched to chroot. */
    val backendMode: BackendMode get() = mode()

    private fun mode(): BackendMode = runCatching {
        BackendMode.valueOf(
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .getString("backend_mode", null)!!,
        )
    }.getOrDefault(BackendMode.PROOT)

    suspend fun backend(): Pair<com.daryan.tessera.container.ContainerBackend, Boolean> {
        val probe = withContext(Dispatchers.IO) { HostProbe(container.paths).probe() }
        val backend = when (mode()) {
            BackendMode.PROOT -> container.proot()
            BackendMode.CHROOT -> probe.su?.let { container.chroot(it) }
        } ?: throw IllegalStateException("The ${mode().label} backend is not ready; start a Linux app once")
        return backend to (mode() != BackendMode.PROOT)
    }

    private val guestLock = Mutex()

    /**
     * One script in a one-shot guest shell, at the backend the launcher chose. The setup tools and
     * the launcher's Health check both run their guest-side checks through here.
     *
     * The shell gets the session's own bridge credential at /run/tessera-session/token while it
     * runs (so `tessera-mcp install` can fetch the live tool list instead of writing a blank
     * skill), and the token is removed as soon as the shell exits. Calls are serialised so two
     * shells never share the setup session.
     */
    suspend fun guest(script: String): com.daryan.tessera.container.GuestShell.Result = guestLock.withLock {
        val (b, root) = backend()
        val session = Session(id = "setup")
        val token = container.paths.prepareAgentSession(session)
        try {
            com.daryan.tessera.container.GuestShell.startOneShot(
                b, container.paths, session.id, root = root, network = true,
            ).use { it.run(script) }
        } finally {
            runCatching { token.deleteRecursively() }
            runCatching { container.paths.deleteSessionCache(session) }
        }
    }

    /**
     * First launch after an install or update: refresh the generated skill and AGENTS.md note
     * inside the guest without waiting for a login shell, on either backend. When the guest is
     * already at this build's revision the host marker skips the shell entirely; a deleted skill
     * is still caught by the login hook in profile.d. The install is local and offline.
     */
    private suspend fun ensureGuestSkill() {
        val key = "${backendMode.name}:${registry.revision()}"
        val marker = File(dir, "skill-revision")
        if (runCatching { marker.readText().trim() }.getOrNull() == key) return
        val result = guest(guestSkillRefresh(context.applicationInfo.uid))
        if (result.ok) {
            runCatching {
                marker.parentFile?.mkdirs()
                marker.writeText(key + "\n")
            }
        }
    }

    fun start() {
        if (!enabled(context)) return
        if (!running.compareAndSet(false, true)) return
        installed = this
        dir.mkdirs()
        guestDir.mkdirs()
        ensureUserFiles()
        writeToken()
        registerAgentTools(this)
        registerCompanionTools(this)
        registerAgentSetupTools(this)
        registerDeviceTools(this)
        registerRecipeTools(this)
        registerDeviceUiTools(this)
        registerVDisplayTools(this)
        registerMacroTools(this)
        registerCommsTools(this)
        registerAppTools(this)
        registerPhoneTools(this)
        registerAssistantTools(this)
        registerAssistantControlTools(this)
        registerVoiceTools(this)
        registerAutomationTools(this)
        registerBrowserTools(this)
        automation.start()
        automation.setListenerConnected(NotificationRulesService.connected)
        copyShim()
        recordChangelog()
        startServer()
        // The probe shells out, so it never holds up the socket. When it changes which tools the
        // phone can run, connected harnesses reload their list.
        profileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scope ->
            scope.launch {
                val before = unavailableTools().keys
                runCatching { profile.ensureFresh() }
                if (unavailableTools().keys != before) toolsChanged()
            }
            scope.launch { runCatching { ensureGuestSkill() } }
        }
        Log.i(TAG, "agent bridge on ${socketFile.absolutePath}, ${registry.size} tools, revision ${registry.revision()}")
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        profileScope?.cancel()
        profileScope = null
        runCatching { server?.close() }
        runCatching { serverSocket?.close() }
        server = null
        serverSocket = null
        clients.forEach { it.close() }
        clients.clear()
        socketFile.delete()
        assistantPrompts.cancelAll()
        assistantOverlay.clear()
        voice.shutdown()
        automation.shutdown()
        if (installed === this) installed = null
    }

    /** Tools the profile says this phone cannot run right now, with the reason and fix. */
    fun unavailableTools(): Map<String, Unmet> = profile.unavailable(registry.all())

    /** Every reason a tool is not listed: user-disabled in config, or unmet on this phone. */
    fun hiddenTools(): Set<String> = disabledTools() + unavailableTools().keys

    /** The profile as a resource; refreshes when the build or privilege state moved. */
    suspend fun profileText(): String = profile.report(profile.ensureFresh()).toString(2)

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
                // A thread per client: past the cap, refuse rather than grow without bound.
                if (clients.size >= MAX_CLIENTS) {
                    runCatching { socket.close() }
                    continue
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

    /** Internal, not private: [AgentBroker] filters the tool list and refuses calls with it. */
    internal fun disabledTools(): Set<String> = runCatching {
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

    internal fun copyShim() {
        runCatching {
            guestDir.mkdirs()
            val target = File(guestDir, SHIM)
            val fresh = context.assets.open("agent/$SHIM").use { input -> input.readBytes() }
            if (!target.exists() || !target.readBytes().contentEquals(fresh)) {
                target.writeBytes(fresh)
            }
            target.setExecutable(true, false)
            target.setReadable(true, false)
            // The guest assistant daemon: runs configured agent commands over /run/tessera/assistant.sock.
            runCatching {
                val daemon = File(guestDir, "assistant-daemon.py")
                val bytes = context.assets.open("agent/assistant-daemon.py").use { it.readBytes() }
                if (!daemon.exists() || !daemon.readBytes().contentEquals(bytes)) daemon.writeBytes(bytes)
                daemon.setExecutable(true, false)
                daemon.setReadable(true, false)
            }
            // The guest repair copies this over the harness's wrapper; /run/tessera is the
            // one folder both sides see.
            runCatching {
                val wrapper = File(guestDir, "camoufox-mcp-server.mjs")
                val fresh = context.assets.open("agent/camoufox-mcp-server.mjs").use { it.readBytes() }
                if (!wrapper.exists() || !wrapper.readBytes().contentEquals(fresh)) wrapper.writeBytes(fresh)
                wrapper.setReadable(true, false)
            }
            // The optional browser helper is started by node inside the guest; readable is enough.
            // Replace through a temp file so an existing helper of any owner/mode is swapped in one rename.
            runCatching {
                val helper = File(guestDir, "browser-bridge.mjs")
                val fresh = context.assets.open("agent/browser-bridge.mjs").use { it.readBytes() }
                if (!helper.exists() || !helper.readBytes().contentEquals(fresh)) {
                    val tmp = File(guestDir, "browser-bridge.mjs.tmp")
                    tmp.writeBytes(fresh)
                    tmp.setReadable(true, false)
                    if (!tmp.renameTo(helper)) {
                        helper.delete()
                        if (!tmp.renameTo(helper)) {
                            tmp.delete()
                            throw java.io.IOException("could not install browser-bridge.mjs")
                        }
                    }
                    helper.setReadable(true, false)
                }
            }
            File(guestDir, "revision").writeText(registry.revision())
        }.onFailure { Log.w(TAG, "couldn't install $SHIM", it) }
    }

    /**
     * First launch after an install or update: refresh the generated skill and AGENTS.md note
     * inside the guest as the app's own uid (never root-owned), on either backend. When the
     * guest is already at this build's revision the host marker skips the shell entirely; a
     * deleted skill is still caught by the login hook in profile.d. Local and offline.
     */
    private fun guestSkillRefresh(appUid: Int) = """
        TARGET=/home/user
        [ -d "${'$'}TARGET" ] || TARGET="${'$'}HOME"
        [ -x /run/tessera/tessera-mcp ] || exit 1
        command -v python3 >/dev/null 2>&1 || exit 1
        if [ "$(cat /run/tessera/revision 2>/dev/null)" = "$(cat "${'$'}TARGET/.tessera/revision" 2>/dev/null)" ] && [ -f "${'$'}TARGET/.agents/skills/tessera/SKILL.md" ]; then
          exit 0
        fi
        RUN="python3"
        if [ "$(id -u)" = 0 ] && [ "$appUid" != 0 ] && command -v setpriv >/dev/null 2>&1; then
          if [ "$(stat -c %u "${'$'}TARGET" 2>/dev/null)" != "$appUid" ]; then chown -R "$appUid:$appUid" "${'$'}TARGET" 2>/dev/null || true; fi
          RUN="setpriv --reuid=$appUid --regid=$appUid --clear-groups python3"
        fi
        exec env HOME="${'$'}TARGET" ${'$'}RUN /run/tessera/tessera-mcp install --quiet >/dev/null 2>&1
    """.trimIndent()

    /** Re-applies the files the guest runs; [registerAgentSetupTools]' repair calls this. */
    fun repairFiles() {
        dir.mkdirs()
        guestDir.mkdirs()
        ensureUserFiles()
        writeToken()
        copyShim()
    }

    /**
     * The global token is host-only now: guests get a per-session one ([ContainerPaths.prepareAgentSession])
     * and this directory is never mounted. It is replaced on every start so a stale copy is worthless.
     */
    private fun writeToken() {
        runCatching {
            val file = File(dir, TOKEN)
            file.delete()
            val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
            file.writeText(bytes.joinToString("") { "%02x".format(it) })
            file.setReadable(false, false)
            file.setReadable(true, true)
        }
    }

    /**
     * The session a presented token belongs to, or null. Looked up in that session's own token
     * file, which only its guest has mounted; the request's `session` field plays no part.
     */
    private fun authenticate(token: String): String? {
        val tokenSession = AgentToken.sessionOf(token) ?: return null
        val stored = runCatching { container.paths.agentSessionToken(tokenSession).readText().trim() }.getOrNull()
            ?: return null
        return tokenSession.takeIf { AgentToken.matches(token, stored) }
    }

    private class LineTooLong : java.io.IOException("request line too long")

    /** Like readLine, but gives up past [MAX_LINE_BYTES] instead of buffering whatever a guest sends. */
    private fun readBoundedLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        var bytes = 0
        while (true) {
            val c = reader.read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString()
            // UTF-8 size of the char (a surrogate pair is 2 + 2), so the cap is on bytes.
            bytes += when {
                c < 0x80 -> 1
                c < 0x800 -> 2
                Character.isSurrogate(c.toChar()) -> 2
                else -> 3
            }
            if (bytes > MAX_LINE_BYTES) throw LineTooLong()
            line.append(c.toChar())
        }
    }

    internal fun versionName(): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    }.getOrDefault("")

    internal fun versionCode(): Long = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()
    }.getOrDefault(0L)

    // The client's transport refusals (bad JSON, auth, busy) share the broker's envelope; a
    // member also keeps a bare error(...) from resolving to Kotlin's stdlib error().
    private fun error(id: Any?, code: Int, message: String): JSONObject = AgentBroker.error(id, code, message)

    /** One harness connection: reads requests, answers on the same socket, can be notified. */
    private inner class Client(private val socket: LocalSocket) {
        private val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
        private val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
        private val writeLock = Any()
        private val alive = AtomicBoolean(true)
        private val pending = AtomicInteger()

        /** Hello, token, session: decided in one place a test can call; see [BridgeAdmission]. */
        private val admission = BridgeAdmission(::authenticate)

        /**
         * Work this connection dispatched. Closing the socket cancels it, so a request that arrived
         * before the harness gave up cannot start a tool after the connection is gone.
         */
        private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Room for one more request on this connection and in the whole bridge; false means busy. */
        private fun admit(): Boolean {
            if (pending.incrementAndGet() > MAX_PENDING) {
                pending.decrementAndGet()
                return false
            }
            if (inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
                inFlight.decrementAndGet()
                pending.decrementAndGet()
                return false
            }
            return true
        }

        fun start() = Thread({ loop() }, "tessera-agent-client").apply {
            isDaemon = true
            start()
        }

        private fun loop() {
            try {
                while (alive.get()) {
                    val line: String? = try {
                        readBoundedLine(reader)
                    } catch (e: LineTooLong) {
                        // Closing is the only safe answer: the rest of the line is still in the pipe.
                        send(error(null, -32600, "Request too large"))
                        null
                    }
                    if (line == null) break
                    if (line.isBlank()) continue
                    val request = runCatching { JSONObject(line) }.getOrElse {
                        send(error(null, -32700, "Invalid JSON"))
                        continue
                    }
                    val id = request.opt("id")
                    val isHello = request.optString("method") == "hello"
                    // Captured here, before the request leaves this thread: the handler runs on
                    // another coroutine after more lines may have arrived. It comes from the
                    // token, never from the request, because approval scope depends on it.
                    val declared = request.optString("session").takeIf { it.isNotBlank() }
                    val session = when (val step = admission.offer(isHello, request.optString("token"), declared)) {
                        is BridgeAdmission.Step.Refused -> {
                            send(error(id, step.code, step.message))
                            if (step.close) break else continue
                        }
                        is BridgeAdmission.Step.Ready -> step.session
                    }
                    if (!admit()) {
                        send(error(id, -32003, "busy"))
                        continue
                    }
                    // A slow tool must not hold up the next request on this connection. The
                    // counters are released from completion, which runs even if the job is
                    // cancelled before its body starts.
                    val job = work.launch { send(broker.dispatch(request, session)) }
                    job.invokeOnCompletion {
                        pending.decrementAndGet()
                        inFlight.decrementAndGet()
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
            work.cancel()
            clients.remove(this)
            runCatching { reader.close() }
            runCatching { writer.close() }
            runCatching { socket.close() }
        }
    }

    companion object {
        /** Internal so [AgentBroker] logs under the same tag. */
        internal const val TAG = "TesseraAgent"

        /**
         * The live bridge in this process, for Android-started components such as
         * [NotificationRulesService]; null while the bridge is off.
         */
        @Volatile
        internal var installed: AgentBridge? = null
        private const val SOCKET_NAME = "agent.sock"
        private const val SHIM = "tessera-mcp"
        private const val TOKEN = "token"
        private const val CHANGELOG = "changelog.json"
        private const val CONFIG = "config.json"
        private const val SKILL = "skill.md"

        // The compatibility rule lives in AgentBroker; these delegates keep AgentApiTest and any
        // other caller of the bridge's surface compiling unchanged.
        const val API_VERSION = AgentBroker.API_VERSION
        internal fun apiCompatible(clientApi: Int): Boolean = AgentBroker.apiCompatible(clientApi)
        internal fun apiMismatch(clientApi: Int): String? = AgentBroker.apiMismatch(clientApi)

        private const val MAX_CLIENTS = 16
        private const val MAX_LINE_BYTES = 1_048_576

        /** Unanswered requests one connection may have. */
        private const val MAX_PENDING = 8

        /** Unanswered requests the whole bridge may have. */
        private const val MAX_IN_FLIGHT = 32
        private const val KEY_ENABLED = "agent_enabled"

        /**
         * The master switch. Off until the user turns it on in Setup: the socket reaches every
         * guest, so enabling it is a trust decision, not a default.
         */
        fun enabled(context: Context): Boolean =
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)

        fun setEnabled(context: Context, on: Boolean) {
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply()
        }
    }
}
