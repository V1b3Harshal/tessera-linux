// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * What a tool needs from the phone before it can run. Requirements are declared on the tool,
 * evaluated against the cached [DeviceProfile], and reported with the reason and the fix, so
 * availability follows what this phone actually answers instead of a vendor list.
 */
data class ToolRequirement(
    val minSdk: Int = 0,
    /** Any privileged backend: su or a running, permitted Shizuku. */
    val privilege: Boolean = false,
    /** A running, permitted Shizuku binder (su alone cannot call the hidden platform services). */
    val shizuku: Boolean = false,
    /** Root uid: su or Shizuku running as root. */
    val root: Boolean = false,
    /**
     * The adb shell identity (uid 2000) must hold this runtime permission. Root satisfies it
     * too: a root shell is not limited to the permission set `com.android.shell` was granted.
     */
    val shellPermission: String? = null,
    /** A `cmd` service must be listed by `cmd -l` on this phone. */
    val cmdService: String? = null,
    /**
     * The live probe must have created and released a virtual display inside the privileged
     * service process (`device.profile` reports the answer under `virtualDisplay`).
     */
    val virtualDisplay: Boolean = false,
    /**
     * Satisfied when any listed branch is met, e.g. firewall control that works through
     * either `cmd connectivity` or the Shizuku connectivity binder. All branches are
     * evaluated against the same [DeviceProfile].
     */
    val anyOf: List<ToolRequirement> = emptyList(),
) {
    val isNone: Boolean get() = this == None

    companion object {
        val None = ToolRequirement()
    }
}

/** Why a requirement is unmet on this phone, and what the user can do about it. */
data class Unmet(val requirement: String, val reason: String, val fix: String) {
    fun toJson(): JSONObject = JSONObject()
        .put("requirement", requirement)
        .put("reason", reason)
        .put("fix", fix)
}

/**
 * The phone as it actually answers: build identity, which privileged identity is available,
 * the `cmd` services, package features, the permissions the adb shell identity holds, and the
 * default handler for the actions Tessera routes (dialer, SMS, clock, settings). Probed once per
 * build and privilege state, cached to a file, and refreshed when that key changes.
 */
data class DeviceProfile(
    val generatedAt: Long = 0,
    val cacheKey: String = "",
    val sdk: Int = 0,
    val release: String = "",
    val manufacturer: String = "",
    val model: String = "",
    val device: String = "",
    val fingerprint: String = "",
    val abi: String = "",
    val su: String? = null,
    /** [com.daryan.tessera.container.Privilege.ShizukuState] name, lowercase. */
    val shizuku: String = "absent",
    val backend: String? = null,
    val services: List<String> = emptyList(),
    val features: List<String> = emptyList(),
    val shellPermissions: List<String> = emptyList(),
    val packagesHash: String = "",
    val packageCount: Int = 0,
    val defaultHandlers: Map<String, String> = emptyMap(),
    /** Whether the privileged service could create and release a virtual display. */
    val virtualDisplay: Boolean = false,
    /** Why [virtualDisplay] is false, when the probe ran and failed. */
    val virtualDisplayError: String? = null,
) {
    val privileged: Boolean get() = backend != null
    val root: Boolean get() = su != null || shizuku == "root"

    fun toJson(): JSONObject = JSONObject()
        .put("schema", SCHEMA)
        .put("generatedAt", generatedAt)
        .put("cacheKey", cacheKey)
        .put(
            "android",
            JSONObject()
                .put("sdk", sdk)
                .put("release", release)
                .put("manufacturer", manufacturer)
                .put("model", model)
                .put("device", device)
                .put("fingerprint", fingerprint)
                .put("abi", abi),
        )
        .put(
            "privilege",
            JSONObject()
                .put("su", su ?: JSONObject.NULL)
                .put("shizuku", shizuku)
                .put("backend", backend ?: JSONObject.NULL)
                .put("privileged", privileged)
                .put("root", root),
        )
        .put("services", JSONArray(services))
        .put("features", JSONArray(features))
        .put("shellPermissions", JSONArray(shellPermissions))
        .put("packages", JSONObject().put("count", packageCount).put("hash", packagesHash))
        .put("defaultHandlers", JSONObject().also { out -> defaultHandlers.forEach { (k, v) -> out.put(k, v) } })
        .put(
            "virtualDisplay",
            JSONObject()
                .put("supported", virtualDisplay)
                .put("error", virtualDisplayError ?: JSONObject.NULL),
        )

    companion object {
        const val SCHEMA = 1

        fun parse(text: String): DeviceProfile? = runCatching { parse(JSONObject(text)) }.getOrNull()

        fun parse(json: JSONObject): DeviceProfile {
            val android = json.optJSONObject("android") ?: JSONObject()
            val privilege = json.optJSONObject("privilege") ?: JSONObject()
            val packages = json.optJSONObject("packages") ?: JSONObject()
            val handlers = json.optJSONObject("defaultHandlers") ?: JSONObject()
            val virtualDisplay = json.optJSONObject("virtualDisplay") ?: JSONObject()
            return DeviceProfile(
                generatedAt = json.optLong("generatedAt", 0),
                cacheKey = json.optString("cacheKey"),
                sdk = android.optInt("sdk", 0),
                release = android.optString("release"),
                manufacturer = android.optString("manufacturer"),
                model = android.optString("model"),
                device = android.optString("device"),
                fingerprint = android.optString("fingerprint"),
                abi = android.optString("abi"),
                su = privilege.optString("su").takeIf { it.isNotBlank() && it != "null" },
                shizuku = privilege.optString("shizuku", "absent"),
                backend = privilege.optString("backend").takeIf { it.isNotBlank() && it != "null" },
                services = strings(json.optJSONArray("services")),
                features = strings(json.optJSONArray("features")),
                shellPermissions = strings(json.optJSONArray("shellPermissions")),
                packagesHash = packages.optString("hash"),
                packageCount = packages.optInt("count", 0),
                defaultHandlers = handlers.keys().asSequence().associateWith { handlers.optString(it) },
                virtualDisplay = virtualDisplay.optBoolean("supported", false),
                virtualDisplayError = virtualDisplay.optString("error")
                    .takeIf { it.isNotBlank() && it != "null" },
            )
        }

        private fun strings(array: JSONArray?): List<String> =
            array?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }
                ?: emptyList()
    }
}

