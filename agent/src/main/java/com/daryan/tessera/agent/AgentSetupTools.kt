// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import android.provider.Settings
import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.container.ContainerBackend
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.container.GuestShell
import com.daryan.tessera.container.ContainerService
import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.container.GpuDriver
import com.daryan.tessera.container.Provenance
import com.daryan.tessera.core.NativeLibraries
import com.daryan.tessera.container.HostProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Setup is a feature, not a ritual: [tessera.doctor] says what is wrong with the bridge, the
 * guest and every harness, and [tessera.repair] fixes what it can without a reinstall.
 *
 * Everything inside Linux is inspected by a script running in the container, not by the app:
 * the app process cannot read /data/local/linux (SELinux), and the guest's own view is the one
 * that matters. The app still owns the bridge files and the display registry.
 */
internal fun registerAgentSetupTools(bridge: AgentBridge) {
    val registry = bridge.registry
    val container = bridge.container
    val context = bridge.context
    val paths = container.paths

    fun add(
        name: String,
        title: String,
        description: String,
        input: JSONObject,
        readOnly: Boolean = false,
        destructive: Boolean = !readOnly,
        handler: suspend (JSONObject, AgentCall) -> Any?,
    ) = registry.register(
        AgentTool(
            name, "setup", title, description, input,
            readOnly = readOnly, destructive = destructive, handler = handler,
        ),
    )

    fun mode(): BackendMode = runCatching {
        BackendMode.valueOf(
            context.getSharedPreferences("launcher", Context.MODE_PRIVATE)
                .getString("backend_mode", null)!!,
        )
    }.getOrDefault(BackendMode.PROOT)

    suspend fun backend(): Pair<ContainerBackend, Boolean> {
        val probe = withContext(Dispatchers.IO) { HostProbe(paths).probe() }
        val backend = when (mode()) {
            BackendMode.PROOT -> container.proot()
            BackendMode.CHROOT -> probe.su?.let { container.chroot(it) }
        } ?: throw IllegalStateException("The ${mode().label} backend is not ready; start a Linux app once")
        return backend to (mode() != BackendMode.PROOT)
    }

    suspend fun guest(script: String): GuestShell.Result {
        val (b, root) = backend()
        return GuestShell.startOneShot(
            b, paths, "setup", root = root, network = true,
        ).use { it.run(script) }
    }

    add(
        "tessera.doctor",
        "Check the whole setup",
        "Checks the bridge socket and shim, that /run/tessera is visible inside Linux, the display registry, xdotool, the opencode and hermes MCP entries, the opencode service record, and Android's phantom-process killer. Every failed check carries the fix, and tessera.repair applies them. Run this first when an agent or a display misbehaves.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        doctor(bridge, ::guest)
    }

    add(
        "tessera.repair",
        "Repair the setup",
        "Re-applies everything tessera.doctor checks: reinstalls the bridge shim and token, removes stale display and opencode service records, reconciles the tessera MCP entry in opencode and hermes, updates the camoufox wrapper to use display ids, and optionally installs xdotool and disables Android's phantom-process killer. Idempotent: running it twice changes nothing the second time.",
        objectSchema(
            JSONObject()
                .put("packages", booleanProperty("Install missing guest packages (xdotool for display.input).", false))
                .put("system", booleanProperty("Change Android settings that kill long-running services (needs root).", false)),
        ),
    ) { args, _ ->
        repair(
            bridge = bridge,
            guest = ::guest,
            packages = args.optBoolean("packages", false),
            system = args.optBoolean("system", false),
        )
    }

    add(
        "tessera.update_mcp",
        "Refresh the MCP wiring",
        "Updates the harness side of the bridge from this build, offline: rewrites the shim, token and revision, runs `tessera-mcp install --force` inside Linux to regenerate the skill and AGENTS.md note, and reconciles the opencode and hermes entries. Nothing is downloaded. Reconnect the harness afterwards to pick up the new tool list.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val report = repair(bridge = bridge, guest = ::guest, packages = false, system = false)
        // Connected clients reload their tool list; the skill text is already on disk.
        bridge.toolsChanged()
        report
            .put("revision", registry.revision())
            .put("tools", registry.size)
            .put("reload", "Reconnect or restart the harness's tessera MCP server. Its tools and skill are now this build's; no internet was used.")
    }

    add(
        "tessera.capabilities",
        "Everything this app can do",
        "The full capability list, grouped: every tool with its schema and annotations, every resource, and every prompt. Same data as tessera://capabilities, in one call, for an agent that wants to plan before it acts.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("revision", registry.revision())
            .put("tools", registry.manifest()["tools"])
            .put(
                "resources",
                JSONArray(listOf(
                    "tessera://capabilities", "tessera://state", "tessera://info",
                    "tessera://apps", "tessera://changelog", "tessera://doctor",
                )),
            )
            .put("prompts", JSONArray(AgentPrompts.all().map { it.name }))
    }
}

