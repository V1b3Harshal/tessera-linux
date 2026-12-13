// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import androidx.compose.ui.graphics.vector.ImageVector
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.PrivilegedExecutor
import com.daryan.tessera.ui.LauncherIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.daryan.tessera.core.Permissions
import com.daryan.tessera.core.shellQuote

/**
 * The shell behind the Labs tab.
 *
 * Every feature here is one the phone only lets the shell or root do, so [Privilege] (su first,
 * Shizuku second) is the whole backend. The commands are the platform's own: `settings`, `wm`,
 * `cmd`, `pm`, `am`. Nothing is remembered unless the platform has nowhere to keep it, and then
 * it is kept in [prefs] under a name that says so.
 */
object Lab {
    private const val PREFS = "labs"

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** A string as one shell word; the one implementation lives beside every other root script. */
    fun quote(value: String): String = com.daryan.tessera.core.shellQuote(value)

    suspend fun execResult(
        context: Context,
        su: String?,
        script: String,
        timeoutMs: Long = 60_000,
        executor: PrivilegedExecutor = Privilege,
    ): Privilege.ExecResult = executor.execResult(context, su, script, timeoutMs)

    fun failureMessage(result: Privilege.ExecResult, timeoutMs: Long): String? = when (result) {
        is Privilege.ExecResult.Exit -> result.failureText
        is Privilege.ExecResult.StartFailed -> "Privileged command failed to start: ${result.message}"
        Privilege.ExecResult.TimedOut -> "Privileged command timed out after $timeoutMs ms"
        Privilege.ExecResult.NoBackend ->
            "No root or Shizuku access. Enable su, or start Shizuku and allow Tessera in Setup."
    }

    /** Compatibility for Labs screens that only need an exit or no result. */
    suspend fun exec(
        context: Context,
        su: String?,
        script: String,
        timeoutMs: Long = 60_000,
        executor: PrivilegedExecutor = Privilege,
    ): Privilege.Exec? = when (val result = executor.execResult(context, su, script, timeoutMs)) {
        is Privilege.ExecResult.Exit -> Privilege.Exec(result.code, result.out, result.err)
        Privilege.ExecResult.TimedOut -> Privilege.Exec(124, "", result.failureText.orEmpty())
        // Screens like Activities treat non-null as "it ran", so a start failure stays null.
        is Privilege.ExecResult.StartFailed, Privilege.ExecResult.NoBackend -> null
    }

    /** Standard output when the command succeeded and said something, else null. */
    suspend fun out(context: Context, su: String?, script: String): String? =
        execResult(context, su, script).let { result ->
            if (result.ok) result.out.trim().takeIf { it.isNotEmpty() } else null
        }

    suspend fun lines(context: Context, su: String?, script: String): List<String> =
        out(context, su, script)?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toList()
            ?: emptyList()

    /** A whole settings value, or null when the setting has never been written. */
    suspend fun setting(context: Context, su: String?, namespace: String, key: String): String? =
        out(context, su, "settings get ${quote(namespace)} ${quote(key)}")

    suspend fun putSetting(context: Context, su: String?, namespace: String, key: String, value: String): Boolean =
        exec(context, su, "settings put ${quote(namespace)} ${quote(key)} ${quote(value)}")?.code == 0

    /** The packages the launcher should list, with the labels Android shows for them. */
    suspend fun apps(context: Context, su: String?, includeSystem: Boolean = false): List<LabApp> {
        val names = lines(context, su, "pm list packages" + if (includeSystem) "" else " -3")
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return appsOf(context, names)
    }

    /** [names] with their labels, sorted by what a person reads. */
    suspend fun appsOf(context: Context, names: Collection<String>): List<LabApp> {
        val pm = context.packageManager
        return withContext(Dispatchers.IO) {
            names.distinct().map { name ->
                LabApp(name, runCatching { pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString() }.getOrDefault(name))
            }.sortedBy { it.label.lowercase() }
        }
    }

