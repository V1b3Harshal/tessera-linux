// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import android.os.Build
import com.daryan.tessera.container.Privilege
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Probes the phone for [DeviceProfile] and keeps the latest answer. The probe runs through
 * [Privilege] when a backend exists and records only what the phone answered: build identity,
 * the privileged identity, `cmd -l`, `pm list features`, the shell package's granted
 * permissions, a package-set hash, the default handlers for dialer, SMS, clock and settings,
 * and a live create/release probe for virtual-display support. A probe without a privileged
 * backend still succeeds, with those lists empty — the profile then says plainly which tools
 * are unavailable and why.
 *
 * The cache key is build fingerprint + SDK + su path + Shizuku state, so a Shizuku start, stop or
 * permission grant invalidates the cache on the next check without polling the phone.
 */
class DeviceProfileStore(private val bridge: AgentBridge) {
    private val file get() = File(bridge.dir, PROFILE_FILE)
    private val lock = Mutex()

    @Volatile
    private var current: DeviceProfile? = null

    @Volatile
    private var loaded = false

    /** The last profile this process loaded or probed, or null before the first probe. */
    fun snapshot(): DeviceProfile? {
        if (!loaded) {
            synchronized(this) {
                if (!loaded) {
                    current = load()
                    loaded = true
                }
            }
        }
        return current
    }

    /** Tools whose stated requirements this phone does not meet, keyed by tool name. */
    fun unavailable(tools: List<AgentTool>): Map<String, Unmet> {
        val profile = snapshot() ?: return emptyMap()
        val out = LinkedHashMap<String, Unmet>()
        tools.forEach { tool ->
            requirementProblem(profile, tool.requires)?.let { out[tool.name] = it }
        }
        return out
    }

    /**
     * Checks one requirement against a profile that is fresh for the current privilege state.
     * Tools with no requirements skip the check entirely; they cannot be gated by the profile.
     */
    suspend fun checkRequirement(requirement: ToolRequirement): Unmet? {
        if (requirement.isNone) return null
        val profile = ensureFresh()
        return requirementProblem(profile, requirement)
    }

    /** Re-probes only when the build or privilege state changed since the cached profile. */
    suspend fun ensureFresh(): DeviceProfile = lock.withLock {
        val su = bridge.su
        val status = withContext(Dispatchers.IO) { Privilege.status(bridge.context, su) }
        val key = profileCacheKey(Build.FINGERPRINT, Build.VERSION.SDK_INT, su, status.shizuku.name.lowercase())
        snapshot()?.takeIf { it.cacheKey == key }?.let { return it }
        probeLocked(su, status, key)
    }

    /** Probes now when [force] is set, otherwise the same freshness check as [ensureFresh]. */
    suspend fun refresh(force: Boolean = false): DeviceProfile = lock.withLock {
        val su = bridge.su
        val status = withContext(Dispatchers.IO) { Privilege.status(bridge.context, su) }
        val key = profileCacheKey(Build.FINGERPRINT, Build.VERSION.SDK_INT, su, status.shizuku.name.lowercase())
        if (!force) snapshot()?.takeIf { it.cacheKey == key }?.let { return it }
        probeLocked(su, status, key)
    }

    /** The profile as `device.profile` and `tessera://profile` show it, with unmet tools. */
    fun report(profile: DeviceProfile): JSONObject =
        profile.toJson().put("unavailable", unavailableJson(unavailable(bridge.registry.all())))

    private suspend fun probeLocked(
        su: String?,
        status: Privilege.Status,
        key: String,
    ): DeviceProfile {
        val backend = status.backend
        val context: Context = bridge.context
        val services = if (backend != null) {
            commandText(context, su, "cmd -l", 20_000)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && it.length <= 80 && !it.contains(' ') }
                .distinct()
                .take(MAX_ITEMS)
                .toList()
        } else {
            emptyList()
        }
        val features = if (backend != null) {
            commandText(context, su, "pm list features", 20_000)
                .lineSequence()
                .map { it.trim().removePrefix("feature:").trim() }
                .filter { it.isNotEmpty() && it.length <= 160 }
                .distinct()
                .take(MAX_ITEMS)
                .toList()
        } else {
            emptyList()
        }
        val shellPermissions = if (backend != null) {
            parseShellPermissions(
                commandText(context, su, "dumpsys package com.android.shell | grep granted=true || true", 20_000),
            )
        } else {
            emptyList()
        }
        val packages = if (backend != null) {
            commandText(context, su, "pm list packages", 20_000)
                .lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .sorted()
                .toList()
        } else {
            emptyList()
        }
        val handlers = if (backend != null) {
            DEFAULT_HANDLERS.mapValues { (_, spec) ->
                resolveHandler(context, su, spec)
            }.filterValues { it != null }.mapValues { it.value!! }
        } else {
            emptyMap()
        }
        // Live check, not a vendor list: the privileged service creates and releases a tiny
        // virtual display so `device.vdisplay` is listed only where the platform allows it.
        val vdisplay = if (backend != null) {
            Privilege.vdisplayProbe(context)
        } else {
            Privilege.BinderOutcome(null, "no privileged backend")
        }

        val profile = DeviceProfile(
            generatedAt = System.currentTimeMillis(),
            cacheKey = key,
            sdk = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            fingerprint = Build.FINGERPRINT.orEmpty(),
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            su = su,
            shizuku = status.shizuku.name.lowercase(),
            backend = backend,
            services = services,
            features = features,
            shellPermissions = shellPermissions,
            packagesHash = sha256Short(packages.joinToString("\n")),
            packageCount = packages.size,
            defaultHandlers = handlers,
            virtualDisplay = vdisplay.value == true,
            virtualDisplayError = if (vdisplay.value == true) null else vdisplay.error,
        )
        current = profile
        save(profile)
        return profile
    }

    private suspend fun resolveHandler(context: Context, su: String?, spec: String): String? {
        val out = commandText(context, su, "cmd package resolve-activity --brief -a $spec 2>/dev/null", 15_000)
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains('/') && !it.startsWith("priority=") && !it.contains(' ') }
            ?.takeIf { it.length <= 240 }
    }

    private fun load(): DeviceProfile? = runCatching {
        file.takeIf { it.isFile }?.readText()?.let(DeviceProfile::parse)
    }.getOrNull()

    private fun save(profile: DeviceProfile) {
        runCatching {
            bridge.dir.mkdirs()
            val text = profile.toJson().toString(2)
            val tmp = File(bridge.dir, "$PROFILE_FILE.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    private suspend fun commandText(context: Context, su: String?, script: String, timeoutMs: Long): String =
        when (val result = Privilege.execResult(context, su, script, timeoutMs)) {
            is Privilege.ExecResult.Exit -> result.out
            else -> ""
        }

    private fun parseShellPermissions(text: String): List<String> {
        val pattern = Regex("""(android\.permission\.[A-Za-z0-9_]+): granted=true""")
        return pattern.findAll(text).map { it.groupValues[1] }.distinct().sorted().take(MAX_ITEMS).toList()
    }

    private fun sha256Short(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }

    companion object {
        const val PROFILE_FILE = "device-profile.json"
        private const val MAX_ITEMS = 1_500

        /** Actions whose default handler differs per phone and skin; values are shell arguments. */
        private val DEFAULT_HANDLERS = linkedMapOf(
            "dial" to "android.intent.action.DIAL",
            "sms" to "android.intent.action.SENDTO -d 'sms:'",
            "alarm" to "android.intent.action.SET_ALARM",
            "settings" to "android.settings.SETTINGS",
        )
    }
}
