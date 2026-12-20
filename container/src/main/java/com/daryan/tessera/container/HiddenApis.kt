// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

/**
 * Makes hidden platform interfaces reachable in this process.
 *
 * `setHiddenApiExemptions` is itself hidden, so it is reached through the reflective handles
 * of `Class` rather than a direct call: the runtime only refuses lookups made on the class
 * it can see, and this process never asks it for one of those.
 */
internal fun exemptHiddenApis() {
    runCatching {
        val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
        val getDeclaredMethod = Class::class.java.getDeclaredMethod(
            "getDeclaredMethod",
            String::class.java,
            emptyArray<Class<*>>()::class.java,
        )
        val runtimeClass = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
        val getRuntime = getDeclaredMethod.invoke(
            runtimeClass,
            "getRuntime",
            arrayOf<Class<*>>(),
        ) as java.lang.reflect.Method
        val setExemptions = getDeclaredMethod.invoke(
            runtimeClass,
            "setHiddenApiExemptions",
            arrayOf(emptyArray<String>()::class.java),
        ) as java.lang.reflect.Method
        val runtime = getRuntime.invoke(null)
        setExemptions.invoke(runtime, arrayOf("L"))
    }
}

/** `ServiceManager.getService(name)` without a compile-time dependency on the hidden class. */
internal fun serviceBinder(name: String): android.os.IBinder? = runCatching {
    Class.forName("android.os.ServiceManager")
        .getMethod("getService", String::class.java)
        .invoke(null, name) as? android.os.IBinder
}.getOrNull()
