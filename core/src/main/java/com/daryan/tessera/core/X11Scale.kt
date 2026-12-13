// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

/**
 * How big each app draws: the X screen is the window's size divided by a scale, in percent (250
 * makes a 1440-pixel-wide window a 576-pixel screen, so everything is 2.5 times as big). Each
 * app keeps its own, set from its window's panel; without one it follows Termux:X11's display
 * setting, which the launcher sets from the phone's density.
 */
object X11Scale {
    const val MIN = 100
    const val MAX = 400
    private const val PREFS = "x11_scale"

    /** The display setting's scale, which apps without their own use. */
    fun default(c: android.content.Context): Int =
        c.getSharedPreferences("${c.packageName}_preferences", android.content.Context.MODE_PRIVATE).getInt("displayScale", 100)

    /** [appId]'s own scale, or null when it follows the default. */
    fun forApp(c: android.content.Context, appId: String): Int? =
        c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getInt(appId, 0).takeIf { it > 0 }

    /** Sets [appId]'s scale; null goes back to the default. */
    fun set(c: android.content.Context, appId: String, percent: Int?) =
        c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().apply {
            if (percent == null) remove(appId) else putInt(appId, percent.coerceIn(MIN, MAX))
        }.apply()

    /**
     * Whether [appId] draws at the window's full resolution, its interface enlarged by its scale
     * ([com.daryan.tessera.container.Session.uiScale]), rather than on a smaller screen that is
     * stretched. Sharper, but the app must start again for it, and not every app enlarges all
     * of itself.
     */
    fun fullResolution(c: android.content.Context, appId: String): Boolean =
        c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getBoolean(FULL + appId, false)

    fun setFullResolution(c: android.content.Context, appId: String, on: Boolean) =
        c.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit().putBoolean(FULL + appId, on).apply()

    /** The interface scale a session of [appId] starts with: its scale at full resolution, else null. */
    fun uiScaleFor(c: android.content.Context, appId: String): Int? =
        if (fullResolution(c, appId)) forApp(c, appId) ?: default(c) else null

    /**
     * The X screen's scale for an app that enlarges itself by [uiScale] and should look [live]
     * percent large: only what's left over is stretched, so at [uiScale] its pixels are the
     * window's. Below 100 the screen is larger than the window and shrunk to fit it.
     */
    fun screenOverride(live: Int, uiScale: Int): Int =
        (live * 100 / uiScale.coerceAtLeast(1)).coerceAtLeast(MIN_OVERRIDE)

    /** The lowest the slider goes: at full resolution, no X screen over twice the window's size. */
    fun minLive(uiScale: Int?): Int = uiScale?.let { maxOf(MIN, (it * MIN_OVERRIDE + 99) / 100) } ?: MIN

    private const val MIN_OVERRIDE = 50

    /** Key prefix of the full-resolution switches, apart from the apps' scales (ints). */
    private const val FULL = "full/"
}
