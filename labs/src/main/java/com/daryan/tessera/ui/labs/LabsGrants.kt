// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager

/**
 * The three grants hiding needs, given once by the shell.
 *
 * All three are AppOp-and-pm-grant territory rather than runtime permissions, so none can be
 * asked for with a dialog: there is no prompt to show, only a command to run. All three are
 * declared in the manifest, which is not a formality - a permission an app has not declared
 * cannot be granted to it, and the command appears to do nothing at all.
 *
 *     cmd appops set --user current <package> GET_USAGE_STATS allow   which app is in front
 *     pm grant <package> android.permission.DUMP                      why another app was closed
 *     pm grant <package> android.permission.WRITE_SECURE_SETTINGS     the setting writes
 *
 * Shizuku-Next asks for them silently when a hiding list is opened, because there is no decision
 * in them worth a screen: the user turned on the list, and without the grants the list cannot
 * work. The first is the one the watch cannot do without - it reads the foreground from the
 * platform instead of through the shell, and the shell is the first thing to die when the setting
 * being hidden is the one carrying it.
 */
object LabsGrants {
    fun usageAccess(context: Context): Boolean = Lab.hasUsageAccess(context)

    fun dump(context: Context): Boolean = granted(context, Manifest.permission.DUMP)

    fun writeSecureSettings(context: Context): Boolean =
        granted(context, Manifest.permission.WRITE_SECURE_SETTINGS)

    fun all(context: Context): Boolean =
        usageAccess(context) && dump(context) && writeSecureSettings(context)

    private fun granted(context: Context, permission: String): Boolean = runCatching {
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Asks for whichever is missing, and says whether all three are in place afterwards. */
    suspend fun ensure(context: Context, su: String?): Boolean {
        if (all(context)) return true
        val packageName = context.packageName
        val commands = buildList {
            if (!usageAccess(context)) {
                add("cmd appops set --user current $packageName GET_USAGE_STATS allow")
            }
            if (!dump(context)) add("pm grant $packageName android.permission.DUMP")
            if (!writeSecureSettings(context)) {
                add("pm grant $packageName android.permission.WRITE_SECURE_SETTINGS")
            }
        }
        if (commands.isEmpty()) return true
        Lab.exec(context, su, commands.joinToString("; ")) ?: return false
        return all(context)
    }
}
