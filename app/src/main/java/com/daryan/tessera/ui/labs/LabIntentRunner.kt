// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The Batch tab without the tab.
 *
 * An agent writes `labs/intents.json` and makes one provider call; the results go to
 * `labs/intents.out` as JSON, so the next command can read them:
 *
 *     adb shell content call --uri content://com.daryan.tessera.labs --method intents
 *     adb shell cat /sdcard/Android/data/com.daryan.tessera/files/labs/intents.out
 *
 * Only the shell, root and this app may trigger it; [LabTriggerProvider] checks the binder uid.
 */
internal object IntentRunner {
    fun run(context: Context, text: String? = null): JSONObject = runBlocking {
        val started = System.currentTimeMillis()
        val source = text ?: IntentBatch.readFile(context).orEmpty()
        val su = LabTriggers.su()
        val outcomes = IntentBatch.parse(source).map { IntentBatch.run(context, su, it) }

        val results = JSONArray()
        outcomes.forEach { outcome ->
            results.put(
                JSONObject()
                    .put("op", if (outcome.spec.broadcast) "broadcast" else "activity")
                    .put("command", outcome.command)
                    .put("code", outcome.code ?: JSONObject.NULL)
                    .put("output", outcome.output),
            )
        }
        val report = JSONObject()
            .put("started", started)
            .put("finished", System.currentTimeMillis())
            .put("file", IntentBatch.file(context).absolutePath)
            .put("results", results)

        writeReport(IntentBatch.outputFile(context), report)
        Log.i(TAG, "ran ${outcomes.size} intent(s)")
        report
    }

    private const val TAG = "TesseraLabs"
}

/** Writes [report] where an agent reads it, replacing the last one atomically. */
internal fun writeReport(file: File, report: JSONObject) {
    runCatching {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(report.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(report.toString(2))
            tmp.delete()
        }
    }.onFailure { Log.w("TesseraLabs", "couldn't write ${file.absolutePath}", it) }
}
