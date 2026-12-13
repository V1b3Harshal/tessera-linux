// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.x11

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import com.daryan.tessera.LauncherContainer
import com.daryan.tessera.container.ChrootBackend
import com.daryan.tessera.container.HostDevices
import com.daryan.tessera.container.UsbBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What this app can do with a connected USB device, as the dock shows it. */
enum class UsbState(val label: String) {
    IN_USE("Shared with this app"),
    NEXT_LAUNCH("Shared from the app's next start"),
    NOT_SHARED("Not shared with this app"),
}

/** One connected USB device and what the app that owns this window may do with it. */
data class UsbEntry(val path: String, val label: String, val detail: String, val state: UsbState)

/**
 * The phone's USB devices as one window sees them.
 *
 * The list is per window because sharing is per app: a device is "shared" only if the running
 * session's manifest grants it, and whether it is already open depends on that session's engine
 * (PRoot gets the fds opened at launch, chroot the device node). The receiver is exported
 * because attach/detach come from the system, not from this app.
 */
internal class UsbTracker(
    private val context: Context,
    private val sessionTag: () -> String?,
    private val container: LauncherContainer,
) {
    private val _devices = MutableStateFlow<List<UsbEntry>>(emptyList())
    val devices: StateFlow<List<UsbEntry>> = _devices

    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refresh()
        }
    }

    /** Starts following the system's USB broadcasts; calling it twice is harmless. */
    fun start() {
        refresh()
        if (registered) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        registered = true
    }

    fun stop() {
        if (!registered) return
        runCatching { context.unregisterReceiver(receiver) }
        registered = false
    }

    /** Re-reads the list, e.g. when the window comes back to the front. */
    fun refresh() {
        _devices.value = current()
    }

    private fun current(): List<UsbEntry> {
        val running = sessionTag()?.let { container.sessions.forWindowTag(it) }
        val granted = running?.app?.permissions?.devices.orEmpty()
        return HostDevices.list(context).filter { it.path.startsWith(UsbBridge.USB_PATH) }.map { d ->
            val state = when {
                running == null || d.path !in granted -> UsbState.NOT_SHARED
                // PRoot apps get what was opened for them at launch; chroot apps the device itself.
                d.path in running.session.usbFds || running.backend == ChrootBackend.NAME -> UsbState.IN_USE
                else -> UsbState.NEXT_LAUNCH
            }
            UsbEntry(d.path, d.label, d.detail, state)
        }
    }
}
