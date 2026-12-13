// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.input

import com.termux.x11.input.InputStub

enum class MouseButton(val stub: Int) {
    LEFT(InputStub.BUTTON_LEFT),
    RIGHT(InputStub.BUTTON_RIGHT),
    MIDDLE(InputStub.BUTTON_MIDDLE),
}
