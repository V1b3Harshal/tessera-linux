// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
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

    /**
     * Installs the APK whose bytes are [apk] ([size] of them) with `pm install`, through su when
     * there is one and Shizuku otherwise. The descriptor is consumed: the caller closes it.
     *
     * The bytes go over a pipe rather than a path, because neither identity can read a file in
     * the app's private storage: `pm install -S` reads the APK from stdin, which both paths have.
     */
    suspend fun install(
        context: Context,
        su: String?,
        apk: ParcelFileDescriptor,
        size: Long,
        flags: List<String> = emptyList(),
    ): Exec? {
        if (su != null) {
            val command = "pm install " + flags.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" } +
                " -S $size"
            return execSu(su, command, 10 * 60_000, apk)
        }
        val state = shizukuState(context)
        if (state != ShizukuState.Root && state != ShizukuState.Shell) return null
        val bound = runCatching { boundService(context) }.getOrNull() ?: return null
        val argv = arrayOf("/system/bin/pm", "install", *flags.toTypedArray(), "-S", size.toString())
        val result = withContext(Dispatchers.IO) {
            runCatching { bound.execWithInput(argv, apk) }.getOrNull()
        } ?: return null
        return Exec(
            result.getInt(PrivilegedService.KEY_CODE, -1),
            result.getByteArray(PrivilegedService.KEY_OUT)?.toString(Charsets.UTF_8).orEmpty(),
            result.getByteArray(PrivilegedService.KEY_ERR)?.toString(Charsets.UTF_8).orEmpty(),
        )
    }

    // ---- Labs: the hidden calls the shell can make ---------------------------------

    /** The saved wifi networks with their keys, through the privileged wifi service. */
    suspend fun wifiNetworks(context: Context, su: String?): String? {
        if (su != null) return null
        val bound = service(context) ?: return null
        return withContext(Dispatchers.IO) {
            runCatching { bound.wifiNetworks() }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
    }

    private suspend fun service(context: Context): IPrivilegedService? {
        val state = shizukuState(context)
        if (state != ShizukuState.Root && state != ShizukuState.Shell) return null
        return runCatching { boundService(context) }.getOrNull()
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
                    .version(3)
                    .debuggable(false)
                args = serviceArgs
                runCatching { Shizuku.bindUserService(serviceArgs, conn) }
                    .onFailure { if (cont.isActive) cont.resume(null) }
            }
        }
    }

    private suspend fun execSu(
        su: String,
        script: String,
        timeoutMs: Long,
        stdin: ParcelFileDescriptor? = null,
    ): Exec? = execSuResult(su, script, timeoutMs, stdin).legacy()

    private suspend fun execSuResult(
        su: String,
        script: String,
        timeoutMs: Long,
        stdin: ParcelFileDescriptor? = null,
    ): ExecResult = withContext(Dispatchers.IO) {
        val process = try {
            // Without input the script goes down su's own stdin, which every su accepts; the
            // installer needs that pipe for the APK, so there the script is passed with -c.
            if (stdin == null) {
                ProcessBuilder(su).start().also { started ->
                    started.outputStream.bufferedWriter().use {
                        it.write(script)
                        it.write("\n")
                    }
                }
            } else {
                ProcessBuilder(su, "-c", script).start()
            }
        } catch (e: Exception) {
            return@withContext ExecResult.StartFailed(e.message ?: e.javaClass.simpleName)
        }
        val feed = stdin?.let { apk ->
            Thread {
                runCatching { ParcelFileDescriptor.AutoCloseInputStream(apk).use { it.copyTo(process.outputStream) } }
                runCatching { process.outputStream.close() }
            }.apply { start() }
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
        feed?.join(1000)
        if (!finished) return@withContext ExecResult.TimedOut
        ExecResult.Exit(
            process.exitValue(),
            out.toString(Charsets.UTF_8.name()),
            err.toString(Charsets.UTF_8.name()),
        )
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
