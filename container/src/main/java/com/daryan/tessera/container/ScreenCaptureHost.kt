// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Process
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Captures the user's real screen (display 0) from inside the privileged service, where
 * `screencap` runs with the shell/root identity. The PNG is scaled to `maxDim`, capped in bytes
 * and returned as a Bundle; the app never has to read `/data/local/tmp` itself.
 */
internal class ScreenCaptureHost {
    fun screenshot(maxDim: Int): Bundle = try {
        val limit = maxDim.coerceIn(MIN_SHOT_DIM, MAX_SHOT_DIM)
        val raw = File("/data/local/tmp", "tessera-screen-${System.nanoTime()}.png")
        try {
            val result = runCommand("/system/bin/screencap", "-p", raw.path)
            if (result.code != 0 || !raw.isFile) {
                throw IllegalStateException(
                    "screencap failed (exit ${result.code}): " +
                        (result.out + result.err).trim().ifEmpty { "no output" }.take(300),
                )
            }
            if (raw.length() <= 0 || raw.length() > MAX_RAW_BYTES) {
                throw IllegalStateException("screencap wrote ${raw.length()} bytes, outside 1..$MAX_RAW_BYTES")
            }
            val bytes = raw.readBytes()
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalStateException(
                    "screencap returned PNG data BitmapFactory could not decode (${bytes.size} bytes)",
                )
            val sourceWidth = decoded.width
            val sourceHeight = decoded.height
            var bitmap = decoded
            val longest = maxOf(sourceWidth, sourceHeight)
            if (longest > limit) {
                val scale = limit.toFloat() / longest
                val nw = (sourceWidth * scale).toInt().coerceAtLeast(1)
                val nh = (sourceHeight * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, nw, nh, true)
                if (scaled !== decoded) {
                    decoded.recycle()
                    bitmap = scaled
                }
            }
            var png = compressPng(bitmap)
            while (png.size > MAX_PNG_BYTES && maxOf(bitmap.width, bitmap.height) > MIN_SHOT_DIM) {
                val nw = (bitmap.width * 0.75f).toInt().coerceAtLeast(MIN_SHOT_DIM)
                val nh = (bitmap.height * 0.75f).toInt().coerceAtLeast(MIN_SHOT_DIM)
                if (nw >= bitmap.width && nh >= bitmap.height) break
                val scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
                if (scaled !== bitmap) bitmap.recycle()
                bitmap = scaled
                png = compressPng(bitmap)
            }
            val outWidth = bitmap.width
            val outHeight = bitmap.height
            val luma = meanLuma(bitmap)
            bitmap.recycle()
            if (png.size > MAX_PNG_BYTES) {
                throw IllegalStateException(
                    "screenshot PNG is ${png.size} bytes (cap $MAX_PNG_BYTES); lower maxDim or capture a simpler screen",
                )
            }
            Bundle().apply {
                putBoolean(KEY_OK, true)
                putInt(KEY_UID, Process.myUid())
                putByteArray(KEY_PNG, png)
                putInt(KEY_WIDTH, outWidth)
                putInt(KEY_HEIGHT, outHeight)
                putInt(KEY_BYTES, png.size)
                putInt(KEY_LUMA, luma)
                putBoolean(KEY_SCALED, outWidth != sourceWidth || outHeight != sourceHeight)
            }
        } finally {
            runCatching { raw.delete() }
        }
    } catch (t: Throwable) {
        Bundle().apply {
            putBoolean(KEY_OK, false)
            putInt(KEY_UID, Process.myUid())
            putString(KEY_ERR, (t.message ?: t.javaClass.simpleName).take(600))
        }
    }

    private data class CommandResult(val code: Int, val out: String, val err: String)

    private fun runCommand(vararg argv: String): CommandResult {
        val process = ProcessBuilder(*argv).apply {
            environment()["PATH"] = PATH
        }.start()
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val drainOut = Thread { process.inputStream.drain(out) }.apply { isDaemon = true; start() }
        val drainErr = Thread { process.errorStream.drain(err) }.apply { isDaemon = true; start() }
        val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        drainOut.join(1_000)
        drainErr.join(1_000)
        return CommandResult(
            code = if (finished) process.exitValue() else 124,
            out = out.toByteArray().toString(Charsets.UTF_8),
            err = err.toByteArray().toString(Charsets.UTF_8),
        )
    }

    private fun InputStream.drain(into: ByteArrayOutputStream) {
        val buffer = ByteArray(8192)
        var kept = 0
        try {
            while (true) {
                val n = read(buffer)
                if (n < 0) return
                if (kept < COMMAND_CAP) {
                    val take = minOf(n, COMMAND_CAP - kept)
                    into.write(buffer, 0, take)
                    kept += take
                }
            }
        } catch (_: java.io.IOException) {
            // Process closed its pipe; what was captured is enough to report.
        }
    }

    private fun meanLuma(bitmap: Bitmap): Int {
        val stepX = maxOf(1, bitmap.width / 32)
        val stepY = maxOf(1, bitmap.height / 32)
        var sum = 0L
        var count = 0L
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val c = bitmap.getPixel(x, y)
                sum += ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) (sum / count).toInt() else 0
    }

    private fun compressPng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
            throw IllegalStateException("PNG compression failed")
        }
        return out.toByteArray()
    }

    companion object {
        const val KEY_OK = "ok"
        const val KEY_ERR = "err"
        const val KEY_UID = "uid"
        const val KEY_PNG = "png"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_BYTES = "bytes"
        const val KEY_LUMA = "luma"
        const val KEY_SCALED = "scaled"

        private const val MIN_SHOT_DIM = 240
        private const val MAX_SHOT_DIM = 2_400
        private const val MAX_PNG_BYTES = 450_000
        private const val MAX_RAW_BYTES = 32L * 1024 * 1024
        private const val COMMAND_TIMEOUT_SECONDS = 10L
        private const val COMMAND_CAP = 64 * 1024
        private const val PATH =
            "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:" +
                "/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"
    }
}
