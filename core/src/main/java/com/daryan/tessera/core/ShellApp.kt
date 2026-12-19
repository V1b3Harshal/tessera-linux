// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * The phone-side shell: aShellYou, a real ADB/root shell app with OTG, wireless debugging,
 * fastboot and logcat, instead of a half-built remote-device page in Tessera. Tessera keeps
 * `shell.device` for commands an agent runs by itself; aShellYou is for a shell the user drives,
 * and for the other devices Tessera does not drive.
 *
 * Its screens and action names come from the generated catalogue, so a deeplink added upstream is
 * exposed after `scripts/companions/sync.py` runs without touching this class.
 */
object ShellApp {
    const val PACKAGE = "in.hridayan.ashell"
    const val MAIN = "in.hridayan.ashell.activities.MainActivity"
    const val STORE = "https://github.com/DP-Hridayan/aShellYou/releases/latest"

    /** aShellYou's own shortcut actions; each opens straight to that screen. */
    const val ACTION_LOGCAT = "in.hridayan.ashell.ACTION_OPEN_LOGCAT"
    const val ACTION_PORTS = "in.hridayan.ashell.ACTION_OPEN_PORTS"
    const val ACTION_AI = "in.hridayan.ashell.ACTION_OPEN_AI_AGENT"

    private val catalog: CompanionApp? get() = CompanionCatalog.shellApp

    fun installed(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName(), 0)
    }.isSuccess

    fun version(context: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(packageName(), 0).versionName
    }.getOrNull()

    fun packageName(): String = catalog?.packageName?.takeIf { it.isNotBlank() } ?: PACKAGE

    fun activityName(): String = catalog?.activity?.takeIf { it.isNotBlank() } ?: MAIN

    fun store(): String = catalog?.store?.takeIf { it.isNotBlank() } ?: STORE

    /** The screens the catalogue knows about: id to (label, action or null for the main shell). */
    fun screens(): List<Pair<String, String>> {
        val fromCatalog = catalog?.screens.orEmpty().filter { it.id.isNotBlank() }
        if (fromCatalog.isNotEmpty()) return fromCatalog.map { it.id to it.label }
        return listOf(
            "shell" to "Local shell",
            "logcat" to "Logcat",
            "ports" to "Port forwarding",
            "ai" to "AI chat",
        )
    }

    /**
     * Opens aShellYou's local shell. [command] is put in its command field, not run: the user
     * still presses run, and the app has to be started fresh for the text to land.
     */
    fun open(context: Context, command: String? = null): Boolean {
        if (!installed(context)) return false
        val intent = if (command.isNullOrBlank()) {
            Intent(Intent.ACTION_MAIN).setClassName(packageName(), activityName())
        } else {
            Intent(Intent.ACTION_SEND)
                .setPackage(packageName())
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, command)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens one of aShellYou's screens, resolved from the generated catalogue. */
    fun openScreen(context: Context, screen: String): Boolean {
        if (!installed(context)) return false
        val entry = catalog?.screens?.firstOrNull { it.id.equals(screen, ignoreCase = true) }
        val action = entry?.action ?: when (screen) {
            "logcat" -> ACTION_LOGCAT
            "ports" -> ACTION_PORTS
            "ai" -> ACTION_AI
            else -> null
        }
        if (action == null) return open(context)
        val intent = Intent(action)
            .setClassName(packageName(), activityName())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens a catalogued custom link (for example aShellYou's connect/invite link). */
    fun openLink(context: Context, link: String): Boolean {
        if (!installed(context)) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link))
            .setPackage(packageName())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens aShellYou's release page: Play when it answers, GitHub releases otherwise. */
    fun install(context: Context): Boolean {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${packageName()}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(market) }.isSuccess) return true
        return WebLinks.open(context, store())
    }
}
