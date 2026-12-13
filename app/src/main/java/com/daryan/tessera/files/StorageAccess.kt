// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.files

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Phone-storage access in one place: what to ask for, and whether it is granted.
 *
 * Four screens each used to spell out the READ/WRITE pair and its API-level rule (Files, Setup,
 * the launcher's first-run prompt, and `MainActivity`'s startup request). One of them would
 * eventually ask for the wrong thing; keeping the rule here means a change to the permission
 * model is one edit, and the UI only decides when to ask, not what to ask for.
 *
 * The app targets SDK 28, so the legacy pair is what applies. On API 30+ a target-28 app is
 * still granted the legacy read access with READ only; asking for WRITE there is harmless but
 * redundant, which is why [writePermissions] drops it.
 */
object StorageAccess {
    /** What reading shared storage needs. Enough for the files tools and the pickers. */
    fun readPermissions(): Array<String> = listOf(Manifest.permission.READ_EXTERNAL_STORAGE).toTypedArray()

    /** What copying files in shared storage needs; on API 30+ read alone covers it. */
    fun writePermissions(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        readPermissions()
    } else {
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    /** Every permission a storage request may include, for the "ask once" paths. */
    fun all(): Array<String> =
        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    fun readable(context: Context): Boolean = granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)

    /** True when writes will not be refused; implies [readable] on this target. */
    fun writable(context: Context): Boolean =
        readable(context) && granted(context, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    fun granted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