/** The cache key a profile is valid under: build identity plus the identity a privileged call gets. */
fun profileCacheKey(fingerprint: String, sdk: Int, su: String?, shizuku: String): String =
    "$fingerprint|$sdk|${su ?: "-"}|$shizuku"

/**
 * Why [requirement] is unmet on a profiled phone, or null when it is satisfied. Pure: the
 * registry gate and the call-time check both read it, and the UI can list it without a device.
 */
fun requirementProblem(profile: DeviceProfile, requirement: ToolRequirement): Unmet? {
    if (requirement.isNone) return null
    if (requirement.minSdk > 0 && profile.sdk < requirement.minSdk) {
        return Unmet(
            "minSdk",
            "needs Android API ${requirement.minSdk}+ (this phone is API ${profile.sdk})",
            "No fix; this feature needs a newer Android",
        )
    }
    if ((requirement.privilege || requirement.root) && !profile.privileged) {
        val reason = when (profile.shizuku) {
            "needspermission" -> "Shizuku is running but Tessera has not been allowed yet"
            "stopped" -> "Shizuku is installed but not running"
            "absent" -> "no root or Shizuku backend is available"
            else -> "no privileged backend is available (${profile.shizuku})"
        }
        return Unmet(
            "privilege",
            reason,
            "Start Shizuku-Next (shizuku.start; shizuku.install opens its release page) and allow Tessera, or root the phone",
        )
    }
    if (requirement.shizuku && profile.shizuku !in setOf("root", "shell")) {
        val (reason, fix) = when (profile.shizuku) {
            "needspermission" -> "Shizuku is running but Tessera has not been allowed yet" to
                "Allow Tessera in Shizuku-Next, then retry"
            "stopped" -> "Shizuku is installed but not running" to
                "Start Shizuku-Next (shizuku.start or its app), then retry"
            "absent" -> "Shizuku is not installed" to
                "Install Shizuku-Next (shizuku.install opens its release page)"
            else -> "Shizuku is not available (${profile.shizuku})" to
                "Start Shizuku-Next and allow Tessera"
        }
        return Unmet("shizuku", reason, fix)
    }
    if (requirement.root && !profile.root) {
        return Unmet(
            "root",
            "Shizuku is running with adb's identity (uid 2000), not root",
            "Start Shizuku as root in Shizuku-Next, or use su",
        )
    }
    val permission = requirement.shellPermission
    if (permission != null && !profile.root && permission !in profile.shellPermissions) {
        return Unmet(
            "shellPermission",
            "the adb shell identity lacks $permission",
            "Grant $permission to the shell identity through Shizuku/root, or use root",
        )
    }
    val service = requirement.cmdService
    if (service != null && service !in profile.services) {
        return Unmet(
            "cmdService",
            "cmd $service is not available on this phone",
            "No fix; this Android build does not expose that cmd service",
        )
    }
    if (requirement.virtualDisplay && !profile.virtualDisplay) {
        val why = profile.virtualDisplayError?.takeIf { it.isNotBlank() }
            ?: "this phone did not create and release a virtual display through the privileged service"
        return Unmet(
            "virtualDisplay",
            why,
            "Keep Shizuku running with permission (root or adb shell) and refresh device.profile; virtual displays need IDisplayManager access from the service process",
        )
    }
    if (requirement.anyOf.isNotEmpty()) {
        val problems = requirement.anyOf.map { requirementProblem(profile, it) }
        if (problems.any { it == null }) return null
        val present = problems.filterNotNull()
        return Unmet(
            "route",
            present.joinToString(" or ") { it.reason },
            present.map { it.fix }.distinct().joinToString("; "),
        )
    }
    return null
}

/** Unmet requirements keyed by tool name, as the manifest and resources show them. */
fun unavailableJson(unmet: Map<String, Unmet>): JSONObject = JSONObject().also { out ->
    unmet.toSortedMap().forEach { (name, problem) -> out.put(name, problem.toJson()) }
}
