// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;

/**
 * Runs commands with the identity Shizuku has (root, or adb's shell). Shizuku starts
 * [com.daryan.tessera.container.PrivilegedService] in its own process and hands this binder to
 * the app; [com.daryan.tessera.container.Privilege] is the only caller.
 */
interface IPrivilegedService {
    Bundle exec(in String[] argv) = 1;

    /** [exec], with [input] piped to the command's stdin (Labs' APK installer). */
    Bundle execWithInput(in String[] argv, in ParcelFileDescriptor input) = 2;

    /**
     * The saved wifi networks, one per line as `ssid\u001fpassword\u001fsecurity`.
     *
     * The privileged wifi list is a hidden service call, so it is made here, where the identity
     * is the shell's; an app asking would only get the redacted public list.
     */
    String wifiNetworks() = 3;

    /** Shizuku's reserved code for stopping the service. */
    void destroy() = 16777114;
}
