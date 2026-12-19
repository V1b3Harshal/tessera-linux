// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.core.CompanionApp
import com.daryan.tessera.core.CompanionCatalog
import com.daryan.tessera.core.DisplayViewer
import com.daryan.tessera.core.ShellApp
import com.daryan.tessera.core.ShizukuNext
import com.daryan.tessera.core.shellQuote
import org.json.JSONArray
import org.json.JSONObject

/**
 * The companion apps Tessera hands work to, exposed as MCP tools: Shizuku-Next for privileged
 * service control and its Labs switches, aShellYou for a user-driven shell, AVNC for screens.
 * The catalogue is generated from upstream by `scripts/companions/sync.py`, so the tool surface
 * follows the installed companion's own screens and switches instead of a hand-maintained list.
 */
internal fun registerCompanionTools(bridge: AgentBridge) {
    val context = bridge.context
    val add = ToolRegistrar(bridge)

    // ---- catalogue and status --------------------------------------------------------------

    add(
        "companions.status",
        "companions",
        "Check companion apps",
        "Whether Shizuku-Next, aShellYou and AVNC are installed, their versions against the upstream catalogue, and what each offers (screens, Lab switches, launch extras). Read-only; use companions.catalog for the full upstream descriptors.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("apps", JSONArray(CompanionCatalog.apps.map { appStatus(context, it) }))
            .put("tesseraIdentity", Privilege.status(context, bridge.su).toJson())
            .put(
                "sync",
                JSONObject()
                    .put("catalog", "core/src/main/resources/companions.json")
                    .put("refresh", "python3 scripts/companions/sync.py --fetch")
                    .put("checkedWith", "generated from upstream at build time"),
            )
    }

    add(
        "companions.catalog",
        "companions",
        "Read the companion catalogue",
        "The generated catalogue of companion apps: Shizuku-Next's tabs, Labs screens and LabSwitch entries with how each is controlled, its exported broadcast actions and extras; aShellYou's deeplinks and links; AVNC's viewer URI. Pass app to return one entry.",
        objectSchema(
            JSONObject().put(
                "app",
                stringProperty(
                    "Only this companion.",
                    listOf("shizuku-next", "ashell", "avnc"),
                ),
            ),
        ),
        readOnly = true,
    ) { args, _ ->
        val id = args.optionalString("app")
        if (id != null) {
            val app = CompanionCatalog.app(id)
                ?: throw IllegalArgumentException(
                    "No companion '$id'; available: ${CompanionCatalog.apps.joinToString { it.id }}",
                )
            JSONObject().put("app", JSONObject(app.raw))
        } else {
            JSONObject().put(
                "apps",
                JSONArray(CompanionCatalog.apps.map { JSONObject(it.raw) }),
            )
        }
    }

    add(
        "shizuku.labs",
        "shizuku",
        "List Shizuku-Next Labs",
        "Lists Shizuku-Next's Labs screens and LabSwitch entries from the generated catalogue, with how each switch is controlled: `setting` and `firewall` switches are read and written with shizuku.switch.get/set; `start-stop` and `watchdog` use shizuku.start/stop/watchdog; `ui` switches have no exported API and are changed in Shizuku-Next itself.",
        objectSchema(
            JSONObject().put(
                "app",
                stringProperty("Only screens or switches whose id or label contains this text."),
            ),
        ),
        readOnly = true,
    ) { args, _ ->
        val app = CompanionCatalog.shizukuNext
            ?: throw IllegalStateException("companions.json has no shizuku-next entry; run scripts/companions/sync.py")
        val query = args.optionalString("app")?.lowercase()
        fun matches(vararg fields: String?): Boolean =
            query == null || fields.any { it?.lowercase()?.contains(query) == true }
        JSONObject()
            .put(
                "tabs",
                JSONArray(app.tabs.filter { matches(it.id, it.label) }.map { tabJson(it) }),
            )
            .put(
                "screens",
                JSONArray(app.screens.filter { matches(it.id, it.label) }.map { screenJson(it) }),
            )
            .put(
                "switches",
                JSONArray(app.switches.filter { matches(it.id, it.label) }.map { switchJson(it) }),
            )
            .put("upstream", uptimeJson(app))
    }

    // ---- Shizuku-Next ----------------------------------------------------------------------

    add(
        "shizuku.status",
        "shizuku",
        "Check Shizuku-Next",
        "Shizuku-Next (moe.shizuku.privileged.api) install state, version against the upstream catalogue, its watchdog state, the phone's current privilege backend, and the Labs screens and switches it offers. The complex Labs switches (firewall, autostart, hiding, force dark) are driven through Shizuku-Next's own UI; SERVICE, WATCHDOG and the three platform switches are exposed here.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val app = CompanionCatalog.shizukuNext
        val version = ShizukuNext.version(context)
        val installed = ShizukuNext.installed(context)
        val expected = app?.upstream?.version
        val privilege = Privilege.status(context, bridge.su)
        JSONObject()
            .put("id", "shizuku-next")
            .put("package", ShizukuNext.packageName())
            .put("installed", installed)
            .put("version", version ?: JSONObject.NULL)
            .put("expectedVersion", expected ?: JSONObject.NULL)
            .put(
                "versionMatches",
                if (expected == null) JSONObject.NULL else CompanionCatalog.sameVersion(version, expected),
            )
            .put("store", ShizukuNext.store())
            .put(
                "upstream",
                JSONObject()
                    .put("repo", app?.upstream?.repo ?: JSONObject.NULL)
                    .put("commit", app?.upstream?.commit ?: JSONObject.NULL)
                    .put("date", app?.upstream?.date ?: JSONObject.NULL),
            )
            .put(
                "privilege",
                JSONObject()
                    .put("su", privilege.su ?: JSONObject.NULL)
                    .put("shizuku", privilege.shizuku.name.lowercase())
                    .put("shizukuLabel", privilege.shizuku.label)
                    .put("backend", privilege.backend ?: JSONObject.NULL)
                    .put("available", privilege.available),
            )
            .put(
                "watchdog",
                if (installed) ShizukuNext.watchdogStatus(context) ?: JSONObject.NULL else JSONObject.NULL,
            )
            .put("launchScreens", JSONArray(ShizukuNext.launchScreens().map { it.id }))
            .put(
                "labs",
                JSONObject()
                    .put("screens", JSONArray(app?.screens.orEmpty().map { screenJson(it) }))
                    .put(
                        "switches",
                        JSONArray(app?.switches.orEmpty().map { switchJson(it) }),
                    ),
            )
            .put(
                "auth",
                JSONObject()
                    .put("extra", "auth")
                    .put("requiredByDefault", true)
                    .put(
                        "where",
                        "Shizuku-Next → Settings → Intents shows the token and has a regenerate button",
                    )
                    .put(
                        "commands",
                        JSONObject()
                            .put("start", ShizukuNext.broadcastCommand("start", "START"))
                            .put("stop", ShizukuNext.broadcastCommand("stop", "STOP")),
                    ),
            )
    }

    add(
        "shizuku.start",
        "shizuku",
        "Start Shizuku-Next",
        "Broadcasts Shizuku-Next's START action, asking it to bring the privileged service up. Pass auth with the token shown in Shizuku-Next → Settings → Intents; it is required unless the user turned the token requirement off in that screen. Check shizuku.status after a moment for the result.",
        objectSchema(
            JSONObject().put(
                "auth",
                stringProperty("Auth token from Shizuku-Next → Settings → Intents, when it is required."),
            ),
        ),
    ) { args, _ ->
        requireShizukuInstalled(context)
        val token = args.optionalString("auth")?.trim()
        if (!ShizukuNext.start(context, token)) {
            throw IllegalStateException("Could not send the START broadcast to Shizuku-Next")
        }
        JSONObject()
            .put("sent", true)
            .put("action", ShizukuNext.action("start", "START"))
            .put("authProvided", token != null)
    }

    add(
        "shizuku.stop",
        "shizuku",
        "Stop Shizuku-Next",
        "Broadcasts Shizuku-Next's STOP action, stopping the privileged service the same way its own stop button does. The auth extra is required under the same rules as shizuku.start.",
        objectSchema(
            JSONObject().put(
                "auth",
                stringProperty("Auth token from Shizuku-Next → Settings → Intents, when it is required."),
            ),
        ),
    ) { args, _ ->
        requireShizukuInstalled(context)
        val token = args.optionalString("auth")?.trim()
        if (!ShizukuNext.stop(context, token)) {
            throw IllegalStateException("Could not send the STOP broadcast to Shizuku-Next")
        }
        JSONObject()
            .put("sent", true)
            .put("action", ShizukuNext.action("stop", "STOP"))
            .put("authProvided", token != null)
    }

    add(
        "shizuku.watchdog",
        "shizuku",
        "Toggle the Shizuku-Next watchdog",
        "Broadcasts Shizuku-Next's watchdog switch: on, off or toggle. The watchdog restarts the privileged service when Android stops it. Pass auth when Shizuku-Next requires the intent token; read the current state from shizuku.status.",
        objectSchema(
            JSONObject()
                .put("action", stringProperty("Watchdog change.", listOf("on", "off", "toggle")))
                .put("auth", stringProperty("Auth token, when the intent token is required.")),
            required = listOf("action"),
        ),
    ) { args, _ ->
        requireShizukuInstalled(context)
        val action = args.requireString("action").lowercase()
        val token = args.optionalString("auth")?.trim()
        if (!ShizukuNext.watchdog(context, action, token)) {
            throw IllegalStateException("Could not send the WATCHDOG_${action.uppercase()} broadcast to Shizuku-Next")
        }
        JSONObject()
            .put("sent", true)
            .put("action", action)
            .put("authProvided", token != null)
    }

    add(
        "shizuku.open",
        "shizuku",
        "Open Shizuku-Next",
        "Opens Shizuku-Next on one of its launchable screens: home, shell (EXTRA_OPEN_SHELL), pairing (EXTRA_SHOW_PAIRING_DIALOG), or any launch extra the upstream catalogue adds. Its Labs screens have no exported deep link; list them with shizuku.status or companions.catalog and open the app to reach them.",
        objectSchema(
            JSONObject().put(
                "screen",
                stringProperty(
                    "Launch screen from shizuku.status launchScreens.",
                    ShizukuNext.launchScreens().map { it.id },
                    "home",
                ),
            ),
        ),
    ) { args, _ ->
        requireShizukuInstalled(context)
        val screen = args.optionalString("screen")?.lowercase() ?: "home"
        val known = ShizukuNext.launchScreens().map { it.id }
        if (screen !in known) {
            throw IllegalArgumentException("screen must be one of ${known.joinToString()}, got '$screen'")
        }
        if (!ShizukuNext.open(context, screen)) throw IllegalStateException("Shizuku-Next did not open")
        JSONObject().put("opened", true).put("app", "shizuku-next").put("screen", screen)
    }

    add(
        "shizuku.install",
        "shizuku",
        "Install Shizuku-Next",
        "Opens Shizuku-Next's release page so the user can install or update it; Tessera cannot install another app silently. Returns already=true when it is installed.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        val installed = ShizukuNext.installed(context)
        if (!installed) ShizukuNext.install(context)
        JSONObject()
            .put("already", installed)
            .put("package", ShizukuNext.packageName())
            .put("store", ShizukuNext.store())
    }

    add(
        "shizuku.switch.get",
        "shizuku",
        "Read a Shizuku-Next platform switch",
        "Reads one of Shizuku-Next's platform LabSwitch values through the privileged shell: the three platform settings (DEVELOPER_OPTIONS, USB_DEBUGGING, WIRELESS_DEBUGGING, plus any later setting switch the synced catalogue adds) and the FIREWALL chain. Uses the same commands and settings keys Shizuku-Next itself reads.",
        objectSchema(
            JSONObject().put(
                "id",
                stringProperty(
                    "Switch id from companions.catalog or shizuku.labs (control=setting or firewall).",
                    controllableSwitches().map { it.id },
                ),
            ),
            required = listOf("id"),
        ),
        readOnly = true,
    ) { args, _ ->
        val switch = requireControllableSwitch(args.requireString("id"))
        if (switch.control == "firewall") {
            val result = readFirewallChain(bridge)
            return@add JSONObject()
                .put("id", switch.id)
                .put("label", switch.label)
                .put("command", FirewallCommand)
                .put("value", result.value?.let { if (it) 1 else 0 } ?: JSONObject.NULL)
                .put("on", result.value ?: JSONObject.NULL)
                .put("raw", result.raw ?: JSONObject.NULL)
        }
        val key = switch.settingKey ?: error("switch has no setting key")
        val namespace = switch.settingNamespace?.takeIf { it.isNotBlank() } ?: "global"
        val result = readGlobalSetting(bridge, namespace, key)
        JSONObject()
            .put("id", switch.id)
            .put("label", switch.label)
            .put("namespace", namespace)
            .put("key", key)
            .put("value", result.value?.let { if (it) 1 else 0 } ?: JSONObject.NULL)
            .put("on", result.value ?: JSONObject.NULL)
            .put("raw", result.raw ?: JSONObject.NULL)
    }

    add(
        "shizuku.switch.set",
        "shizuku",
        "Set a Shizuku-Next platform switch",
        "Writes one of Shizuku-Next's controllable LabSwitches (the platform settings DEVELOPER_OPTIONS, USB_DEBUGGING, WIRELESS_DEBUGGING, any later setting switch in the synced catalogue, and FIREWALL via `cmd connectivity set-chain3-enabled`), then reads it back. Requires root or Shizuku running with shell/root identity.",
        objectSchema(
            JSONObject()
                .put(
                    "id",
                    stringProperty(
                        "Switch id from companions.catalog or shizuku.labs (control=setting or firewall).",
                        controllableSwitches().map { it.id },
                    ),
                )
                .put("on", booleanProperty("Turn the switch on (true) or off (false).")),
            required = listOf("id", "on"),
        ),
    ) { args, _ ->
        val switch = requireControllableSwitch(args.requireString("id"))
        if (!args.has("on")) throw IllegalArgumentException("on is required")
        val on = args.getBoolean("on")
        if (switch.control == "firewall") {
            val command = "cmd connectivity set-chain3-enabled ${if (on) "true" else "false"}"
            val result = Privilege.execResult(context, bridge.su, command, 15_000)
            if (!result.ok) {
                throw IllegalStateException(
                    "Could not set firewall chain: ${result.failureText ?: "privileged command failed"}",
                )
            }
            val readback = readFirewallChain(bridge)
            return@add JSONObject()
                .put("id", switch.id)
                .put("label", switch.label)
                .put("command", FirewallCommand)
                .put("requested", on)
                .put("on", readback.value ?: JSONObject.NULL)
                .put("applied", readback.value == on)
                .put("raw", readback.raw ?: JSONObject.NULL)
        }
        val key = switch.settingKey ?: error("switch has no setting key")
        val namespace = switch.settingNamespace?.takeIf { it.isNotBlank() } ?: "global"
        val command = "settings put ${shellQuote(namespace)} ${shellQuote(key)} ${if (on) 1 else 0}"
        val result = Privilege.execResult(context, bridge.su, command, 15_000)
        if (!result.ok) {
            throw IllegalStateException(
                "Could not write $key: ${result.failureText ?: "privileged command failed"}",
            )
        }
        val readback = readGlobalSetting(bridge, namespace, key)
        JSONObject()
            .put("id", switch.id)
            .put("label", switch.label)
            .put("namespace", namespace)
            .put("key", key)
            .put("requested", on)
            .put("on", readback.value ?: JSONObject.NULL)
            .put("applied", readback.value == on)
            .put("raw", readback.raw ?: JSONObject.NULL)
    }

    // ---- AVNC ------------------------------------------------------------------------------

    add(
        "avnc.status",
        "avnc",
        "Check AVNC",
        "Whether AVNC (com.gaurav.avnc), the phone's VNC viewer, is installed, its version, and how displays are handed to it (vnc://127.0.0.1:<port>). Read-only; display.start/display.open drive it.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val version = DisplayViewer.version(context)
        val app = CompanionCatalog.avnc
        val expected = app?.upstream?.version
        JSONObject()
            .put("id", "avnc")
            .put("package", DisplayViewer.packageName())
            .put("installed", version != null || DisplayViewer.installed(context))
            .put("version", version ?: JSONObject.NULL)
            .put("expectedVersion", expected ?: JSONObject.NULL)
            .put(
                "versionMatches",
                if (expected == null) JSONObject.NULL else CompanionCatalog.sameVersion(version, expected),
            )
            .put("store", DisplayViewer.store())
            .put(
                "screens",
                JSONArray(app?.screens.orEmpty().map { screen ->
                    JSONObject()
                        .put("id", screen.id)
                        .put("label", screen.label)
                        .put("uri", screen.uri ?: "vnc://127.0.0.1:<port>")
                }),
            )
    }
}

