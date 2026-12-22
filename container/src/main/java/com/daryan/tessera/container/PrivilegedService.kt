// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.AttributionSource
import android.net.wifi.WifiConfiguration
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/** Tessera's application id, hardcoded because this module builds without BuildConfig. */
internal const val PRIVILEGED_APP_PACKAGE = "com.daryan.tessera"

/** The uid in the exact package's `pm list packages -U` line. */
internal fun uidFromPackageList(text: String, packageName: String = PRIVILEGED_APP_PACKAGE): Int? =
    text.lineSequence().firstNotNullOfOrNull { line ->
        val fields = line.trim().removePrefix("package:").split(' ').filter { it.isNotEmpty() }
        if (fields.firstOrNull()?.substringAfterLast('=') != packageName) return@firstNotNullOfOrNull null
        fields.firstOrNull { it.startsWith("uid:") }?.removePrefix("uid:")?.toIntOrNull()
    }

/**
 * The privileged half of [Privilege]: Shizuku starts this class in a process of its own, as root
 * or as adb's shell, and the app calls [exec] and the binder-only recipes over the binder.
 *
 * Shizuku binds this service only to Tessera, but the binder is a real privilege boundary, so
 * [requireApp] verifies the caller too as defense in depth.
 */
class PrivilegedService : IPrivilegedService.Stub() {
    private val expectedUid = AtomicInteger(UID_UNINITIALIZED)
    private val vdisplay = VirtualDisplayHost()
    private val screen = ScreenCaptureHost()

    override fun screenScreenshot(maxDim: Int): Bundle {
        requireApp()
        return screen.screenshot(maxDim)
    }

    override fun vdisplayProbe(): Bundle {
        requireApp()
        return vdisplay.probe()
    }

    override fun vdisplayCreate(width: Int, height: Int, density: Int): Bundle {
        requireApp()
        return vdisplay.create(width, height, density)
    }

    override fun vdisplayLaunch(displayId: Int, component: String): Bundle {
        requireApp()
        return vdisplay.launch(displayId, component)
    }

    override fun vdisplayTree(displayId: Int, maxNodes: Int, timeoutMs: Int): Bundle {
        requireApp()
        return vdisplay.tree(displayId, maxNodes, timeoutMs)
    }

    override fun vdisplayTap(displayId: Int, x: Int, y: Int): Bundle {
        requireApp()
        return vdisplay.tap(displayId, x, y)
    }

    override fun vdisplaySwipe(
        displayId: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ): Bundle {
        requireApp()
        return vdisplay.swipe(displayId, x1, y1, x2, y2, durationMs)
    }

    override fun vdisplayText(displayId: Int, value: String): Bundle {
        requireApp()
        return vdisplay.text(displayId, value)
    }

    override fun vdisplayKey(displayId: Int, keyCode: Int): Bundle {
        requireApp()
        return vdisplay.key(displayId, keyCode)
    }

    override fun vdisplayScreenshot(displayId: Int, maxDim: Int): Bundle {
        requireApp()
        return vdisplay.screenshot(displayId, maxDim)
    }

    override fun vdisplayRelease(displayId: Int): Bundle {
        requireApp()
        return vdisplay.release(displayId)
    }

    override fun vdisplayList(): Bundle {
        requireApp()
        return vdisplay.list()
    }

    override fun vdisplayCloseApp(displayId: Int, packageName: String): Bundle {
        requireApp()
        return vdisplay.closeApp(displayId, packageName)
    }

    override fun exec(argv: Array<out String>): Bundle {
        requireApp()
        return run(argv, null)
    }

    override fun execWithInput(argv: Array<out String>, input: ParcelFileDescriptor): Bundle {
        try {
            requireApp()
        } catch (e: SecurityException) {
            // Refused before reading a byte, but the caller's descriptor is still ours to close.
            runCatching { input.close() }
            throw e
        }
        return ParcelFileDescriptor.AutoCloseInputStream(input).use { run(argv, it) }
    }

    // ---- Wi-Fi keys: the privileged configured-network list -------------------------------

    override fun wifiNetworks(): Bundle {
        requireApp()
        return try {
            Bundle().apply {
                putBoolean(KEY_OK, true)
                putStringArray(KEY_LINES, wifi().toTypedArray())
            }
        } catch (t: Throwable) {
            Bundle().apply {
                putBoolean(KEY_OK, false)
                putString(KEY_ERR, (t.message ?: t.javaClass.simpleName).take(400))
            }
        }
    }

