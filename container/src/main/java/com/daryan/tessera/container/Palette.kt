// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import android.content.res.Configuration

/**
 * The colors Linux apps are themed with: Android's Material color scheme, named the way the
 * toolkits' themes name their colors (libadwaita's, which adw-gtk3 shares). Colors are 0xRRGGBB.
 */
data class Palette(
    val dark: Boolean,
    /** Buttons and selections that stand out, and text on them. */
    val accent: Int,
    val onAccent: Int,
    /** The window's background and text. */
    val window: Int,
    val onWindow: Int,
    /** Content areas: lists, text views, grids. */
    val view: Int,
    /** Header bars and toolbars. */
    val headerbar: Int,
    val sidebar: Int,
    val card: Int,
    /** Popovers, menus and dialogs. */
    val popover: Int,
    val border: Int,
    val error: Int,
    val onError: Int,
) {
    companion object {
        /** An imported Linux theme's colors as a palette (its light or dark from its background). */
        fun from(theme: LinuxTheme) = theme.colors.let { c ->
            Palette(
                dark = theme.dark,
                accent = c.accent,
                onAccent = c.onAccent,
                window = c.background,
                onWindow = c.foreground,
                view = c.view,
                headerbar = c.headerbar,
                sidebar = c.background,
                card = c.view,
                popover = c.background,
                border = GtkThemeReader.mix(c.foreground, c.background, 0.8),
                error = 0xE01B24,
                onError = 0xFFFFFF,
            )
        }

        /** Whether Android is in dark mode now, or [mode] says which. */
        fun isDark(context: Context, mode: ColorMode) = when (mode) {
            ColorMode.DARK -> true
            ColorMode.LIGHT -> false
            ColorMode.SYSTEM -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        }
    }
}

/**
 * Where the app's own colors come from.
 *
 * The launcher draws with Material's scheme, which carries the wallpaper's colors on Android 12+
 * — that lives in Compose, which the runtime layer does not have. So the runtime asks for a
 * palette when it writes a session's theme, and the launcher answers with the scheme it is drawing.
 */
fun interface PaletteSource {
    /** The palette for a [dark] ground; [dynamic] asks for the phone's own colors. */
    fun palette(dark: Boolean, dynamic: Boolean): Palette
}
