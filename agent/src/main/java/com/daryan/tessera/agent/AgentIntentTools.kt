// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.daryan.tessera.ui.labs.DebloatRunner
import com.daryan.tessera.ui.labs.IntentRunner
import org.json.JSONObject

/** What happens outside Tessera: intents, debloating, links and the launcher's own surface. */
internal fun registerIntentTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val context = bridge.context

    // ---- Labs -----------------------------------------------------------------------------

    add(
        "intents.run",
        "labs",
        "Run Android intents",
        "Runs a batch of activities or broadcasts, one per line (or a JSON array), and returns each result. Same format as Labs → Batch.",
        objectSchema(
            JSONObject().put("batch", stringProperty("The batch text. Omit to use Labs' saved labs/intents.json.")),
        ),
    ) { args, _ -> IntentRunner.run(context, args.optionalString("batch")) }

    add(
        "debloat.run",
        "labs",
        "Debloat Android packages",
        "Applies a debloat plan, one `action package` per line (or a JSON array), and returns each step's result. Same format as Labs → Debloat.",
        objectSchema(
            JSONObject().put("plan", stringProperty("The plan text. Omit to use Labs' saved labs/debloat.txt.")),
        ),
        destructive = true,
    ) { args, _ -> DebloatRunner.run(context, args.optionalString("plan")) }

    add(
        "notifications.post",
        "ui",
        "Show a notification",
        "Shows a notification from Tessera: a result the user should see without switching back to the terminal.",
        objectSchema(
            JSONObject()
                .put("title", stringProperty("Notification title."))
                .put("message", stringProperty("Body text.")),
            required = listOf("title", "message"),
        ),
    ) { args, _ ->
        val title = args.requireString("title")
        val message = args.requireString("message")
        val manager = context.getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Agent", NotificationManager.IMPORTANCE_DEFAULT),
            )
            android.app.Notification.Builder(context, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(android.app.Notification.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID.incrementAndGet(), notification)
        JSONObject().put("shown", true)
    }

    add(
        "open.url",
        "ui",
        "Open a link",
        "Opens a URL in the phone's browser (or the app that handles it).",
        objectSchema(
            JSONObject().put("url", stringProperty("An http, https or other URI.")),
            required = listOf("url"),
        ),
    ) { args, _ ->
        val url = args.requireString("url")
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        JSONObject().put("opened", url)
    }

    add(
        "ui.state",
        "ui",
        "Read the launcher",
        "What the launcher last showed: its tab, the folder open in Files, and how many files are selected. Only meaningful while Tessera's launcher is in front.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        JSONObject()
            .put("tab", com.daryan.tessera.core.UiRequests.visibleTab ?: JSONObject.NULL)
            .put("filesPath", com.daryan.tessera.core.UiRequests.filesPath ?: JSONObject.NULL)
            .put("filesSelection", com.daryan.tessera.core.UiRequests.filesSelection)
    }

    add(
        "ui.tab",
        "ui",
        "Open a launcher tab",
        "Switches Tessera's launcher to Apps, Files, Sessions, Labs or Setup. Applied when the launcher is shown.",
        objectSchema(
            JSONObject().put(
                "tab",
                stringProperty("The tab.", listOf("apps", "files", "sessions", "labs", "setup")),
            ),
            required = listOf("tab"),
        ),
    ) { args, _ ->
        val name = args.requireString("tab").uppercase()
        val surface = runCatching { com.daryan.tessera.core.UiRequests.Surface.valueOf(name) }.getOrNull()
            ?: throw IllegalArgumentException("tab must be apps, files, sessions, labs or setup")
        com.daryan.tessera.core.UiRequests.ask(com.daryan.tessera.core.UiRequests.Request.Tab(surface))
        JSONObject().put("queued", true).put("tab", surface.name.lowercase())
    }

    add(
        "ui.files.open",
        "ui",
        "Show a folder in Files",
        "Switches to the Files tab and opens a folder, Android or Linux, exactly as tapping it would. Omit path to just show the tab.",
        objectSchema(
            JSONObject().put("path", stringProperty("Absolute path, e.g. /sdcard/Download or /home/user.")),
        ),
    ) { args, _ ->
        val path = args.optionalString("path")
        if (path != null) {
            if (path.isBlank() || !path.startsWith("/")) throw IllegalArgumentException("Path must be absolute")
            com.daryan.tessera.core.UiRequests.ask(com.daryan.tessera.core.UiRequests.Request.OpenFolder(path))
        } else {
            com.daryan.tessera.core.UiRequests.ask(
                com.daryan.tessera.core.UiRequests.Request.Tab(com.daryan.tessera.core.UiRequests.Surface.FILES),
            )
        }
        JSONObject().put("queued", true).put("path", path ?: JSONObject.NULL)
    }

    add(
        "ui.settings",
        "ui",
        "Open Settings",
        "Shows or closes Tessera's Settings sheet in the launcher.",
        objectSchema(
            JSONObject().put("open", booleanProperty("Open it (default true).", true)),
        ),
    ) { args, _ ->
        val open = args.optBoolean("open", true)
        com.daryan.tessera.core.UiRequests.ask(com.daryan.tessera.core.UiRequests.Request.Settings(open))
        JSONObject().put("queued", true).put("open", open)
    }

    add(
        "ui.menu",
        "ui",
        "Open the side menu",
        "Opens or closes the launcher's navigation drawer: terminal and browser, the MCP switch, privilege, Settings and Setup.",
        objectSchema(
            JSONObject().put("open", booleanProperty("Open it (default true).", true)),
        ),
    ) { args, _ ->
        val open = args.optBoolean("open", true)
        com.daryan.tessera.core.UiRequests.ask(com.daryan.tessera.core.UiRequests.Request.Menu(open))
        JSONObject().put("queued", true).put("open", open)
    }
}

private const val CHANNEL = "agent"
private val NOTIFICATION_ID = java.util.concurrent.atomic.AtomicInteger(4100)
