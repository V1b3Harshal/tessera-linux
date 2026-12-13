// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.ClipData
import android.content.ClipboardManager
import org.json.JSONObject

/** The phone's clipboard, as two tools. */
internal fun registerClipboardTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val context = bridge.context

    add(
        "clipboard.get",
        "ui",
        "Read the clipboard",
        "The phone's current clipboard text. Android may hide it while Tessera is in the background.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        JSONObject().put("text", text ?: JSONObject.NULL)
    }

    add(
        "clipboard.set",
        "ui",
        "Set the clipboard",
        "Puts text on the phone's clipboard.",
        objectSchema(
            JSONObject().put("text", stringProperty("What to copy.")),
            required = listOf("text"),
        ),
    ) { args, _ ->
        val text = args.requireString("text")
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Tessera", text))
        JSONObject().put("copied", text.length)
    }
}
