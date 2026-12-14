// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** The scale maths a full-resolution app starts with; the parts that need no Context. */
class X11ScaleTest {
    @Test
    fun `a screen at the app's own scale needs no stretch`() {
        // Enlarged 200% and asked to look 200%: the X screen is the window's pixels, 100%.
        assertEquals(100, X11Scale.screenOverride(live = 200, uiScale = 200))
        assertEquals(100, X11Scale.screenOverride(live = 100, uiScale = 100))
    }

    @Test
    fun `only what is left over is stretched`() {
        // Enlarged 200% and asked to look 300%: the rest (150%) is the screen's stretch.
        assertEquals(150, X11Scale.screenOverride(live = 300, uiScale = 200))
        // Asked to look smaller than it enlarges: the screen follows the app down.
        assertEquals(50, X11Scale.screenOverride(live = 100, uiScale = 200))
    }

    @Test
    fun `a screen is never more than twice the window`() {
        assertEquals(50, X11Scale.screenOverride(live = 100, uiScale = 400))
        assertEquals(50, X11Scale.screenOverride(live = 10, uiScale = 100))
    }

    @Test
    fun `a ui scale of one hands the whole enlargement to the screen`() {
        // Nothing is drawn by the app itself, so the screen is shrunk to a fraction and stretched:
        // the kind of value a slider that starts at 100 never sends.
        assertEquals(10_000, X11Scale.screenOverride(live = 100, uiScale = 1))
        assertEquals(20_000, X11Scale.screenOverride(live = 200, uiScale = 1))
    }

    @Test
    fun `the slider never asks for more than twice the window`() {
        assertEquals(100, X11Scale.minLive(null))
        // 400% enlarged: below 200% the app's own scale already supersedes the slider.
        assertEquals(200, X11Scale.minLive(400))
        assertEquals(100, X11Scale.minLive(50))
        assertEquals(100, X11Scale.minLive(100))
    }
}