    // ---- hiding: the settings an app reads to decide what to show ------------------

    /**
     * One settings value, the value that hides it, and the value that shows it again.
     *
     * A signal is hidden only while an app on its list is in front, which is why the list and the
     * watch exist: the settings provider answers every caller the same, so hiding is the device's
     * for as long as the app that objects is open and no longer.
     */
    data class Signal(
        val id: String,
        val title: String,
        val summary: String,
        val keys: List<Key>,
        /** The tunnel: not a setting anywhere, so it is hidden by stopping its client. */
        val tunnel: Boolean = false,
    ) {
        data class Key(
            val namespace: String,
            val name: String,
            val hidden: String,
            /** Written back when the original was never recorded; null deletes the key. */
            val visible: String? = null,
        ) {
            val id: String get() = "$namespace/$name"
        }
    }

    val signals = listOf(
        Signal(
            "developer_options",
            "Developer options",
            "Apps that check the switch see them off, and hide their own debug screens",
            listOf(Signal.Key("global", "development_settings_enabled", "0", "1")),
        ),
        Signal(
            "usb_debugging",
            "USB debugging",
            "The adb switch reads off while this is on",
            listOf(Signal.Key("global", "adb_enabled", "0", "1")),
        ),
        Signal(
            "wireless_debugging",
            "Wireless debugging",
            "Wireless adb reads off while this is on",
            listOf(Signal.Key("global", "adb_wifi_enabled", "0", "1")),
        ),
        Signal(
            "accessibility",
            "Accessibility",
            "The service list is emptied and the master switch turned off",
            listOf(
                Signal.Key("secure", "enabled_accessibility_services", ""),
                Signal.Key("secure", "accessibility_enabled", "0", "1"),
            ),
        ),
        Signal(
            "private_dns",
            "Private DNS",
            "Private DNS reads off, hostname and all",
            listOf(
                Signal.Key("global", "private_dns_mode", "off"),
                Signal.Key("global", "private_dns_specifier", ""),
            ),
        ),
        Signal(
            "vpn",
            "VPN",
            "The tunnel is taken down while one of these apps is in front",
            emptyList(),
            tunnel = true,
        ),
    )

    private const val PREF_HIDING_ENABLED = "hiding_enabled"
    private const val PREF_HIDING_PAUSED = "hiding_paused"
    private const val PREF_HIDING_DISABLED = "hiding_disabled"
    private const val PREF_VPN_CLIENT = "hiding_vpn_client"
    private const val PREF_VPN_CHOSEN = "hiding_vpn_chosen"
    private const val PREF_AUTOSTART_GATE = "autostart_gate"
    private const val PREF_AUTOSTART_KEPT = "autostart_kept"
    private const val FIELD = "\u001f"

    private fun appsPref(signal: Signal) = "hiding_apps_${signal.id}"
    private fun originalsPref(signal: Signal) = "hiding_originals_${signal.id}"

    fun isHidingEnabled(context: Context): Boolean =
        prefs(context).getBoolean(PREF_HIDING_ENABLED, true)

