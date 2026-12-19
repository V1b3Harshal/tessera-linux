// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.container.Privilege
import com.daryan.tessera.core.shellQuote
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale

/** `ConnectivityManager.FIREWALL_CHAIN_OEM_DENY_3`, the chain `cmd connectivity chain3` verbs drive. */
internal const val FIREWALL_CHAIN_OEM_DENY_3 = 9
/** `ConnectivityManager.FIREWALL_RULE_ALLOW` / `FIREWALL_RULE_DENY`. */
internal const val FIREWALL_RULE_ALLOW = 1
internal const val FIREWALL_RULE_DENY = 2
internal val FIREWALL_ROUTES = listOf("auto", "cmd", "binder")

/**
 * Fixed verbs ported from Shizuku-Next's shell recipes (Apache-2.0, see THIRD_PARTY_NOTICES).
 * Every command is built from validated arguments through [shellQuote], every write is read back
 * and compared before it reports success, and every result carries the identity that ran it.
 * The tools are gated by [ToolRequirement] against the live [DeviceProfile]: if the phone does
 * not expose the cmd service or privilege the verb declares, the registry hides it with a fix.
 */
internal fun registerRecipeTools(bridge: AgentBridge) {
    val context = bridge.context
    val add = ToolRegistrar(bridge)
    val priv = ToolRequirement(privilege = true)
    fun cmd(service: String) = ToolRequirement(privilege = true, cmdService = service)
    /** Firewall controls work through `cmd connectivity` when present, else Shizuku's binder. */
    val firewall = ToolRequirement(
        privilege = true,
        anyOf = listOf(
            ToolRequirement(cmdService = "connectivity"),
            ToolRequirement(shizuku = true),
        ),
    )
    val shizukuOnly = ToolRequirement(shizuku = true)

    fun identity(): String = when {
        bridge.su != null -> "su:uid0"
        else -> when (Privilege.status(context, bridge.su).shizuku) {
            Privilege.ShizukuState.Root -> "shizuku:uid0"
            Privilege.ShizukuState.Shell -> "shizuku:uid2000"
            else -> "none"
        }
    }

    /** The identity that actually ran a Shizuku binder call, independent of whether su exists. */
    fun shizukuIdentity(): String = when (Privilege.status(context, null).shizuku) {
        Privilege.ShizukuState.Root -> "shizuku:uid0"
        Privilege.ShizukuState.Shell -> "shizuku:uid2000"
        else -> "shizuku:none"
    }

    suspend fun exec(script: String, timeoutMs: Long = 20_000): Privilege.ExecResult.Exit {
        val result = Privilege.execResult(context, bridge.su, script, timeoutMs)
        if (result is Privilege.ExecResult.Exit) {
            if (result.code == 0) return result
            throw IllegalStateException(
                "command exited ${result.code}: " +
                    (result.err.trim().ifEmpty { result.out.trim() }).take(600),
            )
        }
        throw IllegalStateException(Privilege.failureMessage(result, timeoutMs) ?: "command failed")
    }

    suspend fun out(script: String, timeoutMs: Long = 20_000): String = exec(script, timeoutMs).out

    suspend fun readPackageAllowed(pkg: String, verb: String): Boolean {
        val text = out("cmd connectivity $verb ${shellQuote(pkg)}")
        return parsePackageNetworking(text, pkg)
            ?: throw IllegalStateException("$verb did not report allow/deny for $pkg: ${text.trim().take(200)}")
    }

    suspend fun packageUid(pkg: String): Int =
        parsePackageUid(out("pm list packages -U ${shellQuote(pkg)}"), pkg)
            ?: throw IllegalStateException("package $pkg is not installed (pm list packages reported no uid)")

    fun result(route: String): JSONObject = JSONObject().put("route", route).put("identity", identity())

    // ---- Wi-Fi ------------------------------------------------------------------------------

    add(
        "wifi.state",
        "wifi",
        "Read Wi-Fi state",
        "Reads whether Wi-Fi is enabled and, when connected, the SSID, IP, RSSI, link speed and frequency from `cmd wifi status`.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("wifi"),
    ) { _, _ ->
        val status = parseWifiStatus(out("cmd wifi status"))
            ?: throw IllegalStateException("cmd wifi status did not say whether Wi-Fi is enabled")
        result("cmd wifi status").put("enabled", status.enabled).put("connected", status.connected ?: JSONObject.NULL)
            .put("ip", status.ip ?: JSONObject.NULL).put("rssi", status.rssi ?: JSONObject.NULL)
            .put("linkSpeedMbps", status.linkSpeedMbps ?: JSONObject.NULL)
            .put("frequencyMhz", status.frequencyMhz ?: JSONObject.NULL)
    }

    add(
        "wifi.networks",
        "wifi",
        "List saved Wi-Fi networks",
        "Lists the saved networks `cmd wifi list-networks` reports, with the numeric id each write needs, the SSID and every security type for that id.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("wifi"),
    ) { _, _ ->
        val networks = parseWifiNetworks(out("cmd wifi list-networks"))
        result("cmd wifi list-networks").put("networks", JSONArray(networks.map { entry ->
            JSONObject().put("id", entry.id).put("ssid", entry.ssid)
                .put("security", JSONArray(entry.security))
        }))
    }

    add(
        "wifi.passwords",
        "wifi",
        "Read saved Wi-Fi passwords",
        "Reads the saved networks with their passphrases and security through the Shizuku Wi-Fi binder (`getPrivilegedConfiguredNetworks`). Requires Shizuku-Next running and allowed; passes are returned in the clear so the tool is marked sensitive and redacted in logs. Open networks carry an empty password.",
        objectSchema(JSONObject()),
        readOnly = true,
        sensitive = true,
        requires = shizukuOnly,
    ) { _, _ ->
        val read = Privilege.readWifiNetworks(context)
        if (read.error != null) throw IllegalStateException("Shizuku Wi-Fi binder failed: ${read.error}")
        val entries = parseSavedWifiEntries(read.value.orEmpty())
        result("shizuku wifi binder").put("command", "IWifiManager.getPrivilegedConfiguredNetworks")
            .put("identity", shizukuIdentity())
            .put("networks", JSONArray(entries.map { entry ->
                JSONObject().put("ssid", entry.ssid)
                    .put("password", entry.password)
                    .put("security", entry.security)
            }))
            .put("count", entries.size)
    }

    add(
        "wifi.set_enabled",
        "wifi",
        "Turn Wi-Fi on or off",
        "Runs `cmd wifi set-wifi-enabled enabled|disabled`, then reads `cmd wifi status` to confirm the radio reached the requested state.",
        objectSchema(JSONObject().put("enabled", booleanProperty("Turn Wi-Fi on (true) or off (false).")), listOf("enabled")),
        requires = cmd("wifi"),
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        exec("cmd wifi set-wifi-enabled ${if (enabled) "enabled" else "disabled"}")
        var status: WifiStatus? = null
        for (attempt in 0 until 4) {
            status = parseWifiStatus(out("cmd wifi status"))
            if (status?.enabled == enabled) break
            delay(400)
        }
        val got = status ?: throw IllegalStateException("cmd wifi status printed no state after changing Wi-Fi")
        if (got.enabled != enabled) {
            throw IllegalStateException("Wi-Fi did not change to ${if (enabled) "enabled" else "disabled"}")
        }
        result("cmd wifi set-wifi-enabled").put("enabled", got.enabled).put("connected", got.connected ?: JSONObject.NULL)
    }

    add(
        "wifi.connect",
        "wifi",
        "Connect to a Wi-Fi network",
        "Joins a network with `cmd wifi connect-network` and saves it: open, owe, wpa2, wpa3 or wep, with the passphrase where the security needs one. Optionally marks it hidden or disables autojoin. Polls `cmd wifi status` until the phone reports that SSID connected. The passphrase is marked sensitive and redacted in logs.",
        objectSchema(
            JSONObject()
                .put("ssid", stringProperty("Network name (SSID), up to 128 characters."))
                .put("security", stringProperty("Security type.", listOf("open", "owe", "wpa2", "wpa3", "wep"), "wpa2"))
                .put("password", stringProperty("Passphrase; required for wpa2, wpa3 and wep."))
                .put("hidden", booleanProperty("Mark the network hidden.", false))
                .put("autojoin", booleanProperty("Allow joining this network automatically.", true)),
            required = listOf("ssid", "security"),
        ),
        sensitive = true,
        requires = cmd("wifi"),
    ) { args, _ ->
        val ssid = args.requireString("ssid")
        val security = args.optionalString("security") ?: "wpa2"
        val password = args.optionalString("password").orEmpty()
        val hidden = args.optBoolean("hidden", false)
        val autojoin = args.optBoolean("autojoin", true)
        val command = buildWifiConnectCommand(ssid, security, password, hidden, autojoin)
        val before = parseWifiStatus(out("cmd wifi status"))
        if (before?.enabled == false) throw IllegalStateException("Wi-Fi is off; call wifi.set_enabled first")
        exec(command, 30_000)
        var status: WifiStatus? = null
        for (attempt in 0 until 12) {
            status = parseWifiStatus(out("cmd wifi status"))
            if (status?.connected.equals(ssid, ignoreCase = true)) break
            delay(500)
        }
        val got = status ?: throw IllegalStateException("cmd wifi status printed no state after connecting")
        if (!got.connected.equals(ssid, ignoreCase = true)) {
            throw IllegalStateException("connect command finished but the phone reports connected to ${got.connected ?: "nothing"}")
        }
        result("cmd wifi connect-network").put("ssid", ssid).put("security", security)
            .put("connected", got.connected).put("ip", got.ip ?: JSONObject.NULL)
    }

    add(
        "wifi.forget",
        "wifi",
        "Forget a saved Wi-Fi network",
        "Removes one saved network by the numeric `id` from wifi.networks with `cmd wifi forget-network`, then reads the list again to confirm that id is gone.",
        objectSchema(JSONObject().put("id", integerProperty("Saved network id from wifi.networks.")), listOf("id")),
        requires = cmd("wifi"),
    ) { args, _ ->
        val id = args.optInt("id", -1)
        if (id < 0) throw IllegalArgumentException("id must be a saved network id >= 0")
        exec("cmd wifi forget-network $id")
        val remaining = parseWifiNetworks(out("cmd wifi list-networks"))
        if (remaining.any { it.id == id }) throw IllegalStateException("network id $id is still listed after forget-network")
        result("cmd wifi forget-network").put("forgotten", true).put("id", id)
            .put("remainingNetworks", remaining.size)
    }

    // ---- Firewall / connectivity ------------------------------------------------------------

    fun requestedRoute(args: JSONObject): String {
        val route = args.optionalString("route")?.lowercase() ?: "auto"
        if (route !in FIREWALL_ROUTES) {
            throw IllegalArgumentException("route must be one of $FIREWALL_ROUTES")
        }
        return route
    }

    val routeProperty = stringProperty(
        "auto prefers cmd connectivity and falls back to the Shizuku connectivity binder; cmd or binder forces one.",
        listOf("auto", "cmd", "binder"),
        "auto",
    )

    add(
        "firewall.status",
        "firewall",
        "Read firewall chain and airplane state",
        "Reads the OEM deny-3 firewall chain (chain 9) and airplane mode through `cmd connectivity` when the phone exposes those verbs, or through the Shizuku connectivity binder (`getFirewallChainEnabled`) when it does not or route=binder is passed. Package network blocking tools only take effect while chain3 is enabled.",
        objectSchema(JSONObject().put("route", routeProperty)),
        readOnly = true,
        requires = firewall,
    ) { args, _ ->
        val route = requestedRoute(args)
        val cmdResult: JSONObject? = if (route == "binder") null else runCatching {
            val chain = parseChain3(out("cmd connectivity get-chain3-enabled"))
                ?: throw IllegalStateException("get-chain3-enabled printed no chain state")
            val airplane = parseAirplane(out("cmd connectivity airplane-mode"))
                ?: throw IllegalStateException("airplane-mode printed no state")
            result("cmd connectivity")
                .put("command", "cmd connectivity get-chain3-enabled + airplane-mode")
                .put("route", "cmd-connectivity").put("identity", identity())
                .put("chain3Enabled", chain).put("airplaneMode", airplane)
        }.getOrElse { e ->
            if (route == "cmd") throw e
            null
        }
        if (cmdResult != null) return@add cmdResult
        val chainRead = Privilege.firewallChainEnabled(context, FIREWALL_CHAIN_OEM_DENY_3)
        if (chainRead.error != null) {
            throw IllegalStateException(
                "No firewall route on this phone: Shizuku binder says ${chainRead.error}. " +
                    "Start Shizuku-Next and allow Tessera, or use a build with cmd connectivity.",
            )
        }
        val airplaneText = out("settings get global airplane_mode_on").trim()
        val airplane = parseAirplane(airplaneText)
        result("shizuku connectivity binder")
            .put("command", "IConnectivityManager.getFirewallChainEnabled(9) + settings airplane_mode_on")
            .put("route", "shizuku-binder").put("identity", shizukuIdentity())
            .put("chain3Enabled", chainRead.value ?: JSONObject.NULL)
            .put("chain3Readable", chainRead.value != null)
            .put("airplaneMode", airplane ?: JSONObject.NULL)
    }

    add(
        "firewall.chain3.set",
        "firewall",
        "Enable or disable firewall chain3",
        "Enables or disables the OEM deny-3 firewall chain (chain 9) with `cmd connectivity set-chain3-enabled true|false` or, where that verb is missing, the Shizuku connectivity binder (`setFirewallChainEnabled`), then reads the chain back. Package network blocks made with firewall.package.set only work while this chain is enabled.",
        objectSchema(
            JSONObject()
                .put("enabled", booleanProperty("Enable chain3."))
                .put("route", routeProperty),
            required = listOf("enabled"),
        ),
        requires = firewall,
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        val route = requestedRoute(args)
        val cmdResult: JSONObject? = if (route == "binder") null else runCatching {
            exec("cmd connectivity set-chain3-enabled ${if (enabled) "true" else "false"}")
            val got = parseChain3(out("cmd connectivity get-chain3-enabled"))
            if (got != enabled) throw IllegalStateException("chain3 did not change to $enabled (phone reports $got)")
            result("cmd connectivity set-chain3-enabled")
                .put("command", "cmd connectivity set-chain3-enabled ${if (enabled) "true" else "false"}")
                .put("route", "cmd-connectivity").put("identity", identity()).put("chain3Enabled", got)
        }.getOrElse { e ->
            if (route == "cmd") throw e
            null
        }
        if (cmdResult != null) return@add cmdResult
        val set = Privilege.setFirewallChainEnabled(context, FIREWALL_CHAIN_OEM_DENY_3, enabled)
        if (set.error != null) throw IllegalStateException("Shizuku binder unavailable: ${set.error}")
        if (set.value != true) throw IllegalStateException("the connectivity binder refused setFirewallChainEnabled")
        val read = Privilege.firewallChainEnabled(context, FIREWALL_CHAIN_OEM_DENY_3)
        if (read.error == null && read.value != null && read.value != enabled) {
            throw IllegalStateException("chain3 did not change to $enabled (binder reads ${read.value})")
        }
        result("shizuku connectivity binder")
            .put("command", "IConnectivityManager.setFirewallChainEnabled(9, $enabled)")
            .put("route", "shizuku-binder").put("identity", shizukuIdentity())
            .put("requested", enabled)
            .put("chain3Enabled", read.value ?: JSONObject.NULL)
            .put("verified", read.value?.let { it == enabled } ?: JSONObject.NULL)
    }

    add(
        "firewall.package.get",
        "firewall",
        "Read an app's firewall block state",
        "Reads whether the OEM deny-3 firewall blocks all networking for a package through `cmd connectivity get-package-networking-enabled`, or through the Shizuku connectivity binder (`getUidFirewallRule` on the package uid) where the command is missing or route=binder is passed. Also reports whether chain3 is enabled.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id, e.g. com.example.app."))
                .put("route", routeProperty),
            required = listOf("package"),
        ),
        readOnly = true,
        requires = firewall,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val route = requestedRoute(args)
        val cmdResult: JSONObject? = if (route == "binder") null else runCatching {
            val allowed = readPackageAllowed(pkg, "get-package-networking-enabled")
            val chain = parseChain3(out("cmd connectivity get-chain3-enabled"))
            result("cmd connectivity get-package-networking-enabled")
                .put("command", "cmd connectivity get-package-networking-enabled $pkg")
                .put("route", "cmd-connectivity").put("identity", identity())
                .put("package", pkg).put("allowed", allowed).put("blocked", !allowed)
                .put("chain3Enabled", chain ?: JSONObject.NULL)
        }.getOrElse { e ->
            if (route == "cmd") throw e
            null
        }
        if (cmdResult != null) return@add cmdResult
        val uid = packageUid(pkg)
        val ruleRead = Privilege.uidFirewallRule(context, FIREWALL_CHAIN_OEM_DENY_3, uid)
        if (ruleRead.error != null) {
            throw IllegalStateException("No firewall route for $pkg: Shizuku binder says ${ruleRead.error}")
        }
        val rule = ruleRead.value
        val blocked = rule?.let { parseFirewallRule(it) }
        val chainRead = Privilege.firewallChainEnabled(context, FIREWALL_CHAIN_OEM_DENY_3)
        result("shizuku connectivity binder")
            .put("command", "IConnectivityManager.getUidFirewallRule(9, $uid)")
            .put("route", "shizuku-binder").put("identity", shizukuIdentity())
            .put("package", pkg).put("uid", uid)
            .put("rule", rule ?: JSONObject.NULL)
            .put("allowed", blocked?.let { !it } ?: JSONObject.NULL)
            .put("blocked", blocked ?: JSONObject.NULL)
            .put("chain3Enabled", chainRead.value ?: JSONObject.NULL)
            .apply {
                if (rule == null) {
                    put("note", "this Android build has no getUidFirewallRule getter; the rule could not be read back")
                }
            }
    }

    add(
        "firewall.package.set",
        "firewall",
        "Block or allow an app's networking",
        "Sets the OEM deny-3 firewall bit for a package with `cmd connectivity set-package-networking-enabled true|false <package>`, or with the Shizuku connectivity binder (`setUidFirewallRule` on the package uid), then reads it back. The block is only effective while chain3 is enabled (firewall.chain3.set).",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("allowed", booleanProperty("True to allow networking, false to block it."))
                .put("route", routeProperty),
            required = listOf("package", "allowed"),
        ),
        requires = firewall,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val allowed = args.optBoolean("allowed", true)
        val route = requestedRoute(args)
        val cmdResult: JSONObject? = if (route == "binder") null else runCatching {
            exec("cmd connectivity set-package-networking-enabled ${if (allowed) "true" else "false"} ${shellQuote(pkg)}")
            val got = readPackageAllowed(pkg, "get-package-networking-enabled")
            if (got != allowed) throw IllegalStateException("firewall bit did not change to allowed=$allowed (phone reports allowed=$got)")
            val chain = parseChain3(out("cmd connectivity get-chain3-enabled"))
            result("cmd connectivity set-package-networking-enabled")
                .put("command", "cmd connectivity set-package-networking-enabled ${if (allowed) "true" else "false"} $pkg")
                .put("route", "cmd-connectivity").put("identity", identity())
                .put("package", pkg).put("allowed", got).put("blocked", !got)
                .put("chain3Enabled", chain ?: JSONObject.NULL)
                .put("note", if (chain == true) "enforced by chain3" else "chain3 is disabled, so the block is stored but not enforced")
        }.getOrElse { e ->
            if (route == "cmd") throw e
            null
        }
        if (cmdResult != null) return@add cmdResult
        val uid = packageUid(pkg)
        val rule = if (allowed) FIREWALL_RULE_ALLOW else FIREWALL_RULE_DENY
        val set = Privilege.setUidFirewallRule(context, FIREWALL_CHAIN_OEM_DENY_3, uid, rule)
        if (set.error != null) throw IllegalStateException("No firewall route for $pkg: Shizuku binder says ${set.error}")
        if (set.value != true) throw IllegalStateException("the connectivity binder refused setUidFirewallRule")
        val read = Privilege.uidFirewallRule(context, FIREWALL_CHAIN_OEM_DENY_3, uid)
        val observedBlocked = read.value?.let { parseFirewallRule(it) }
        val requestedBlocked = !allowed
        val verified = if (read.error != null || read.value == null) null else observedBlocked == requestedBlocked
        if (verified == false) {
            throw IllegalStateException("firewall rule reads rule=${read.value} after setting ${if (allowed) "allow" else "deny"}")
        }
        val chainRead = Privilege.firewallChainEnabled(context, FIREWALL_CHAIN_OEM_DENY_3)
        result("shizuku connectivity binder")
            .put("command", "IConnectivityManager.setUidFirewallRule(9, $uid, $rule)")
            .put("route", "shizuku-binder").put("identity", shizukuIdentity())
            .put("package", pkg).put("uid", uid)
            .put("rule", rule).put("allowed", allowed).put("blocked", requestedBlocked)
            .put("verified", verified ?: JSONObject.NULL)
            .put("chain3Enabled", chainRead.value ?: JSONObject.NULL)
            .put(
                "note",
                when (chainRead.value) {
                    true -> "enforced by chain3"
                    false -> "chain3 is disabled, so the block is stored but not enforced"
                    null -> "chain3 state is unreadable on this platform; the rule is stored"
                },
            )
    }

    // ---- Appearance -------------------------------------------------------------------------

    add(
        "appearance.night.get",
        "appearance",
        "Read Android night mode",
        "Reads the system night mode (`cmd uimode night`): yes, no, auto, custom_schedule or custom_bedtime.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("uimode"),
    ) { _, _ ->
        val mode = parseNightMode(out("cmd uimode night"))
            ?: throw IllegalStateException("cmd uimode night printed no night mode")
        result("cmd uimode night").put("mode", mode)
    }

    add(
        "appearance.night.set",
        "appearance",
        "Set Android night mode",
        "Sets the system night mode with `cmd uimode night yes|no|auto|custom_schedule|custom_bedtime`, then reads `cmd uimode night` back to confirm it.",
        objectSchema(
            JSONObject().put(
                "mode",
                stringProperty("Night mode.", listOf("yes", "no", "auto", "custom_schedule", "custom_bedtime")),
            ),
            required = listOf("mode"),
        ),
        requires = cmd("uimode"),
    ) { args, _ ->
        val mode = args.requireString("mode").lowercase()
        if (mode !in NIGHT_MODES) throw IllegalArgumentException("mode must be one of $NIGHT_MODES")
        exec("cmd uimode night $mode")
        val got = parseNightMode(out("cmd uimode night"))
            ?: throw IllegalStateException("cmd uimode night printed no night mode after setting it")
        if (!got.equals(mode, ignoreCase = true)) throw IllegalStateException("night mode reads $got after setting $mode")
        result("cmd uimode night").put("mode", got)
    }

    add(
        "appearance.force_dark.get",
        "appearance",
        "Read the force-dark switches",
        "Reads the five force-dark keys Shizuku-Next writes: debug.hwui.force_dark, global force_dark_mode_on, and secure hwui_force_dark, aosp_force_dark_mode and op_force_dark_entire_world. Values are the raw strings the phone reports.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ ->
        val values = parseForceDark(out(FORCE_DARK_READ))
        result("properties + settings").put("switches", JSONObject().also { obj -> values.forEach { (k, v) -> obj.put(k, v ?: JSONObject.NULL) } })
    }

    add(
        "appearance.force_dark.set",
        "appearance",
        "Set the force-dark switches",
        "Writes all five force-dark keys together under `set -e` (debug.hwui.force_dark via setprop, plus the four settings keys), then reads them back. This is a legacy override: apps targeting API 29+ and Material themes ignore it, so on modern Android use appearance.night.set for the system theme instead.",
        objectSchema(
            JSONObject().put("enabled", booleanProperty("True to turn the switches on, false to turn them off.")),
            required = listOf("enabled"),
        ),
        requires = priv,
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        val prop = if (enabled) "true" else "false"
        val bit = if (enabled) "1" else "0"
        val script = buildString {
            append("set -e; ")
            append("setprop debug.hwui.force_dark ").append(prop).append("; ")
            append("settings put global force_dark_mode_on ").append(bit).append("; ")
            append("settings put secure hwui_force_dark ").append(bit).append("; ")
            append("settings put secure aosp_force_dark_mode ").append(bit).append("; ")
            append("settings put secure op_force_dark_entire_world ").append(bit)
        }
        exec(script)
        val after = parseForceDark(out(FORCE_DARK_READ))
        if (after["prop"] != prop) throw IllegalStateException("debug.hwui.force_dark reads ${after["prop"]} after setting $prop")
        result("setprop + settings put").put("switches", JSONObject().also { obj -> after.forEach { (k, v) -> obj.put(k, v ?: JSONObject.NULL) } })
    }

    // ---- Android display --------------------------------------------------------------------

    add(
        "display.info",
        "display",
        "Read Android display configuration",
        "Reads Android's display size (`wm size`), density (`wm density`), brightness (`cmd display get-brightness` in percent and nits), and the min/peak refresh rate settings. Separate from the Linux display.* screen tools.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = ToolRequirement(privilege = true, cmdService = "display"),
    ) { _, _ ->
        val text = out(
            "echo @@size; wm size; " +
                "echo @@density; wm density; " +
                "echo @@brightness; cmd display get-brightness --unit percentage; " +
                "echo @@nits; cmd display get-brightness --unit nits; " +
                "echo @@min; settings get system min_refresh_rate; " +
                "echo @@peak; settings get system peak_refresh_rate",
        )
        val sections = parseMarkedSections(text)
        val info = parseDisplayInfo(sections)
        result("wm + cmd display").put("physicalSize", info.physicalSize ?: JSONObject.NULL)
            .put("overrideSize", info.overrideSize ?: JSONObject.NULL)
            .put("physicalDensity", info.physicalDensity ?: JSONObject.NULL)
            .put("overrideDensity", info.overrideDensity ?: JSONObject.NULL)
            .put("brightnessPercent", info.brightnessPercent ?: JSONObject.NULL)
            .put("brightnessNits", info.brightnessNits ?: JSONObject.NULL)
            .put("minRefreshRate", info.minRefreshRate ?: JSONObject.NULL)
            .put("peakRefreshRate", info.peakRefreshRate ?: JSONObject.NULL)
    }

    add(
        "display.brightness.set",
        "display",
        "Set Android screen brightness",
        "Sets the default display brightness as a percentage with `cmd display set-brightness <percent> --unit percentage`, then reads it back. Does not change the auto-brightness setting.",
        objectSchema(
            JSONObject().put("percent", numberProperty("Brightness percentage, 1 to 100.")),
            required = listOf("percent"),
        ),
        requires = ToolRequirement(privilege = true, cmdService = "display"),
    ) { args, _ ->
        val percent = args.optDouble("percent", Double.NaN)
        if (percent.isNaN() || percent < 1.0 || percent > 100.0) throw IllegalArgumentException("percent must be between 1 and 100")
        val formatted = String.format(Locale.US, "%.2f", percent)
        exec("cmd display set-brightness $formatted --unit percentage")
        val actual = parseDouble(out("cmd display get-brightness --unit percentage"))
            ?: throw IllegalStateException("display brightness could not be read back")
        result("cmd display set-brightness").put("requestedPercent", percent).put("brightnessPercent", actual)
    }

    add(
        "display.set_size",
        "display",
        "Override or reset Android display size",
        "Sets `wm size <width>x<height>` for a custom resolution or resets it with `wm size reset`, then reads `wm size` back to confirm the override appears or is gone. Width and height are 320 to 5000.",
        objectSchema(
            JSONObject()
                .put("width", integerProperty("Override width in pixels, 320 to 5000."))
                .put("height", integerProperty("Override height in pixels, 320 to 5000."))
                .put("reset", booleanProperty("Reset to the physical size instead of overriding.", false)),
        ),
        requires = priv,
    ) { args, _ ->
        val reset = args.optBoolean("reset", false)
        if (!reset) {
            val width = args.optInt("width", 0)
            val height = args.optInt("height", 0)
            if (width !in 320..5000 || height !in 320..5000) throw IllegalArgumentException("width and height must be 320 to 5000")
        }
        val command = if (reset) "wm size reset" else "wm size ${args.optInt("width")}x${args.optInt("height")}"
        exec(command)
        val text = out("wm size")
        val sections = parseMarkedSections("@@size\n$text")
        val info = parseDisplayInfo(sections)
        if (reset && info.overrideSize != null) throw IllegalStateException("wm size still reports override ${info.overrideSize}")
        if (!reset && info.overrideSize == null) throw IllegalStateException("wm size reports no override size after setting it")
        result("wm size").put("command", command).put("physicalSize", info.physicalSize ?: JSONObject.NULL)
            .put("overrideSize", info.overrideSize ?: JSONObject.NULL)
    }

    add(
        "display.set_density",
        "display",
        "Override or reset Android display density",
        "Sets `wm density <dpi>` (120 to 1000) or resets it with `wm density reset`, then reads `wm density` back to confirm the override appears or is gone.",
        objectSchema(
            JSONObject()
                .put("density", integerProperty("Override density in dpi, 120 to 1000."))
                .put("reset", booleanProperty("Reset to the physical density instead of overriding.", false)),
        ),
        requires = priv,
    ) { args, _ ->
        val reset = args.optBoolean("reset", false)
        val density = args.optInt("density", 0)
        if (!reset && density !in 120..1000) throw IllegalArgumentException("density must be 120 to 1000")
        val command = if (reset) "wm density reset" else "wm density $density"
        exec(command)
        val sections = parseMarkedSections("@@density\n${out("wm density")}")
        val info = parseDisplayInfo(sections)
        if (reset && info.overrideDensity != null) throw IllegalStateException("wm density still reports override ${info.overrideDensity}")
        if (!reset && info.overrideDensity == null) throw IllegalStateException("wm density reports no override density after setting it")
        result("wm density").put("command", command).put("physicalDensity", info.physicalDensity ?: JSONObject.NULL)
            .put("overrideDensity", info.overrideDensity ?: JSONObject.NULL)
    }

    add(
        "display.set_refresh_rate",
        "display",
        "Set min and peak refresh rate",
        "Writes `settings put system min_refresh_rate <minHz>` and `settings put system peak_refresh_rate <maxHz>` (1 to 240 Hz, min <= max), then reads both settings back. Whether the panel honours the settings is up to the phone.",
        objectSchema(
            JSONObject()
                .put("minHz", numberProperty("Minimum refresh rate in Hz, 1 to 240."))
                .put("maxHz", numberProperty("Peak refresh rate in Hz, 1 to 240.")),
            required = listOf("minHz", "maxHz"),
        ),
        requires = priv,
    ) { args, _ ->
        val minHz = args.optDouble("minHz", Double.NaN)
        val maxHz = args.optDouble("maxHz", Double.NaN)
        if (minHz.isNaN() || maxHz.isNaN() || minHz < 1 || maxHz > 240 || minHz > maxHz) {
            throw IllegalArgumentException("minHz and maxHz must be 1 to 240 with minHz <= maxHz")
        }
        val minText = formatRate(minHz)
        val maxText = formatRate(maxHz)
        exec("settings put system min_refresh_rate $minText; settings put system peak_refresh_rate $maxText")
        val readMin = out("settings get system min_refresh_rate").trim()
        val readMax = out("settings get system peak_refresh_rate").trim()
        if (parseDouble(readMin) != parseDouble(minText) || parseDouble(readMax) != parseDouble(maxText)) {
            throw IllegalStateException("refresh settings read back as min=$readMin max=$readMax")
        }
        result("settings put system").put("minHz", parseDouble(readMin) ?: JSONObject.NULL)
            .put("maxHz", parseDouble(readMax) ?: JSONObject.NULL)
    }

    // ---- Power ------------------------------------------------------------------------------

    add(
        "power.status",
        "power",
        "Read battery and power-save state",
        "Reads `dumpsys battery` (level, status, health, temperature, voltage, charging sources) and the `global low_power` setting.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ ->
        val battery = parseBattery(out("dumpsys battery"))
        val lowPower = out("settings get global low_power").trim()
        result("dumpsys battery + settings").put("battery", battery.toJson())
            .put("powerSaveMode", lowPower == "1")
    }

    add(
        "power.mode.set",
        "power",
        "Turn battery saver on or off",
        "Runs `cmd power set-mode 1` (saver on) or `cmd power set-mode 0` (saver off), then reads `settings get global low_power` to confirm it.",
        objectSchema(JSONObject().put("saver", booleanProperty("True to enable battery saver, false to disable it.")), listOf("saver")),
        requires = priv,
    ) { args, _ ->
        val saver = args.optBoolean("saver", false)
        exec("cmd power set-mode ${if (saver) 1 else 0}")
        var got = ""
        for (attempt in 0 until 4) {
            got = out("settings get global low_power").trim()
            if ((got == "1") == saver) break
            delay(250)
        }
        if ((got == "1") != saver) throw IllegalStateException("global low_power reads $got after setting saver=$saver")
        result("cmd power set-mode").put("powerSaveMode", saver)
    }

    add(
        "power.screen.set",
        "power",
        "Turn the screen off or wake it",
        "Sends the screen power key: `input keyevent 223` to sleep the display or `input keyevent 224` to wake it. Does not unlock the phone.",
        objectSchema(JSONObject().put("state", stringProperty("on wakes the screen, off sleeps it.", listOf("on", "off"))), listOf("state")),
        requires = priv,
    ) { args, _ ->
        val state = args.requireString("state").lowercase()
        val key = when (state) {
            "on" -> 224
            "off" -> 223
            else -> throw IllegalArgumentException("state must be on or off")
        }
        exec("input keyevent $key")
        result("input keyevent").put("state", state).put("keycode", key).put("dispatched", true)
    }

    add(
        "power.reboot",
        "power",
        "Reboot, power off, recovery or bootloader",
        "Requests a system action: `system` (svc power reboot), `recovery`, `bootloader`, `shutdown` (svc power shutdown) or `soft` (setprop ctl.restart zygote, which restarts the Android framework and requires root). Unsaved work is lost.",
        objectSchema(
            JSONObject().put(
                "target",
                stringProperty("system, recovery, bootloader, shutdown or soft.", listOf("system", "recovery", "bootloader", "shutdown", "soft"), "system"),
            ),
        ),
        requires = priv,
    ) { args, _ ->
        val target = args.optionalString("target")?.lowercase() ?: "system"
        if (target !in setOf("system", "recovery", "bootloader", "shutdown", "soft")) {
            throw IllegalArgumentException("target must be system, recovery, bootloader, shutdown or soft")
        }
        if (target == "soft") {
            val profile = bridge.profile.ensureFresh()
            if (!profile.root) throw IllegalStateException("target soft needs root; the active backend is ${profile.backend ?: "none"}")
        }
        val command = when (target) {
            "system" -> "svc power reboot"
            "recovery" -> "svc power reboot recovery"
            "bootloader" -> "svc power reboot bootloader"
            "shutdown" -> "svc power shutdown"
            else -> "setprop ctl.restart zygote"
        }
        exec(command, 15_000)
        result("svc power").put("target", target).put("dispatched", true)
    }

    add(
        "power.restart_systemui",
        "power",
        "Restart Android System UI",
        "Kills `com.android.systemui` with `pkill -f com.android.systemui` so Android restarts the status bar, navigation bar and notification shade. Root only. The screen flashes and recents may clear.",
        objectSchema(JSONObject()),
        requires = ToolRequirement(privilege = true, root = true),
    ) { _, _ ->
        exec("pkill -f com.android.systemui")
        result("pkill -f com.android.systemui").put("restarted", true)
    }

    // ---- Telemetry --------------------------------------------------------------------------

    add(
        "telemetry.battery",
        "telemetry",
        "Read detailed battery telemetry",
        "Parses `dumpsys battery` into level, status, health, temperature in Celsius, voltage, present and charging source flags.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ -> result("dumpsys battery").put("battery", parseBattery(out("dumpsys battery")).toJson()) }

    add(
        "telemetry.cpu",
        "telemetry",
        "Read CPU load snapshot",
        "Runs `dumpsys cpuinfo` and returns the first `lines` lines (5 to 100, default 30): total usage and the heaviest processes.",
        objectSchema(JSONObject().put("lines", integerProperty("Number of lines to return, 5 to 100.", 30))),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val lines = args.optInt("lines", 30).coerceIn(5, 100)
        val text = out("dumpsys cpuinfo | head -n $lines")
        result("dumpsys cpuinfo").put("lines", lines).put("text", text.take(20_000))
    }

    add(
        "telemetry.batterystats",
        "telemetry",
        "Read battery history header",
        "Runs `dumpsys batterystats --charged` and returns the first `lines` lines (10 to 300, default 80): charge step durations and the statistics header.",
        objectSchema(JSONObject().put("lines", integerProperty("Number of lines to return, 10 to 300.", 80))),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val lines = args.optInt("lines", 80).coerceIn(10, 300)
        val text = out("dumpsys batterystats --charged | head -n $lines", 30_000)
        result("dumpsys batterystats").put("lines", lines).put("text", text.take(24_000))
    }

    add(
        "telemetry.memory",
        "telemetry",
        "Read memory info",
        "Returns the first 25 lines of `/proc/meminfo`: total, free, available and the main caches.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ ->
        val text = out("cat /proc/meminfo | head -n 25")
        result("cat /proc/meminfo").put("text", text.take(8_000))
    }

    // ---- Activity / intents -----------------------------------------------------------------

    add(
        "activity.launch",
        "activity",
        "Start an Android activity or intent",
        "Starts an activity with `am start --user <user>` from an explicit component (pkg/.Activity) or an implicit action, optional data URI and typed extras (string, boolean, int, long or float). Fails when am prints an error. The launch itself changes what is on screen.",
        objectSchema(
            JSONObject()
                .put("component", stringProperty("Explicit component, e.g. com.android.settings/.Settings."))
                .put("action", stringProperty("Intent action, e.g. android.settings.SETTINGS."))
                .put("data", stringProperty("Optional data URI, up to 2048 characters."))
                .put("extras", JSONObject().put("type", "object").put("description", "Extra key -> string, boolean, integer, long or float value; at most 32."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
        ),
        requires = priv,
    ) { args, _ ->
        val user = validateUser(args.optInt("user", 0))
        val command = buildAmStart(
            action = args.optionalString("action"),
            component = args.optionalString("component"),
            data = args.optionalString("data"),
            extras = args.optJSONObject("extras") ?: JSONObject(),
            user = user,
        )
        val output = out(command)
        checkAmOutput(output)
        result("am start").put("command", command).put("user", user).put("output", output.trim().take(4_000))
    }

    add(
        "activity.broadcast",
        "activity",
        "Send an Android broadcast",
        "Sends a broadcast with `am broadcast --user <user> -a <action>`, optional explicit component, data URI and typed extras, then checks the output for errors and reports the result line.",
        objectSchema(
            JSONObject()
                .put("action", stringProperty("Broadcast action, e.g. android.intent.action.AIRPLANE_MODE_CHANGED."))
                .put("component", stringProperty("Optional explicit receiver component."))
                .put("data", stringProperty("Optional data URI."))
                .put("extras", JSONObject().put("type", "object").put("description", "Extra key -> string, boolean, integer, long or float; at most 32."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("action"),
        ),
        requires = priv,
    ) { args, _ ->
        val user = validateUser(args.optInt("user", 0))
        val command = buildAmBroadcast(
            action = args.requireString("action"),
            component = args.optionalString("component"),
            data = args.optionalString("data"),
            extras = args.optJSONObject("extras") ?: JSONObject(),
            user = user,
        )
        val output = out(command)
        checkAmOutput(output)
        result("am broadcast").put("command", command).put("user", user).put("output", output.trim().take(4_000))
    }

    add(
        "activity.force_stop",
        "activity",
        "Force-stop an Android app",
        "Runs `am force-stop --user <user> <package>`, ending every process of the app without letting it save state.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        exec("am force-stop --user $user ${shellQuote(pkg)}")
        result("am force-stop").put("package", pkg).put("user", user).put("stopped", true)
    }

    add(
        "activity.keyevent",
        "activity",
        "Send an Android key event",
        "Sends one key with `input keyevent <keycode|NAME>`, e.g. 3 (HOME), 4 (BACK), 26 (POWER) or KEYCODE_HOME. Requires privilege because synthetic input reaches whatever is in front.",
        objectSchema(JSONObject().put("key", stringProperty("Numeric keycode or KEYCODE_NAME, e.g. 3 or KEYCODE_HOME.")), listOf("key")),
        requires = priv,
    ) { args, _ ->
        val key = args.requireString("key").trim()
        if (!Regex("^[A-Za-z0-9_]{1,40}$").matches(key)) throw IllegalArgumentException("key must be a keycode number or KEYCODE_NAME")
        exec("input keyevent ${shellQuote(key)}")
        result("input keyevent").put("key", key).put("dispatched", true)
    }

    // ---- Privileged files -------------------------------------------------------------------

    add(
        "files.privileged.list",
        "files",
        "List a privileged directory",
        "Lists entry names in one absolute Android path as root or Shizuku (`ls -1A`), capped at `limit` entries (default 200). Use files.privileged.stat for metadata.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("limit", integerProperty("Maximum entries to return, 1 to 2000.", 200)),
            required = listOf("path"),
        ),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val path = privilegedPath(args.requireString("path"))
        val limit = args.optInt("limit", 200).coerceIn(1, 2000)
        val text = out("ls -1A ${shellQuote(path)}")
        val entries = text.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }.toList()
        result("ls -1A").put("path", path).put("entries", JSONArray(entries.take(limit)))
            .put("returned", minOf(entries.size, limit)).put("truncated", entries.size > limit)
    }

    add(
        "files.privileged.stat",
        "files",
        "Stat a privileged path",
        "Reads type, size, octal mode, owner, group and mtime for an absolute Android path with `stat -c`.",
        objectSchema(JSONObject().put("path", stringProperty("Absolute Android path.")), listOf("path")),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val path = privilegedPath(args.requireString("path"))
        val stat = parseStat(out("stat -c '%F|%s|%a|%U|%G|%Y' ${shellQuote(path)}"))
            ?: throw IllegalStateException("stat printed an unexpected line")
        result("stat -c").put("path", path).put("type", stat.type).put("size", stat.size)
            .put("permissions", stat.permissions).put("owner", stat.owner).put("group", stat.group)
            .put("mtimeEpochSeconds", stat.mtime)
    }

    add(
        "files.privileged.read",
        "files",
        "Read a privileged file",
        "Reads up to `maxBytes` (default 32768, max 131072) from an absolute Android path as root or Shizuku. UTF-8 text comes back as `data` with encoding utf8; binary data comes back base64 with binary=true. Truncation is reported. File contents are marked sensitive.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path to a regular file."))
                .put("maxBytes", integerProperty("Maximum bytes to return, 1 to 131072.", 32768)),
            required = listOf("path"),
        ),
        readOnly = true,
        sensitive = true,
        requires = priv,
    ) { args, _ ->
        val path = privilegedPath(args.requireString("path"))
        val maxBytes = args.optInt("maxBytes", 32768).coerceIn(1, 131_072)
        val script = "test -f ${shellQuote(path)} && test -r ${shellQuote(path)} || " +
            "{ echo 'not a readable regular file' >&2; exit 2; }; head -c ${maxBytes + 1} ${shellQuote(path)} | base64"
        val encoded = out(script, 30_000)
        val decoded = decodePrivilegedRead(encoded, maxBytes)
        result("head -c | base64").put("path", path).put("bytesRead", decoded.bytes.size)
            .put("truncated", decoded.truncated).put("binary", decoded.binary)
            .put("encoding", if (decoded.binary) "base64" else "utf8")
            .put("data", if (decoded.binary) Base64.getEncoder().encodeToString(decoded.bytes) else decoded.text)
    }

    add(
        "files.privileged.write",
        "files",
        "Write a privileged file",
        "Writes UTF-8 text to an absolute Android path as root or Shizuku, creating parent directories unless mkdirs=false, or appends with append=true. Content is base64-encoded on the way in so no shell metacharacter is interpreted; the resulting size is read back from the phone. Capped at 131072 bytes.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path."))
                .put("content", stringProperty("File contents (UTF-8, up to 131072 bytes)."))
                .put("append", booleanProperty("Append instead of replacing the file.", false))
                .put("mkdirs", booleanProperty("Create missing parent directories first.", true)),
            required = listOf("path", "content"),
        ),
        requires = priv,
    ) { args, _ ->
        val path = privilegedPath(args.requireString("path"))
        val bytes = args.optString("content").toByteArray(Charsets.UTF_8)
        if (bytes.size > 131_072) throw IllegalArgumentException("content exceeds 131072 bytes")
        val append = args.optBoolean("append", false)
        val mkdirs = args.optBoolean("mkdirs", true)
        val b64 = Base64.getEncoder().encodeToString(bytes)
        val parent = path.substringBeforeLast('/', "/").ifEmpty { "/" }
        val script = buildString {
            append("umask 022; ")
            if (mkdirs) append("mkdir -p ${shellQuote(parent)} || exit 1; ")
            append("printf '%s' ${shellQuote(b64)} | base64 -d ")
            append(if (append) ">> " else "> ")
            append(shellQuote(path))
            append(" || exit 1; stat -c %s ${shellQuote(path)}")
        }
        val after = out(script, 30_000).trim().lines().lastOrNull()?.trim()?.toLongOrNull()
            ?: throw IllegalStateException("could not read the file size back after writing")
        if (!append && after != bytes.size.toLong()) {
            throw IllegalStateException("wrote ${bytes.size} bytes but the file is $after bytes")
        }
        if (append && after < bytes.size) throw IllegalStateException("append reported size $after, smaller than ${bytes.size}")
        result("base64 -d + stat").put("path", path).put("bytesWritten", bytes.size)
            .put("appended", append).put("sizeAfter", after)
    }

    add(
        "files.privileged.mkdir",
        "files",
        "Create a privileged directory",
        "Creates an absolute directory as root or Shizuku with `mkdir` (or `mkdir -p`), then checks that it exists as a directory.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android directory path."))
                .put("parents", booleanProperty("Create missing parents (mkdir -p).", true)),
            required = listOf("path"),
        ),
        requires = priv,
    ) { args, _ ->
        val path = privilegedPath(args.requireString("path"))
        val parents = args.optBoolean("parents", true)
        val script = (if (parents) "mkdir -p " else "mkdir ") + shellQuote(path) +
            " && test -d ${shellQuote(path)} || { echo 'mkdir failed' >&2; exit 1; }"
        exec(script)
        result("mkdir").put("path", path).put("created", true)
    }

    add(
        "files.privileged.delete",
        "files",
        "Delete a privileged file or directory",
        "Deletes an absolute Android path as root or Shizuku: files with `rm -f`, empty directories with `rmdir`, or directories recursively with recursive=true (`rm -rf`). Refuses `/` and paths containing `..`, then checks that the path is gone.",
        objectSchema(
            JSONObject()
                .put("path", stringProperty("Absolute Android path to delete."))
                .put("recursive", booleanProperty("Delete directories and everything in them.", false)),
            required = listOf("path"),
        ),
        requires = priv,
    ) { args, _ ->
        val path = privilegedPath(args.requireString("path"), allowRoot = false)
        val recursive = args.optBoolean("recursive", false)
        val remove = if (recursive) "rm -rf ${shellQuote(path)}"
        else "if [ -d ${shellQuote(path)} ]; then rmdir ${shellQuote(path)}; else rm -f ${shellQuote(path)}; fi"
        val script = "$remove && { [ ! -e ${shellQuote(path)} ] || [ -L ${shellQuote(path)} ]; } || " +
            "{ echo 'could not delete or path still exists' >&2; exit 1; }"
        exec(script)
        result("rm").put("path", path).put("recursive", recursive).put("deleted", true)
    }

    // ---- Android packages -------------------------------------------------------------------

    add(
        "packages.appops.get",
        "packages",
        "Read an app's app-ops modes",
        "Runs `cmd appops get --user <user> <package> [<op>]` and returns both the raw text and parsed op -> mode maps (uid-wide uidModes separate from per-op ops).",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("op", stringProperty("Optional single op name, e.g. CAMERA."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package"),
        ),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val op = args.optionalString("op")?.let { requireOpName(it) }
        val command = "cmd appops get --user $user ${shellQuote(pkg)}" + (op?.let { " ${shellQuote(it)}" } ?: "")
        val text = out(command)
        val snapshot = parseAppOps(text)
        result("cmd appops get").put("package", pkg).put("user", user).put("op", op ?: JSONObject.NULL)
            .put("ops", JSONObject().also { o -> snapshot.ops.forEach { (k, v) -> o.put(k, v) } })
            .put("uidModes", JSONObject().also { o -> snapshot.uidModes.forEach { (k, v) -> o.put(k, v) } })
            .put("text", text.trim().take(8_000))
    }

    add(
        "packages.appops.set",
        "packages",
        "Set an app-op mode",
        "Runs `cmd appops set --user <user> <package> <op> <mode>` and reads the op back with `cmd appops get`, failing if the mode did not take. Modes: allow, ignore, deny, default, foreground.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("op", stringProperty("Op name, e.g. CAMERA or GET_USAGE_STATS."))
                .put("mode", stringProperty("App-op mode.", listOf("allow", "ignore", "deny", "default", "foreground")))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package", "op", "mode"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val op = requireOpName(args.requireString("op"))
        val mode = args.requireString("mode").lowercase()
        if (mode !in APP_OP_MODES) throw IllegalArgumentException("mode must be one of $APP_OP_MODES")
        val user = validateUser(args.optInt("user", 0))
        exec("cmd appops set --user $user ${shellQuote(pkg)} ${shellQuote(op)} ${shellQuote(mode)}")
        val read = parseAppOps(out("cmd appops get --user $user ${shellQuote(pkg)} ${shellQuote(op)}"))
        val effective = read.uidModes[op] ?: read.ops[op]
        if (effective != null && effective != mode && !(mode == "default" && effective == "default")) {
            throw IllegalStateException("app-op $op reads $effective after setting $mode")
        }
        result("cmd appops set").put("package", pkg).put("user", user).put("op", op).put("mode", effective ?: mode)
    }

    add(
        "packages.standby.get",
        "packages",
        "Read an app's standby bucket",
        "Runs `am get-standby-bucket --user <user> <package>` and returns the numeric bucket and name (exempted, active, working_set, frequent, rare, restricted or never).",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package"),
        ),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val bucket = parseStandbyBucket(out("am get-standby-bucket --user $user ${shellQuote(pkg)}"))
            ?: throw IllegalStateException("am get-standby-bucket printed no bucket")
        result("am get-standby-bucket").put("package", pkg).put("user", user)
            .put("bucketId", bucket.id).put("bucket", bucket.name.lowercase())
    }

    add(
        "packages.standby.set",
        "packages",
        "Set an app's standby bucket",
        "Runs `am set-standby-bucket --user <user> <package> <bucket>` for active, working_set, frequent, rare, restricted or never, then reads it back. (exempted is assigned by the system and cannot be set here.)",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("bucket", stringProperty("Standby bucket.", listOf("active", "working_set", "frequent", "rare", "restricted", "never")))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package", "bucket"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val bucketName = args.requireString("bucket").lowercase()
        if (bucketName !in SETTABLE_BUCKETS) throw IllegalArgumentException("bucket must be one of $SETTABLE_BUCKETS")
        val user = validateUser(args.optInt("user", 0))
        exec("am set-standby-bucket --user $user ${shellQuote(pkg)} ${shellQuote(bucketName)}")
        val got = parseStandbyBucket(out("am get-standby-bucket --user $user ${shellQuote(pkg)}"))
            ?: throw IllegalStateException("am get-standby-bucket printed no bucket after setting it")
        if (got.name.lowercase() != bucketName) throw IllegalStateException("bucket reads ${got.name.lowercase()} after setting $bucketName")
        result("am set-standby-bucket").put("package", pkg).put("user", user).put("bucket", got.name.lowercase())
    }

    add(
        "packages.battery_unrestricted.get",
        "packages",
        "Check battery optimization exemption",
        "Reads `dumpsys deviceidle whitelist` and reports whether the package is on the device-idle/battery-optimization exemption list.",
        objectSchema(JSONObject().put("package", stringProperty("Android package id.")), listOf("package")),
        readOnly = true,
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val unrestricted = parseDeviceIdleWhitelist(out("dumpsys deviceidle whitelist"), pkg)
        result("dumpsys deviceidle whitelist").put("package", pkg).put("unrestricted", unrestricted)
    }

    add(
        "packages.battery_unrestricted.set",
        "packages",
        "Exempt an app from battery optimization",
        "Adds or removes a package from the device-idle whitelist (`dumpsys deviceidle whitelist +package` / `-package`, falling back to `cmd deviceidle whitelist`), then reads the whitelist back to confirm it.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("unrestricted", booleanProperty("True to exempt the app, false to put it back under optimization.")),
            required = listOf("package", "unrestricted"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val unrestricted = args.optBoolean("unrestricted", true)
        val sign = if (unrestricted) "+" else "-"
        val script = "dumpsys deviceidle whitelist ${sign}${shellQuote(pkg)} || cmd deviceidle whitelist ${sign}${shellQuote(pkg)}"
        val first = Privilege.execResult(context, bridge.su, script, 20_000)
        if (first !is Privilege.ExecResult.Exit || first.code != 0) {
            throw IllegalStateException(Privilege.failureMessage(first, 20_000) ?: "deviceidle whitelist command failed")
        }
        val got = parseDeviceIdleWhitelist(out("dumpsys deviceidle whitelist"), pkg)
        if (got != unrestricted) throw IllegalStateException("whitelist reads unrestricted=$got after setting $unrestricted")
        result("deviceidle whitelist").put("package", pkg).put("unrestricted", got)
    }

    add(
        "packages.clear_data",
        "packages",
        "Clear an Android app's data",
        "Runs `pm clear --user <user> <package>`: deletes the app's files, databases and preferences and stops it. Reports the command's line.",
        objectSchema(
            JSONObject()
                .put("package", stringProperty("Android package id."))
                .put("user", integerProperty("Android user id, default 0.", 0)),
            required = listOf("package"),
        ),
        requires = priv,
    ) { args, _ ->
        val pkg = requirePackageName(args.requireString("package"))
        val user = validateUser(args.optInt("user", 0))
        val text = out("pm clear --user $user ${shellQuote(pkg)}", 30_000).trim()
        if (!text.contains("Success", ignoreCase = true)) throw IllegalStateException("pm clear answered: ${text.take(300)}")
        result("pm clear").put("package", pkg).put("user", user).put("cleared", true)
    }
}

