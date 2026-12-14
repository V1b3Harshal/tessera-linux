// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.ui.labs.AccessibilityKeepAlive
import com.daryan.tessera.ui.labs.Debloat
import com.daryan.tessera.ui.labs.Extra
import com.daryan.tessera.ui.labs.ExtraType
import com.daryan.tessera.ui.labs.IntentSpec
import com.daryan.tessera.ui.labs.IntentFlags
import com.daryan.tessera.ui.labs.IntentOperation
import com.daryan.tessera.ui.labs.Lab
import com.daryan.tessera.ui.labs.LabActivities
import com.daryan.tessera.ui.labs.LabDeviceInfo
import com.daryan.tessera.ui.labs.LabFeature
import com.daryan.tessera.ui.labs.LabInstall
import com.daryan.tessera.ui.labs.LabLog
import com.daryan.tessera.ui.labs.LabManage
import com.daryan.tessera.ui.labs.LabWifi
import com.daryan.tessera.ui.labs.LabWifiBackup
import com.daryan.tessera.ui.labs.LabWatch
import com.daryan.tessera.ui.labs.LabsGrants
import com.daryan.tessera.ui.labs.powerActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The Labs tab as tools: every screen has a call, and each one runs the same object the screen
 * runs, so an agent and the UI cannot disagree about what a switch did.
 *
 * Reads are `readOnly`; anything that changes the phone is `destructive`, which makes the bridge
 * ask the user first unless they allowed it in Agent permissions. Labs already needs root or
 * Shizuku, so these calls fail with the same message the tab shows when neither is there.
 */