private data class Check(
    val id: String,
    val title: String,
    val state: String,
    val detail: String,
    val fix: String? = null,
)

private suspend fun doctor(
    bridge: AgentBridge,
    guest: suspend (String) -> GuestShell.Result,
): JSONObject {
    val checks = mutableListOf<Check>()

    fun check(id: String, title: String, ok: Boolean, detail: String, fix: String? = null, warn: Boolean = false) {
        checks += Check(id, title, if (ok) "ok" else if (warn) "warn" else "fail", detail, fix)
    }

    // App-side: the files the guest runs, and the display registry. The shim lives in the
    // guest-facing folder; the token and policy stay in the host-only one.
    val dir = bridge.dir
    val guestDir = bridge.guestDir
    val shim = File(guestDir, "tessera-mcp")
    check(
        "bridge.shim", "Bridge shim",
        shim.isFile && shim.canExecute(),
        if (shim.isFile) "${shim.length()} bytes, executable=${shim.canExecute()}" else "missing",
        "tessera.repair",
    )
    check("bridge.token", "Bridge token", File(dir, "token").isFile, "token file", "tessera.repair")
    val recorded = runCatching { File(guestDir, "revision").readText().trim() }.getOrDefault("")
    check(
        "bridge.revision", "Bridge revision",
        recorded == bridge.registry.revision(),
        "recorded=${recorded.ifBlank { "none" }}, live=${bridge.registry.revision()}",
        "tessera.repair",
    )
    check("bridge.socket", "Bridge socket", bridge.socketFile.exists(), bridge.socketFile.path, "Restart Tessera")

    // Things the rest of the app only notices when someone asks about a failure.
    val paths = bridge.container.paths
    val native = runCatching { NativeLibraries.missing(paths.nativeLibDir, NativeLibraries.required).size }.getOrDefault(0)
    check(
        "native.libraries", "Native libraries",
        native == 0, runCatching { NativeLibraries.state(paths.nativeLibDir) }.getOrDefault("unknown"),
        "Reinstall Tessera: the APK is missing libraries for this phone's ABI", warn = native > 0,
    )
    val stale = paths.sessionsDir.listFiles()?.count { it.isDirectory } ?: 0
    check(
        "sessions.stale", "Leftover session folders",
        stale == 0, "$stale on disk", "They are swept at the next start", warn = stale > 0,
    )
    val interrupted = runCatching {
        File(paths.filesDir, "install-journal.json").takeIf { it.isFile }?.readText()?.let {
            Regex("\"id\":").findAll(it).count()
        } ?: 0
    }.getOrDefault(0)
    check(
        "install.journal", "Interrupted installs",
        interrupted == 0, "$interrupted recorded", "They appear as failed in Installs; retry them there", warn = interrupted > 0,
    )

    // Which system is installed is one thing; whether anyone recorded what it is, another.
    val marker = runCatching { File(paths.prootRootfs, ContainerPaths.INSTALLED_MARKER).readText().trim() }.getOrNull()
    val provenance = Provenance.last(Provenance.file(paths), "rootfs")
    check(
        "rootfs.provenance", "Linux install provenance",
        marker == null || provenance != null,
        when {
            marker == null -> "no PRoot system installed"
            provenance == null -> "installed (${marker.ifBlank { "unmarked" }}), never recorded: installed before provenance was kept"
            else -> "${provenance.id} ${provenance.digest} from ${provenance.source}"
        },
        "Reinstall Linux in Setup so this install is recorded",
        warn = marker != null && provenance == null,
    )
    val gpuNeeded = GpuDriver.available(bridge.context)
    val gpuReady = !gpuNeeded || GpuDriver.installed(bridge.context, paths.prootRootfs)
    check(
        "gpu.driver", "GPU driver",
        gpuReady,
        when {
            !gpuNeeded -> "this phone needs no bundled driver"
            gpuReady -> "unpacked into the PRoot system"
            else -> "missing from the PRoot system"
        },
        "It is unpacked at the next refresh; relaunch Tessera",
        warn = !gpuReady,
    )
    check(
        "bridge.enabled", "Agent bridge",
        com.daryan.tessera.agent.AgentBridge.enabled(bridge.context),
        if (com.daryan.tessera.agent.AgentBridge.enabled(bridge.context)) "on (Setup, Agent)" else "off (Setup, Agent)",
        "Turn it on in Setup if a harness outside Tessera should reach these tools",
        warn = true,
    )
    // A GUI app that stopped printing may be hung, not busy: its heartbeat only moves with output.
    val stuck = bridge.container.diagnostics.hungSessions(System.currentTimeMillis(), 5 * 60_000)
    check(
        "sessions.hung", "Apps that stopped responding",
        stuck.isEmpty(),
        when {
            !bridge.container.diagnostics.appOutputLogging() -> "diagnostics are off in Setup, so no heartbeat is kept"
            stuck.isEmpty() -> "none"
            else -> stuck.joinToString()
        },
        "End the app in Sessions, then start it again; its output is in Diagnostics",
        warn = stuck.isNotEmpty(),
    )
    val busy = bridge.container.sessions.sessions.value.any { it.running } ||
        bridge.container.installer.state.value.running
    check(
        "fgs.state", "Foreground service",
        ContainerService.running == busy,
        if (ContainerService.running) "running" else "not running",
        if (busy) "Start Tessera again; a running app without it loses network and may be killed" else "none",
        warn = busy && !ContainerService.running,
    )

    val displays = runCatching { DisplayServer.status(bridge.container.paths, guest) }.getOrDefault(emptyList())
    val notReady = displays.filter { !it.ready }
    check(
        "displays", "Displays",
        notReady.isEmpty(),
        if (displays.isEmpty()) "none running"
        else displays.joinToString { "${it.id}:${if (it.ready) "ready" else "stale(${it.failed.joinToString()})"}" },
        "tessera.repair",
        warn = true,
    )

    // Guest-side: one script, one JSON answer.
    val result = guest(GUEST_DOCTOR)
    val report = guestJson(result.text)
    if (report == null) {
        check(
            "guest", "Linux guest",
            false,
            result.err.ifBlank { result.text }.trim().ifBlank { "the guest did not answer" },
            "Start a Linux app once, then run tessera.doctor again",
        )
    } else {
        check(
            "guest.bridge", "/run/tessera inside Linux",
            report.optBoolean("bridge"), if (report.optBoolean("bridge")) "visible" else "missing",
            "tessera.repair",
        )
        check(
            "guest.xdotool", "xdotool (display.input)",
            report.optBoolean("xdotool"),
            if (report.optBoolean("xdotool")) "installed" else "not installed",
            "tessera.repair with packages=true",
            warn = true,
        )
        val opencode = report.optJSONObject("opencode") ?: JSONObject()
        check(
            "harness.opencode", "opencode MCP config",
            opencode.optBoolean("valid") && opencode.optBoolean("tessera"),
            when {
                !opencode.optBoolean("exists") -> "config missing"
                !opencode.optBoolean("valid") -> "config is not valid JSON"
                opencode.optBoolean("tessera") -> "tessera registered"
                else -> "tessera not registered"
            },
            "tessera.repair",
        )
        val hermes = report.optJSONObject("hermes") ?: JSONObject()
        check(
            "harness.hermes", "hermes MCP config",
            hermes.optBoolean("tessera"),
            if (!hermes.optBoolean("exists")) "config missing"
            else "tessera block present=${hermes.optBoolean("tessera")}",
            "tessera.repair",
            warn = true,
        )
        val camoufox = report.optJSONObject("camoufox") ?: JSONObject()
        check(
            "harness.camoufox", "camoufox display handling",
            !camoufox.optBoolean("pinned"),
            if (camoufox.optBoolean("pinned")) "pinned to a port; displays are allocated now"
            else if (!camoufox.optBoolean("exists")) "wrapper not installed"
            else "uses display ids",
            "tessera.repair",
        )
        val service = report.optJSONObject("service") ?: JSONObject()
        check(
            "harness.service", "opencode service record",
            !service.optBoolean("exists") || service.optBoolean("alive"),
            if (!service.optBoolean("exists")) "none"
            else "pid=${service.optInt("pid")} alive=${service.optBoolean("alive")}",
            "tessera.repair",
            warn = true,
        )
    }

    // Android's own killer, which is why long-lived harness servers vanish on some phones.
    val phantom = runCatching {
        Settings.Global.getString(bridge.context.contentResolver, "settings_enable_monitor_phantom_procs")
    }.getOrNull()
    check(
        "android.phantom", "Phantom-process killer",
        phantom != "1" && phantom != "true",
        when (phantom) {
            null -> "not readable on this Android"
            "1", "true" -> "enabled: Android may kill background harness servers past 32 processes"
            else -> "disabled"
        },
        "tessera.repair with system=true",
        warn = true,
    )

    val failed = checks.count { it.state == "fail" }
    val warned = checks.count { it.state == "warn" }
    return JSONObject()
        .put("ok", failed == 0)
        .put("summary", "$failed failed, $warned warnings, ${checks.size - failed - warned} ok")
        .put("checks", JSONArray(checks.map {
            JSONObject().put("id", it.id).put("title", it.title).put("state", it.state)
                .put("detail", it.detail).apply { it.fix?.let { fix -> put("fix", fix) } }
        }))
}

