// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.x11

/** Termux:X11's touchMode preference values. */
enum class TouchMode(val pref: String, val label: String, val detail: String) {
    DIRECT("3", "Direct touch", "Like a phone app: tap, swipe to scroll, pinch to zoom."),
    TOUCHPAD("1", "Touchpad", "The screen is a touchpad: move a pointer, tap to click, two fingers to scroll."),
    SIMULATED("2", "Touchscreen mouse", "Taps click where you touch, drag to drag. For apps without touch support."),
}

/**
 * How fingers drive every Linux window: Termux:X11's settings, which each window reads (and
 * follows live). Set from the launcher's side menu or a window's own panel.
 */
object X11Input {
    private fun prefs(c: android.content.Context) =
        c.getSharedPreferences("${c.packageName}_preferences", android.content.Context.MODE_PRIVATE)

    fun mode(c: android.content.Context): TouchMode {
        val v = prefs(c).getString("touchMode", TouchMode.DIRECT.pref)
        return TouchMode.entries.firstOrNull { it.pref == v } ?: TouchMode.DIRECT
    }

    fun setMode(c: android.content.Context, mode: TouchMode) = prefs(c).edit().putString("touchMode", mode.pref).apply()

    // Termux:X11 has one mode for every window. Apps differ (GTK 4 apps take touch, an old game
    // only clicks), so each may keep its own, put in force as its window comes to the front (#22).
    private fun own(c: android.content.Context) = c.getSharedPreferences("x11_input", android.content.Context.MODE_PRIVATE)

    private fun named(name: String?) = TouchMode.entries.firstOrNull { it.name == name }

    /** The mode of apps without their own: the side menu's choice. */
    fun defaultMode(c: android.content.Context): TouchMode = named(own(c).getString(DEFAULT, null)) ?: mode(c)

    fun setDefaultMode(c: android.content.Context, mode: TouchMode) {
        own(c).edit().putString(DEFAULT, mode.name).apply()
        setMode(c, mode)
    }

    /** [appId]'s own mode, or null when it follows the default. */
    fun forApp(c: android.content.Context, appId: String): TouchMode? = named(own(c).getString(APP + appId, null))

    /** Gives [appId] its own mode, in force at once; null goes back to the default. */
    fun setForApp(c: android.content.Context, appId: String, mode: TouchMode?) {
        val edit = own(c).edit()
        // What's in force now is the default, until an app's own replaces it there.
        if (!own(c).contains(DEFAULT)) edit.putString(DEFAULT, mode(c).name)
        if (mode == null) edit.remove(APP + appId) else edit.putString(APP + appId, mode.name)
        edit.apply()
        apply(c, appId)
    }

    /** Puts [appId]'s mode in force, as its window comes to the front. */
    fun apply(c: android.content.Context, appId: String?) {
        val wanted = appId?.let { forApp(c, it) } ?: defaultMode(c)
        if (wanted != mode(c)) setMode(c, wanted)
    }

    private const val DEFAULT = "default"
    private const val APP = "app/"

    /** Touch and hold right-clicks in the pointer modes (Termux:X11's longPressRightClick). */
    fun longPressRightClick(c: android.content.Context) = prefs(c).getBoolean("longPressRightClick", true)

    fun setLongPressRightClick(c: android.content.Context, on: Boolean) =
        prefs(c).edit().putBoolean("longPressRightClick", on).apply()
}
