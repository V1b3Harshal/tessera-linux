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

    /** Creates and releases a small virtual display so `device.profile` can report support. */
    Bundle vdisplayProbe() = 8;

    /**
     * Creates a virtual display owned by this service process; returns `display` (always > 0),
     * width, height, density and `ok`. Display 0 is never returned.
     */
    Bundle vdisplayCreate(in int width, in int height, in int density) = 9;

    /** Launches a package or package/activity on a Tessera-owned display and verifies placement. */
    Bundle vdisplayLaunch(in int displayId, in String component) = 10;

    /** Accessibility hierarchy of a Tessera-owned display as uiautomator-style XML. */
    Bundle vdisplayTree(in int displayId, in int maxNodes, in int timeoutMs) = 11;

    /** Taps (x, y) on a Tessera-owned display through IInputManager; display 0 is refused. */
    Bundle vdisplayTap(in int displayId, in int x, in int y) = 12;

    /** Swipes between two points on a Tessera-owned display over durationMs. */
    Bundle vdisplaySwipe(
        in int displayId, in int x1, in int y1, in int x2, in int y2, in int durationMs
    ) = 13;

    /** Sets text on the focused editable field of a Tessera-owned display. */
    Bundle vdisplayText(in int displayId, in String value) = 14;

    /** Sends a key code to a Tessera-owned display. */
    Bundle vdisplayKey(in int displayId, in int keyCode) = 15;

    /** Captures a PNG screenshot of a Tessera-owned display (bounded bytes). */
    Bundle vdisplayScreenshot(in int displayId, in int maxDim) = 16;

    /** Releases a Tessera-owned display; display 0 is refused. */
    Bundle vdisplayRelease(in int displayId) = 17;

    /** Lists the virtual displays currently owned by this service as `id\\tw\\th\\td` lines. */
    Bundle vdisplayList() = 18;

    /** Captures a PNG of the real screen (display 0), scaled to maxDim and byte-capped. */
    Bundle screenScreenshot(in int maxDim) = 19;

    /**
     * Force-stops [packageName] on a Tessera-owned display; when [packageName] is blank, stops every
     * app task currently on that display. Display 0 is refused.
     */
    Bundle vdisplayCloseApp(in int displayId, in String packageName) = 20;

    /** Shizuku's reserved code for stopping the service. */
    void destroy() = 16777114;
}
