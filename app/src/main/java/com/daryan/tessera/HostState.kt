// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import com.daryan.tessera.container.ContainerPaths
import com.daryan.tessera.container.HostStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.daryan.tessera.core.BackendMode

/**
 * Which engine this phone runs Linux with, and what the last probe found.
 *
 * The rule worth keeping in one place: the mode follows the system that is really installed
 * (a reinstalled app starts on PRoot with no memory of the system an earlier copy left under
 * `/data/local`), unless the user picked one in Setup - then nothing moves it.
 *
 * [save] persists a mode change; [choose] marks it as the user's, [adopt] as a following of what
 * was found. No Android types, so the rules are pinned by a test rather than by a phone.
 */
internal class HostState(
    initial: BackendMode,
    userChose: Boolean = false,
    private val save: (mode: BackendMode, chosen: Boolean) -> Unit = { _, _ -> },
) {
    private val _mode = MutableStateFlow(initial)
    val mode: StateFlow<BackendMode> = _mode

    private val _status = MutableStateFlow<HostStatus?>(null)
    val status: StateFlow<HostStatus?> = _status

    /** Whether Setup's pick is the user's own; the probe must not override it. */
    var chosen: Boolean = userChose
        private set

    /** The probe is running: nothing is known about this phone until it answers. */
    fun beginProbe() {
        _status.value = null
    }

    /** Records what the probe found, and follows the engine that is really installed. */
    fun observed(found: HostStatus) {
        _status.value = found
        if (chosen) return
        when {
            _mode.value == BackendMode.PROOT && !found.prootRootfs && found.chrootRootfs == true ->
                adopt(BackendMode.CHROOT)
            _mode.value == BackendMode.CHROOT && found.chrootRootfs == false && found.prootRootfs ->
                adopt(BackendMode.PROOT)
        }
    }

    /** The user picked [mode] in Setup: keep it across refreshes and restarts. */
    fun choose(mode: BackendMode) {
        chosen = true
        _mode.value = mode
        save(mode, true)
    }

    /** Follow a mode the phone turned out to have; this is not the user's pick. */
    fun adopt(mode: BackendMode) {
        _mode.value = mode
        save(mode, false)
    }

    /**
     * Drops to [mode] for this run only: what the current one needs (root, say) isn't here.
     * Not saved, because the pick is still the user's for the next time su answers.
     */
    fun fallback(mode: BackendMode) {
        _mode.value = mode
    }

    /**
     * Whether Linux is installed for [mode], and the sentence Setup shows: where it is, or what
     * is missing. Chroot's system is outside app storage, so only su can say it's there.
     */
    fun linux(paths: ContainerPaths): Pair<Boolean, String> = when (_mode.value) {
        BackendMode.PROOT -> (_status.value?.prootRootfs == true) to
            if (_status.value?.prootRootfs == true) "Debian at ${paths.prootRootfs}"
            else "Not installed in app storage."
        BackendMode.CHROOT -> (_status.value?.chrootRootfs == true) to when {
            _status.value?.chrootRootfs == true -> "Debian at ${paths.chrootRootfs.path}"
            _status.value?.su == null -> "Root access not found, so it couldn't be checked."
            else -> "Not installed at ${paths.chrootRootfs.path}."
        }
    }
}
