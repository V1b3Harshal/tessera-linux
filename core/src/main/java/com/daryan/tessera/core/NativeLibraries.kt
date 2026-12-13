// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import java.io.File

object NativeLibraries {
    val required = listOf("launcher", "proot")

    fun missing(nativeLibDir: File, names: List<String>): List<String> =
        names.filterNot { File(nativeLibDir, "lib$it.so").isFile }

    fun state(nativeLibDir: File): String {
        val missing = missing(nativeLibDir, required)
        return if (missing.isEmpty()) {
            "${required.joinToString()}: ok"
        } else {
            "missing: ${missing.joinToString()}"
        }
    }
}
