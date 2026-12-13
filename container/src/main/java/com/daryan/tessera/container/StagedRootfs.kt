// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import java.io.File

/**
 * Replacing a PRoot system without ever leaving the user with neither the old one nor the new.
 *
 * The usual staged install - build somewhere, verify, rename into place - cannot be used here:
 * PRoot's `--link2symlink` turns the archive's hard links into symlinks holding *absolute* paths,
 * so a finished tree is only valid at the path it was extracted into. Renaming it afterwards
 * breaks every one of those links.
 *
 * So the swap is the other way round: the old tree is renamed aside (a directory rename, so it
 * keeps its contents, and the paths inside it still exist while it sits beside the real name),
 * the new tree is built at the real path, and only then is the old one deleted. If the build
 * fails - a dead download, a broken archive, apt with no network, cancellation - the half-built
 * tree goes and the old one is renamed back to exactly where its links expect it.
 *
 * A process killed between those two renames leaves the old tree aside and an unusable tree in
 * place; [recover] puts that back before the next attempt, because a crash must not cost the user
 * their Linux.
 */
internal object StagedRootfs {
    /** Where the tree [root] is moved while a new one is built. */
    fun aside(root: File, stamp: Long): File = File(root.absoluteFile.parentFile, "${root.name}.old-$stamp")

    /** Trees a previous swap left beside [root], oldest first. */
    fun leftovers(root: File): List<File> =
        root.absoluteFile.parentFile?.listFiles { f -> f.isDirectory && f.name.startsWith("${root.name}.old-") }
            ?.sortedBy { it.name }
            .orEmpty()

    /**
     * Whether [root] holds an installed system, as opposed to a tree that was never finished.
     * The marker is written last, so its presence is the only claim worth trusting.
     */
    fun installed(root: File, marker: String): Boolean = File(root, marker).isFile

    /**
     * Deletes [dir] without following the links in it. `File.deleteRecursively` would walk
     * through a symlink into the folder it points at - and a guest system has at least one of
     * those, its window onto phone storage - so deleting a tree that ever ran a guest goes
     * through rm, which unlinks the link instead.
     */
    fun deleteTree(dir: File) {
        if (!dir.exists()) return
        val code = ProcessBuilder("/system/bin/rm", "-rf", "--", dir.path).redirectErrorStream(true).start().let { p ->
            p.inputStream.readBytes()
            p.waitFor()
        }
        check(code == 0 && !dir.exists()) { "Couldn't clear ${dir.path}" }
    }

    /**
     * Puts back a system an interrupted swap left aside, and deletes the trees it moved out of
     * the way but never cleaned up. Returns true when something was restored.
     *
     * A tree without the marker is not a system: it is a build that never finished, and the
     * aside tree is what the user actually had.
     */
    fun recover(root: File, marker: String, remove: (File) -> Unit): Boolean {
        val asides = leftovers(root)
        if (installed(root, marker)) {
            // The new tree is whole, so the leftovers are just disk space.
            asides.forEach(remove)
            return false
        }
        if (asides.isEmpty()) return false
        remove(root)
        // Newest first: the last swap is the one that interrupted the install that was running.
        val restored = asides.last()
        asides.dropLast(1).forEach(remove)
        if (!restored.renameTo(root)) {
            // Leave it where it is; the name is the only thing wrong with it.
            throw IllegalStateException("Couldn't put the old system back; it is still at ${restored.path}")
        }
        return true
    }

    /**
     * Builds [root] with [build], keeping whatever was there until the build finishes.
     *
     * [build] receives [root] itself, because that is the only path its output can be valid at.
     * It may throw anything, cancellation included: [root] is then emptied and the previous tree
     * is renamed back, so the caller sees the failure and the user keeps their system.
     */
    suspend fun <T> rebuild(root: File, stamp: Long, remove: (File) -> Unit, build: suspend (File) -> T): T {
        val aside = aside(root, stamp)
        // A tree with the same stamp is a leftover from a retry in the same millisecond.
        remove(aside)
        val hadPrevious = root.exists()
        if (hadPrevious && !root.renameTo(aside)) {
            throw IllegalStateException("Couldn't move the old system aside from ${root.path}")
        }
        try {
            root.mkdirs()
            val result = build(root)
            remove(aside)
            return result
        } catch (e: Throwable) {
            remove(root)
            if (hadPrevious && !aside.renameTo(root)) {
                // The build's failure is the useful error; where the data is goes in suppressed.
                e.addSuppressed(IllegalStateException("The old system is still at ${aside.path}"))
            }
            throw e
        }
    }
}