private suspend fun repair(
    bridge: AgentBridge,
    guest: suspend (String) -> GuestShell.Result,
    packages: Boolean,
    system: Boolean,
): JSONObject {
    val done = JSONArray()
    val errors = JSONArray()

    fun ok(what: String) { done.put(what) }
    fun err(what: String, error: Throwable) { errors.put("$what: ${error.message ?: error}") }

    runCatching { bridge.repairFiles() }.onSuccess { ok("bridge shim, token and revision") }
        .onFailure { err("bridge files", it) }

    // Stale displays: whatever part is left of them is stopped, then the record goes.
    runCatching {
        val stale = DisplayServer.status(bridge.container.paths, guest).filter { !it.ready }
        for (state in stale) {
            runCatching { guest(DisplayServer.stopScript(state.id)) }
            DisplayServer.registry(bridge.container.paths).resolve(state.id)?.file?.delete()
        }
        if (stale.isNotEmpty()) ok("ended ${stale.size} stale display(s)")
    }.onFailure { err("display records", it) }

    // The guest does the rest where it can see its own files.
    val script = GUEST_REPAIR
        .replace("\$PACKAGES", if (packages) "True" else "False")
    val result = guest(script)
    val report = guestJson(result.text)
    if (report == null) {
        err("guest repair", IllegalStateException(result.err.ifBlank { result.text }.trim().ifBlank { "no answer" }))
    } else {
        report.optJSONArray("done")?.let { array ->
            for (i in 0 until array.length()) ok(array.optString(i))
        }
        report.optJSONArray("errors")?.let { array ->
            for (i in 0 until array.length()) errors.put(array.optString(i))
        }
    }

    if (system) {
        val su = bridge.su
        if (su == null) {
            err("phantom-process killer", IllegalStateException("no root"))
        } else {
            runCatching {
                val process = ProcessBuilder(
                    su, "-c",
                    "device_config put activity_manager max_phantom_processes 2147483647; " +
                        "settings put global settings_enable_monitor_phantom_procs false",
                ).redirectErrorStream(true).start()
                process.waitFor(20, TimeUnit.SECONDS)
                if (process.exitValue() == 0) ok("phantom-process killer disabled")
                else err("phantom-process killer", IllegalStateException(process.inputStream.bufferedReader().readText().trim()))
            }.onFailure { err("phantom-process killer", it) }
        }
    }

    val after = doctor(bridge, guest)
    return JSONObject()
        .put("repaired", done)
        .put("errors", errors)
        .put("ok", after.optBoolean("ok"))
        .put("doctor", after)
}

