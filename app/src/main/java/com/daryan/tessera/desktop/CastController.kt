// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.desktop

import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.widget.Toast
import com.daryan.tessera.CastPresentation
import com.daryan.tessera.CastTarget
import com.termux.x11.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A cast in progress, to the display named [display]. */
data class CastState(val display: String)

/**
 * The app's picture on another screen: what it can be shown on, and the presentation itself.
 *
 * A cast is a second surface onto the same X screen, so the window that starts one stops taking
 * touches and the presentation's own view takes them instead; the activity reads [view] for
 * that. What the controller can't do is touch the activity's keyboard surfaces, so those come
 * in as callbacks.
 */
class CastController(
    private val host: MainActivity,
    private val hideWindowKeyboard: () -> Unit,
    private val closeProxyKeyboard: () -> Unit,
) {
    private var cast: CastPresentation? = null
    private val castState = MutableStateFlow<CastState?>(null)
    private val castTargets = MutableStateFlow<List<CastTarget>>(emptyList())
    private val displays get() = checkNotNull(host.getSystemService(DisplayManager::class.java))

    val state: StateFlow<CastState?> get() = castState
    val targets: StateFlow<List<CastTarget>> get() = castTargets
    val view get() = cast?.view

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) { castTargets.value = currentTargets() }
        override fun onDisplayRemoved(displayId: Int) { castTargets.value = currentTargets() }
        override fun onDisplayChanged(displayId: Int) { castTargets.value = currentTargets() }
    }

    /** Keeps [targets] to the displays there are to cast to; a cast ends with its display. */
    fun followDisplays() {
        castTargets.value = currentTargets()
        displays.registerDisplayListener(displayListener, null)
    }

    private fun currentTargets(): List<CastTarget> =
        displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
            .filter { it.displayId != Display.DEFAULT_DISPLAY }
            .map { d ->
                val mode = d.mode
                CastTarget(d.displayId, d.name, "${mode.physicalWidth}×${mode.physicalHeight}")
            }

    fun startCast(displayId: Int) {
        if (cast != null) return
        val display = displays.getDisplay(displayId) ?: return
        val connection = host.takeDisplayConnection() ?: run {
            Toast.makeText(host, "The app's display isn't ready yet", Toast.LENGTH_SHORT).show()
            return
        }
        val presentation = CastPresentation(host, display, connection)
        presentation.setOnDismissListener { if (cast === presentation) endCast() }
        try {
            presentation.show()
        } catch (e: Exception) {
            Log.w("X11Window", "couldn't cast to ${display.name}", e)
            runCatching { connection.close() }
            host.reclaimDisplayConnection()
            Toast.makeText(host, "Couldn't show the app on ${display.name}", Toast.LENGTH_SHORT).show()
            return
        }
        cast = presentation
        hideWindowKeyboard()
        castState.value = CastState(display.name)
    }

    /** Ends the cast, if there is one, and shows the app on the phone again. */
    fun endCast() {
        val presentation = cast ?: return
        cast = null
        closeProxyKeyboard()
        runCatching { presentation.dismiss() }
        host.reclaimDisplayConnection()
        castState.value = null
    }

    /** The window is going away: end the cast and stop hearing about displays. */
    fun destroy() {
        endCast()
        runCatching { displays.unregisterDisplayListener(displayListener) }
    }
}