    fun setHidingEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(PREF_HIDING_ENABLED, enabled).apply()
    }

    fun isPaused(context: Context): Boolean = prefs(context).getBoolean(PREF_HIDING_PAUSED, false)

    fun setPaused(context: Context, paused: Boolean) {
        prefs(context).edit().putBoolean(PREF_HIDING_PAUSED, paused).apply()
    }

    fun isSignalEnabled(context: Context, signal: Signal): Boolean =
        signal.id !in prefs(context).getStringSet(PREF_HIDING_DISABLED, emptySet()).orEmpty()

    fun setSignalEnabled(context: Context, signal: Signal, enabled: Boolean) {
        val disabled = prefs(context).getStringSet(PREF_HIDING_DISABLED, emptySet()).orEmpty().toMutableSet()
        if (enabled) disabled.remove(signal.id) else disabled.add(signal.id)
        prefs(context).edit().putStringSet(PREF_HIDING_DISABLED, disabled).apply()
    }

    fun appsFor(context: Context, signal: Signal): Set<String> =
        prefs(context).getStringSet(appsPref(signal), emptySet()).orEmpty().toSet()

    /** Puts one app on or off a signal's list. Membership is the rule, not the current hide. */
    fun setOnList(context: Context, signal: Signal, packageName: String, listed: Boolean) {
        val apps = appsFor(context, signal).toMutableSet()
        if (listed) apps.add(packageName) else apps.remove(packageName)
        prefs(context).edit().putStringSet(appsPref(signal), apps).apply()
        // Changing a list is asking for the rule to run, so it also ends a suspension.
        setPaused(context, false)
    }

    /** Whether any list would be applied. A suspension keeps the lists, so the watch stays up. */
    fun hasRules(context: Context): Boolean =
        isHidingEnabled(context) &&
            signals.any { isSignalEnabled(context, it) && appsFor(context, it).isNotEmpty() }

    fun hasWorkToDo(context: Context): Boolean = hasRules(context) && !isPaused(context)

    fun isActive(context: Context): Boolean = hasWorkToDo(context)

    private fun originals(context: Context, signal: Signal): MutableMap<String, String> =
        prefs(context).getStringSet(originalsPref(signal), emptySet()).orEmpty()
            .mapNotNull { entry ->
                val at = entry.indexOf(FIELD)
                if (at < 0) null else entry.substring(0, at) to entry.substring(at + 1)
            }
            .toMap().toMutableMap()

    private fun saveOriginals(context: Context, signal: Signal, values: Map<String, String>) {
        prefs(context).edit()
            .putStringSet(originalsPref(signal), values.map { "${it.key}$FIELD${it.value}" }.toSet())
            .apply()
    }

    private fun hasRecord(context: Context, signal: Signal): Boolean =
        if (signal.tunnel) rememberedVpnClient(context) != null else originals(context, signal).isNotEmpty()

    /** Every setting the signals read, in one shell call. Null means "was never set". */
    private suspend fun readValues(context: Context, su: String?): Map<String, String?> {
        val script = buildString {
            signals.forEach { signal ->
                signal.keys.forEach { key ->
                    append("echo '@").append(key.id).append("'\n")
                    append("settings get ").append(key.namespace).append(' ').append(key.name)
                        .append(" 2>/dev/null\n")
                }
            }
        }
        val output = exec(context, su, script)?.out ?: return emptyMap()
        val values = mutableMapOf<String, String?>()
        var key: String? = null
        output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("@")) {
                key = trimmed.substring(1)
            } else if (key != null) {
                values[key] = if (trimmed == "null") null else trimmed
                key = null
            }
        }
        return values
    }

    private fun hidden(context: Context, signal: Signal, values: Map<String, String?>): Boolean =
        if (signal.tunnel) vpnTakenDown(context) else signal.keys.all { values[it.id] == it.hidden }

    /** Writes the hidden values, remembering what each key held first. */
    private suspend fun hide(
        context: Context,
        su: String?,
        signal: Signal,
        values: Map<String, String?>,
    ): Boolean {
        if (signal.tunnel) return takeVpnDown(context, su)
        val saved = originals(context, signal)
        signal.keys.forEach { key ->
            if (!saved.containsKey(key.id)) {
                val current = values[key.id]
                if (current != null && current != key.hidden) saved[key.id] = current
            }
        }
        saveOriginals(context, signal, saved)
        val script = signal.keys.joinToString("\n") { key ->
            "settings put ${key.namespace} ${key.name} ${quote(key.hidden)}"
        }
        return exec(context, su, script)?.code == 0
    }

    /** Puts a signal back the way it was found; keys it never touched are left alone. */
    private suspend fun restore(
        context: Context,
        su: String?,
        signal: Signal,
        values: Map<String, String?>,
    ): Boolean {
        if (signal.tunnel) return bringVpnBack(context, su)
        val saved = originals(context, signal)
        val commands = signal.keys.mapNotNull { key ->
            val recorded = saved[key.id]
            when {
                recorded != null -> "settings put ${key.namespace} ${key.name} ${quote(recorded)}"
                values[key.id] == key.hidden && key.visible != null ->
                    "settings put ${key.namespace} ${key.name} ${quote(key.visible)}"
                values[key.id] == key.hidden -> "settings delete ${key.namespace} ${key.name}"
                else -> null
            }
        }
        if (commands.isEmpty()) {
            if (saved.isNotEmpty()) saveOriginals(context, signal, emptyMap())
            return true
        }
        val ok = exec(context, su, commands.joinToString("\n"))?.code == 0
        if (ok) saveOriginals(context, signal, emptyMap())
        return ok
    }

    /** One pass of the rule: the app in front decides which lists are hidden. */
    suspend fun reconcile(context: Context, su: String?, foreground: String?): String? {
        val values = readValues(context, su)
        if (values.isEmpty() && signals.none { it.tunnel }) return null
        var hidingFor: String? = null
        var accessibilityHeld = false

        for (signal in signals) {
            if (!signal.tunnel && values.isEmpty()) continue
            val apps = appsFor(context, signal)
            val wanted = isSignalEnabled(context, signal) && apps.isNotEmpty() &&
                foreground != null && foreground in apps && !carriesSession(su, signal)
            val currently = hidden(context, signal, values)

            if (wanted) {
                if (!currently && !hide(context, su, signal, values)) continue
                hidingFor = foreground
                if (signal.id == "accessibility") accessibilityHeld = true
            } else if (currently || hasRecord(context, signal)) {
                restore(context, su, signal, values)
            }
        }

        LabWatch.hidingAccessibility = accessibilityHeld
        return hidingFor
    }

    suspend fun restoreAll(context: Context, su: String?) {
        val values = readValues(context, su)
        signals.forEach { signal ->
            if (!signal.tunnel && values.isEmpty() && !hasRecord(context, signal)) return@forEach
            if (hidden(context, signal, values) || hasRecord(context, signal)) restore(context, su, signal, values)
        }
        LabWatch.hidingAccessibility = false
    }

    // ---- autostart ------------------------------------------------------------------

    /** Whether the autostart list is being applied. On until somebody says otherwise. */
    fun isAutostartGateOn(context: Context): Boolean =
        prefs(context).getBoolean(PREF_AUTOSTART_GATE, true)

    fun setAutostartGate(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(PREF_AUTOSTART_GATE, on).apply()
    }

    /** What was on the list when the gate was last turned off. */
    fun autostartKept(context: Context): Set<String> =
        prefs(context).getStringSet(PREF_AUTOSTART_KEPT, emptySet()).orEmpty().toSet()

    fun setAutostartKept(context: Context, packages: Set<String>) {
        prefs(context).edit().putStringSet(PREF_AUTOSTART_KEPT, packages.toSet()).apply()
    }

    // ---- the tunnel -----------------------------------------------------------------

    /** Whether a VPN is up, asked of the platform rather than the shell. */
    fun vpnUp(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        manager.allNetworks
            .mapNotNull { manager.getNetworkCapabilities(it) }
            .any { it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }
    }.getOrDefault(false)

    /** The apps that could be holding a tunnel: every app that declares a VpnService. */
    fun vpnCandidates(context: Context): List<String> = runCatching {
        context.packageManager.queryIntentServices(Intent("android.net.VpnService"), 0)
            .map { it.serviceInfo.packageName }
            .distinct()
    }.getOrDefault(emptyList())

    fun chosenVpnClient(context: Context): String? =
        prefs(context).getString(PREF_VPN_CHOSEN, null)

    /** Set once a choice is made, so a second client cannot be acted on by accident. */
    fun chooseVpnClient(context: Context, packageName: String) {
        prefs(context).edit().putString(PREF_VPN_CHOSEN, packageName).apply()
    }

    private fun rememberedVpnClient(context: Context): String? =
        prefs(context).getString(PREF_VPN_CLIENT, null)

    private fun rememberVpnClient(context: Context, packageName: String) {
        prefs(context).edit().putString(PREF_VPN_CLIENT, packageName).apply()
    }

    private fun forgetVpnClient(context: Context) {
        prefs(context).edit().remove(PREF_VPN_CLIENT).apply()
    }

    /** Hidden means: this app took a tunnel down, and it is still down. */
    private fun vpnTakenDown(context: Context): Boolean =
        rememberedVpnClient(context) != null && !vpnUp(context)

    /**
     * The client to act on: the one chosen, or the only one there is.
     *
     * More than one candidate and no choice made means this refuses rather than guesses, because
     * stopping the wrong client leaves a tunnel down that nothing knows how to bring back.
     */
    private fun vpnClientPackage(context: Context): String? {
        chosenVpnClient(context)?.let { return it }
        val candidates = vpnCandidates(context)
        return if (candidates.size == 1) candidates.first() else null
    }

    /** Takes the tunnel down by stopping the client that owns it. */
    private suspend fun takeVpnDown(context: Context, su: String?): Boolean {
        if (!vpnUp(context)) {
            forgetVpnClient(context)
            return true
        }
        val client = vpnClientPackage(context) ?: return false
        rememberVpnClient(context, client)
        exec(context, su, "am force-stop ${quote(client)}")
        // Asked, not assumed: the tunnel is gone when the platform says there is no VPN network.
        return !vpnUp(context)
    }

    /** Asks the same client for the tunnel back, and only if this app took it away. */
    private suspend fun bringVpnBack(context: Context, su: String?): Boolean {
        val client = rememberedVpnClient(context) ?: return true
        if (vpnUp(context)) {
            forgetVpnClient(context)
            return true
        }
        val command = vpnStartCommand(client)
        exec(context, su, command)
        forgetVpnClient(context)
        return true
    }

    /**
     * The commands that start a known client's tunnel, taken from what VPNOnOff sends. Anything
     * else is relaunched and left to reconnect on its own.
     */
    private fun vpnStartCommand(client: String): String = VPN_START[client]
        ?: "monkey -p $client -c android.intent.category.LAUNCHER 1"

    private val VPN_START = mapOf(
        "com.github.metacubex.clash.meta" to
            "am start -a com.github.metacubex.clash.meta.action.START_CLASH " +
            "-n com.github.metacubex.clash.meta/com.github.kr328.clash.ExternalControlActivity " +
            "--activity-multiple-task --activity-no-history --activity-no-animation " +
            "--activity-exclude-from-recents",
        "com.appshub.bettbox" to
            "am start -a com.appshub.bettbox.action.START " +
            "-n com.appshub.bettbox/com.appshub.bettbox.TempActivity " +
            "--activity-multiple-task --activity-no-history --activity-no-animation " +
            "--activity-exclude-from-recents",
        "com.follow.clash" to
            "am start -a com.follow.clash.action.START -n com.follow.clash/.TempActivity " +
            "--activity-multiple-task --activity-no-history --activity-no-animation " +
            "--activity-exclude-from-recents",
        "com.getsurfboard" to
            "am start -a android.intent.action.VIEW -d surfboard:///start -p com.getsurfboard",
        "com.nebula.clashmi" to
            "cmd deviceidle tempwhitelist -d 10000 com.nebula.clashmi >/dev/null 2>&1; " +
            "am broadcast --user current --receiver-foreground --include-stopped-packages " +
            "-a com.nebula.clashmi.action.CONNECT " +
            "-n com.nebula.clashmi/com.nebula.clashmi.AutomationCommandReceiver",
    )

    /**
     * Whether hiding [signal] would cut the shell Labs is running through.
     *
     * With su the shell is the phone's own and stays; with Shizuku, turning adb off can kill the
     * server that would have to put it back. The list keeps the app; the rule is just not applied.
     */
    fun carriesSession(su: String?, signal: Signal): Boolean =
        su == null && signal.id in setOf("usb_debugging", "wireless_debugging")

    // ---- foreground -----------------------------------------------------------------

    /** Whether the platform will say which app is in front without a shell. */
    fun hasUsageAccess(context: Context): Boolean = runCatching {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun openUsageAccess(context: Context) {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Some ROMs ignore the package URI, so the whole page is the fallback.
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { runCatching { context.startActivity(intent) } }
    }

    private data class Top(val packageName: String, val className: String?, val resumedAt: Long = 0L)

    private var settledUntil = 0L
    private var settledTop: Top? = null
    private var cachedForeground: String? = null

    private fun fold(top: Top?, type: Int, pkg: String?, cls: String?, at: Long): Top? {
        if (pkg == null) return top
        return when (type) {
            UsageEvents.Event.ACTIVITY_RESUMED -> Top(pkg, cls, at)
            UsageEvents.Event.ACTIVITY_PAUSED -> when {
                top == null || top.packageName != pkg -> top
                top.className == null || cls == null -> null
                top.className == cls -> null
                else -> top
            }
            else -> top
        }
    }

    private fun usageForeground(context: Context): String? {
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return cachedForeground
        val now = System.currentTimeMillis()
        val since = if (settledUntil == 0L) now - 10 * 60_000L else settledUntil
        val events = runCatching { manager.queryEvents(since, now) }.getOrNull() ?: return cachedForeground
        val settleBefore = now - 5_000L
        val event = UsageEvents.Event()
        var top = settledTop
        var settled = settledTop
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            top = fold(top, event.eventType, event.packageName, event.className, event.timeStamp)
            if (event.timeStamp < settleBefore) settled = top
        }
        settledUntil = maxOf(since, settleBefore)
        settledTop = settled
        cachedForeground = top?.packageName
        return cachedForeground
    }

    /** The app in front, from usage access when it is granted, else from one dumpsys line. */
    suspend fun foregroundPackage(context: Context, su: String?): String? {
        if (hasUsageAccess(context)) return usageForeground(context)
        val line = out(
            context,
            su,
            "dumpsys activity activities 2>/dev/null | grep -m1 -E 'topResumedActivity|mResumedActivity'",
        ) ?: return null
        return Regex("""\bu\d+\s+([A-Za-z0-9_.]+)/""").find(line)?.groupValues?.get(1)
    }

    // ---- wifi -----------------------------------------------------------------------

    data class SavedNetwork(val ssid: String, val password: String, val security: String = "")

    /**
     * The saved networks and their keys.
     *
     * Root reads the store as a file; an adb-shell Shizuku reaches the same store through the
     * privileged wifi service, which is the call that returns keys instead of the `"*"` a public
     * read leaves behind. The names are the last fallback, still worth showing.
     */
    suspend fun wifi(context: Context, su: String?): Pair<List<SavedNetwork>, String?> = withContext(Dispatchers.IO) {
        val xml = out(
            context,
            su,
            "cat /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml 2>/dev/null || " +
                "cat /data/misc/wifi/WifiConfigStore.xml 2>/dev/null",
        )
        if (xml != null && xml.contains("<Network>")) return@withContext parseWifi(xml) to null

        Privilege.wifiNetworks(context, null)?.let { encoded ->
            if (encoded.isNotEmpty()) return@withContext parseBinderWifi(encoded) to null
        }

        val names = out(context, su, "cmd wifi list-networks 2>/dev/null")
        emptyList<SavedNetwork>() to (names?.let {
            "The keys need root or a running Shizuku. The saved names are:\n\n$it"
        } ?: "This phone wouldn't show the saved networks to the shell.")
    }

    private fun parseBinderWifi(encoded: String): List<SavedNetwork> = encoded.lineSequence()
        .mapNotNull { line ->
            val parts = line.split('\u001f')
            if (parts.size < 2 || parts[0].isEmpty()) null else SavedNetwork(parts[0], parts[1], parts.getOrElse(2) { "" })
        }
        .distinctBy { it.ssid }
        .sortedBy { it.ssid.lowercase() }
        .toList()

    private fun parseWifi(xml: String): List<SavedNetwork> {
        val networks = Regex("<Network>(.*?)</Network>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
        return networks.mapNotNull { match ->
            val block = match.groupValues[1]
            val ssid = Regex("<string name=\"SSID\">(.*?)</string>").find(block)?.groupValues?.get(1)
                ?.let(::xmlText)?.trim('"') ?: return@mapNotNull null
            val key = Regex("<string name=\"PreSharedKey\">(.*?)</string>").find(block)?.groupValues?.get(1)
                ?.let(::xmlText)?.trim('"').orEmpty()
            SavedNetwork(ssid, key)
        }.distinctBy { it.ssid }.sortedBy { it.ssid.lowercase() }.toList()
    }

    private fun xmlText(value: String): String = value
        .replace("&quot;", "\"")
        .replace("&#34;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    // ---- the dot beside a row -------------------------------------------------------

    /** The Labs features that are doing something right now. */
    suspend fun active(context: Context, su: String?): Set<LabFeature> = buildSet {
        if (isAutostartGateOn(context)) {
            val autostart = lines(context, su, "cmd appops query-op RUN_ANY_IN_BACKGROUND deny 2>/dev/null")
                .filter { !it.contains(' ') && !it.startsWith("-") }
            if (autostart.isNotEmpty()) add(LabFeature.AUTOSTART)
        }

        if (isActive(context)) add(LabFeature.HIDING)
        if (AccessibilityKeepAlive.isEnabled(context) && AccessibilityKeepAlive.pinned(context).isNotEmpty()) {
            add(LabFeature.ACCESSIBILITY)
        }
    }
}

/** One installed app, as every Labs list shows it. */
data class LabApp(val packageName: String, val label: String)

/** The rows of the Labs list, in the order the list sorts them. */
enum class LabFeature(val title: String, val summary: String, val icon: ImageVector) {
    APP_OPS("App ops", "Every permission and op the platform keeps, per app", LauncherIcons.Admin),
    AUTOSTART("Autostart", "Stop an app from running in the background", LauncherIcons.Restart),
    HIDING("Hiding", "Hide developer options, debugging, accessibility and private DNS", LauncherIcons.Dark),
    LOG("Log", "The system log, as logcat writes it", LauncherIcons.Bug),
    DEVICE_INFO("Device info", "Battery, CPU, memory and the props the system reports", LauncherIcons.Phone),
    SHELL("Shell", "ADB and root shells, OTG and wireless debugging through aShellYou", LauncherIcons.Terminal),
    ACCESSIBILITY("Accessibility", "The services the system is allowed to run", LauncherIcons.Access),
    ACTIVITIES("Activities", "Open any screen an installed app declares, or send an intent", LauncherIcons.Apps),
    POWER("Power", "Reboot, recovery, bootloader, power off", LauncherIcons.Power),
    WIFI_PASSWORDS("WiFi passwords", "The saved networks and the keys behind the dots", LauncherIcons.Wifi),
    INSTALL("Install", "Install an APK with the flags a terminal would need a cable for", LauncherIcons.Install),
    DEBLOAT("Debloater", "Remove or freeze what the vendor preinstalled, with UAD's ratings", LauncherIcons.Tune),
    PERMISSIONS("Permissions", "Tessera's own grants, and any app's runtime permissions", LauncherIcons.Shield),
}