/** The guest prints logs too (apt), so take the last line that is a JSON object. */
private fun guestJson(text: String): JSONObject? = text.lineSequence()
    .map { it.trim() }
    .lastOrNull { it.startsWith("{") && it.endsWith("}") }
    ?.let { runCatching { JSONObject(it) }.getOrNull() }

private val GUEST_DOCTOR = """
    python3 - <<'TESSERA_PY'
    import json, os, shutil

    HOME = "/home/user"
    def read(path):
        try:
            with open(path, "r", encoding="utf-8") as handle:
                return handle.read()
        except OSError:
            return None

    def load(path):
        text = read(path)
        if text is None:
            return None
        try:
            return json.loads(text)
        except ValueError:
            return "invalid"

    opencode_path = HOME + "/.config/opencode/opencode.json"
    opencode = load(opencode_path)
    mcp = opencode.get("mcp") if isinstance(opencode, dict) else None
    project = load(HOME + "/opencode.json")

    hermes_text = read(HOME + "/.hermes/config.yaml") or ""
    camoufox_text = read(HOME + "/.local/lib/camoufox-mcp/server.mjs") or ""
    service = load(HOME + "/.local/state/opencode/service.json")
    pid = service.get("pid") if isinstance(service, dict) else 0
    alive = False
    if isinstance(pid, int) and pid > 0:
        try:
            os.kill(pid, 0)
            alive = True
        except ProcessLookupError:
            alive = False
        except PermissionError:
            alive = True

    print(json.dumps({
        "bridge": os.access("/run/tessera/tessera-mcp", os.X_OK),
        "xdotool": shutil.which("xdotool") is not None,
        "opencode": {
            "exists": opencode is not None,
            "valid": isinstance(opencode, dict),
            "tessera": isinstance(mcp, dict) and "tessera" in mcp,
            "projectDuplicate": isinstance(project, dict) and isinstance(project.get("mcp"), dict)
                and "tessera" in project.get("mcp", {}),
        },
        "hermes": {
            "exists": bool(hermes_text),
            "tessera": "tessera:" in hermes_text and "/run/tessera/tessera-mcp" in hermes_text,
        },
        "camoufox": {
            "exists": bool(camoufox_text),
            "pinned": "CAMOUFOX_WEB_PORT" in camoufox_text
                or "CAMOUFOX_WEB_PORT" in hermes_text
                or isinstance(mcp, dict) and "CAMOUFOX_WEB_PORT" in (
                    mcp.get("camoufox", {}).get("environment", {}) if isinstance(mcp.get("camoufox"), dict) else {}
                ),
        },
        "service": {"exists": service is not None, "pid": pid if isinstance(pid, int) else 0, "alive": alive},
    }))
    TESSERA_PY
""".trimIndent()

