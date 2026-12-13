// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

/** Characters a POSIX shell passes through untouched, so a value made of them needs no quotes. */
private const val SAFE = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789@%+=:,./_-"

/**
 * One [value] as one shell word.
 *
 * Every root script in the app is a string that a shell will read, and most of them interpolate
 * a path, a package id or a session id. Those values are usually safe, and that is exactly how a
 * quoting bug ships: one day a path contains a space, a `$(...)` or an apostrophe and the script
 * does something else. Scripts quote through here; a reviewer can then grep for the raw
 * `'$value'` pattern and know that anything left is deliberate.
 *
 * Single quotes protect everything except a single quote itself, which is closed, escaped and
 * reopened in the usual way; the safe-character fast path only skips quoting when the result is
 * byte-identical.
 */
fun shellQuote(value: String): String =
    if (value.isNotEmpty() && value.all { it in SAFE }) value
    else "'" + value.replace("'", """'\''""") + "'"
