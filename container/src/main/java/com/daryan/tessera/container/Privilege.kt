// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * A way to run something with more than the app's own identity: su (Magisk, KernelSU, APatch) or
 * Shizuku (started as root, or with adb's shell). Features ask for one; whichever is there does
 * the work, so a phone with Shizuku but no su still gets the features that only needed root.
 *
 * su goes first: it is already installed, prompts on first use and gives root. Shizuku needs
 * [requestPermission] once, and gives whatever it was started with (root or shell).
 */
object Privilege : PrivilegedExecutor {
    enum class ShizukuState(val label: String) {
        /** Shizuku (and Sui) aren't installed. */
        Absent("not installed"),
        /** Installed, but not running: start it, or let it start at boot. */
        Stopped("installed, not running"),
        /** Running, but Tessera hasn't been allowed yet. */
        NeedsPermission("running, waiting for your permission"),
        /** Running with adb's identity (uid 2000): can do what adb can, not what root can. */
        Shell("running with adb's identity"),
        /** Running as root: can do anything su can. */
        Root("running as root"),
    }

    /** What this phone offers right now. */
    data class Status(val su: String?, val shizuku: ShizukuState) {
        /** The name of what a privileged command would use, or null when there's nothing. */
        val backend: String? get() = when {
            su != null -> su
            shizuku == ShizukuState.Root -> "Shizuku (root)"
            shizuku == ShizukuState.Shell -> "Shizuku (adb)"
            else -> null
        }
        val available get() = backend != null
    }

    data class Exec(val code: Int, val out: String, val err: String)

    sealed interface ExecResult {
        data class Exit(val code: Int, override val out: String, override val err: String) : ExecResult
        data class StartFailed(val message: String) : ExecResult {
            override val err: String get() = message
        }
        data object TimedOut : ExecResult {
            override val err = "timed out"
        }
        data object NoBackend : ExecResult {
            override val err = "no root or Shizuku backend"
        }

        val ok: Boolean get() = this is Exit && code == 0
        val out: String get() = ""
        val err: String get() = ""
        val failureText: String?
            get() = when (this) {
                is Exit -> if (ok) null else buildString {
                    append("exit code ").append(code)
                    err.trim().takeIf { it.isNotEmpty() }?.let { append(": ").append(it) }
                }
                is StartFailed -> "failed to start: $message"
                TimedOut -> "timed out"
                NoBackend -> "no root or Shizuku backend"
            }
    }

    private const val REQUEST = 7714
    private const val BIND_TIMEOUT_MS = 15_000L

    /**
     * Managers that speak the Shizuku API, in the order Setup prefers them. Shizuku Next keeps
     * the official package id, so it is the first entry; OmniShizuku ships its own.
     */
    private val MANAGERS = listOf(
        "moe.shizuku.privileged.api",
        "com.krishna.omnishizuku",
    )

    /** Where a phone without a manager can get one; both are forks with newer start methods. */
    const val NEXT_URL = "https://github.com/rushiranpise/Shizuku-Next/releases/latest"
    const val OMNI_URL = "https://github.com/krishna3163/OmniShizuku/releases/latest"

    private val bindLock = Mutex()
    private var service: IPrivilegedService? = null
    private var connection: ServiceConnection? = null
    private var args: Shizuku.UserServiceArgs? = null

    init {
        // Shizuku restarted or stopped: the next command binds again.
        runCatching {
            Shizuku.addBinderDeadListener {
                service = null
                connection = null
            }
        }
    }

    fun status(context: Context, su: String?): Status = Status(su, shizukuState(context))

    /** Asks Shizuku to show its allow prompt; the answer comes to the listener [LauncherViewModel] registers. */
    fun requestPermission() {
        runCatching { if (Shizuku.pingBinder()) Shizuku.requestPermission(REQUEST) }
    }

    /** Opens a manager's download page: Shizuku Next by default, OmniShizuku when asked. */
    fun openInstall(context: Context, url: String = NEXT_URL) {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** Brings the installed manager's own screen up so it can be started or configured. */
    fun openApp(context: Context) {
        val intent = MANAGERS.firstNotNullOfOrNull {
            runCatching { context.packageManager.getLaunchIntentForPackage(it) }.getOrNull()
        } ?: return
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Runs [script] through su first, then Shizuku, preserving why execution failed. */
    override suspend fun execResult(
        context: Context,
        su: String?,
        script: String,
        timeoutMs: Long,
    ): ExecResult {
        if (su != null) return execSuResult(su, script, timeoutMs)
        val state = shizukuState(context)
        if (state != ShizukuState.Root && state != ShizukuState.Shell) return ExecResult.NoBackend
        return execShizukuResult(context, script)
    }

    /**
     * Compatibility API for callers that only distinguish an exit from no result. New callers
     * use [execResult], which keeps backend, start and timeout failures separate.
     */
    override suspend fun exec(
        context: Context,
        su: String?,
        script: String,
        timeoutMs: Long,
    ): Exec? = execResult(context, su, script, timeoutMs).legacy()

    /** Outcome of a binder-only call: [error] is null when the call reached the service. */
    data class BinderOutcome<T>(val value: T?, val error: String?)

    private suspend fun <T> binderCall(
        context: Context,
        block: (IPrivilegedService) -> T,
    ): BinderOutcome<T> = withContext(Dispatchers.IO) {
        val state = shizukuState(context)
        if (state != ShizukuState.Root && state != ShizukuState.Shell) {
            return@withContext BinderOutcome(
                null,
                "Shizuku is not running with permission (${state.name.lowercase()})",
            )
        }
        val bound = runCatching { boundService(context) }.getOrNull()
            ?: return@withContext BinderOutcome(null, "couldn't bind the Shizuku service")
        try {
            BinderOutcome(block(bound), null)
        } catch (e: Exception) {
            BinderOutcome(null, e.message ?: e.javaClass.simpleName)
        }
    }

    /** The privileged saved Wi-Fi list (`ssid`, password, security per entry), via Shizuku. */
    suspend fun readWifiNetworks(context: Context): BinderOutcome<List<String>> = binderCall(context) { bound ->
        val bundle = bound.wifiNetworks()
        if (bundle.getBoolean(PrivilegedService.KEY_OK, false)) {
            bundle.getStringArray(PrivilegedService.KEY_LINES)?.toList().orEmpty()
        } else {
            throw IllegalStateException(bundle.getString(PrivilegedService.KEY_ERR) ?: "the wifi service refused the call")
        }
    }

    /** Chain state through the connectivity binder; value null when the platform has no getter. */
    suspend fun firewallChainEnabled(context: Context, chain: Int): BinderOutcome<Boolean?> =
        binderCall(context) { bound ->
            when (bound.getFirewallChainEnabled(chain)) {
                1 -> true
                0 -> false
                else -> null
            }
        }

    suspend fun setFirewallChainEnabled(context: Context, chain: Int, enabled: Boolean): BinderOutcome<Boolean> =
        binderCall(context) { bound -> bound.setFirewallChainEnabled(chain, enabled) }

    /** Rule for [uid] on [chain] (0 default, 1 allow, 2 deny); value null when unreadable. */
    suspend fun uidFirewallRule(context: Context, chain: Int, uid: Int): BinderOutcome<Int?> =
        binderCall(context) { bound -> bound.getUidFirewallRule(chain, uid).takeIf { it >= 0 } }

    suspend fun setUidFirewallRule(context: Context, chain: Int, uid: Int, rule: Int): BinderOutcome<Boolean> =
        binderCall(context) { bound -> bound.setUidFirewallRule(chain, uid, rule) }

    // ---- Virtual displays: create, drive and release a private display ----------------------

    /** One virtual display owned by the privileged service; [display] is always > 0. */
    data class VDisplayInfo(val display: Int, val width: Int, val height: Int, val density: Int)

    data class VDisplayLaunch(
        val display: Int,
        val component: String,
        val placed: Boolean,
        val resumed: Boolean,
        val resumedTask: Int,
        val previousTop: String,
        val top: String,
        val route: String,
        val display0Before: String,
        val display0After: String,
        val output: String,
    )

    data class VDisplayTree(val display: Int, val xml: String, val windows: Int, val waitedMs: Long)

    data class VDisplayText(val display: Int, val route: String, val length: Int)

    data class VDisplayKey(val display: Int, val keyCode: Int, val route: String)

    data class VDisplayClose(
        val display: Int,
        val packages: List<String>,
        val stopped: Boolean,
        val top: String,
        val output: String,
    )

    data class VDisplayShot(
        val display: Int,
        val png: ByteArray,
        val width: Int,
        val height: Int,
        val luma: Int,
        val scaled: Boolean,
    )

    data class ScreenShot(
        val png: ByteArray,
        val width: Int,
        val height: Int,
        val luma: Int,
        val scaled: Boolean,
    )

    private fun requireVirtualDisplay(display: Int) {
        require(display > 0) {
            "display $display refused: display 0 is the user's screen; virtual displays use the positive id returned by create"
        }
    }

    private suspend fun <T> vdisplayBundle(
        context: Context,
        block: (IPrivilegedService) -> Bundle,
        map: (Bundle) -> T,
    ): BinderOutcome<T> = binderCall(context) { bound ->
        val bundle = block(bound)
        if (!bundle.getBoolean(VirtualDisplayHost.KEY_OK, false)) {
            throw IllegalStateException(
                bundle.getString(VirtualDisplayHost.KEY_ERR) ?: "the virtual display service refused the call",
            )
        }
        map(bundle)
    }

    /** Live capability probe: creates and releases a small display inside the Shizuku service. */
    suspend fun vdisplayProbe(context: Context): BinderOutcome<Boolean> =
        vdisplayBundle(context, { it.vdisplayProbe() }) { true }

    suspend fun vdisplayCreate(
        context: Context,
        width: Int,
        height: Int,
        density: Int,
    ): BinderOutcome<VDisplayInfo> =
        vdisplayBundle(context, { it.vdisplayCreate(width, height, density) }) { bundle ->
            val display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, 0)
            if (display <= 0) {
                throw IllegalStateException("the display service returned display id $display; refusing a non-virtual display")
            }
            VDisplayInfo(
                display = display,
                width = bundle.getInt(VirtualDisplayHost.KEY_WIDTH, width),
                height = bundle.getInt(VirtualDisplayHost.KEY_HEIGHT, height),
                density = bundle.getInt(VirtualDisplayHost.KEY_DENSITY, density),
            )
        }

    suspend fun vdisplayLaunch(
        context: Context,
        display: Int,
        component: String,
    ): BinderOutcome<VDisplayLaunch> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayLaunch(display, component) }) { bundle ->
            VDisplayLaunch(
                display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, display),
                component = bundle.getString(VirtualDisplayHost.KEY_COMPONENT).orEmpty(),
                placed = bundle.getBoolean(VirtualDisplayHost.KEY_PLACED, false),
                resumed = bundle.getBoolean(VirtualDisplayHost.KEY_RESUMED, false),
                resumedTask = bundle.getInt(VirtualDisplayHost.KEY_RESUMED_TASK, 0),
                previousTop = bundle.getString(VirtualDisplayHost.KEY_PREVIOUS_TOP).orEmpty(),
                top = bundle.getString(VirtualDisplayHost.KEY_TOP).orEmpty(),
                route = bundle.getString(VirtualDisplayHost.KEY_ROUTE).orEmpty(),
                display0Before = bundle.getString(VirtualDisplayHost.KEY_DISPLAY0_BEFORE).orEmpty(),
                display0After = bundle.getString(VirtualDisplayHost.KEY_DISPLAY0_AFTER).orEmpty(),
                output = bundle.getString(VirtualDisplayHost.KEY_OUTPUT).orEmpty(),
            )
        }
    }

    suspend fun vdisplayTree(
        context: Context,
        display: Int,
        maxNodes: Int,
        timeoutMs: Int,
    ): BinderOutcome<VDisplayTree> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayTree(display, maxNodes, timeoutMs) }) { bundle ->
            VDisplayTree(
                display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, display),
                xml = bundle.getString(VirtualDisplayHost.KEY_XML).orEmpty(),
                windows = bundle.getInt(VirtualDisplayHost.KEY_WINDOWS, 0),
                waitedMs = bundle.getLong(VirtualDisplayHost.KEY_WAITED_MS, 0),
            )
        }
    }

    suspend fun vdisplayTap(context: Context, display: Int, x: Int, y: Int): BinderOutcome<Boolean> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayTap(display, x, y) }) {
            it.getBoolean(VirtualDisplayHost.KEY_DISPATCHED, false)
        }
    }

    suspend fun vdisplaySwipe(
        context: Context,
        display: Int,
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Int,
    ): BinderOutcome<Boolean> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplaySwipe(display, x1, y1, x2, y2, durationMs) }) {
            it.getBoolean(VirtualDisplayHost.KEY_DISPATCHED, false)
        }
    }

    suspend fun vdisplayText(
        context: Context,
        display: Int,
        value: String,
    ): BinderOutcome<VDisplayText> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayText(display, value) }) { bundle ->
            VDisplayText(
                display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, display),
                route = bundle.getString(VirtualDisplayHost.KEY_ROUTE).orEmpty(),
                length = bundle.getInt(VirtualDisplayHost.KEY_LENGTH, 0),
            )
        }
    }

    suspend fun vdisplayKey(context: Context, display: Int, keyCode: Int): BinderOutcome<VDisplayKey> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayKey(display, keyCode) }) { bundle ->
            VDisplayKey(
                display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, display),
                keyCode = bundle.getInt(VirtualDisplayHost.KEY_KEY_CODE, keyCode),
                route = bundle.getString(VirtualDisplayHost.KEY_ROUTE)
                    ?.takeIf { it.isNotBlank() }
                    ?: "IInputManager.injectInputEvent",
            )
        }
    }

    suspend fun vdisplayCloseApp(
        context: Context,
        display: Int,
        packageName: String = "",
    ): BinderOutcome<VDisplayClose> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayCloseApp(display, packageName) }) { bundle ->
            VDisplayClose(
                display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, display),
                packages = bundle.getStringArray(VirtualDisplayHost.KEY_PACKAGES).orEmpty().toList(),
                stopped = bundle.getBoolean(VirtualDisplayHost.KEY_STOPPED, false),
                top = bundle.getString(VirtualDisplayHost.KEY_TOP).orEmpty(),
                output = bundle.getString(VirtualDisplayHost.KEY_OUTPUT).orEmpty(),
            )
        }
    }

    suspend fun vdisplayScreenshot(
        context: Context,
        display: Int,
        maxDim: Int,
    ): BinderOutcome<VDisplayShot> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayScreenshot(display, maxDim) }) { bundle ->
            val png = bundle.getByteArray(VirtualDisplayHost.KEY_PNG)
                ?: throw IllegalStateException("the display service returned no screenshot bytes")
            VDisplayShot(
                display = bundle.getInt(VirtualDisplayHost.KEY_DISPLAY, display),
                png = png,
                width = bundle.getInt(VirtualDisplayHost.KEY_WIDTH, 0),
                height = bundle.getInt(VirtualDisplayHost.KEY_HEIGHT, 0),
                luma = bundle.getInt(VirtualDisplayHost.KEY_LUMA, 0),
                scaled = bundle.getBoolean(VirtualDisplayHost.KEY_SCALED, false),
            )
        }
    }

    suspend fun vdisplayRelease(context: Context, display: Int): BinderOutcome<Boolean> {
        requireVirtualDisplay(display)
        return vdisplayBundle(context, { it.vdisplayRelease(display) }) {
            it.getBoolean(VirtualDisplayHost.KEY_RELEASED, false)
        }
    }

    suspend fun vdisplayList(context: Context): BinderOutcome<List<VDisplayInfo>> =
        vdisplayBundle(context, { it.vdisplayList() }) { bundle ->
            bundle.getStringArray(VirtualDisplayHost.KEY_LINES).orEmpty().mapNotNull { line ->
                val parts = line.split('\t')
                val id = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                if (id <= 0) return@mapNotNull null
                VDisplayInfo(
                    display = id,
                    width = parts.getOrNull(1)?.toIntOrNull() ?: 0,
                    height = parts.getOrNull(2)?.toIntOrNull() ?: 0,
                    density = parts.getOrNull(3)?.toIntOrNull() ?: 0,
                )
            }
        }

    /** Captures the real screen (display 0) through the privileged service as a bounded PNG. */
    suspend fun screenScreenshot(context: Context, maxDim: Int): BinderOutcome<ScreenShot> =
        binderCall(context) { bound ->
            val bundle = bound.screenScreenshot(maxDim)
            if (!bundle.getBoolean(ScreenCaptureHost.KEY_OK, false)) {
                throw IllegalStateException(
                    bundle.getString(ScreenCaptureHost.KEY_ERR) ?: "the screen capture service refused the call",
                )
            }
            val png = bundle.getByteArray(ScreenCaptureHost.KEY_PNG)
                ?: throw IllegalStateException("the screen capture service returned no screenshot bytes")
            ScreenShot(
                png = png,
                width = bundle.getInt(ScreenCaptureHost.KEY_WIDTH, 0),
                height = bundle.getInt(ScreenCaptureHost.KEY_HEIGHT, 0),
                luma = bundle.getInt(ScreenCaptureHost.KEY_LUMA, 0),
                scaled = bundle.getBoolean(ScreenCaptureHost.KEY_SCALED, false),
            )
        }

    /** Stops the Shizuku user service, so no root process outlives the launcher. */
    fun stop() {
        val conn = connection ?: return
        val serviceArgs = args
        runCatching { if (serviceArgs != null) Shizuku.unbindUserService(serviceArgs, conn, true) }
        connection = null
        args = null
        service = null
    }

    private fun shizukuState(context: Context): ShizukuState {
        if (!Shizuku.pingBinder()) {
            val installed = MANAGERS.any {
                runCatching { context.packageManager.getPackageInfo(it, 0) }.isSuccess
            }
            return if (installed) ShizukuState.Stopped else ShizukuState.Absent
        }
        return runCatching {
            when {
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> ShizukuState.NeedsPermission
                Shizuku.getUid() == 0 -> ShizukuState.Root
                else -> ShizukuState.Shell
            }
        }.getOrDefault(ShizukuState.Stopped)
    }

    private suspend fun execShizukuResult(context: Context, script: String): ExecResult {
        val bound = try {
            boundService(context)
        } catch (e: Exception) {
            return ExecResult.StartFailed(e.message ?: e.javaClass.simpleName)
        } ?: return ExecResult.StartFailed("couldn't bind the Shizuku service")
        val result = try {
            withContext(Dispatchers.IO) {
                bound.exec(arrayOf("/system/bin/sh", "-c", script))
            }
        } catch (e: Exception) {
            return ExecResult.StartFailed(e.message ?: e.javaClass.simpleName)
        }
        val code = result.getInt(PrivilegedService.KEY_CODE, -1)
        if (result.getBoolean(PrivilegedService.KEY_TIMED_OUT, false)) return ExecResult.TimedOut
        return ExecResult.Exit(
            code,
            result.getByteArray(PrivilegedService.KEY_OUT)?.toString(Charsets.UTF_8).orEmpty(),
            result.getByteArray(PrivilegedService.KEY_ERR)?.toString(Charsets.UTF_8).orEmpty(),
        )
    }

    /** The user service, bound once and kept until Shizuku goes away. */
    private suspend fun boundService(context: Context): IPrivilegedService? = bindLock.withLock {
        service ?: bind(context).also { service = it }
    }

    private suspend fun bind(context: Context): IPrivilegedService? = withContext(Dispatchers.Main) {
        withTimeoutOrNull(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        val bound = IPrivilegedService.Stub.asInterface(binder)
                        if (cont.isActive) cont.resume(bound) else service = bound
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        service = null
                    }
                }
                connection = conn
                val serviceArgs = Shizuku.UserServiceArgs(
                    ComponentName(context.packageName, PrivilegedService::class.java.name),
                )
                    .daemon(false)
                    .processNameSuffix("privileged")
                    .version(6)
                    .debuggable(false)
                args = serviceArgs
                runCatching { Shizuku.bindUserService(serviceArgs, conn) }
                    .onFailure { if (cont.isActive) cont.resume(null) }
            }
        }
    }

    private suspend fun execSuResult(
        su: String,
        script: String,
        timeoutMs: Long,
    ): ExecResult = withContext(Dispatchers.IO) {
        val process = try {
            // Without input the script goes down su's own stdin, which every su accepts.
            ProcessBuilder(su).start().also { started ->
                started.outputStream.bufferedWriter().use {
                    it.write(script)
                    it.write("\n")
                }
            }
        } catch (e: Exception) {
            return@withContext ExecResult.StartFailed(e.message ?: e.javaClass.simpleName)
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val readOut = pump(process.inputStream, out)
        val readErr = pump(process.errorStream, err)
        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            process.destroy()
            return@withContext ExecResult.StartFailed(e.message ?: e.javaClass.simpleName)
        }
        if (!finished) process.destroy()
        readOut.join(1000)
        readErr.join(1000)
        if (!finished) return@withContext ExecResult.TimedOut
        ExecResult.Exit(
            process.exitValue(),
            out.toString(Charsets.UTF_8.name()),
            err.toString(Charsets.UTF_8.name()),
        )
    }

    /**
     * Standard output when the command succeeded and said something, else null.
     * Null [su] runs through Shizuku; both paths keep their failure reason in [ExecResult].
     */
    suspend fun out(context: Context, su: String?, script: String): String? =
        execResult(context, su, script).let { result ->
            if (result.ok) result.out.trim().takeIf { it.isNotEmpty() } else null
        }

    suspend fun lines(context: Context, su: String?, script: String): List<String> =
        out(context, su, script)?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toList()
            ?: emptyList()

    /** A whole settings value, or null when the setting has never been written. */
    suspend fun setting(context: Context, su: String?, namespace: String, key: String): String? =
        out(context, su, "settings get ${com.daryan.tessera.core.shellQuote(namespace)} ${com.daryan.tessera.core.shellQuote(key)}")

    suspend fun putSetting(context: Context, su: String?, namespace: String, key: String, value: String): Boolean =
        exec(context, su, "settings put ${com.daryan.tessera.core.shellQuote(namespace)} ${com.daryan.tessera.core.shellQuote(key)} ${com.daryan.tessera.core.shellQuote(value)}")?.code == 0

    /** The human-readable reason [result] failed, for tools that report it to an agent. */
    fun failureMessage(result: ExecResult, timeoutMs: Long): String? = when (result) {
        is ExecResult.Exit -> result.failureText
        is ExecResult.StartFailed -> "Privileged command failed to start: ${result.message}"
        ExecResult.TimedOut -> "Privileged command timed out after $timeoutMs ms"
        ExecResult.NoBackend ->
            "No root or Shizuku access. Enable su, or start Shizuku and allow Tessera in Setup."
    }

    private fun ExecResult.legacy(): Exec? = when (this) {
        is ExecResult.Exit -> Exec(code, out, err)
        ExecResult.TimedOut -> Exec(124, "", failureText.orEmpty())
        // Unmigrated callers read null as "it didn't run"; a start failure is exactly that.
        is ExecResult.StartFailed, ExecResult.NoBackend -> null
    }

    /**
     * Drains a su pipe on its own thread. Closing the process from another thread ends the read
     * with an InterruptedIOException, which is normal shutdown; anything else is logged. An
     * uncaught exception here used to kill the whole app (bug report, BUG-2).
     */
    private fun pump(from: java.io.InputStream, to: java.io.OutputStream) = Thread {
        try {
            from.use { it.copyTo(to) }
        } catch (_: java.io.IOException) {
            // Stream closed while we were reading: the exec is over.
        } catch (t: Throwable) {
            android.util.Log.w("Tessera", "su output pump ended", t)
        }
    }.apply { start() }
}
