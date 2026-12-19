// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * The phone-side viewer for Linux screens: AVNC, a real VNC client, instead of a noVNC page in
 * Tessera. A display is Xvfb plus x11vnc inside the container; AVNC on the host opens
 * `vnc://127.0.0.1:<port>`, so the two need no web proxy in between.
 */
object DisplayViewer {
    const val PACKAGE = "com.gaurav.avnc"
    const val STORE = "https://f-droid.org/packages/$PACKAGE/"

    private val catalog: CompanionApp? get() = CompanionCatalog.avnc

    fun packageName(): String = catalog?.packageName?.takeIf { it.isNotBlank() } ?: PACKAGE

    fun store(): String = catalog?.store?.takeIf { it.isNotBlank() } ?: STORE

    fun installed(context: Context): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName(), 0)
    }.isSuccess

    fun version(context: Context): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(packageName(), 0).versionName
    }.getOrNull()

    /** The address AVNC understands; [name] labels the connection without saving a profile. */
    fun uri(vnc: Int, name: String? = null): String {
        val builder = Uri.Builder().scheme("vnc").encodedAuthority("127.0.0.1:$vnc")
        if (!name.isNullOrBlank()) builder.appendQueryParameter("ConnectionName", name)
        return builder.build().toString()
    }

    /** Hand [vnc] to AVNC. False when it isn't installed, so the caller can offer the install. */
    fun open(context: Context, vnc: Int, name: String? = null): Boolean {
        if (!installed(context)) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri(vnc, name)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    /** Opens AVNC's store page: Play when it answers, F-Droid's page in a browser otherwise. */
    fun install(context: Context): Boolean {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${packageName()}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(market) }.isSuccess) return true
        return WebLinks.open(context, store())
    }
}
