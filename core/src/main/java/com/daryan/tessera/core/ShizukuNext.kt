// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Shizuku-Next's exported automation surface: start and stop broadcasts, the watchdog broadcasts
 * and the three platform switches (`development_settings_enabled`, `adb_enabled`,
 * `adb_wifi_enabled`). Everything else in its Labs tab is reachable through its own UI; the
 * catalogue tells an agent what exists and where it lives.
 *
 * Start and stop carry the app's auth token when one is supplied. The token is shown on
 * Shizuku-Next's Intents screen (Settings → Intents); it is app-private and cannot be read from
 * here. With the token requirement switched off in Shizuku-Next the extra is unnecessary.
 */
object ShizukuNext {
    const val PACKAGE = "moe.shizuku.privileged.api"
    private const val MAIN_ACTIVITY = "moe.shizuku.manager.MainActivity"
    const val STORE = "https://github.com/rushiranpise/Shizuku-Next/releases/latest"

    private val catalog: CompanionApp? get() = CompanionCatalog.shizukuNext

    fun installed(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName(), 0)
    }.isSuccess

    fun version(context: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(packageName(), 0).versionName
    }.getOrNull()

    fun packageName(): String = catalog?.packageName?.takeIf { it.isNotBlank() } ?: PACKAGE

    fun action(key: String, fallbackSuffix: String): String =
        catalog?.actions?.get(key)?.takeIf { it.isNotBlank() }
            ?: "${packageName()}.$fallbackSuffix"

    fun launchScreens(): List<CompanionLaunchScreen> =
        (catalog?.launchScreens ?: emptyList()).map {
            CompanionLaunchScreen(it.id, it.label, it.kind, it.extra)
        }

    /** Sends `${package}.START`; true when the broadcast left the app. */
    fun start(context: Context, authToken: String? = null): Boolean =
        sendAutomation(context, "start", "START", authToken)

    /** Sends `${package}.STOP`; true when the broadcast left the app. */
    fun stop(context: Context, authToken: String? = null): Boolean =
        sendAutomation(context, "stop", "STOP", authToken)

    /**
     * Sends one of the watchdog broadcasts (`on`, `off`, `toggle`). The auth token is optional
     * here for symmetry with start/stop; Shizuku-Next authenticates these receivers too when its
     * token requirement is on.
     */
    fun watchdog(context: Context, on: String, authToken: String? = null): Boolean {
        val (key, fallback) = when (on.lowercase()) {
            "on" -> "watchdogOn" to "WATCHDOG_ON"
            "off" -> "watchdogOff" to "WATCHDOG_OFF"
            "toggle" -> "watchdogToggle" to "WATCHDOG_TOGGLE"
            else -> throw IllegalArgumentException("watchdog action must be on, off or toggle")
        }
        return sendAutomation(context, key, fallback, authToken)
    }

    /**
     * Reads the watchdog state with an ordered broadcast; null when Shizuku-Next is missing,
     * does not answer in time, or answers something other than 1/0.
     */
    suspend fun watchdogStatus(context: Context, timeoutMs: Long = 3_000): Boolean? {
        if (!installed(context)) return null
        val action = action("watchdogStatus", "WATCHDOG_STATUS")
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        val value = when (resultData) {
                            "1" -> true
                            "0" -> false
                            else -> null
                        }
                        if (cont.isActive) cont.resume(value)
                    }
                }
                val intent = Intent(action).setPackage(packageName())
                val sent = runCatching {
                    context.sendOrderedBroadcast(intent, null, receiver, null, Activity.RESULT_OK, null, null)
                }.isSuccess
                if (!sent && cont.isActive) cont.resume(null)
            }
        }
    }

    /**
     * Opens Shizuku-Next at a catalogue launch screen: `home`, `shell`, `pairing`, or any extra
     * added upstream to AppConstants and read by MainActivity. Extra screens are sent as boolean
     * extras.
     */
    fun open(context: Context, screen: String = "home"): Boolean {
        if (!installed(context)) return false
        val entry = launchScreens().firstOrNull { it.id.equals(screen, ignoreCase = true) }
        val intent = Intent(Intent.ACTION_MAIN).setClassName(packageName(), mainActivity())
        if (entry?.kind == "extra" && !entry.extra.isNullOrBlank()) {
            intent.putExtra(entry.extra, true)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens the app's release page: Play when it answers, GitHub releases otherwise. */
    fun install(context: Context): Boolean {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${packageName()}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(market) }.isSuccess) return true
        return WebLinks.open(context, store())
    }

    fun store(): String = catalog?.store?.takeIf { it.isNotBlank() } ?: STORE

    /** The `am broadcast` line from Shizuku-Next's Intents screen, for a human to copy. */
    fun broadcastCommand(key: String, fallbackSuffix: String, authToken: String? = null): String =
        buildString {
            append("adb shell am broadcast -a ").append(action(key, fallbackSuffix))
            append(" -p ").append(packageName())
            if (!authToken.isNullOrBlank()) {
                append(" --es auth ").append(authToken)
            }
        }

    private fun mainActivity(): String = catalog?.namespace?.takeIf { it.isNotBlank() }
        ?.let { "$it.MainActivity" } ?: MAIN_ACTIVITY

    private fun sendAutomation(
        context: Context,
        key: String,
        fallbackSuffix: String,
        authToken: String?,
    ): Boolean {
        if (!installed(context)) return false
        val intent = Intent(action(key, fallbackSuffix)).setPackage(packageName())
        if (!authToken.isNullOrBlank()) intent.putExtra("auth", authToken)
        return runCatching { context.sendBroadcast(intent) }.isSuccess
    }
}

/** A launch screen resolved from the catalogue. */
data class CompanionLaunchScreen(
    val id: String,
    val label: String,
    val kind: String = "activity",
    val extra: String? = null,
)