internal fun registerAgentLabTools(bridge: AgentBridge) {
    val registry = bridge.registry
    val context = bridge.context
    val su = bridge.su

    fun add(
        name: String,
        title: String,
        description: String,
        input: JSONObject,
        readOnly: Boolean = false,
        destructive: Boolean = !readOnly,
        escalates: (JSONObject) -> Boolean = { false },
        handler: suspend (JSONObject, AgentCall) -> Any?,
    ) = registry.register(
        AgentTool(
            name, "labs", title, description, input,
            readOnly = readOnly, destructive = destructive, escalates = escalates, handler = handler,
        ),
    )

    fun ready(): String? {
        val status = Privilege.status(context, su)
        return if (status.available) null else "Labs needs root or Shizuku. Open Tessera → Setup and enable one."
    }

    fun checkReady() {
        ready()?.let { throw IllegalStateException(it) }
    }

    fun nullable(value: Any?): Any = value ?: JSONObject.NULL

    fun strings(raw: String?): List<String> =
        raw?.let { text ->
            runCatching {
                val array = JSONArray(text)
                (0 until array.length()).map { array.getString(it) }
            }.getOrElse {
                text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            }
        }.orEmpty()

    suspend fun deniedPackages(): Set<String> =
        Lab.lines(context, su, "cmd appops query-op RUN_ANY_IN_BACKGROUND deny 2>/dev/null")
            .filter { !it.contains(' ') && !it.startsWith("-") }
            .toSet()

    suspend fun setAutostart(packageName: String, block: Boolean): Boolean {
        val mode = if (block) "deny" else "allow"
        return Lab.exec(context, su, "cmd appops set ${Lab.quote(packageName)} RUN_ANY_IN_BACKGROUND $mode")?.code == 0
    }

    suspend fun accessibilityServices(): List<JSONObject> {
        val enabled = Lab.setting(context, su, "secure", "enabled_accessibility_services")
            ?.split(':')?.filter { it.isNotBlank() }?.toSet().orEmpty()
        val pm = context.packageManager
        return pm.queryIntentServices(
            Intent("android.accessibilityservice.AccessibilityService"),
            PackageManager.MATCH_DISABLED_COMPONENTS,
        ).mapNotNull { it.serviceInfo }
            .filter { it.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE" }
            .map { info ->
                val id = ComponentName(info.packageName, info.name).flattenToString()
                JSONObject()
                    .put("id", id)
                    .put("package", info.packageName)
                    .put("label", runCatching { info.loadLabel(pm).toString() }.getOrDefault(info.name))
                    .put("on", id in enabled)
            }
            .sortedBy { it.getString("label").lowercase() }
    }

    // ---- the tab itself -------------------------------------------------------------------

    add(
        "labs.state",
        "Labs state",
        "What Labs has: the privilege it runs with, which features are active, hiding and autostart switches, and whether the log is recording.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val status = Privilege.status(context, su)
        JSONObject()
            .put("available", status.available)
            .put("identity", nullable(status.backend))
            .put("active", JSONArray(Lab.active(context, su).map { it.name.lowercase() }))
            .put("features", JSONArray(LabFeature.entries.map { it.name.lowercase() }))
            .put("hidingEnabled", Lab.isHidingEnabled(context))
            .put("hidingPaused", Lab.isPaused(context))
            .put("autostartGate", Lab.isAutostartGateOn(context))
            .put("watchRunning", LabWatch.isRunning())
            .put("logRunning", LabLog.isRunning())
            .put("accessibilityKeepAlive", AccessibilityKeepAlive.isEnabled(context))
    }

    // ---- app ops, permissions and app management ------------------------------------------

    add(
        "labs.appops.get",
        "Read an app's ops and permissions",
        "Everything Labs → App ops shows for one package: version, UID, permissions, app-op modes, app bucket and battery state.",
        objectSchema(
            JSONObject().put("package", stringProperty("The package name, e.g. com.example.app.")),
            required = listOf("package"),
        ),
        readOnly = true,
    ) { args, _ ->
        checkReady()
        val detail = LabManage.detail(context, su, args.requireString("package"))
            ?: throw IllegalArgumentException("No installed package with that name")
        JSONObject()
            .put("package", detail.packageName)
            .put("label", detail.label)
            .put("versionName", nullable(detail.versionName))
            .put("versionCode", detail.versionCode)
            .put("uid", detail.uid)
            .put("targetSdk", detail.targetSdk)
            .put("minSdk", detail.minSdk)
            .put("systemApp", detail.systemApp)
            .put("enabled", detail.enabled)
            .put("suspended", detail.suspended)
            .put("uninstalled", detail.uninstalled)
            .put("bucket", nullable(detail.bucket?.id))
            .put("batteryUnrestricted", detail.batteryUnrestricted)
            .put(
                "permissions",
                JSONArray(detail.permissions.map {
                    JSONObject()
                        .put("name", it.name)
                        .put("granted", it.granted)
                        .put("changeable", it.changeable)
                        .put("kind", it.kind.name.lowercase())
                }),
            )
            .put(
                "ops",
                JSONArray(detail.ops.map {
                    JSONObject().put("name", it.name).put("mode", it.mode.id).put("label", it.label)
                }),
            )
    }

    add(
        "labs.appops.set",
        "Change an app's ops or permissions",
        "One write, chosen by `action`: op (with `mode`), permission (with `grant`), bucket, battery, suspend, enable, forceStop, clearData, uninstall or restore. Every write is read back by Labs.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("The package name."))
                .put(
                    "action",
                    stringProperty(
                        "What to change.",
                        listOf(
                            "op", "permission", "bucket", "battery", "suspend",
                            "enable", "forceStop", "clearData", "uninstall", "restore",
                        ),
                    ),
                )
                .put("op", stringProperty("The app-op name, e.g. RUN_ANY_IN_BACKGROUND."))
                .put(
                    "mode",
                    stringProperty("The op mode.", listOf("default", "allow", "foreground", "ignore", "deny")),
                )
                .put("permission", stringProperty("The permission name."))
                .put("grant", booleanProperty("true grants the permission, false revokes it."))
                .put(
                    "bucket",
                    stringProperty(
                        "The app bucket.",
                        listOf("active", "working_set", "frequent", "rare", "restricted", "never"),
                    ),
                )
                .put("value", booleanProperty("For battery: true leaves it unrestricted. For suspend/enable: the new state.")),
            required = listOf("package", "action"),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val packageName = args.requireString("package")
        val action = args.requireString("action")
        val ok = when (action) {
            "op" -> {
                val op = args.requireString("op")
                val mode = LabManage.OpMode.from(args.requireString("mode"))
                LabManage.setOp(context, su, packageName, op, mode)
            }
            "permission" -> LabManage.setPermission(
                context, su, packageName,
                args.requireString("permission"),
                args.optBoolean("grant", true),
            )
            "bucket" -> LabManage.setBucket(
                context, su, packageName,
                LabManage.Bucket.from(args.requireString("bucket"))
                    ?: throw IllegalArgumentException("Unknown bucket"),
            )
            "battery" -> LabManage.setBatteryUnrestricted(context, su, packageName, args.optBoolean("value", true))
            "suspend" -> LabManage.setSuspended(context, su, packageName, args.optBoolean("value", true))
            "enable" -> LabManage.setDisabled(context, su, packageName, !args.optBoolean("value", true))
            "forceStop" -> LabManage.forceStop(context, su, packageName)
            "clearData" -> LabManage.clearData(context, su, packageName)
            "uninstall" -> LabManage.uninstallForUser(context, su, packageName)
            "restore" -> LabManage.restoreSystemApp(context, su, packageName)
            else -> throw IllegalArgumentException("Unknown action '$action'")
        }
        JSONObject().put("ok", ok).put("package", packageName).put("action", action)
    }

    // ---- autostart ------------------------------------------------------------------------

    add(
        "labs.autostart.get",
        "Read the autostart list",
        "The Autostart gate and the packages it denies background execution to.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        checkReady()
        val gate = Lab.isAutostartGateOn(context)
        val blocked = if (gate) deniedPackages() else Lab.autostartKept(context)
        JSONObject()
            .put("enabled", gate)
            .put("packages", JSONArray(blocked.sorted()))
    }

    add(
        "labs.autostart.set",
        "Change the autostart list",
        "Switches the Autostart gate on or off, and adds or removes packages. With the gate off, changes are kept and applied when it is switched on.",
        objectSchema(
            JSONObject()
                .put("enabled", booleanProperty("Turn the gate on or off."))
                .put("packages", stringProperty("JSON array (or comma-separated list) of package names."))
                .put("block", booleanProperty("true adds them to the list, false removes them.", true)),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        var gate = Lab.isAutostartGateOn(context)
        if (args.has("enabled")) {
            val on = args.optBoolean("enabled", gate)
            if (on && !gate) {
                Lab.autostartKept(context).forEach { setAutostart(it, true) }
                Lab.setAutostartGate(context, true)
                gate = true
            } else if (!on && gate) {
                deniedPackages().forEach { setAutostart(it, false) }
                Lab.setAutostartGate(context, false)
                gate = false
            }
        }
        val block = args.optBoolean("block", true)
        strings(args.optionalString("packages")).forEach { packageName ->
            if (gate) {
                setAutostart(packageName, block)
            } else {
                val kept = Lab.autostartKept(context)
                Lab.setAutostartKept(context, if (block) kept + packageName else kept - packageName)
            }
        }
        val blocked = if (gate) deniedPackages() else Lab.autostartKept(context)
        JSONObject().put("enabled", gate).put("packages", JSONArray(blocked.sorted()))
    }

    // ---- hiding ---------------------------------------------------------------------------

    add(
        "labs.hiding.get",
        "Read the hiding rules",
        "Each signal Labs can hide, whether it is enabled, and the apps whose presence triggers it.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("enabled", Lab.isHidingEnabled(context))
            .put("paused", Lab.isPaused(context))
            .put("active", Lab.isActive(context))
            .put("watchRunning", LabWatch.isRunning())
            .put("vpnUp", Lab.vpnUp(context))
            .put("vpnCandidates", JSONArray(Lab.vpnCandidates(context)))
            .put("vpnClient", nullable(Lab.chosenVpnClient(context)))
            .put("signals", JSONArray(Lab.signals.map { signal ->
                JSONObject()
                    .put("id", signal.id)
                    .put("title", signal.title)
                    .put("summary", signal.summary)
                    .put("enabled", Lab.isSignalEnabled(context, signal))
                    .put("tunnel", signal.tunnel)
                    .put("packages", JSONArray(Lab.appsFor(context, signal).sorted()))
                    .put("keys", JSONArray(signal.keys.map {
                        JSONObject().put("id", it.id).put("hidden", it.hidden)
                    }))
            }))
    }

    add(
        "labs.hiding.set",
        "Change the hiding rules",
        "Enables or pauses hiding, restores every hidden setting, or puts one app on or off one signal's list. A list is a rule: the setting is hidden only while one of its apps is in front.",
        objectSchema(
            JSONObject()
                .put("enabled", booleanProperty("Turn hiding on or off."))
                .put("paused", booleanProperty("Pause without deleting the lists."))
                .put("restoreAll", booleanProperty("Put every hidden setting back now."))
                .put("signal", stringProperty("The signal id from labs.hiding.get, e.g. developer_options."))
                .put("signalEnabled", booleanProperty("Turn that signal's rule on or off."))
                .put("package", stringProperty("The package to add or remove."))
                .put("listed", booleanProperty("true adds the package to the signal's list, false removes it.", true))
                .put("vpnClient", stringProperty("The package hiding should stop for the VPN tunnel.")),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        if (args.has("enabled")) Lab.setHidingEnabled(context, args.optBoolean("enabled", true))
        if (args.has("paused")) Lab.setPaused(context, args.optBoolean("paused", false))
        if (args.optBoolean("restoreAll", false)) Lab.restoreAll(context, su)
        args.optionalString("vpnClient")?.let { Lab.chooseVpnClient(context, it) }
        val signalId = args.optionalString("signal")
        if (signalId != null) {
            val signal = Lab.signals.firstOrNull { it.id == signalId }
                ?: throw IllegalArgumentException("No signal '$signalId'")
            if (args.has("signalEnabled")) Lab.setSignalEnabled(context, signal, args.optBoolean("signalEnabled", true))
            args.optionalString("package")?.let {
                Lab.setOnList(context, signal, it, args.optBoolean("listed", true))
            }
        }
        LabWatch.refresh(context)
        JSONObject()
            .put("enabled", Lab.isHidingEnabled(context))
            .put("paused", Lab.isPaused(context))
            .put("active", Lab.isActive(context))
            .put("watchRunning", LabWatch.isRunning())
    }

    // ---- logcat ---------------------------------------------------------------------------

    add(
        "labs.logcat.sessions",
        "List recorded logs",
        "The logcat sessions Labs has saved, newest first.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject().put("running", LabLog.isRunning()).put(
            "sessions",
            JSONArray(LabLog.sessions(context).map {
                JSONObject()
                    .put("file", it.file.name)
                    .put("scope", it.scope)
                    .put("startedAt", it.startedAt)
                    .put("bytes", it.bytes)
            }),
        )
    }

    add(
        "labs.logcat.start",
        "Record logcat",
        "Starts recording the device log, or one app's log, the same way Labs → Log does.",
        objectSchema(
            JSONObject()
                .put("scope", stringProperty("device or app.", listOf("device", "app"), "device"))
                .put("package", stringProperty("The package to record when scope is app.")),
        ),
    ) { args, _ ->
        checkReady()
        if (LabLog.isRunning()) throw IllegalStateException("A log is already recording; stop it first")
        val scope = args.optString("scope", "device")
        val started = if (scope == "app") {
            val packageName = args.requireString("package")
            val info = context.packageManager.getApplicationInfo(packageName, 0)
            val label = runCatching { info.loadLabel(context.packageManager).toString() }.getOrDefault(packageName)
            LabLog.start(context, su, LabLog.Scope.App(packageName, label, info.uid))
        } else {
            LabLog.start(context, su, LabLog.Scope.Device)
        }
        JSONObject().put("started", started).put("scope", scope)
    }

    add(
        "labs.logcat.stop",
        "Stop recording logcat",
        "Stops the recording Labs → Log started.",
        objectSchema(JSONObject()),
    ) { _, _ ->
        LabLog.stop("Stopped from an agent")
        JSONObject().put("running", LabLog.isRunning())
    }

    add(
        "labs.logcat.read",
        "Read recorded logcat",
        "Lines from the running recording or a saved session, optionally filtered by level or text.",
        objectSchema(
            JSONObject()
                .put("file", stringProperty("A session file from labs.logcat.sessions; omit for the running log."))
                .put("limit", integerProperty("How many of the newest lines to return (default 300).", 300))
                .put("level", stringProperty("Keep lines at this level or above.", listOf("V", "D", "I", "W", "E", "F")))
                .put("query", stringProperty("Only lines containing this text.")),
        ),
        readOnly = true,
    ) { args, _ ->
        val limit = args.optInt("limit", 300).coerceIn(1, 3000)
        val file = args.optionalString("file")
        val lines = if (file == null) {
            LabLog.state.value.lines
        } else {
            val session = LabLog.sessions(context).firstOrNull { it.file.name == file }
                ?: throw IllegalArgumentException("No session '$file'")
            LabLog.read(session, limit)
        }
        val order = listOf("V", "D", "I", "W", "E", "F")
        val floor = args.optionalString("level")?.uppercase()?.let { order.indexOf(it.first().toString()) } ?: -1
        val query = args.optionalString("query")
        val shown = lines
            .filter { floor < 0 || order.indexOf(it.level.uppercaseChar().toString()) >= floor }
            .filter { query == null || it.message.contains(query, true) || it.tag.contains(query, true) }
            .takeLast(limit)
        JSONObject().put("count", shown.size).put(
            "lines",
            JSONArray(shown.map {
                JSONObject()
                    .put("at", it.at)
                    .put("level", it.level.toString())
                    .put("tag", it.tag)
                    .put("pid", it.pid)
                    .put("message", it.message)
                    .put("crash", it.crash)
            }),
        )
    }

    add(
        "labs.logcat.clear",
        "Delete recorded logs",
        "Deletes every saved logcat session. The running recording, if any, is left alone.",
        objectSchema(JSONObject()),
        destructive = true,
    ) { _, _ ->
        if (LabLog.isRunning()) throw IllegalStateException("Stop the recording before deleting the saved logs")
        val deleted = LabLog.sessions(context).count { LabLog.delete(it) }
        JSONObject().put("deleted", deleted)
    }

    // ---- device info ----------------------------------------------------------------------

    add(
        "labs.device.info",
        "Read device info",
        "Battery, capacity, charge history, usage, drain, thermal zones, CPU load and system facts, as Labs → Device info reads them.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val snapshot = LabDeviceInfo.snapshot(context, su)
        val battery = snapshot.battery
        val facts = snapshot.facts
        JSONObject()
            .put(
                "battery",
                JSONObject()
                    .put("level", nullable(battery.level))
                    .put("status", nullable(battery.status))
                    .put("health", nullable(battery.health))
                    .put("plugged", nullable(battery.plugged))
                    .put("temperatureC", nullable(battery.temperatureC))
                    .put("voltageMv", nullable(battery.voltageMv))
                    .put("currentUa", nullable(battery.currentUa))
                    .put("technology", nullable(battery.technology)),
            )
            .put(
                "capacity",
                JSONObject()
                    .put("estimated", nullable(snapshot.capacity.estimated))
                    .put("last", nullable(snapshot.capacity.last))
                    .put("min", nullable(snapshot.capacity.min))
                    .put("max", nullable(snapshot.capacity.max))
                    .put("rated", nullable(snapshot.capacity.rated))
                    .put("typical", nullable(snapshot.capacity.typical)),
            )
            .put("usage", JSONObject()
                .put("screenOn", nullable(snapshot.usage.screenOn))
                .put("onBattery", nullable(snapshot.usage.onBattery))
                .put("screenOff", nullable(snapshot.usage.screenOff))
                .put("doze", nullable(snapshot.usage.doze)))
            .put("drain", JSONArray(snapshot.drain.map { JSONObject().put("name", it.first).put("percent", it.second) }))
            .put(
                "facts",
                JSONObject()
                    .put("model", facts.model)
                    .put("android", facts.android)
                    .put("sdk", facts.sdk)
                    .put("kernel", facts.kernel)
                    .put("abi", facts.abi)
                    .put("cores", facts.cores)
                    .put("uptimeMillis", facts.uptimeMillis)
                    .put("memoryTotalMb", nullable(facts.memoryTotalMb))
                    .put("memoryUsedMb", nullable(facts.memoryUsedMb))
                    .put("storageTotalMb", nullable(facts.storageTotalMb))
                    .put("storageFreeMb", nullable(facts.storageFreeMb)),
            )
            .put("thermal", JSONArray(snapshot.thermal.zones.map {
                JSONObject().put("name", it.name).put("temperatureC", it.temperatureC)
            }))
            .put("cpuLoad", JSONArray(snapshot.cpu.load))
            .put("cpuProcesses", JSONArray(snapshot.cpu.processes.map {
                JSONObject().put("name", it.name).put("percent", it.percent)
            }))
    }

    // ---- accessibility --------------------------------------------------------------------

    add(
        "labs.accessibility.get",
        "Read accessibility services",
        "Every service the phone declares, whether it is on, and the keep-alive state.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("keepAlive", AccessibilityKeepAlive.isEnabled(context))
            .put("autoBoot", AccessibilityKeepAlive.isAutoBoot(context))
            .put("pinned", JSONArray(AccessibilityKeepAlive.pinned(context).sorted()))
            .put("services", JSONArray(accessibilityServices()))
    }

    add(
        "labs.accessibility.set",
        "Change accessibility services",
        "Switches one service on or off, or arms the keep-alive that puts a dropped service back.",
        objectSchema(
            JSONObject()
                .put("service", stringProperty("The service id from labs.accessibility.get, package/class."))
                .put("enabled", booleanProperty("Turn the service on or off."))
                .put("keepAlive", booleanProperty("Arm or disarm the keep-alive."))
                .put("autoBoot", booleanProperty("Bring the keep-alive back after a reboot.")),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val services = accessibilityServices()
        if (args.has("keepAlive")) {
            val on = args.optBoolean("keepAlive", true)
            AccessibilityKeepAlive.setEnabled(context, on)
            if (on) {
                AccessibilityKeepAlive.pinAll(
                    context,
                    services.filter { it.optBoolean("on") }.map { it.getString("id") }.toSet(),
                )
            } else {
                AccessibilityKeepAlive.clearPinned(context)
            }
        }
        if (args.has("autoBoot")) AccessibilityKeepAlive.setAutoBoot(context, args.optBoolean("autoBoot", true))
        val service = args.optionalString("service")
        if (service != null) {
            val on = args.optBoolean("enabled", true)
            val current = services.filter { it.optBoolean("on") }.map { it.getString("id") }.toMutableSet()
            if (on) current.add(service) else current.remove(service)
            val script = "settings put secure enabled_accessibility_services " +
                Lab.quote(current.joinToString(":")) +
                "; settings put secure accessibility_enabled " + if (current.isEmpty()) "0" else "1"
            val result = Lab.exec(context, su, script)
            if (result?.code != 0) throw IllegalStateException(result?.err?.trim() ?: "The phone refused the change")
            if (on && AccessibilityKeepAlive.isEnabled(context)) AccessibilityKeepAlive.pin(context, service)
            if (!on) AccessibilityKeepAlive.unpin(context, service)
            AccessibilityKeepAlive.refresh(context)
        }
        JSONObject().put("ok", true)
    }

    // ---- activities -----------------------------------------------------------------------

    add(
        "labs.activities.list",
        "List launchable activities",
        "The apps that declare activities, or one package's activities. Use intents.run to start one.",
        objectSchema(
            JSONObject().put("package", stringProperty("The package whose activities to list. Omit for every app.")),
        ),
        readOnly = true,
    ) { args, _ ->
        val packageName = args.optionalString("package")
        if (packageName == null) {
            JSONObject().put(
                "apps",
                JSONArray(LabActivities.apps(context).map {
                    JSONObject().put("package", it.packageName).put("label", it.label).put("count", it.count)
                }),
            )
        } else {
            JSONObject().put("package", packageName).put(
                "activities",
                JSONArray(LabActivities.list(context, packageName).map {
                    JSONObject()
                        .put("package", it.packageName)
                        .put("name", it.name)
                        .put("label", nullable(it.label))
                        .put("exported", it.exported)
                        .put("launcher", it.launcher)
                }),
            )
        }
    }

    add(
        "labs.intents.send",
        "Send one intent",
        "The Activities tab's intent editor: an activity or broadcast with an action, data, type, component, package, categories, extras and flags. Also accepts a full intent URI (`intent:#Intent;…;end`).",
        objectSchema(
            JSONObject()
                .put("operation", stringProperty("Activity or broadcast.", listOf("activity", "broadcast"), "activity"))
                .put("uri", stringProperty("An intent URI; when set, it fills every other field."))
                .put("action", stringProperty("The intent action, e.g. android.intent.action.VIEW."))
                .put("data", stringProperty("The data URI."))
                .put("type", stringProperty("The MIME type."))
                .put("component", stringProperty("package/class, or a class with `package` set."))
                .put("package", stringProperty("The target package."))
                .put("categories", stringProperty("Comma-separated categories."))
                .put("extras", stringProperty("JSON array of {key, type, value}; type is string, int, long, float, double or boolean."))
                .put("flags", stringProperty("JSON array of flag names from labs.activities.flags, or raw integers.")),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val uri = args.optionalString("uri")
        val spec = if (uri != null) {
            IntentSpec.parse(uri) ?: throw IllegalArgumentException("That is not an intent URI.")
        } else {
            val extras = args.optionalString("extras")?.let { JSONArray(it) }
            val flags = args.optionalString("flags")?.let { JSONArray(it) }
            IntentSpec(
                operation = if (args.optString("operation", "activity") == "broadcast") {
                    IntentOperation.BROADCAST
                } else {
                    IntentOperation.ACTIVITY
                },
                action = args.optString("action"),
                data = args.optString("data"),
                type = args.optString("type"),
                component = args.optString("component"),
                packageName = args.optString("package"),
                categories = args.optString("categories"),
                extras = if (extras == null) {
                    emptyList()
                } else {
                    (0 until extras.length()).map { index ->
                        val extra = extras.getJSONObject(index)
                        Extra(
                            key = extra.requireString("key"),
                            type = runCatching {
                                ExtraType.valueOf(extra.optString("type", "string").uppercase())
                            }.getOrDefault(ExtraType.STRING),
                            value = extra.optString("value"),
                            id = index + 1,
                        )
                    }
                },
                flags = if (flags == null) {
                    emptySet()
                } else {
                    (0 until flags.length()).mapNotNull { index ->
                        when (val raw = flags.opt(index)) {
                            is Number -> raw.toInt()
                            is String -> IntentFlags.firstOrNull {
                                it.label.equals(raw, true) || it.value.toString() == raw
                            }?.value
                            else -> null
                        }
                    }.toSet()
                },
            )
        }
        if (!spec.sendable()) {
            throw IllegalArgumentException("Nothing to send: fill in an action, data, a component or a package")
        }
        val broadcast = spec.broadcast
        val intent = spec.build()
        val outcome = if (broadcast) {
            LabActivities.broadcast(context, su, intent)
        } else {
            LabActivities.launch(context, su, intent)
        }
        JSONObject()
            .put("outcome", outcome.name.lowercase())
            .put("broadcast", broadcast)
            .put("command", LabActivities.command(intent, broadcast))
    }

    add(
        "labs.activities.flags",
        "List intent flags",
        "The flags the intent editor offers, with the integer each one sets.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject().put(
            "flags",
            JSONArray(IntentFlags.map { JSONObject().put("label", it.label).put("value", it.value) }),
        )
    }

    // ---- power ----------------------------------------------------------------------------

    add(
        "labs.power",
        "Run a power action",
        "Reboot, recovery, bootloader, power off, soft reboot, restart System UI or screen off. Runs at once; the phone may not come back before the call returns.",
        objectSchema(
            JSONObject().put(
                "action",
                stringProperty(
                    "What to do.",
                    listOf(
                        "reboot", "recovery", "bootloader", "poweroff",
                        "soft_reboot", "restart_systemui", "screen_off",
                    ),
                ),
            ),
            required = listOf("action"),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val wanted = args.requireString("action")
        val action = powerActions.firstOrNull { it.title.lowercase().replace(' ', '_') == wanted }
            ?: throw IllegalArgumentException("Unknown action '$wanted'")
        if (action.rootOnly && su == null) throw IllegalStateException("${action.title} needs root")
        val result = Lab.exec(context, su, action.command)
            ?: throw IllegalStateException("No root or Shizuku access")
        JSONObject().put("code", result.code).put("output", result.out.trim()).put("error", result.err.trim())
    }

    // ---- wifi -----------------------------------------------------------------------------

    add(
        "labs.wifi.get",
        "Read saved WiFi networks",
        "The saved networks, the radio state and the connected network. Passwords are left out unless `credentials` is true, so ordinary output is safe to paste into a chat or a log.",
        objectSchema(
            JSONObject().put("credentials", booleanProperty("Include saved passwords in plaintext.", false)),
        ),
        readOnly = true,
        // Names are harmless; passwords are a secret the user must release explicitly.
        escalates = { it.optBoolean("credentials", false) },
    ) { args, _ ->
        checkReady()
        val credentials = args.optBoolean("credentials", false)
        val (saved, problem) = Lab.wifi(context, su)
        val state = LabWifi.state(context, su)
        JSONObject()
            .put("enabled", nullable(state?.enabled))
            .put("connected", nullable(state?.connected))
            .put("problem", nullable(problem))
            .put(
                "networks",
                JSONArray(saved.map {
                    JSONObject()
                        .put("ssid", it.ssid)
                        .put("password", if (credentials) it.password else JSONObject.NULL)
                        .put("security", it.security)
                }),
            )
            .put(
                "entries",
                JSONArray(LabWifi.entries(context, su).map {
                    JSONObject().put("id", it.id).put("ssid", it.ssid).put("security", it.security)
                }),
            )
    }

    add(
        "labs.wifi.connect",
        "Join a WiFi network",
        "Joins a network by SSID, with the same security type the saved list shows.",
        objectSchema(
            JSONObject()
                .put("ssid", stringProperty("The network name."))
                .put("security", stringProperty("WPA2, WPA3, WEP, OWE or open.", null, "WPA2"))
                .put("password", stringProperty("The key; empty for open and OWE.")),
            required = listOf("ssid"),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val result = LabWifi.connect(
            context, su,
            args.requireString("ssid"),
            args.optString("security", "WPA2"),
            args.optString("password"),
        )
        JSONObject().put("result", result.name.lowercase())
    }

    add(
        "labs.wifi.forget",
        "Forget WiFi networks",
        "Forgets one saved network by id, or every saved network.",
        objectSchema(
            JSONObject()
                .put("id", integerProperty("The network id from labs.wifi.get."))
                .put("all", booleanProperty("Forget every saved network.", false)),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        if (args.optBoolean("all", false)) {
            JSONObject().put("forgotten", LabWifi.forgetAll(context, su))
        } else {
            val id = args.optInt("id", -1)
            if (id < 0) throw IllegalArgumentException("id or all is required")
            // A typo'd id would otherwise "succeed" without removing anything.
            if (LabWifi.entries(context, su).none { it.id == id }) {
                JSONObject().put("ok", false).put("error", "no such network").put("id", id)
            } else {
                JSONObject().put("ok", LabWifi.forget(context, su, id)).put("id", id)
            }
        }
    }

    add(
        "labs.wifi.import",
        "Import WiFi networks",
        "Adds the networks in a Labs WiFi backup (the JSON array of ssid, security and password).",
        objectSchema(
            JSONObject().put("networks", stringProperty("The backup's JSON text.")),
            required = listOf("networks"),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val parsed = LabWifiBackup.parse(args.requireString("networks"))
        if (parsed.isEmpty()) throw IllegalArgumentException("No networks in that text")
        JSONObject().put("added", LabWifi.importAll(context, su, parsed))
    }

    // ---- install and grants ---------------------------------------------------------------

    add(
        "labs.apk.install",
        "Install an APK",
        "Installs an APK from shared storage or Tessera's own folder, with the flags Labs → Install offers.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute path, under /sdcard or Tessera's diagnostics folder."))
                .put("downgrade", booleanProperty("Allow replacing with an older version.", false))
                .put("grantAll", booleanProperty("Grant every runtime permission on install.", false))
                .put("allowTest", booleanProperty("Allow a test-only build.", false))
                .put("keepRunning", booleanProperty("Keep the old app's process running.", false))
                .put("user", stringProperty("current, all, or a user id.", null, "current")),
            required = listOf("path"),
        ),
        destructive = true,
    ) { args, _ ->
        checkReady()
        val file = installFile(bridge, args.requireString("path"))
        val options = LabInstall.Options(
            downgrade = args.optBoolean("downgrade", false),
            grantAll = args.optBoolean("grantAll", false),
            allowTest = args.optBoolean("allowTest", false),
            keepRunning = args.optBoolean("keepRunning", false),
            user = args.optString("user", "current"),
        )
        val descriptor = withContext(Dispatchers.IO) {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        val result = descriptor.use { LabInstall.install(context, su, it, file.length(), options) }
            ?: throw IllegalStateException("No root or Shizuku access")
        JSONObject().put("code", result.code).put("output", result.out.trim()).put("error", result.err.trim())
    }

    add(
        "labs.grants.ensure",
        "Grant Labs its shell permissions",
        "Grants Tessera usage access, DUMP and WRITE_SECURE_SETTINGS, which hiding and the log need.",
        objectSchema(JSONObject()),
        destructive = true,
    ) { _, _ ->
        checkReady()
        JSONObject().put("ok", LabsGrants.ensure(context, su))
    }

    add(
        "labs.debloat.list",
        "List debloat candidates",
        "Installed packages with UAD's risk rating and whether they are installed, disabled or removed for this user.",
        objectSchema(
            JSONObject()
                .put("query", stringProperty("Only packages or labels containing this text."))
                .put("userOnly", booleanProperty("Only apps installed by the user.", false)),
        ),
        readOnly = true,
    ) { args, _ ->
        checkReady()
        val query = args.optionalString("query")
        val apps = Debloat.apps(context, su)
            .filter { !args.optBoolean("userOnly", false) || it.entry == null }
            .filter { query == null || it.packageName.contains(query, true) || it.label.contains(query, true) }
        JSONObject().put("count", apps.size).put(
            "apps",
            JSONArray(apps.map {
                JSONObject()
                    .put("package", it.packageName)
                    .put("label", it.label)
                    .put("risk", it.risk.label)
                    .put("state", it.state.label)
                    .put("list", nullable(it.entry?.list))
                    .put("description", nullable(it.entry?.description))
            }),
        )
    }

}

/** Resolves an APK path and refuses anything outside the folders Labs may read. */
private fun installFile(bridge: AgentBridge, path: String): File {
    val file = File(path)
    if (!file.isAbsolute) throw IllegalArgumentException("Path must be absolute: $path")
    val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
    if (!canonical.isFile) throw IllegalArgumentException("No file at $path")
    val roots = listOf(
        "/sdcard",
        "/storage/emulated/0",
        "/storage/self/primary",
        bridge.container.diagnostics.dir.path,
    ).map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
    val allowed = roots.any { root -> canonical.path == root || canonical.path.startsWith("$root/") }
    if (!allowed) throw IllegalArgumentException("Outside shared storage: $path")
    return canonical
}