private fun requireShizukuInstalled(context: Context) {
    if (!ShizukuNext.installed(context)) {
        throw IllegalStateException(
            "Shizuku-Next is not installed (${ShizukuNext.packageName()}). Call shizuku.install to open its release page.",
        )
    }
}

private fun tabJson(tab: com.daryan.tessera.core.CompanionScreen): JSONObject =
    JSONObject().put("id", tab.id).put("label", tab.label)

private fun screenJson(screen: com.daryan.tessera.core.CompanionScreen): JSONObject =
    JSONObject()
        .put("id", screen.id)
        .put("label", screen.label)
        .put("kind", screen.kind.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
        .put("feature", screen.feature ?: JSONObject.NULL)
        .put("backTo", screen.backTo ?: JSONObject.NULL)
        .put("extra", screen.extra ?: JSONObject.NULL)
        .put("uri", screen.uri ?: JSONObject.NULL)
        .put("action", screen.action ?: JSONObject.NULL)

private fun switchJson(switch: com.daryan.tessera.core.CompanionSwitch): JSONObject =
    JSONObject()
        .put("id", switch.id)
        .put("label", switch.label)
        .put("settingKey", switch.settingKey ?: JSONObject.NULL)
        .put("settingNamespace", switch.settingNamespace ?: JSONObject.NULL)
        .put("control", switch.control)
        .put("how", switch.how)

private fun uptimeJson(app: CompanionApp): JSONObject =
    JSONObject()
        .put("repo", app.upstream.repo)
        .put("commit", app.upstream.commit ?: JSONObject.NULL)
        .put("date", app.upstream.date ?: JSONObject.NULL)
        .put("version", app.upstream.version ?: JSONObject.NULL)

private const val FirewallCommand = "cmd connectivity get-chain3-enabled"

private fun controllableSwitches() =
    CompanionCatalog.shizukuNext?.switches?.filter {
        (it.control == "setting" && !it.settingKey.isNullOrBlank()) || it.control == "firewall"
    }.orEmpty()

private fun requireControllableSwitch(id: String) =
    controllableSwitches().firstOrNull { it.id.equals(id, ignoreCase = true) }
        ?: throw IllegalArgumentException(
            "id must be one of ${controllableSwitches().joinToString { it.id }}, got '$id'",
        )

private data class GlobalValue(val value: Boolean?, val raw: String?)

private suspend fun readGlobalSetting(bridge: AgentBridge, namespace: String, key: String): GlobalValue {
    val result = Privilege.execResult(
        bridge.context,
        bridge.su,
        "settings get ${shellQuote(namespace)} ${shellQuote(key)}",
        15_000,
    )
    val text = when (result) {
        is Privilege.ExecResult.Exit -> {
            if (!result.ok) {
                throw IllegalStateException(
                    "Could not read $key: ${result.failureText ?: "settings get failed"}",
                )
            }
            result.out.trim()
        }
        else -> throw IllegalStateException(
            "Could not read $key: ${result.failureText ?: "privileged command failed"}",
        )
    }
    val value = when (text) {
        "1" -> true
        "0" -> false
        else -> null
    }
    return GlobalValue(value, text.takeIf { it.isNotEmpty() })
}

private suspend fun readFirewallChain(bridge: AgentBridge): GlobalValue {
    val result = Privilege.execResult(
        bridge.context,
        bridge.su,
        FirewallCommand,
        15_000,
    )
    val text = when (result) {
        is Privilege.ExecResult.Exit -> {
            if (!result.ok) {
                throw IllegalStateException(
                    "Could not read firewall chain: ${result.failureText ?: "command failed"}",
                )
            }
            result.out.trim()
        }
        else -> throw IllegalStateException(
            "Could not read firewall chain: ${result.failureText ?: "privileged command failed"}",
        )
    }
    val value = when {
        text.endsWith(":enabled") -> true
        text.endsWith(":disabled") -> false
        else -> null
    }
    return GlobalValue(value, text.takeIf { it.isNotEmpty() })
}

private fun appStatus(context: Context, app: CompanionApp): JSONObject {
    val version = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(app.packageName, 0).versionName
    }.getOrNull()
    val installed = runCatching {
        context.packageManager.getApplicationInfo(app.packageName, 0)
    }.isSuccess || version != null
    val expected = app.upstream.version
    return JSONObject()
        .put("id", app.id)
        .put("name", app.name)
        .put("package", app.packageName)
        .put("installed", installed)
        .put("version", version ?: JSONObject.NULL)
        .put("expectedVersion", expected ?: JSONObject.NULL)
        .put(
            "versionMatches",
            if (expected == null || !installed) JSONObject.NULL
            else CompanionCatalog.sameVersion(version, expected),
        )
        .put("store", app.store)
        .put(
            "upstream",
            JSONObject()
                .put("repo", app.upstream.repo)
                .put("commit", app.upstream.commit ?: JSONObject.NULL)
                .put("date", app.upstream.date ?: JSONObject.NULL)
                .put("version", app.upstream.version ?: JSONObject.NULL),
        )
        .put("screens", JSONArray(app.screens.map { it.id }))
        .put("switches", JSONArray(app.switches.map { it.id }))
        .put("launchScreens", JSONArray(app.launchScreens.map { it.id }))
}

private fun Privilege.Status.toJson(): JSONObject = JSONObject()
    .put("su", su ?: JSONObject.NULL)
    .put("shizuku", shizuku.name.lowercase())
    .put("shizukuLabel", shizuku.label)
    .put("backend", backend ?: JSONObject.NULL)
    .put("available", available)
