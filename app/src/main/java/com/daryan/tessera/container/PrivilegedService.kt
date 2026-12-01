// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.AttributionSource
import android.net.wifi.WifiConfiguration
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The privileged half of [Privilege]: Shizuku starts this class in a process of its own, as root
 * or as adb's shell, and the app calls [exec] over the binder. Only the app's own code can reach
 * it, so the commands are the ones [Privilege] was asked to run.
 */
class PrivilegedService : IPrivilegedService.Stub() {
    override fun exec(argv: Array<out String>): Bundle = run(argv, null)

    override fun execWithInput(argv: Array<out String>, input: ParcelFileDescriptor): Bundle =
        ParcelFileDescriptor.AutoCloseInputStream(input).use { run(argv, it) }

    // ---- Labs: the calls the shell can make that `cmd` cannot ----------------------

    override fun wifiNetworks(): String = try {
        wifi()
    } catch (_: Throwable) {
        ""
    }

    /**
     * `getPrivilegedConfiguredNetworks`, in whichever shape this platform declares it.
     *
     * The call is made here rather than in the app because the permission being borrowed is the
     * shell's; a hidden interface cannot be compiled against, so it is reached by name.
     */
    @Suppress("NewApi")
    private fun wifi(): String {
        exemptHiddenApis()
        val binder = serviceBinder("wifi") ?: return ""
        val service = Class.forName("android.net.wifi.IWifiManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder) ?: return ""

        val methods = service.javaClass.methods.filter { it.name == "getPrivilegedConfiguredNetworks" }
        val method = methods.firstOrNull { it.parameterTypes.size == 3 }
            ?: methods.firstOrNull { it.parameterTypes.size == 2 }
            ?: return ""

        val extras = Bundle().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                putParcelable(
                    "EXTRA_PARAM_KEY_ATTRIBUTION_SOURCE",
                    AttributionSource.Builder(Process.myUid())
                        .setPackageName(SHELL_PACKAGE)
                        .setAttributionTag(SHELL_PACKAGE)
                        .build(),
                )
            }
        }
        val args: Array<Any?> = if (method.parameterTypes.size == 3) {
            arrayOf(user(), SHELL_PACKAGE, extras)
        } else {
            arrayOf(user(), SHELL_PACKAGE)
        }
        val slice = method.invoke(service, *args) ?: return ""
        return sliceList(slice).mapNotNull { network(it) }.joinToString("\n")
    }

    private fun sliceList(slice: Any): List<*> {
        var type: Class<*>? = slice.javaClass
        while (type != null) {
            val method = runCatching { type.getDeclaredMethod("getList") }.getOrNull()
            if (method != null) {
                method.isAccessible = true
                return method.invoke(slice) as? List<*> ?: emptyList<Any>()
            }
            type = type.superclass
        }
        return emptyList<Any>()
    }

    private fun network(config: Any?): String? {
        val wifi = config as? WifiConfiguration ?: return null
        val ssid = wifi.SSID?.removeSurrounding("\"")?.takeIf { it.isNotEmpty() } ?: return null
        val psk = wifi.preSharedKey?.removeSurrounding("\"")
        val password = if (!psk.isNullOrEmpty()) {
            psk
        } else {
            wifi.wepKeys.orEmpty().firstOrNull { !it.isNullOrBlank() }?.removeSurrounding("\"").orEmpty()
        }
        val keyManagement = wifi.allowedKeyManagement
        val security = when {
            keyManagement?.get(WifiConfiguration.KeyMgmt.SAE) == true -> "WPA3"
            keyManagement?.get(WifiConfiguration.KeyMgmt.OWE) == true -> "OWE"
            keyManagement?.get(WifiConfiguration.KeyMgmt.WPA_PSK) == true ||
                keyManagement?.get(WifiConfiguration.KeyMgmt.WPA_EAP) == true ||
                keyManagement?.get(WifiConfiguration.KeyMgmt.WPA2_PSK) == true -> "WPA2"
            wifi.wepKeys.orEmpty().any { !it.isNullOrBlank() } -> "WEP"
            else -> "Open"
        }
        return listOf(ssid, password, security)
            .joinToString("\u001f") { it.replace('\n', ' ').replace('\u001f', ' ') }
    }

    private fun serviceBinder(name: String): IBinder? = runCatching {
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder
    }.getOrNull()

    /**
     * Makes the hidden interfaces above reachable in this process.
     *
     * `setHiddenApiExemptions` is itself hidden, so it is reached through the reflective handles
     * of `Class` rather than a direct call: the runtime only refuses lookups made on the class
     * it can see, and this process never asks it for one of those.
     */
    private fun exemptHiddenApis() {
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

    private fun user(): String = when (Process.myUid()) {
        0 -> "root"
        1000 -> "system"
        else -> "shell"
    }

    private fun run(argv: Array<out String>, stdin: InputStream?): Bundle {
        val result = Bundle()
        val process = try {
            ProcessBuilder(*argv).apply {
                environment()["PATH"] = PATH
                environment()["HOME"] = "/"
            }.start()
        } catch (e: Exception) {
            return result.apply {
                putInt(KEY_CODE, 127)
                putByteArray(KEY_ERR, (e.message ?: "couldn't start it").toByteArray())
            }
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val drainOut = Thread { process.inputStream.drain(out) }.apply { start() }
        val drainErr = Thread { process.errorStream.drain(err) }.apply { start() }
        // The APK goes in while `pm install -S` reads it; closing the pipe is the end of the file.
        val feed = stdin?.let { input ->
            Thread {
                runCatching {
                    input.copyTo(process.outputStream)
                    process.outputStream.close()
                }
            }.apply { start() }
        }
        val code = if (process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
            process.exitValue()
        } else {
            process.destroyForcibly()
            124
        }
        drainOut.join(1000)
        drainErr.join(1000)
        feed?.join(1000)
        return result.apply {
            putInt(KEY_CODE, code)
            putByteArray(KEY_OUT, out.toByteArray())
            putByteArray(KEY_ERR, err.toByteArray())
        }
    }

    override fun destroy() = exitProcess(0)

    /** Reads [this] to the end, keeping the first [CAP] bytes so the binder call stays small. */
    private fun InputStream.drain(into: ByteArrayOutputStream) {
        val buffer = ByteArray(8192)
        var kept = 0
        try {
            while (true) {
                val n = read(buffer)
                if (n < 0) return
                if (kept < CAP) {
                    val take = minOf(n, CAP - kept)
                    into.write(buffer, 0, take)
                    kept += take
                }
            }
        } catch (_: java.io.IOException) {
            // Process closed while we were reading it: normal shutdown, not an app crash.
        }
    }

    companion object {
        const val KEY_CODE = "code"
        const val KEY_OUT = "out"
        const val KEY_ERR = "err"
        private const val SHELL_PACKAGE = "com.android.shell"
        /** The Android shell's PATH, so pm, am, input and friends are found. */
        private const val PATH =
            "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:" +
                "/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"
        /** Binder transactions have about 1 MB in total; two streams must fit in it. */
        private const val CAP = 256 * 1024
        private const val TIMEOUT_MINUTES = 5L
    }
}
