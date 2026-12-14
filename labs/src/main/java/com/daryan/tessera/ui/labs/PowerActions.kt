// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

// ---- power --------------------------------------------------------------------------

public data class PowerAction(val title: String, val detail: String, val command: String, val rootOnly: Boolean = false)

public val powerActions = listOf(
    PowerAction("Reboot", "Restart the phone", "svc power reboot"),
    PowerAction("Recovery", "Reboot into recovery", "svc power reboot recovery"),
    PowerAction("Bootloader", "Reboot into the bootloader", "svc power reboot bootloader"),
    PowerAction("Power off", "Turn the phone off", "svc power shutdown"),
    PowerAction("Soft reboot", "Restart Android without the kernel", "setprop ctl.restart zygote", rootOnly = true),
    PowerAction("Restart System UI", "Bring back a status bar that stopped drawing", "pkill -f com.android.systemui", rootOnly = true),
    PowerAction("Screen off", "Put the display to sleep; the power button wakes it", "input keyevent 223"),
)
