// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import java.io.File
import com.daryan.tessera.core.ArchiveValidator
import com.daryan.tessera.core.UnsafeArchiveException

/**
 * The one gate an archive passes before root or PRoot unpacks it.
 *
 * Three flows install archives they did not write: the rootfs pulled from a registry, a backup
 * restored in PRoot, and a backup restored through `su`. They always verify in the same order
 * (bytes are the ones that were named, then every entry is safe), and the extraction after the
 * gate is deliberately different in each: chroot unpacks into `R.partial` and renames, PRoot
 * unpacks in place because a `link2symlink` tree cannot be moved. This type owns the gate only;
 * it does not pretend the extractions are interchangeable.
 *
 * [digestMatches] exists because only [OciRegistry] can re-hash a layer against its manifest
 * digest; a backup has no registry to ask, so its check is the validator alone.
 */
class ArchiveInstaller(
    private val digestMatches: (File, String) -> Boolean = { _, _ -> true },
    private val limits: ArchiveValidator.Limits = ArchiveValidator.Limits(),
) {
    /** Null when [archive] is safe to extract; otherwise why not, in the user's words. */
    fun check(archive: File, digest: String? = null): String? {
        if (!archive.isFile) return "the archive is missing"
        val unsafe = runCatching { ArchiveValidator.validate(archive, limits) }.exceptionOrNull()
        if (unsafe != null) {
            // The entry name is the difference between a message a user can act on and one
            // that only says the archive is bad.
            val entry = (unsafe as? UnsafeArchiveException)?.entry
            return buildString {
                append(unsafe.message ?: "the archive could not be read")
                if (!entry.isNullOrBlank()) append(" ($entry)")
            }
        }
        // The digest proves the bytes are the ones that were named, not that naming them was
        // safe; both checks run before anything is unpacked.
        if (digest != null && !digestMatches(archive, digest)) {
            return "the digest does not match the downloaded bytes"
        }
        return null
    }

    companion object {
        /** The gate with no digest check, for archives that arrive from the user. */
        val plain = ArchiveInstaller()
    }
}