private val GUEST_REPAIR = """
    python3 - <<'TESSERA_PY'
    import json, os, shutil, subprocess

    HOME = "/home/user"
    PACKAGES = ${'$'}PACKAGES
    done = []
    errors = []

    def read(path):
        try:
            with open(path, "r", encoding="utf-8") as handle:
                return handle.read()
        except OSError:
            return None

    def write(path, text):
        os.makedirs(os.path.dirname(path), exist_ok=True)
        if os.path.exists(path):
            shutil.copyfile(path, path + ".tessera.bak")
        tmp = path + ".tessera.tmp"
        with open(tmp, "w", encoding="utf-8") as handle:
            handle.write(text)
        os.replace(tmp, path)

    # The skill and AGENTS note travel with the shim; --force rewrites stale copies.
    try:
        proc = subprocess.run(
            ["python3", "/run/tessera/tessera-mcp", "install", "--force", "--quiet"],
            env=dict(os.environ, HOME=HOME), timeout=120,
            stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
        )
        if proc.returncode == 0:
            done.append("MCP skill and AGENTS note")
        else:
            errors.append("MCP skill: %s" % proc.stderr.decode("utf-8", "replace").strip())
    except Exception as error:
        errors.append("MCP skill: %s" % error)

    # opencode: one tessera entry in the global config, none in the project file.
    global_path = HOME + "/.config/opencode/opencode.json"
    try:
        text = read(global_path)
        config = json.loads(text) if text else {}
        mcp = config.setdefault("mcp", {})
        entry = {"type": "local", "command": ["/run/tessera/tessera-mcp"], "enabled": True}
        changed = False
        if mcp.get("tessera") != entry:
            mcp["tessera"] = entry
            changed = True
        # Displays are allocated now; a pinned port would stop the wrong screen.
        for server in mcp.values():
            if isinstance(server, dict) and isinstance(server.get("environment"), dict):
                if "CAMOUFOX_WEB_PORT" in server["environment"]:
                    server["environment"].pop("CAMOUFOX_WEB_PORT", None)
                    changed = True
        if changed:
            write(global_path, json.dumps(config, indent=2) + "\n")
            done.append("opencode MCP entry")
        project_path = HOME + "/opencode.json"
        project_text = read(project_path)
        if project_text:
            project = json.loads(project_text)
            changed = False
            if isinstance(project.get("mcp"), dict):
                if "tessera" in project["mcp"]:
                    project["mcp"].pop("tessera", None)
                    changed = True
                for server in project["mcp"].values():
                    if isinstance(server, dict) and isinstance(server.get("environment"), dict):
                        if "CAMOUFOX_WEB_PORT" in server["environment"]:
                            server["environment"].pop("CAMOUFOX_WEB_PORT", None)
                            changed = True
                if not project["mcp"]:
                    project.pop("mcp", None)
            if changed:
                write(project_path, json.dumps(project, indent=2) + "\n")
                done.append("cleaned the project config")
    except Exception as error:
        errors.append("opencode config: %s" % error)

    # hermes: the marker block is the app's, the rest of the file is the user's.
    try:
        hermes_path = HOME + "/.hermes/config.yaml"
        text = read(hermes_path)
        if text:
            block = (
                "  # tessera:begin\n"
                "  tessera:\n"
                '    command: "/run/tessera/tessera-mcp"\n'
                "    enabled: true\n"
                "  # tessera:end"
            )
            lines = [line for line in text.splitlines() if "CAMOUFOX_WEB_PORT:" not in line]
            cleaned = "\n".join(lines)
            begin = cleaned.find("# tessera:begin")
            end = cleaned.find("# tessera:end")
            if begin >= 0 and end > begin:
                line_start = cleaned.rfind("\n", 0, begin) + 1
                line_end = cleaned.find("\n", end)
                line_end = len(cleaned) if line_end < 0 else line_end + 1
                out = cleaned[:line_start] + block + "\n" + cleaned[line_end:]
            else:
                anchor = next((i for i, line in enumerate(lines) if line.strip() == "mcp_servers:"), -1)
                if anchor >= 0:
                    lines.insert(anchor + 1, block)
                    out = "\n".join(lines)
                else:
                    out = cleaned.rstrip("\n") + "\n\nmcp_servers:\n" + block + "\n"
            if out != text:
                write(hermes_path, out)
                done.append("hermes MCP entry")
    except Exception as error:
        errors.append("hermes config: %s" % error)

    # camoufox: use the display id the bridge returns, never a port.
    try:
        target = HOME + "/.local/lib/camoufox-mcp/server.mjs"
        source = "/run/tessera/camoufox-mcp-server.mjs"
        installed = os.path.isdir("/opt/camoufox-official")
        if os.path.isfile(source) and (os.path.isfile(target) or installed):
            fresh = open(source, "rb").read()
            current = open(target, "rb").read() if os.path.isfile(target) else b""
            if fresh != current:
                if current:
                    shutil.copyfile(target, target + ".tessera.bak")
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with open(target, "wb") as handle:
                    handle.write(fresh)
                os.chmod(target, 0o644)
                done.append("camoufox display handling")
    except Exception as error:
        errors.append("camoufox wrapper: %s" % error)

    # A service record naming a dead PID makes the next launch bind a dead port.
    try:
        service_path = HOME + "/.local/state/opencode/service.json"
        text = read(service_path)
        if text:
            data = json.loads(text)
            pid = data.get("pid", 0)
            alive = False
            if isinstance(pid, int) and pid > 0:
                try:
                    os.kill(pid, 0)
                    alive = True
                except ProcessLookupError:
                    alive = False
                except PermissionError:
                    alive = True
            if not alive:
                os.remove(service_path)
                done.append("removed a stale opencode service record")
    except Exception as error:
        errors.append("opencode service record: %s" % error)

    if PACKAGES and shutil.which("xdotool") is None:
        try:
            env = dict(os.environ, DEBIAN_FRONTEND="noninteractive")
            subprocess.run(["apt-get", "update", "-qq"], check=True, env=env, timeout=300,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            subprocess.run(["apt-get", "install", "-y", "-qq", "xdotool"], check=True, env=env, timeout=300,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            done.append("installed xdotool")
        except Exception as error:
            errors.append("xdotool: %s" % error)

    print(json.dumps({"done": done, "errors": errors}))
    TESSERA_PY
""".trimIndent()