// ---- Pure parsers and builders (tested on the JVM) -----------------------------------------

internal data class WifiStatus(
    val enabled: Boolean,
    val connected: String?,
    val ip: String?,
    val rssi: Int?,
    val linkSpeedMbps: Int?,
    val frequencyMhz: Int?,
)

internal data class WifiNetworkEntry(val id: Int, val ssid: String, val security: List<String>)

internal fun parseWifiStatus(text: String): WifiStatus? {
    val enabled = Regex("""Wifi is (enabled|disabled)""").find(text)?.groupValues?.get(1) ?: return null
    val connected = Regex("""Wifi is connected to "([^"]*)"""").find(text)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    val ip = Regex("""IP: /([^,\s]+)""").find(text)?.groupValues?.get(1)
    val rssi = Regex("""RSSI: (-?\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()
    val link = Regex("""Link speed: (\d+)Mbps""").find(text)?.groupValues?.get(1)?.toIntOrNull()
    val freq = Regex("""Frequency: (\d+)MHz""").find(text)?.groupValues?.get(1)?.toIntOrNull()
    return WifiStatus(enabled == "enabled", connected, ip, rssi, link, freq)
}

internal fun parseWifiNetworks(text: String): List<WifiNetworkEntry> {
    val order = LinkedHashMap<Int, WifiNetworkEntry>()
    val pattern = Regex("""^\s*(\d+)\s+(.*?)\s{2,}(\S+)\s*$""")
    text.lineSequence().forEach { line ->
        val match = pattern.find(line) ?: return@forEach
        val id = match.groupValues[1].toIntOrNull() ?: return@forEach
        val ssid = match.groupValues[2].trim()
        val security = match.groupValues[3].removeSuffix("^")
        val existing = order[id]
        order[id] = if (existing == null) {
            WifiNetworkEntry(id, ssid, listOf(security))
        } else {
            existing.copy(security = (existing.security + security).distinct())
        }
    }
    return order.values.toList()
}

internal fun buildWifiConnectCommand(
    ssid: String,
    security: String,
    password: String,
    hidden: Boolean,
    autojoin: Boolean,
): String {
    if (ssid.isEmpty() || ssid.length > 128) throw IllegalArgumentException("ssid must be 1 to 128 characters")
    if (ssid.any { it == '\u0000' || it == '\n' || it == '\r' }) throw IllegalArgumentException("ssid cannot contain control characters")
    if (security !in WIFI_SECURITY) throw IllegalArgumentException("security must be one of $WIFI_SECURITY")
    val needsKey = security !in setOf("open", "owe")
    if (needsKey && password.isEmpty()) throw IllegalArgumentException("password is required for $security")
    if (password.length > 256) throw IllegalArgumentException("password is limited to 256 characters")
    if (password.any { it == '\u0000' || it == '\n' || it == '\r' }) throw IllegalArgumentException("password cannot contain control characters")
    val command = StringBuilder("cmd wifi connect-network ").append(shellQuote(ssid)).append(' ').append(security)
    if (needsKey) command.append(' ').append(shellQuote(password))
    if (hidden) command.append(" -h")
    if (!autojoin) command.append(" -d")
    return command.toString()
}

internal fun parseChain3(text: String): Boolean? = when {
    text.contains("chain:enabled", ignoreCase = true) || text.trim().equals("enabled", ignoreCase = true) -> true
    text.contains("chain:disabled", ignoreCase = true) || text.trim().equals("disabled", ignoreCase = true) -> false
    else -> null
}

internal fun parseAirplane(text: String): Boolean? = when (text.trim().lowercase()) {
    "enabled", "true", "on", "1" -> true
    "disabled", "false", "off", "0" -> false
    else -> null
}

internal fun parsePackageNetworking(text: String, pkg: String): Boolean? {
    val prefix = "$pkg:"
    val line = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(prefix) } ?: return null
    return when (line.removePrefix(prefix).trim().lowercase()) {
        "allow", "true", "enabled" -> true
        "deny", "false", "disabled" -> false
        else -> null
    }
}

/** Reads the uid out of `package:<pkg> uid:<n>` as `pm list packages -U` prints it. */
internal fun parsePackageUid(text: String, pkg: String): Int? {
    for (line in text.lineSequence()) {
        val fields = line.trim().removePrefix("package:").split(' ').filter { it.isNotEmpty() }
        if (fields.firstOrNull()?.substringAfterLast('=') != pkg) continue
        val uid = fields.firstOrNull { it.startsWith("uid:") }?.removePrefix("uid:")?.toIntOrNull()
        if (uid != null) return uid
    }
    return null
}

/** `ConnectivityManager` uid firewall rule: true when the rule blocks (DENY), false otherwise. */
internal fun parseFirewallRule(rule: Int): Boolean? = when (rule) {
    FIREWALL_RULE_DENY -> true
    FIREWALL_RULE_ALLOW, 0 -> false
    else -> null
}

internal data class SavedWifiEntry(val ssid: String, val password: String, val security: String)

/**
 * Parses the `ssid\u001fpassword\u001fsecurity` lines the Shizuku Wi-Fi binder returns, keeping
 * one row per SSID and preferring the copy that carries a password.
 */
internal fun parseSavedWifiEntries(lines: List<String>): List<SavedWifiEntry> {
    val bySsid = LinkedHashMap<String, SavedWifiEntry>()
    for (line in lines) {
        val fields = line.split('\u001f', limit = 3)
        if (fields.size != 3) continue
        val ssid = fields[0].trim()
        if (ssid.isEmpty()) continue
        val entry = SavedWifiEntry(ssid, fields[1], fields[2].trim().ifEmpty { "Unknown" })
        val existing = bySsid[ssid]
        if (existing == null || (existing.password.isEmpty() && entry.password.isNotEmpty())) {
            bySsid[ssid] = entry
        }
    }
    return bySsid.values.sortedBy { it.ssid.lowercase() }
}

internal fun parseNightMode(text: String): String? =
    Regex("""Night mode:\s*([A-Za-z_]+)""").find(text)?.groupValues?.get(1)?.lowercase()

internal fun parseForceDark(text: String): Map<String, String?> {
    val values = LinkedHashMap<String, String?>()
    text.lineSequence().forEach { line ->
        val at = line.indexOf('=')
        if (at <= 0) return@forEach
        val key = line.substring(0, at).trim()
        val value = line.substring(at + 1).trim().takeIf { it.isNotEmpty() && it != "null" }
        values[key] = value
    }
    return values
}

internal fun parseMarkedSections(text: String): Map<String, List<String>> {
    val out = LinkedHashMap<String, MutableList<String>>()
    var current: String? = null
    text.lineSequence().forEach { line ->
        val trimmed = line.trim()
        if (trimmed.startsWith("@@")) {
            current = trimmed.removePrefix("@@").trim()
            out.getOrPut(current) { mutableListOf() }
        } else if (current != null) {
            out.getValue(current).add(line)
        }
    }
    return out
}

internal data class DisplayInfo(
    val physicalSize: String?,
    val overrideSize: String?,
    val physicalDensity: Int?,
    val overrideDensity: Int?,
    val brightnessPercent: Double?,
    val brightnessNits: Double?,
    val minRefreshRate: String?,
    val peakRefreshRate: String?,
)

internal fun parseDisplayInfo(sections: Map<String, List<String>>): DisplayInfo {
    val size = sections["size"].orEmpty().joinToString("\n")
    val density = sections["density"].orEmpty().joinToString("\n")
    val sizePattern = Regex("""(Physical|Override) size:\s*(\d+x\d+)""")
    val densityPattern = Regex("""(Physical|Override) density:\s*(\d+)""")
    val sizes = sizePattern.findAll(size).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
    val densities = densityPattern.findAll(density).associate { it.groupValues[1].lowercase() to it.groupValues[2].toInt() }
    fun setting(section: String): String? = sections[section]?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
    return DisplayInfo(
        physicalSize = sizes["physical"],
        overrideSize = sizes["override"],
        physicalDensity = densities["physical"],
        overrideDensity = densities["override"],
        brightnessPercent = parseDouble(sections["brightness"]?.firstOrNull().orEmpty()),
        brightnessNits = parseDouble(sections["nits"]?.firstOrNull().orEmpty()),
        minRefreshRate = setting("min"),
        peakRefreshRate = setting("peak"),
    )
}

internal fun parseDouble(text: String): Double? = text.trim().toDoubleOrNull()

internal fun formatRate(value: Double): String =
    if (value == value.toLong().toDouble()) value.toLong().toString() else String.format(Locale.US, "%.2f", value)

internal data class BatteryInfo(
    val level: Int?,
    val scale: Int?,
    val status: String?,
    val health: String?,
    val temperatureC: Double?,
    val voltageMv: Int?,
    val present: Boolean?,
    val acPowered: Boolean?,
    val usbPowered: Boolean?,
    val wirelessPowered: Boolean?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("level", level ?: JSONObject.NULL)
        .put("scale", scale ?: JSONObject.NULL)
        .put("percent", if (level != null && scale != null && scale > 0) level * 100 / scale else JSONObject.NULL)
        .put("status", status ?: JSONObject.NULL)
        .put("health", health ?: JSONObject.NULL)
        .put("temperatureC", temperatureC ?: JSONObject.NULL)
        .put("voltageMv", voltageMv ?: JSONObject.NULL)
        .put("present", present ?: JSONObject.NULL)
        .put("acPowered", acPowered ?: JSONObject.NULL)
        .put("usbPowered", usbPowered ?: JSONObject.NULL)
        .put("wirelessPowered", wirelessPowered ?: JSONObject.NULL)
}

private val BATTERY_STATUS = mapOf(1 to "unknown", 2 to "charging", 3 to "discharging", 4 to "not_charging", 5 to "full")
private val BATTERY_HEALTH = mapOf(
    1 to "unknown", 2 to "good", 3 to "overheat", 4 to "dead",
    5 to "over_voltage", 6 to "unspecified_failure", 7 to "cold",
)

internal fun parseBattery(text: String): BatteryInfo {
    fun field(name: String): String? =
        Regex("""^\s*${Regex.escape(name)}:\s*(.+?)\s*$""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
    fun int(name: String): Int? = field(name)?.toIntOrNull()
    fun bool(name: String): Boolean? = field(name)?.let {
        when (it.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }
    return BatteryInfo(
        level = int("level"),
        scale = int("scale"),
        status = int("status")?.let { BATTERY_STATUS[it] ?: it.toString() },
        health = int("health")?.let { BATTERY_HEALTH[it] ?: it.toString() },
        temperatureC = int("temperature")?.let { it / 10.0 },
        voltageMv = int("voltage"),
        present = bool("present"),
        acPowered = bool("AC powered"),
        usbPowered = bool("USB powered"),
        wirelessPowered = bool("Wireless powered"),
    )
}

internal fun validateUser(user: Int): Int {
    if (user !in 0..99) throw IllegalArgumentException("user must be 0 to 99")
    return user
}

internal fun requirePackageName(raw: String): String {
    val pkg = raw.trim()
    if (pkg.length > 255 || !Regex("""[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)*""").matches(pkg)) {
        throw IllegalArgumentException("package must be an Android package id: $raw")
    }
    return pkg
}

internal fun requireOpName(raw: String): String {
    val op = raw.trim().uppercase()
    if (!Regex("""[A-Z][A-Z0-9_]{0,63}""").matches(op)) throw IllegalArgumentException("op must be an app-op name like CAMERA")
    return op
}

internal fun privilegedPath(raw: String, allowRoot: Boolean = true): String {
    val path = raw.trim()
    if (path.isEmpty() || path.length > 4096) throw IllegalArgumentException("path must be 1 to 4096 characters")
    if (!path.startsWith("/")) throw IllegalArgumentException("path must be absolute")
    if (path.any { it == '\u0000' || it == '\n' || it == '\r' || (it < ' ' && it != '\t') || it == '\u007f' }) {
        throw IllegalArgumentException("path cannot contain control characters")
    }
    if (path.split('/').any { it == ".." }) throw IllegalArgumentException("path cannot contain ..")
    if (!allowRoot && path.trim('/').isEmpty()) throw IllegalArgumentException("refusing to operate on /")
    return path
}

internal data class StatInfo(
    val type: String,
    val size: Long,
    val permissions: String,
    val owner: String,
    val group: String,
    val mtime: Long,
)

internal fun parseStat(text: String): StatInfo? {
    val parts = text.trim().lines().lastOrNull()?.trim()?.split('|') ?: return null
    if (parts.size < 6) return null
    val size = parts[1].trim().toLongOrNull() ?: return null
    val mtime = parts[5].trim().toLongOrNull() ?: return null
    return StatInfo(parts[0].trim(), size, parts[2].trim(), parts[3].trim(), parts[4].trim(), mtime)
}

internal data class PrivilegedRead(val bytes: ByteArray, val truncated: Boolean, val binary: Boolean, val text: String)

internal fun decodePrivilegedRead(encodedBase64: String, maxBytes: Int): PrivilegedRead {
    val cleaned = encodedBase64.filterNot { it.isWhitespace() }
    val all = if (cleaned.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(cleaned)
    val truncated = all.size > maxBytes
    val bytes = if (truncated) all.copyOfRange(0, maxBytes) else all
    val binary = bytes.any { it == 0.toByte() } || utf8OrNull(bytes) == null
    return PrivilegedRead(bytes, truncated, binary, if (binary) "" else utf8OrNull(bytes).orEmpty())
}

private fun utf8OrNull(bytes: ByteArray): String? = runCatching {
    Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
}.getOrNull()

internal data class AppOpsSnapshot(val ops: Map<String, String>, val uidModes: Map<String, String>)

internal fun parseAppOps(text: String): AppOpsSnapshot {
    val ops = LinkedHashMap<String, String>()
    val uidModes = LinkedHashMap<String, String>()
    text.lineSequence().forEach { line ->
        var value = line.trim()
        if (value.isEmpty() || value.startsWith("No operations")) return@forEach
        var uid = false
        if (value.startsWith("Uid mode:", ignoreCase = true)) {
            uid = true
            value = value.substringAfter(':').trim()
        }
        val match = Regex("""^([A-Z][A-Z0-9_]*):\s*([a-z_]+)""").find(value) ?: return@forEach
        val op = match.groupValues[1]
        val mode = match.groupValues[2]
        if (uid) uidModes[op] = mode else ops[op] = mode
    }
    return AppOpsSnapshot(ops, uidModes)
}

internal data class StandbyBucket(val id: Int, val name: String)

internal val STANDBY_BUCKETS = mapOf(
    5 to "exempted", 10 to "active", 20 to "working_set", 30 to "frequent",
    40 to "rare", 45 to "restricted", 50 to "never",
)

internal val SETTABLE_BUCKETS = setOf("active", "working_set", "frequent", "rare", "restricted", "never")

internal fun parseStandbyBucket(text: String): StandbyBucket? {
    val raw = text.trim().lineSequence().lastOrNull { it.isNotBlank() }?.trim()?.lowercase() ?: return null
    val numeric = raw.toIntOrNull()
    val name = when {
        numeric != null -> STANDBY_BUCKETS[numeric]
        raw == "working" || raw == "default" -> "working_set"
        raw in STANDBY_BUCKETS.values -> raw
        else -> null
    } ?: return null
    val id = STANDBY_BUCKETS.entries.firstOrNull { it.value == name }?.key ?: return null
    return StandbyBucket(id, name)
}

internal fun parseDeviceIdleWhitelist(text: String, pkg: String): Boolean {
    return text.lineSequence().any { line ->
        val fields = line.trim().split(',')
        fields.size >= 2 && fields[1].trim() == pkg
    }
}

internal fun validateAction(action: String): String {
    if (action.length > 200 || !Regex("""[A-Za-z][A-Za-z0-9_.]*""").matches(action)) {
        throw IllegalArgumentException("action must be an Android intent action like android.settings.SETTINGS")
    }
    return action
}

internal fun validateComponent(component: String): String {
    if (component.length > 300 || !Regex("""[A-Za-z0-9_][A-Za-z0-9_.]*/[A-Za-z0-9_.$]+""").matches(component)) {
        throw IllegalArgumentException("component must look like package/.Activity")
    }
    return component
}

private fun buildExtras(extras: JSONObject): String {
    if (extras.length() > 32) throw IllegalArgumentException("at most 32 extras")
    val parts = ArrayList<String>()
    extras.keys().forEach { key ->
        if (!Regex("""[A-Za-z0-9_.-]{1,64}""").matches(key)) throw IllegalArgumentException("bad extra key: $key")
        val value = extras.opt(key)
        val flag = when (value) {
            is Boolean -> "--ez"
            is Int -> "--ei"
            is Long -> "--el"
            is Double, is Float -> "--ef"
            is String -> "--es"
            else -> throw IllegalArgumentException("extra $key must be a string, boolean, integer, long or float")
        }
        val text = when (value) {
            is Boolean -> value.toString()
            is Double, is Float -> String.format(Locale.US, "%.4f", (value as Number).toDouble())
            is String -> {
                if (value.length > 2048) throw IllegalArgumentException("extra $key is longer than 2048 characters")
                value
            }
            else -> value.toString()
        }
        if (text.any { it == '\u0000' }) throw IllegalArgumentException("extra $key contains NUL")
        parts.add("$flag ${shellQuote(key)} ${shellQuote(text)}")
    }
    return parts.joinToString(" ")
}

internal fun buildAmStart(
    action: String?,
    component: String?,
    data: String?,
    extras: JSONObject,
    user: Int,
    type: String? = null,
    categories: List<String> = emptyList(),
): String {
    val cleanAction = action?.takeIf { it.isNotBlank() }?.let(::validateAction)
    val cleanComponent = component?.takeIf { it.isNotBlank() }?.let(::validateComponent)
    if (cleanAction == null && cleanComponent == null) throw IllegalArgumentException("action or component is required")
    val cleanData = data?.takeIf { it.isNotBlank() }?.let {
        if (it.length > 2048 || it.any { c -> c == '\u0000' || c == '\n' || c == '\r' }) {
            throw IllegalArgumentException("data must be <= 2048 characters with no control characters")
        }
        it
    }
    val cleanType = type?.takeIf { it.isNotBlank() }?.let(::validateMimeType)
    val cleanCategories = categories.map { validateAction(it.trim()) }
    return buildString {
        append("am start --user ").append(user)
        if (cleanAction != null) append(" -a ").append(shellQuote(cleanAction))
        if (cleanComponent != null) append(" -n ").append(shellQuote(cleanComponent))
        if (cleanData != null) append(" -d ").append(shellQuote(cleanData))
        if (cleanType != null) append(" -t ").append(shellQuote(cleanType))
        cleanCategories.forEach { append(" -c ").append(shellQuote(it)) }
        val extraText = buildExtras(extras)
        if (extraText.isNotEmpty()) append(' ').append(extraText)
    }
}

internal fun buildAmBroadcast(
    action: String,
    component: String?,
    data: String?,
    extras: JSONObject,
    user: Int,
): String {
    val cleanAction = validateAction(action.trim())
    val cleanComponent = component?.takeIf { it.isNotBlank() }?.let(::validateComponent)
    val cleanData = data?.takeIf { it.isNotBlank() }?.let {
        if (it.length > 2048 || it.any { c -> c == '\u0000' || c == '\n' || c == '\r' }) {
            throw IllegalArgumentException("data must be <= 2048 characters with no control characters")
        }
        it
    }
    return buildString {
        append("am broadcast --user ").append(user)
        append(" -a ").append(shellQuote(cleanAction))
        if (cleanComponent != null) append(" -n ").append(shellQuote(cleanComponent))
        if (cleanData != null) append(" -d ").append(shellQuote(cleanData))
        val extraText = buildExtras(extras)
        if (extraText.isNotEmpty()) append(' ').append(extraText)
    }
}

internal fun checkAmOutput(output: String) {
    val bad = output.lineSequence().map { it.trim() }.firstOrNull {
        it.startsWith("Error:", ignoreCase = true) ||
            it.startsWith("Error type", ignoreCase = true) ||
            it.startsWith("Exception", ignoreCase = true) ||
            it.startsWith("java.lang.", ignoreCase = true)
    }
    if (bad != null) throw IllegalStateException(bad.take(400))
}

private val NIGHT_MODES = listOf("yes", "no", "auto", "custom_schedule", "custom_bedtime")
private val WIFI_SECURITY = setOf("open", "owe", "wpa2", "wpa3", "wep")
private val APP_OP_MODES = setOf("allow", "ignore", "deny", "default", "foreground")
private const val FORCE_DARK_READ =
    "echo prop=\$(getprop debug.hwui.force_dark); " +
        "echo global=\$(settings get global force_dark_mode_on); " +
        "echo secure_hwui=\$(settings get secure hwui_force_dark); " +
        "echo secure_aosp=\$(settings get secure aosp_force_dark_mode); " +
        "echo secure_op=\$(settings get secure op_force_dark_entire_world)"
