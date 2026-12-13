// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import kotlinx.serialization.Serializable

@Serializable
data class FlatpakRef(
    /** Flathub's app id, e.g. io.mpv.Mpv. */
    val app: String,
    /** The app's files (its /app), as a path in the container. */
    val appDir: String,
    /** The runtime's files (its /usr). */
    val runtimeDir: String,
    /** The runtime's default GL extension (Mesa), when installed, and where it goes under /usr. */
    val glDir: String? = null,
    val glMount: String? = null,
    /** What the app's metadata says to run, from /app/bin. */
    val command: String,
    /** The runtime's and then the app's [Environment] sections. */
    val env: Map<String, String> = emptyMap(),
)
