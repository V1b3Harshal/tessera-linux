// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import android.content.Context
import android.graphics.Typeface
import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The terminal's typeface. */
enum class TerminalFont(val label: String) {
    /** Bundled Nerd Font: full icon and powerline coverage for agent and TUI programs. */
    JETBRAINS("JetBrains Mono"),
    SYSTEM("System mono"),
}

/**
 * Colour schemes, laid out like a Termux colours.properties: 16 ANSI slots, a foreground, a
 * background and a cursor. The 6x6x6 cube and the greys stay xterm's so scripts keep their colours.
 */
enum class TerminalTheme(
    val label: String,
    val background: Long,
    val foreground: Long,
    val cursor: Long,
    val palette: LongArray,
) {
    CATPPUCCIN("Catppuccin", 0xFF1E1E2E, 0xFFCDD6F4, 0xFFF5E0DC, longArrayOf(
        0xFF45475A, 0xFFF38BA8, 0xFFA6E3A1, 0xFFF9E2AF, 0xFF89B4FA, 0xFFF5C2E7, 0xFF94E2D5, 0xFFBAC2DE,
        0xFF585B70, 0xFFF38BA8, 0xFFA6E3A1, 0xFFF9E2AF, 0xFF89B4FA, 0xFFF5C2E7, 0xFF94E2D5, 0xFFA6ADC8,
    )),
    TOKYO_NIGHT("Tokyo Night", 0xFF1A1B26, 0xFFC0CAF5, 0xFFC0CAF5, longArrayOf(
        0xFF15161E, 0xFFF7768E, 0xFF9ECE6A, 0xFFE0AF68, 0xFF7AA2F7, 0xFFBB9AF7, 0xFF7DCFFF, 0xFFA9B1D6,
        0xFF414868, 0xFFF7768E, 0xFF9ECE6A, 0xFFE0AF68, 0xFF7AA2F7, 0xFFBB9AF7, 0xFF7DCFFF, 0xFFC0CAF5,
    )),
    DRACULA("Dracula", 0xFF282A36, 0xFFF8F8F2, 0xFFF8F8F2, longArrayOf(
        0xFF21222C, 0xFFFF5555, 0xFF50FA7B, 0xFFF1FA8C, 0xFFBD93F9, 0xFFFF79C6, 0xFF8BE9FD, 0xFFF8F8F2,
        0xFF6272A4, 0xFFFF6E6E, 0xFF69FF94, 0xFFFFFFA5, 0xFFD6ACFF, 0xFFFF92DF, 0xFFA4FFFF, 0xFFFFFFFF,
    )),
    NORD("Nord", 0xFF2E3440, 0xFFD8DEE9, 0xFFD8DEE9, longArrayOf(
        0xFF3B4252, 0xFFBF616A, 0xFFA3BE8C, 0xFFEBCB8B, 0xFF81A1C1, 0xFFB48EAD, 0xFF88C0D0, 0xFFE5E9F0,
        0xFF4C566A, 0xFFBF616A, 0xFFA3BE8C, 0xFFEBCB8B, 0xFF81A1C1, 0xFFB48EAD, 0xFF8FBCBB, 0xFFECEFF4,
    )),
    GRUVBOX("Gruvbox", 0xFF282828, 0xFFEBDBB2, 0xFFEBDBB2, longArrayOf(
        0xFF282828, 0xFFCC241D, 0xFF98971A, 0xFFD79921, 0xFF458588, 0xFFB16286, 0xFF689D6A, 0xFFA89984,
        0xFF928374, 0xFFFB4934, 0xFFB8BB26, 0xFFFABD2F, 0xFF83A598, 0xFFD3869B, 0xFF8EC07C, 0xFFEBDBB2,
    )),
    ONE_DARK("One Dark", 0xFF282C34, 0xFFABB2BF, 0xFF528BFF, longArrayOf(
        0xFF282C34, 0xFFE06C75, 0xFF98C379, 0xFFE5C07B, 0xFF61AFEF, 0xFFC678DD, 0xFF56B6C2, 0xFFABB2BF,
        0xFF5C6370, 0xFFE06C75, 0xFF98C379, 0xFFE5C07B, 0xFF61AFEF, 0xFFC678DD, 0xFF56B6C2, 0xFFFFFFFF,
    )),
    SOLARIZED("Solarized", 0xFF002B36, 0xFF839496, 0xFF93A1A1, longArrayOf(
        0xFF073642, 0xFFDC322F, 0xFF859900, 0xFFB58900, 0xFF268BD2, 0xFFD33682, 0xFF2AA198, 0xFFEEE8D5,
        0xFF002B36, 0xFFCB4B16, 0xFF586E75, 0xFF657B83, 0xFF839496, 0xFF6C71C4, 0xFF93A1A1, 0xFFFDF6E3,
    )),
}

