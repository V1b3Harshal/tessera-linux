// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.container.Privilege
import com.daryan.tessera.core.shellQuote
import org.json.JSONArray
import org.json.JSONObject

/**
 * The phone-level tools that adapt to what the device answers instead of assuming an OEM or an
 * Android version: [DeviceProfileStore] says which services and identities exist, `device.profile`
 * shows that map, and `device.cmd` reaches the discovered `cmd` services through argv, never a
 * shell string.
 */
internal fun registerDeviceTools(bridge: AgentBridge) {
    val context = bridge.context
    val add = ToolRegistrar(bridge)

    add(
        "device.profile",
        "device",
        "What this phone offers",
        "One bounded probe of the phone this app is installed on: Android build, which privileged identity answers (su, Shizuku root or Shizuku adb shell), the `cmd` services and package features it exposes, the permissions the adb shell identity holds, the default dialer, SMS, clock and settings handlers, and every tool this phone cannot run with the reason and fix. Cached by build and privilege state; pass refresh=true to probe again after installing or changing something.",
        objectSchema(
            JSONObject().put("refresh", booleanProperty("Probe again instead of using the cached profile.", false)),
        ),
        readOnly = true,
    ) { args, _ ->
        val profile = bridge.profile.refresh(args.optBoolean("refresh", false))
        bridge.profile.report(profile)
    }

    add(
        "device.cmd",
        "device",
        "Run an Android cmd service command",
        "Runs `cmd <service> <args...>` as root (su) or the Shizuku identity, with every argument passed as its own argv entry rather than interpolated into a shell string. The service must be listed in device.profile services (collected from `cmd -l` on this phone). Use it for cmd services the other tools do not cover; discover verbs by calling a service with no args. This can change phone state, so it asks before running unless you allowed it.",
        objectSchema(
            JSONObject()
                .put("service", stringProperty("A cmd service listed in device.profile services, e.g. wifi, notification, statusbar."))
                .put("args", arrayProperty("Arguments passed to the service as separate argv entries.", "string"))
                .put("timeoutMs", integerProperty("Give up after this long (default 20000).", 20_000)),
            required = listOf("service"),
        ),
        requires = ToolRequirement(privilege = true),
    ) { args, _ ->
        val service = args.requireString("service").trim()
        require(service.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "service must be a cmd service name" }
        val argv = args.optJSONArray("args")?.let { array ->
            require(array.length() <= 48) { "at most 48 arguments" }
            (0 until array.length()).map { i ->
                val value = array.optString(i)
                require(value.length <= 512) { "each argument is limited to 512 characters" }
                require(!value.contains('\u0000')) { "arguments cannot contain NUL" }
                value
            }
        } ?: emptyList()
        val timeout = args.optLong("timeoutMs", 20_000).coerceIn(1_000, 120_000)
        val profile = bridge.profile.ensureFresh()
        if (service !in profile.services) {
            throw IllegalArgumentException(
                "cmd $service is not on this phone (cmd -l lists ${profile.services.size} services; see device.profile)",
            )
        }
        val script = (listOf("cmd", shellQuote(service)) + argv.map(::shellQuote)).joinToString(" ")
        val result = Privilege.execResult(context, bridge.su, script, timeout)
        val exec = when (result) {
            is Privilege.ExecResult.Exit -> result
            else -> throw IllegalStateException(
                Privilege.failureMessage(result, timeout) ?: "cmd $service failed",
            )
        }
        val privilege = Privilege.status(context, bridge.su)
        JSONObject()
            .put("service", service)
            .put("argv", JSONArray(argv))
            .put("code", exec.code)
            .put("stdout", exec.out.take(100_000))
            .put("stderr", exec.err.take(20_000))
            .put(
                "identity",
                when {
                    bridge.su != null -> "su"
                    privilege.shizuku == Privilege.ShizukuState.Root -> "shizuku:root"
                    else -> "shizuku:shell"
                },
            )
    }
}
