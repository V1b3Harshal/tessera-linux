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
 */
object ShellApp {
    const val PACKAGE = "in.hridayan.ashell"
    const val MAIN = "in.hridayan.ashell.activities.MainActivity"
    const val STORE = "https://github.com/DP-Hridayan/aShellYou/releases/latest"

    /** aShellYou's own shortcut actions; each opens straight to that screen. */
    const val ACTION_LOGCAT = "in.hridayan.ashell.ACTION_OPEN_LOGCAT"
    const val ACTION_PORTS = "in.hridayan.ashell.ACTION_OPEN_PORTS"
    const val ACTION_AI = "in.hridayan.ashell.ACTION_OPEN_AI_AGENT"

    fun installed(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(PACKAGE, 0)
    }.isSuccess

    fun version(context: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(PACKAGE, 0).versionName
    }.getOrNull()

    /**
     * Opens aShellYou's local shell. [command] is put in its command field, not run: the user
     * still presses run, and the app has to be started fresh for the text to land.
     */
    fun open(context: Context, command: String? = null): Boolean {
        if (!installed(context)) return false
        val intent = if (command.isNullOrBlank()) {
            Intent(Intent.ACTION_MAIN).setClassName(PACKAGE, MAIN)
        } else {
            Intent(Intent.ACTION_SEND)
                .setPackage(PACKAGE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, command)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens one of aShellYou's screens: logcat, port forwarding or its AI chat. */
    fun openScreen(context: Context, screen: String): Boolean {
        if (!installed(context)) return false
        val action = when (screen) {
            "logcat" -> ACTION_LOGCAT
            "ports" -> ACTION_PORTS
            "ai" -> ACTION_AI
            else -> return open(context)
        }
        val intent = Intent(action).setClassName(PACKAGE, MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens aShellYou's release page: Play when it answers, GitHub releases otherwise. */
    fun install(context: Context): Boolean {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$PACKAGE"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(market) }.isSuccess) return true
        return WebLinks.open(context, STORE)
    }
}