/** How a terminal draws: its typeface, colours and text size. */
data class TerminalStyle(
    val font: TerminalFont = TerminalFont.JETBRAINS,
    val theme: TerminalTheme = TerminalTheme.CATPPUCCIN,
    val sizeDp: Float = 13f,
)

/**
 * One style for every session: new emulators copy it when they're created, and open ones copy it
 * when it changes. Process-wide, so the terminal screen and Settings share it without plumbing.
 */
object TerminalSettings {
    private const val PREFS = "launcher"
    private const val KEY_FONT = "terminal_font"
    private const val KEY_THEME = "terminal_theme"
    private const val KEY_SIZE = "terminal_size"

    private val _style = MutableStateFlow(TerminalStyle())
    val style: StateFlow<TerminalStyle> = _style

    private var loaded: Typeface? = null

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = TerminalStyle(
            font = TerminalFont.entries.firstOrNull { it.name == p.getString(KEY_FONT, null) } ?: TerminalFont.JETBRAINS,
            theme = TerminalTheme.entries.firstOrNull { it.name == p.getString(KEY_THEME, null) } ?: TerminalTheme.CATPPUCCIN,
            sizeDp = p.getFloat(KEY_SIZE, 13f),
        )
        _style.value = saved
        paint(saved.theme)
        loaded = null
    }

    fun setFont(context: Context, font: TerminalFont) {
        save(context, _style.value.copy(font = font), KEY_FONT, font.name)
        loaded = null
    }

    fun setTheme(context: Context, theme: TerminalTheme) {
        paint(theme)
        save(context, _style.value.copy(theme = theme), KEY_THEME, theme.name)
    }

    fun setSize(context: Context, sizeDp: Float) {
        val size = sizeDp.coerceIn(9f, 22f)
        if (size == _style.value.sizeDp) return
        save(context, _style.value.copy(sizeDp = size), KEY_SIZE, size)
    }

    private fun save(context: Context, style: TerminalStyle, key: String, value: Any) {
        _style.value = style
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        when (value) {
            is String -> p.putString(key, value)
            is Float -> p.putFloat(key, value)
        }
        p.apply()
    }

    /** The chosen typeface, or null for the platform's monospace. */
    fun typeface(context: Context): Typeface? = when (_style.value.font) {
        TerminalFont.SYSTEM -> Typeface.MONOSPACE
        TerminalFont.JETBRAINS -> loaded ?: runCatching {
            Typeface.createFromAsset(context.assets, "fonts/JetBrainsMonoNerdFontMono-Regular.ttf")
        }.getOrNull()?.also { loaded = it }
    }

    private fun paint(theme: TerminalTheme) {
        val colors = TerminalColors.COLOR_SCHEME.mDefaultColors
        theme.palette.forEachIndexed { i, c -> colors[i] = c.toInt() }
        colors[TextStyle.COLOR_INDEX_FOREGROUND] = theme.foreground.toInt()
        colors[TextStyle.COLOR_INDEX_BACKGROUND] = theme.background.toInt()
        colors[TextStyle.COLOR_INDEX_CURSOR] = theme.cursor.toInt()
    }
}
