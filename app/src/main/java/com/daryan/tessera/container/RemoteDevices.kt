// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import com.daryan.tessera.LauncherContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** A second Android device this phone can drive through adb. */
@Serializable
data class RemoteDevice(
    val serial: String,
    val name: String = serial,
    /** host:port for wireless devices; empty for USB. */
    val address: String = "",
    /** "wireless" or "usb". */
    val transport: String = "wireless",
    val lastSeen: Long = 0,
)

@Serializable
data class RemoteDeviceState(
    val devices: List<RemoteDevice> = emptyList(),
    /** Serial used when a tool does not name one. */
    val default: String? = null,
)

/**
 * Controls other Android devices from this phone through the adb already inside the Linux
 * system. Wireless debugging pairs with a code (Android 11+); USB appears when the chroot
 * shares /dev/bus/usb. The Linux side keeps the adb keys, so pairing survives app restarts.
 */
class RemoteDevices(
    private val context: Context,
    private val container: LauncherContainer,
) {
    data class Outcome(val code: Int, val out: String, val err: String) {
        val ok get() = code == 0
        val text get() = out.ifBlank { err }
    }

    private val file = File(context.filesDir, "remote-devices.json")
    private val _state = MutableStateFlow(load())
    val state: StateFlow<RemoteDeviceState> = _state

    /** The adb path inside the Linux system; Debian's package puts it here. */
    private val adb = "/usr/bin/adb"

    /** Runs one adb command inside Linux, as the app's user, with network access. */
    suspend fun adb(args: List<String>, timeoutMs: Long = 120_000): Outcome = withContext(Dispatchers.IO) {
        val backend = backend() ?: return@withContext Outcome(
            -1, "", "Linux isn't installed. Install it in Setup, then install adb in it.",
        )
        val app = PermissionManifest(
            id = "remote-adb",
            name = "Remote adb",
            exec = listOf("/bin/bash", "--noprofile", "--norc"),
            // USB devices show up in Linux when root can share /dev/bus/usb; the rest is loopback.
            permissions = Permissions(network = true, usb = true),
        )
        val shell = runCatching {
            GuestShell.start(backend, container.paths, app, "remote-adb")
        }.getOrElse { return@withContext Outcome(-1, "", it.message ?: "Couldn't start Linux") }
        try {
            val probe = shell.run("command -v $adb || command -v adb")
            val binary = probe.text.trim().lineSequence().lastOrNull { it.isNotBlank() }
                ?: return@withContext Outcome(127, "", "adb isn't installed in Linux. Install the adb package in Setup.")
            val command = buildString {
                append(binary)
                args.forEach { append(' '); append(shellQuote(it)) }
            }
            val result = shell.run(command)
            Outcome(result.status, result.text.take(200_000), result.err.take(20_000))
        } catch (e: Exception) {
            Outcome(-1, "", e.message ?: "adb failed")
        } finally {
            shell.close()
        }
    }

    /** `adb devices -l`, parsed into the connected serials. */
    suspend fun connected(): Outcome {
        val result = adb(listOf("devices", "-l"))
        if (!result.ok) return result
        val serials = result.out.lineSequence()
            .drop(1)
            .mapNotNull { line ->
                val parts = line.trim().split(Regex("\\s+"))
                parts.takeIf { it.size >= 2 && it[1] == "device" }?.first()
            }
            .filter { it.isNotBlank() }
            .toList()
        remember(serials, result.out)
        return result
    }

    suspend fun pair(host: String, pairingPort: Int, code: String, connectPort: Int = 0): Outcome {
        val paired = adb(listOf("pair", "$host:$pairingPort", code.trim()), timeoutMs = 60_000)
        if (!paired.ok) return paired
        // Wireless debugging shows a different port for connecting than for pairing.
        val port = if (connectPort > 0) connectPort else pairingPort
        return connect(host, port)
    }

    suspend fun connect(host: String, port: Int): Outcome {
        val result = adb(listOf("connect", "$host:$port"), timeoutMs = 45_000)
        if (result.ok) {
            val serial = result.out.lineSequence().firstOrNull { it.contains("connected to") }
                ?.substringAfter("connected to")?.trim()?.takeIf { it.isNotBlank() }
                ?: "$host:$port"
            save(
                RemoteDevice(
                    serial = serial,
                    name = serial,
                    address = "$host:$port",
                    transport = "wireless",
                    lastSeen = System.currentTimeMillis(),
                ),
            )
        }
        return result
    }

    suspend fun disconnect(serial: String): Outcome {
        val result = adb(listOf("disconnect", serial))
        if (result.ok) edit { state -> state.copy(devices = state.devices.filterNot { it.serial == serial }, default = state.default?.takeIf { it != serial }) }
        return result
    }

    /** Forgets [serial] here; adb's own key and connection are left alone. */
    fun forget(serial: String) = edit { state ->
        state.copy(devices = state.devices.filterNot { it.serial == serial }, default = state.default?.takeIf { it != serial })
    }

    fun setDefault(serial: String?) = edit { it.copy(default = serial) }

    /** The serial a tool should use: the one it named, the default, or the only device. */
    fun serial(named: String? = null): String? =
        named?.takeIf { it.isNotBlank() }
            ?: _state.value.default
            ?: _state.value.devices.singleOrNull()?.serial

    private fun remember(serials: List<String>, raw: String) {
        if (serials.isEmpty()) return
        edit { state ->
            val known = state.devices.associateBy { it.serial }
            val updated = serials.map { serial ->
                known[serial]?.copy(lastSeen = System.currentTimeMillis())
                    ?: RemoteDevice(serial = serial, name = serial, transport = if (serial.contains(':')) "wireless" else "usb", lastSeen = System.currentTimeMillis())
            }
            state.copy(
                devices = updated,
                default = state.default?.takeIf { d -> updated.any { it.serial == d } } ?: updated.singleOrNull()?.serial,
            )
        }
    }

    private fun save(device: RemoteDevice) = edit { state ->
        val devices = state.devices.filterNot { it.serial == device.serial } + device
        state.copy(devices = devices, default = state.default ?: device.serial)
    }

    private fun edit(f: (RemoteDeviceState) -> RemoteDeviceState) {
        _state.update(f)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(RemoteDeviceState.serializer(), _state.value))
        }
    }

    private fun load(): RemoteDeviceState = runCatching {
        json.decodeFromString(RemoteDeviceState.serializer(), file.readText())
    }.getOrDefault(RemoteDeviceState())

    /** The Linux backend to run adb in: chroot when root is available, PRoot otherwise. */
    private fun backend(): ContainerBackend? {
        val su = HostProbe.SU_PATHS.firstOrNull { File(it).exists() }
        if (su != null && container.paths.chrootRootfs.exists()) return container.chroot(su)
        if (container.paths.prootRootfs.exists()) return container.proot()
        return null
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    }
}
