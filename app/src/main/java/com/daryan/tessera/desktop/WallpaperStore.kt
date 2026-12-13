// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.InputStream

/**
 * The user's desktop picture, kept beside the app's other per-user files.
 *
 * This was seven members of the X11 activity (the file, two flows, the loader and the picker
 * callback). Moving it out keeps the activity about its window and makes the file rules
 * testable: a picture replaces the old one only after Android confirms it can decode it, and a
 * failed save leaves the previous picture in place.
 */
class WallpaperStore(private val dir: File) {
    private val file: File get() = File(dir, "desktop-wallpaper")

    private val _custom = MutableStateFlow(file.isFile)
    /** Whether the user chose a picture, so the UI can offer "use the phone's wallpaper". */
    val custom: StateFlow<Boolean> = _custom

    private val _version = MutableStateFlow(0)
    /** Bumped on every change; the desktop's shell redraws the background when it moves. */
    val version: StateFlow<Int> = _version

    /**
     * Replaces the picture with [input]. False when the bytes are not an image Android can read,
     * in which case the old picture is untouched. Blocking: call from an IO dispatcher.
     */
    fun save(input: InputStream): Boolean {
        dir.mkdirs()
        val tmp = File(dir, "desktop-wallpaper.tmp")
        val ok = runCatching {
            input.use { source -> tmp.outputStream().use { source.copyTo(it) } }
            // Decode the header only: a picture the picker can't render would otherwise take the
            // old one's place and leave a desktop with no background at all.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.path, bounds)
            bounds.outWidth > 0 && tmp.renameTo(file)
        }.getOrDefault(false)
        if (!ok) tmp.delete()
        if (ok) changed()
        return ok
    }

    /** Goes back to the phone's wallpaper. */
    fun clear() {
        file.delete()
        changed()
    }

    /** The picture at about the size it is shown at; null when none was chosen. */
    fun load(width: Int, height: Int): Bitmap? {
        val picture = file.takeIf { it.isFile } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(picture.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= width && bounds.outHeight / (sample * 2) >= height) sample *= 2
        return runCatching {
            BitmapFactory.decodeFile(picture.path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private fun changed() {
        _custom.value = file.isFile
        _version.value++
    }
}