    /**
     * `getPrivilegedConfiguredNetworks`, in whichever shape this platform declares it.
     *
     * The call is made here rather than in the app because the permission being borrowed is the
     * shell's; a hidden interface cannot be compiled against, so it is reached by name.
     */
    @Suppress("NewApi")
    private fun wifi(): List<String> {
        exemptHiddenApis()
        val binder = serviceBinder("wifi") ?: error("the wifi service is not registered")
        val service = Class.forName("android.net.wifi.IWifiManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder) ?: error("the wifi service binder could not be wrapped")

        val methods = service.javaClass.methods.filter { it.name == "getPrivilegedConfiguredNetworks" }
        val method = methods.firstOrNull { it.parameterTypes.size == 3 }
            ?: methods.firstOrNull { it.parameterTypes.size == 2 }
            ?: error("this platform has no getPrivilegedConfiguredNetworks method")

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
        val slice = method.invoke(service, *args) ?: error("the wifi service returned no network list")
        // One row per name, keeping the copy that actually holds the key.
        return sliceList(slice).mapNotNull { network(it) }
            .groupBy { it.ssid }
            .map { (_, copies) -> copies.firstOrNull { it.password.isNotEmpty() } ?: copies.first() }
            .sortedBy { it.ssid.lowercase() }
            .map { listOf(it.ssid, it.password, it.security).joinToString("\u001f") { field ->
                field.replace('\n', ' ').replace('\r', ' ').replace('\u001f', ' ')
            } }
    }

    private data class SavedNetwork(val ssid: String, val password: String, val security: String)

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

    @Suppress("DEPRECATION")
    private fun network(config: Any?): SavedNetwork? {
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
        return SavedNetwork(ssid, password, security)
    }

    // ---- Firewall: the connectivity binder behind cmd connectivity -------------------------

    override fun getFirewallChainEnabled(chain: Int): Int {
        requireApp()
        val service = connectivity() ?: return -1
        val enabled = runCatching {
            service.javaClass
                .getMethod("getFirewallChainEnabled", Int::class.javaPrimitiveType)
                .invoke(service, chain) as Boolean
        }.getOrNull() ?: return -1
        return if (enabled) 1 else 0
    }

    override fun setFirewallChainEnabled(chain: Int, enabled: Boolean): Boolean {
        requireApp()
        val service = connectivity() ?: return false
        return runCatching {
            service.javaClass
                .getMethod(
                    "setFirewallChainEnabled",
                    Int::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType,
                )
                .invoke(service, chain, enabled)
            true
        }.getOrDefault(false)
    }

    override fun getUidFirewallRule(chain: Int, uid: Int): Int {
        requireApp()
        val service = connectivity() ?: return -1
        return runCatching {
            service.javaClass
                .getMethod(
                    "getUidFirewallRule",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                .invoke(service, chain, uid) as Int
        }.getOrNull() ?: -1
    }

    override fun setUidFirewallRule(chain: Int, uid: Int, rule: Int): Boolean {
        requireApp()
        val service = connectivity() ?: return false
        return runCatching {
            if (chain == CHAIN_METERED && Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                // The metered chain had no per-uid setter before Android 15.
                service.javaClass
                    .getMethod(
                        "updateMeteredNetworkDenyList",
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType,
                    )
                    .invoke(service, uid, rule == RULE_DENY)
            } else {
                service.javaClass
                    .getMethod(
                        "setUidFirewallRule",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    )
                    .invoke(service, chain, uid, rule)
            }
            true
        }.getOrDefault(false)
    }

    private fun connectivity(): Any? {
        exemptHiddenApis()
        return runCatching {
            val binder = serviceBinder("connectivity") ?: return null
            Class.forName("android.net.IConnectivityManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull()
    }

    // ---- Shared helpers --------------------------------------------------------------------

    private fun user(): String = when (Process.myUid()) {
        0 -> "root"
        1000 -> "system"
        else -> "shell"
    }

    private fun appUid(): Int {
        val cached = expectedUid.get()
        if (cached != UID_UNINITIALIZED) return cached
        return synchronized(expectedUid) {
            val resolved = expectedUid.get()
            if (resolved != UID_UNINITIALIZED) return@synchronized resolved
            val uid = runCatching {
                val process = ProcessBuilder(
                    "/system/bin/pm",
                    "list",
                    "packages",
                    "-U",
                    PRIVILEGED_APP_PACKAGE,
                ).redirectErrorStream(true).start()
                val text = process.inputStream.bufferedReader().use { it.readText() }
                process.waitFor()
                uidFromPackageList(text) ?: UID_UNRESOLVED
            }.getOrDefault(UID_UNRESOLVED)
            if (uid == UID_UNRESOLVED) {
                android.util.Log.w(TAG, "couldn't resolve Tessera's uid; refusing remote binder calls")
            }
            expectedUid.set(uid)
            uid
        }
    }

    private fun requireApp() {
        val calling = Binder.getCallingUid()
        if (calling == Process.myUid()) return
        val expected = appUid()
        if (expected != UID_UNRESOLVED && calling == expected) return
        throw SecurityException("refusing binder call from uid $calling")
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
        // Daemon threads: a timed-out call must not keep the service process alive on its pipes.
        val drainOut = Thread { process.inputStream.drain(out) }.apply { isDaemon = true; start() }
        val drainErr = Thread { process.errorStream.drain(err) }.apply { isDaemon = true; start() }
        // The APK goes in while `pm install -S` reads it; closing the pipe is the end of the file.
        val feed = stdin?.let { input ->
            Thread {
                runCatching {
                    input.copyTo(process.outputStream)
                    process.outputStream.close()
                }
            }.apply { isDaemon = true; start() }
        }
        val timedOut = !process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)
        val code = if (!timedOut) {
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
            putBoolean(KEY_TIMED_OUT, timedOut)
            putByteArray(KEY_OUT, out.toByteArray())
            putByteArray(KEY_ERR, err.toByteArray())
        }
    }

    override fun destroy() {
        requireApp()
        runCatching { vdisplay.closeAll() }
        exitProcess(0)
    }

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
        const val KEY_TIMED_OUT = "timed_out"
        const val KEY_OUT = "out"
        const val KEY_ERR = "err"
        const val KEY_OK = "ok"
        const val KEY_LINES = "lines"
        private const val UID_UNINITIALIZED = -2
        private const val UID_UNRESOLVED = -1
        private const val TAG = "PrivilegedService"
        private const val SHELL_PACKAGE = "com.android.shell"
        /** `ConnectivityManager.FIREWALL_CHAIN_METERED_DENY_ADMIN`. */
        private const val CHAIN_METERED = 12
        /** `ConnectivityManager.FIREWALL_RULE_DENY`. */
        private const val RULE_DENY = 2
        /** The Android shell's PATH, so pm, am, input and friends are found. */
        private const val PATH =
            "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:" +
                "/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"
        /** Binder transactions have about 1 MB in total; two streams must fit in it. */
        private const val CAP = 256 * 1024
        private const val TIMEOUT_MINUTES = 5L
    }
}
