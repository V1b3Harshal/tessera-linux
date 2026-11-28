// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

/** What Setup knows about Debian package updates: the last check, and an update under way. */
data class LinuxUpdateState(
    val checking: Boolean = false,
    val running: Boolean = false,
    /** How many packages `apt-get -s upgrade` would upgrade; null until checked. */
    val count: Int? = null,
    val error: String? = null,
    val log: String = "",
    val checkedAt: Long = 0,
)

/**
 * Debian package updates, run in place. This is the layer users mean by "update Linux": every
 * installed package moves to its current version while files, home folders, installed apps and
 * settings stay. `upgrade` is used, not `full-upgrade`, so apt never removes a package to make
 * an upgrade fit; configuration files keep the user's version (`--force-confold`).
 *
 * Agents and their bundled runtimes (Hermes's Node, OpenCode's binary) are not Debian packages;
 * each updates itself, so this leaves them alone.
 */
object LinuxUpdate {
    private const val PRELUDE =
        "export LC_ALL=C DEBIAN_FRONTEND=noninteractive APT_LISTCHANGES_FRONTEND=none\n"

    /** Refreshes apt's lists, then asks apt what an upgrade would do, without changing anything. */
    fun checkScript(): String = PRELUDE + """
        apt-get update -qq || exit 20
        apt-get -s -o Dpkg::Options::=--force-confold upgrade
    """.trimIndent()

    /**
     * Finishes any interrupted dpkg run, refreshes lists, then upgrades every package it can
     * without removing another. A held-back package stays installed and is reported by the next
     * check, rather than being forced through a removal.
     */
    fun updateScript(): String = PRELUDE + """
        dpkg --configure -a || exit 19
        apt-get update || exit 20
        apt-get -y -o Dpkg::Options::=--force-confold -o Dpkg::Options::=--force-confdef upgrade || exit 21
        echo LINUX_UPDATE_DONE
    """.trimIndent()

    /** The "N upgraded" count in apt's summary; 0 when it printed none. */
    fun count(output: String): Int =
        Regex("(\\d+) upgraded").findAll(output).lastOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: 0
}
