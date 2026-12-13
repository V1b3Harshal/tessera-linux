// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import com.daryan.tessera.container.Privilege
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Installing an app, as a command line.
 *
 * `pm` already installs packages and the shell already runs it, so the screen is the flags:
 * replacing an older build, allowing a downgrade, granting every permission on the way in,
 * naming a different installer, installing for another user. The APK's bytes are piped to
 * `pm`'s stdin, so the file never has to be readable by the shell.
 */
object LabInstall {
    data class Options(
        val replace: Boolean = true,
        val downgrade: Boolean = false,
        val grantAll: Boolean = false,
        val allowTest: Boolean = false,
        val keepRunning: Boolean = false,
        val skipVerification: Boolean = false,
        val bypassLowTargetSdk: Boolean = false,
        /** `current`, `all`, or a user id. */
        val user: String = "current",
        /** 0 auto, 1 internal, 2 shared storage. */
        val location: Int = 0,
        val installerPackage: String = "",
        val instant: Boolean = false,
        val rollback: Boolean = false,
        val ignoreDexoptProfile: Boolean = false,
        val dexoptFilter: String = "",
        val referrer: String = "",
    )

    fun flags(options: Options): List<String> = buildList {
        if (options.replace) add("-r")
        if (options.downgrade) add("-d")
        if (options.grantAll) add("-g")
        if (options.allowTest) add("-t")
        if (options.keepRunning) add("--dont-kill")
        if (options.skipVerification) add("--skip-verification")
        // Only where the platform has the switch: an unknown flag makes pm refuse the install.
        if (options.bypassLowTargetSdk && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            add("--bypass-low-target-sdk-block")
        }
        add("--user")
        add(options.user.ifBlank { "current" })
        if (options.location in 1..2) {
            add("--install-location")
            add(options.location.toString())
        }
        options.installerPackage.trim().takeIf { it.isNotEmpty() }?.let {
            add("-i")
            add(it)
        }
        if (options.instant) add("--instant")
        if (options.rollback) add("--enable-rollback")
        if (options.ignoreDexoptProfile) add("--ignore-dexopt-profile")
        options.dexoptFilter.trim().takeIf { it.isNotEmpty() }?.let {
            add("--dexopt-compiler-filter")
            add(it)
        }
        options.referrer.trim().takeIf { it.isNotEmpty() }?.let {
            add("--referrer")
            add(it)
        }
    }

    suspend fun install(
        context: Context,
        su: String?,
        apk: ParcelFileDescriptor,
        size: Long,
        options: Options,
    ): Privilege.Exec? = Privilege.install(context, su, apk, size, flags(options))

    /** The package an APK declares, read from a copy the app can parse. */
    data class Details(
        val label: String?,
        val packageName: String,
        val versionName: String?,
        val versionCode: Long,
        val targetSdk: Int,
        val minSdk: Int,
        val permissions: List<String>,
    )

    suspend fun inspect(context: Context, uri: Uri): Details? = withContext(Dispatchers.IO) {
        val copy = File(context.cacheDir, "inspect-${System.nanoTime()}.apk")
        try {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    copy.outputStream().use { output -> input.copyTo(output) }
                } ?: return@withContext null
            }.getOrElse { return@withContext null }

            val info = context.packageManager.getPackageArchiveInfo(
                copy.absolutePath,
                PackageManager.GET_PERMISSIONS,
            ) ?: return@withContext null
            val app = info.applicationInfo
            if (app != null) {
                app.sourceDir = copy.absolutePath
                app.publicSourceDir = copy.absolutePath
            }
            Details(
                label = runCatching { app?.loadLabel(context.packageManager)?.toString() }.getOrNull(),
                packageName = info.packageName.orEmpty(),
                versionName = info.versionName,
                versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    @Suppress("DEPRECATION") info.versionCode.toLong()
                },
                targetSdk = app?.targetSdkVersion ?: 0,
                minSdk = app?.minSdkVersion ?: 0,
                permissions = info.requestedPermissions?.toList().orEmpty(),
            )
        } finally {
            runCatching { copy.delete() }
        }
    }

    /** The version already on the phone, asked of the shell because it can see every package. */
    suspend fun installed(context: Context, su: String?, packageName: String): String? {
        if (packageName.isBlank()) return null
        val output = Lab.out(
            context,
            su,
            "dumpsys package ${Lab.quote(packageName)} 2>/dev/null | grep -E 'versionName=|versionCode=' | head -2",
        ) ?: return null
        val code = Regex("versionCode=(\\d+)").find(output)?.groupValues?.get(1)
        val name = Regex("versionName=(\\S+)").find(output)?.groupValues?.get(1)
        return when {
            name != null && code != null -> "$name ($code)"
            name != null -> name
            code != null -> code
            else -> null
        }
    }
}
