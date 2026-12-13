// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.x11

/** How [X11Actions.restartAtScale] applies a size. */
enum class ScaleRestart {
    /** At full resolution, at this size, from now on. */
    ALWAYS,
    /** At full resolution, at this size, until the app closes; then as it was saved. */
    THIS_SESSION,
    /** Back to a stretched screen, the slider live and kept, at this size from now on. */
    STRETCHED,
}
