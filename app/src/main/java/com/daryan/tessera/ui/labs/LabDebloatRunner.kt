// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * The debloat plan without the screen.
 *
 * An agent writes `labs/debloat.txt` (one `action package` per line, or a JSON array) and makes
 * one provider call; the results go to `labs/debloat.out` as JSON:
 *
 *     adb shell content call --uri content://com.daryan.tessera.labs --method debloat
 *     adb shell cat /sdcard/Android/data/com.daryan.tessera/files/labs/debloat.out
 *
 * The same caller rules as [IntentRunner]: shell, root or Tessera, checked by
 * [LabTriggerProvider] from the binder uid.
 */
internal object DebloatRunner {
    fun run(context: Context, text: String? = null): JSONObject = runBlocking {
        val started = System.currentTimeMillis()
        val source = text ?: Debloat.readFile(context).orEmpty()
        if (source.isBlank()) {
            throw IllegalArgumentException(
                "The debloat plan is empty. Write one `action package` per line (or a JSON array) " +
                    "to ${Debloat.file(context).absolutePath}, or pass `plan`.",
            )
        }
        val plan = Debloat.parse(source)
        if (plan.isEmpty()) {
            throw IllegalArgumentException("The debloat plan has no steps Tessera understands; nothing was changed.")
        }
        val su = LabTriggers.su()
        val outcomes = plan.map { Debloat.run(context, su, it) }

        val results = JSONArray()
        outcomes.forEach { outcome ->
            results.put(
                JSONObject()
                    .put("action", outcome.spec.action.word)
                    .put("package", outcome.spec.packageName)
                    .put("command", outcome.command)
                    .put("code", outcome.code ?: JSONObject.NULL)
                    .put("output", outcome.output),
            )
        }
        val report = JSONObject()
            .put("started", started)
            .put("finished", System.currentTimeMillis())
            .put("file", Debloat.file(context).absolutePath)
            .put("results", results)

        writeReport(Debloat.outputFile(context), report)
        Log.i(TAG, "ran ${outcomes.size} debloat step(s)")
        report
    }

    private const val TAG = "TesseraLabs"
}
