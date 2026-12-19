// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.core.shellQuote
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adaptive app surface: `apps.mcpfy` scans one installed package on this phone into a stored
 * capability card, and the fixed `app.*` verbs act on what it found (launcher, activities,
 * intent resolution, receivers, card queries and saved macros). Routes come from the device's
 * own package resolver (`dumpsys package`, `cmd package resolve-activity` / `query-receivers`),
 * never from a vendor table; every result names the route and the identity that ran it.
 */
internal fun registerAppTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val priv = ToolRequirement(privilege = true)

    suspend fun resolveLauncher(sh: PrivilegedShell, pkg: String, user: Int): String? {
        val card = runCatching { readAppCard(bridge, pkg) }.getOrNull()
        val stored = card?.optString("launcher")?.takeIf { it.isNotBlank() && !it.equals("null", true) }
        if (stored != null && stored.substringBefore('/') == pkg && runCatching { validateComponent(stored) }.isSuccess) {
            return stored
        }
        return resolveLiveLauncher(sh, pkg, user)
    }

    suspend fun startRoute(sh: PrivilegedShell, command: String): String {
        val exec = sh.exec(command)
        checkAmOutput(exec.out)
        checkAmOutput(exec.err)
        return exec.out.trim().take(4_000)
    }

    add(
        "apps.mcpfy",
        "apps",
        "Scan an app into a capability card",
        "Scans one installed Android package on this phone and stores its capability card as JSON under the agent directory: package metadata, the resolved launcher activity, and every activity, service, receiver and content provider the device resolver reports, with actions, categories, schemes, MIME types, authorities, priority/order/default flags and provider authorities. Reads `dumpsys package <package>`, `pm list packages -U` and `cmd package resolve-activity`. The stored card is served as `tessera://app/<package>` and filtered by app.query.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id to scan."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package"),
        ),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val sh = PrivilegedShell(bridge)
        val dump = sh.out("dumpsys package ${shellQuote(pkg)}", 30_000)
        if (!dump.contains("Package [$pkg]")) {
            throw IllegalStateException("package $pkg is not installed on this phone (dumpsys package reported no package block)")
        }
        val parsed = parseDumpsysPackage(pkg, dump, user)
        val uid = runCatching { parsePackageUid(sh.out("pm list packages -U ${shellQuote(pkg)}"), pkg) }.getOrNull()
        val launcher = resolveLiveLauncher(sh, pkg, user)
        val card = buildAppCard(
            pkg = pkg,
            user = user,
            identity = sh.identity,
            meta = parsed.meta.copy(uid = uid),
            launcher = launcher,
            parsed = parsed,
        )
        writeAppCard(bridge, card)
        JSONObject()
            .put("ok", true)
            .put("route", "dumpsys package + pm list packages -U + cmd package resolve-activity")
            .put("identity", sh.identity)
            .put("package", pkg)
            .put("user", user)
            .put("card", "tessera://app/$pkg")
            .put("scannedAt", card.optLong("scannedAt", 0))
            .put("launcher", launcher ?: JSONObject.NULL)
            .put("meta", card.optJSONObject("meta") ?: JSONObject())
            .put("counts", card.optJSONObject("counts") ?: JSONObject())
            .put("returned", card.optJSONObject("returned") ?: JSONObject())
            .put("truncated", card.optJSONObject("truncated") ?: JSONObject())
    }

    add(
        "app.launch",
        "app",
        "Launch an installed app",
        "Launches an installed Android app by starting its resolved launcher activity: uses the stored capability card's launcher when present, otherwise resolves `android.intent.action.MAIN` + `android.intent.category.LAUNCHER` live on this phone. An explicit `component` overrides the launcher and must belong to the same package. Runs `am start --user <user> -n <component>` with optional action, data URI and typed extras, and fails when am prints an error.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("component", stringProperty("Optional activity in the same package, e.g. .Settings or pkg/.Settings."))
                .put("action", stringProperty("Optional intent action, e.g. android.settings.SETTINGS."))
                .put("data", stringProperty("Optional data URI, up to 2048 characters."))
                .put("extras", JSONObject().put("type", "object").put("description", "Extra key -> string, boolean, integer, long or float; at most 32."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val sh = PrivilegedShell(bridge)
        val explicit = args.optionalString("component")
        val component = if (explicit != null) {
            normalizeAppComponent(pkg, explicit)
        } else {
            resolveLauncher(sh, pkg, user)
                ?: throw IllegalStateException("no launcher activity resolved for $pkg; pass component or call apps.mcpfy")
        }
        val command = buildAmStart(
            action = args.optionalString("action"),
            component = component,
            data = args.optionalString("data"),
            extras = args.optJSONObject("extras") ?: JSONObject(),
            user = user,
        )
        val output = startRoute(sh, command)
        JSONObject()
            .put("route", if (explicit != null) "app.launch am start -n (explicit)" else "app capability card -> am start -n")
            .put("identity", sh.identity)
            .put("package", pkg)
            .put("user", user)
            .put("component", component)
            .put("command", command)
            .put("output", output)
    }

    add(
        "app.activity",
        "app",
        "Start a named activity in an app",
        "Starts one activity inside an installed package. Accepts `.Activity`, `Activity`, `pkg.Class` shorthand or `pkg/.Activity`; confirms the component resolves on this phone with `cmd package resolve-activity --brief --user <user> -n <component>`, then runs `am start --user <user> -n <component>` with optional action, data URI and typed extras. Fails when the package does not declare the activity or am prints an error.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("activity", stringProperty("Activity in the package: .Settings, Settings, pkg.Class or pkg/.Settings."))
                .put("action", stringProperty("Optional intent action."))
                .put("data", stringProperty("Optional data URI, up to 2048 characters."))
                .put("extras", JSONObject().put("type", "object").put("description", "Extra key -> string, boolean, integer, long or float; at most 32."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package", "activity"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val requested = normalizeAppComponent(pkg, args.requireString("activity"))
        val sh = PrivilegedShell(bridge)
        val resolver = "cmd package resolve-activity --brief --user $user -n ${shellQuote(requested)}"
        val component = parseResolvedComponent(sh.out(resolver), pkg)
            ?: throw IllegalStateException("activity $requested is not declared by $pkg on this phone")
        val command = buildAmStart(
            action = args.optionalString("action"),
            component = component,
            data = args.optionalString("data"),
            extras = args.optJSONObject("extras") ?: JSONObject(),
            user = user,
        )
        val output = startRoute(sh, command)
        JSONObject()
            .put("route", "cmd package resolve-activity -> am start -n")
            .put("identity", sh.identity)
            .put("package", pkg)
            .put("user", user)
            .put("component", component)
            .put("command", command)
            .put("output", output)
    }

    add(
        "app.invoke",
        "app",
        "Invoke an app by intent action",
        "Resolves an implicit intent inside one package on this phone with `cmd package resolve-activity --brief --user <user> -a <action> [-d data] [-t type] [-c category...] -p <package>`, then starts the resolved component with `am start -n <component> -a <action>` plus the data URI, MIME type, categories and typed extras. Fails when no activity in the package resolves the intent or am prints an error.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("action", stringProperty("Intent action, e.g. android.settings.SETTINGS."))
                .put("data", stringProperty("Optional data URI, up to 2048 characters."))
                .put("type", stringProperty("Optional MIME type, e.g. image/png."))
                .put("categories", arrayProperty("Optional category names, at most 8.", "string"))
                .put("extras", JSONObject().put("type", "object").put("description", "Extra key -> string, boolean, integer, long or float; at most 32."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package", "action"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val action = validateAction(args.requireString("action"))
        val data = args.optionalString("data")?.let(::validateIntentData)
        val type = args.optionalString("type")?.let(::validateMimeType)
        val categories = parseIntentCategories(args.opt("categories"))
        val sh = PrivilegedShell(bridge)
        val resolver = buildString {
            append("cmd package resolve-activity --brief --user ").append(user)
            append(" -a ").append(shellQuote(action))
            if (data != null) append(" -d ").append(shellQuote(data))
            if (type != null) append(" -t ").append(shellQuote(type))
            for (category in categories) append(" -c ").append(shellQuote(category))
            append(" -p ").append(shellQuote(pkg))
        }
        val component = parseResolvedComponent(sh.out(resolver), pkg)
            ?: throw IllegalStateException("no activity in $pkg resolves action $action on this phone")
        val command = buildAmStart(
            action = action,
            component = component,
            data = data,
            extras = args.optJSONObject("extras") ?: JSONObject(),
            user = user,
            type = type,
            categories = categories,
        )
        val output = startRoute(sh, command)
        JSONObject()
            .put("route", "cmd package resolve-activity -> am start")
            .put("identity", sh.identity)
            .put("package", pkg)
            .put("user", user)
            .put("action", action)
            .put("component", component)
            .put("command", command)
            .put("output", output)
    }

    add(
        "app.broadcast",
        "app",
        "Send a broadcast to an app receiver",
        "Targets a manifest receiver inside one package: without `receiver`, resolves one with `cmd package query-receivers --brief --user <user> -a <action> [-d data] -p <package>` and picks the first receiver in the package; with `receiver`, confirms that component is declared by the package via `query-receivers -n`. Then sends `am broadcast --user <user> -n <receiver> -a <action>` with optional data URI and typed extras, and fails when no receiver in the package handles the action or am prints an error.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("action", stringProperty("Broadcast action."))
                .put("receiver", stringProperty("Optional explicit receiver in the same package, e.g. .BootReceiver or pkg/.BootReceiver."))
                .put("data", stringProperty("Optional data URI, up to 2048 characters."))
                .put("extras", JSONObject().put("type", "object").put("description", "Extra key -> string, boolean, integer, long or float; at most 32."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package", "action"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val action = validateAction(args.requireString("action"))
        val data = args.optionalString("data")?.let(::validateIntentData)
        val explicit = args.optionalString("receiver")?.let { normalizeAppComponent(pkg, it) }
        val sh = PrivilegedShell(bridge)
        val query = buildString {
            append("cmd package query-receivers --brief --user ").append(user)
            if (explicit != null) {
                append(" -n ").append(shellQuote(explicit))
            } else {
                append(" -a ").append(shellQuote(action))
                if (data != null) append(" -d ").append(shellQuote(data))
                append(" -p ").append(shellQuote(pkg))
            }
        }
        val receivers = parseQueryComponents(sh.out(query))
            .filter { it.substringBefore('/') == pkg }
        val receiver = when {
            explicit != null -> receivers.firstOrNull {
                expandedComponent(it) == expandedComponent(explicit)
            } ?: throw IllegalStateException("receiver $explicit is not declared by $pkg on this phone")
            receivers.isEmpty() -> throw IllegalStateException("no receiver in $pkg handles action $action on this phone")
            else -> receivers.first()
        }
        val command = buildAmBroadcast(
            action = action,
            component = receiver,
            data = data,
            extras = args.optJSONObject("extras") ?: JSONObject(),
            user = user,
        )
        val output = startRoute(sh, command)
        JSONObject()
            .put("route", if (explicit != null) "cmd package query-receivers -n -> am broadcast" else "cmd package query-receivers -a -> am broadcast")
            .put("identity", sh.identity)
            .put("package", pkg)
            .put("user", user)
            .put("action", action)
            .put("receiver", receiver)
            .put("command", command)
            .put("output", output)
    }

    add(
        "app.query",
        "app",
        "Query an app capability card",
        "Reads the capability card `apps.mcpfy` stored for a package and filters the discovered routes. Choose `kind` (activities, services, receivers, providers or all), an exact `action`, a case-insensitive `text` match over component names, actions, categories, schemes, MIME types and authorities, and `limit`. Returns scan time, stored identity, launcher, counts and matched routes. Read `tessera://app/<package>` for the full card.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id whose card was scanned by apps.mcpfy."))
                .put("kind", stringProperty("Route kind to search.", listOf("all", "activities", "services", "receivers", "providers"), "all"))
                .put("action", stringProperty("Only routes whose intent filters include this exact action."))
                .put("text", stringProperty("Case-insensitive substring match on route fields."))
                .put("limit", integerProperty("Maximum routes to return, 1 to 200.", 50)),
            required = listOf("package"),
        ),
        readOnly = true,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val card = readAppCard(bridge, pkg)
        val kind = args.optionalString("kind")?.lowercase() ?: "all"
        if (kind != "all" && kind !in APP_ROUTE_KINDS) {
            throw IllegalArgumentException("kind must be all or one of $APP_ROUTE_KINDS")
        }
        val action = args.optionalString("action")?.let { validateAction(it) }
        val text = args.optionalString("text")?.trim()?.takeIf { it.isNotEmpty() }?.also {
            if (it.length > 120) throw IllegalArgumentException("text must be at most 120 characters")
        }
        val limit = args.optInt("limit", 50).also {
            if (it !in 1..200) throw IllegalArgumentException("limit must be 1 to 200")
        }
        val kinds = if (kind == "all") APP_ROUTE_KINDS else listOf(kind)
        val entries = ArrayList<JSONObject>()
        var matched = 0
        for (currentKind in kinds) {
            val routes = card.optJSONArray(currentKind) ?: continue
            for (i in 0 until routes.length()) {
                val route = routes.optJSONObject(i) ?: continue
                if (action != null && !jsonArrayContains(route.optJSONArray("actions"), action)) continue
                if (text != null && !routeMatchesText(route, text)) continue
                matched++
                if (entries.size < limit) {
                    entries.add(JSONObject(route.toString()).put("kind", currentKind))
                }
            }
        }
        val cardTruncated = card.optJSONObject("truncated")?.let { truncated ->
            kinds.any { truncated.optBoolean(it, false) }
        } ?: false
        JSONObject()
            .put("route", "app capability card")
            .put("identity", PrivilegedShell(bridge).identity)
            .put("package", pkg)
            .put("user", card.optInt("user", 0))
            .put("scannedAt", card.optLong("scannedAt", 0))
            .put("launcher", card.opt("launcher") ?: JSONObject.NULL)
            .put("card", "tessera://app/$pkg")
            .put("kind", kind)
            .put("matched", matched)
            .put("returned", entries.size)
            .put("truncated", matched > entries.size || cardTruncated)
            .put("entries", JSONArray(entries))
    }

    add(
        "app.macro.run",
        "app",
        "Run a saved macro against an app",
        "Brings an installed app to the front through its resolved launcher activity (the stored capability card's launcher when present, otherwise live `cmd package resolve-activity`), then runs a saved macro from `device.macro.list` through the same macro engine as device.macro.run. Pass launch=false to run the macro without launching the app first, or dryRun=true to validate and return the plan without touching the phone. Every step and the result name the identity that ran.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id the macro drives."))
                .put("name", stringProperty("Saved macro name from device.macro.list."))
                .put("launch", booleanProperty("Launch the app's resolved launcher before running the macro.", true))
                .put("user", integerProperty("Android user id, default 0.", 0))
                .put("dryRun", booleanProperty("Validate the stored macro and return its plan without running it.", false)),
            required = listOf("package", "name"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val name = validateMacroName(args.requireString("name"))
        val user = validateUser(args.optInt("user", 0))
        val launch = args.optBoolean("launch", true)
        val dryRun = args.optBoolean("dryRun", false)
        val file = macroFile(bridge, name)
        if (!file.isFile) throw IllegalArgumentException("No macro '$name'; call device.macro.list")
        val definition = readMacro(file)
        val sh = PrivilegedShell(bridge)
        if (dryRun) {
            JSONObject()
                .put("ok", true)
                .put("dryRun", true)
                .put("route", "app.macro.run")
                .put("identity", sh.identity)
                .put("package", pkg)
                .put("macro", name)
                .put("launch", launch)
                .put("user", user)
                .put("stepCount", definition.steps.size)
                .put("steps", JSONArray(definition.steps))
        } else {
            var launched: String? = null
            if (launch) {
                val component = resolveLauncher(sh, pkg, user)
                    ?: throw IllegalStateException("no launcher activity resolved for $pkg; pass launch=false or call apps.mcpfy")
                startRoute(sh, buildAmStart(null, component, null, JSONObject(), user))
                launched = component
            }
            val result = MacroRunner(bridge).run(definition)
            result.put("route", "app launcher -> device macro runner")
            result.put("package", pkg)
            result.put("macro", name)
            result.put("user", user)
            if (launched != null) result.put("launched", launched)
            result.put("identity", sh.identity)
            result
        }
    }
}

/** Live launcher resolution, shared by the scanner and the launch verbs when no card exists. */
private suspend fun resolveLiveLauncher(sh: PrivilegedShell, pkg: String, user: Int): String? = runCatching {
    val command = "cmd package resolve-activity --brief --user $user " +
        "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${shellQuote(pkg)}"
    parseResolvedComponent(sh.out(command), pkg)
}.getOrNull()
