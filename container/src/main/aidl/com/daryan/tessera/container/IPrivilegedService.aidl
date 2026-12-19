// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;

/**
 * Runs commands with the identity Shizuku has (root, or adb's shell) and reaches the platform
 * services that only that identity can call. Shizuku starts
 * [com.daryan.tessera.container.PrivilegedService] in its own process and hands this binder to
 * the app; [com.daryan.tessera.container.Privilege] is the only caller.
 */
interface IPrivilegedService {
    Bundle exec(in String[] argv) = 1;

    /** [exec], with [input] piped to the command's stdin (APK installs and pipes). */
    Bundle execWithInput(in String[] argv, in ParcelFileDescriptor input) = 2;

    /**
     * The privileged saved-network list with keys, as `ssid\u001fpassword\u001fsecurity` entries.
     * A Bundle with `ok` (boolean), `lines` (String[]), and `error` (String) when not ok.
     */
    Bundle wifiNetworks() = 3;

    /** Firewall chain state as 1 (enabled), 0 (disabled) or -1 (this platform has no getter). */
    int getFirewallChainEnabled(in int chain) = 4;

    /** Turns a firewall chain on or off; true when the platform took the call. */
    boolean setFirewallChainEnabled(in int chain, in boolean enabled) = 5;

    /** Firewall rule for a uid on a chain, or -1 when the platform has no getter. */
    int getUidFirewallRule(in int chain, in int uid) = 6;

    /** Sets a uid's firewall rule (0 default, 1 allow, 2 deny); true when the call went through. */
    boolean setUidFirewallRule(in int chain, in int uid, in int rule) = 7;

    /** Shizuku's reserved code for stopping the service. */
    void destroy() = 16777114;
}
