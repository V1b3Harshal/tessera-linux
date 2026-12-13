// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import java.io.File

/**
 * The one door agents and humans use to run Labs work without opening the app.
 *
 * A broadcast would be the obvious shape, but Android only tells a receiver who sent it when the
 * sender opts in with `BroadcastOptions.setShareIdentityEnabled` — `am broadcast` doesn't, so
 * every shell and root broadcast arrives as uid -1. A provider call keeps the real binder uid,
 * so the check below is exact:
 *
 *     adb shell content call --uri content://com.daryan.tessera.labs --method intents
 *     adb shell content call --uri content://com.daryan.tessera.labs --method debloat
 *
 * The work is synchronous: when the command returns, the report is already in
 * `labs/intents.out` or `labs/debloat.out`, and the bundle says where.
 */
class LabTriggerProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        if (!LabTriggers.allowed(uid)) {
            throw SecurityException("Labs triggers are for root, the shell and Tessera, not uid $uid")
        }
        val context = context?.applicationContext ?: throw IllegalStateException("no context")
        val text = extras?.getString(EXTRA_TEXT)
        audit(context, uid, method, text?.length ?: 0)
        val (report, out) = when (method) {
            "intents", "run-intents" -> IntentRunner.run(context, text) to IntentBatch.outputFile(context)
            "debloat", "run-debloat" -> DebloatRunner.run(context, text) to Debloat.outputFile(context)
            else -> throw IllegalArgumentException(
                "unknown method \"$method\"; use intents or debloat",
            )
        }
        return Bundle().apply {
            putString("file", out.absolutePath)
            putInt("count", report.optJSONArray("results")?.length() ?: 0)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = throw UnsupportedOperationException("call this provider, don't query it")

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("call this provider, don't insert into it")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("call this provider, don't delete from it")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("call this provider, don't update it")

    private companion object {
        const val EXTRA_TEXT = "text"

        /**
         * One line per trigger call, so a surprising batch has a trail even after the report is
         * overwritten. Bounded: old lines go once the file passes 64 KiB.
         */
        fun audit(context: android.content.Context, uid: Int, method: String, chars: Int) {
            runCatching {
                val dir = File(context.filesDir, "labs").apply { mkdirs() }
                val log = File(dir, "triggers.log")
                if (log.length() > 64 * 1024) log.delete()
                log.appendText("${System.currentTimeMillis()} uid=$uid method=$method chars=$chars\n")
            }
        }
    }
}
