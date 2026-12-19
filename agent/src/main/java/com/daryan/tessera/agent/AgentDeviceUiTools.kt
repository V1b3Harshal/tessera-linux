// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.core.shellQuote
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** The fixed UI verbs `device.ui` and macro `ui` steps dispatch through. */
internal val UI_VERBS = listOf("dump", "current", "tap", "swipe", "text", "key", "wait")

// uiautomator runs one dump at a time: two overlapping invocations kill each other with SIGKILL.
private val UI_DUMP_LOCK = Mutex()

/**
 * A validated `device.ui` call. Parsing is pure so the tool, the macro loader and the JVM tests
 * agree on what a verb takes before a shell command is built.
 */
internal sealed interface UiRequest {
    val verb: String

    data class Dump(val filter: String?, val clickableOnly: Boolean, val limit: Int) : UiRequest {
        override val verb = "dump"
    }

    data class Current(override val verb: String = "current") : UiRequest

    data class Tap(val selector: UiSelector, val x: Int?, val y: Int?) : UiRequest {
        override val verb = "tap"
    }

    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val durationMs: Int) : UiRequest {
        override val verb = "swipe"
    }

    data class Text(val value: String) : UiRequest {
        override val verb = "text"
    }

    data class Key(val key: String) : UiRequest {
        override val verb = "key"
    }

    data class Wait(val selector: UiSelector, val timeoutMs: Long, val intervalMs: Long) : UiRequest {
        override val verb = "wait"
    }
}

internal fun selectorFrom(args: JSONObject): UiSelector = UiSelector(
    text = selectorField(args, "text", 200),
    desc = selectorField(args, "desc", 200),
    resourceId = selectorField(args, "id", 240),
    packageName = args.optionalString("package")?.let(::requirePackageName),
    clickable = if (args.has("clickable")) args.optBoolean("clickable") else null,
)

private fun selectorField(args: JSONObject, key: String, max: Int): String? =
    args.optionalString(key)?.also {
        if (it.length > max) throw IllegalArgumentException("$key must be at most $max characters")
    }

internal fun parseUiRequest(args: JSONObject): UiRequest {
    val verb = args.optString("verb").trim().lowercase()
    return when (verb) {
        "dump" -> UiRequest.Dump(
            filter = selectorField(args, "filter", 200),
            clickableOnly = args.optBoolean("clickableOnly", false),
            limit = args.optInt("limit", 150).also {
                if (it !in 1..1_000) throw IllegalArgumentException("limit must be 1 to 1000")
            },
        )
        "current" -> UiRequest.Current()
        "tap" -> {
            val selector = selectorFrom(args)
            val hasX = args.has("x")
            val hasY = args.has("y")
            if (hasX || hasY) {
                if (!hasX || !hasY) throw IllegalArgumentException("tap at a point needs both x and y")
                if (!selector.isEmpty) throw IllegalArgumentException("tap takes either x and y or selector fields, not both")
                val x = requireCoordinate(args.optInt("x", -1), "x")
                val y = requireCoordinate(args.optInt("y", -1), "y")
                UiRequest.Tap(UiSelector(), x, y)
            } else {
                if (selector.isEmpty) {
                    throw IllegalArgumentException("tap needs x and y, or a selector (text, desc, id, package, clickable)")
                }
                UiRequest.Tap(selector, null, null)
            }
        }
        "swipe" -> UiRequest.Swipe(
            x1 = requireCoordinate(requiredInt(args, "x1"), "x1"),
            y1 = requireCoordinate(requiredInt(args, "y1"), "y1"),
            x2 = requireCoordinate(requiredInt(args, "x2"), "x2"),
            y2 = requireCoordinate(requiredInt(args, "y2"), "y2"),
            durationMs = args.optInt("durationMs", 300).also {
                if (it !in 50..10_000) throw IllegalArgumentException("durationMs must be 50 to 10000")
            },
        )
        "text" -> UiRequest.Text(validateInputText(args.requireString("value")))
        "key" -> UiRequest.Key(normalizeKey(args.requireString("key")))
        "wait" -> {
            val selector = selectorFrom(args)
            if (selector.isEmpty) {
                throw IllegalArgumentException("wait needs a selector (text, desc, id, package, clickable)")
            }
            UiRequest.Wait(
                selector = selector,
                timeoutMs = args.optLong("timeoutMs", 5_000).also {
                    if (it !in 100..60_000) throw IllegalArgumentException("timeoutMs must be 100 to 60000")
                },
                intervalMs = args.optLong("intervalMs", 300).also {
                    if (it !in 50..5_000) throw IllegalArgumentException("intervalMs must be 50 to 5000")
                },
            )
        }
        else -> throw IllegalArgumentException("verb must be one of $UI_VERBS")
    }
}

private fun requiredInt(args: JSONObject, key: String): Int {
    if (!args.has(key)) throw IllegalArgumentException("$key is required")
    val value = args.opt(key)
    if (value !is Number) throw IllegalArgumentException("$key must be a number")
    return value.toInt()
}

/** Runs validated [UiRequest]s through the phone's privileged shell and reports the identity used. */
internal class UiController(private val shell: PrivilegedShell) {
    suspend fun run(request: UiRequest): JSONObject = when (request) {
        is UiRequest.Dump -> dumpResult(request)
        is UiRequest.Current -> currentResult()
        is UiRequest.Tap -> tapResult(request)
        is UiRequest.Swipe -> {
            shell.exec("input swipe ${request.x1} ${request.y1} ${request.x2} ${request.y2} ${request.durationMs}")
            command("input swipe")
                .put("x1", request.x1).put("y1", request.y1)
                .put("x2", request.x2).put("y2", request.y2)
                .put("durationMs", request.durationMs).put("dispatched", true)
        }
        is UiRequest.Text -> {
            val encoded = encodeInputText(request.value)
            shell.exec("input text ${shellQuote(encoded)}")
            command("input text").put("length", request.value.length).put("dispatched", true)
        }
        is UiRequest.Key -> {
            shell.exec("input keyevent ${shellQuote(request.key)}")
            command("input keyevent").put("key", request.key).put("dispatched", true)
        }
        is UiRequest.Wait -> waitResult(request)
    }

    private fun command(route: String): JSONObject = JSONObject().put("route", route).put("identity", shell.identity)

    suspend fun dumpHierarchy(maxNodes: Int = 1_000): UiHierarchy {
        // A per-call name keeps two overlapping dumps from reading each other's XML.
        val path = "/data/local/tmp/tessera-ui-${System.nanoTime()}.xml"
        val quoted = shellQuote(path)
        val script =
            "p=$quoted\n" +
                "out=\$(uiautomator dump --compressed \"\$p\" 2>&1); rc=\$?\n" +
                "if [ \"\$rc\" -ne 0 ]; then rm -f \"\$p\"; printf '%s\\n' \"\$out\" >&2; exit \"\$rc\"; fi\n" +
                "if [ ! -r \"\$p\" ]; then rm -f \"\$p\"; printf '%s\\n' \"\$out\" >&2; echo 'uiautomator wrote no hierarchy' >&2; exit 1; fi\n" +
                "cat \"\$p\"; rc=\$?; rm -f \"\$p\"; exit \"\$rc\""
        val xml = UI_DUMP_LOCK.withLock {
            var failure: Throwable? = null
            var text = ""
            for (attempt in 0 until 2) {
                try {
                    text = shell.exec(script, 30_000).out
                    failure = null
                    break
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: IllegalStateException) {
                    failure = e
                    // A concurrent external uiautomator can still SIGKILL a dump; one retry settles it.
                    if ("exited 137" !in (e.message ?: "") && "idle state" !in (e.message ?: "")) break
                    delay(200)
                }
            }
            if (failure != null) throw failure
            text
        }
        if (xml.isBlank()) throw IllegalStateException("uiautomator produced no hierarchy")
        return parseUiHierarchy(xml, maxNodes)
    }

    private suspend fun dumpResult(request: UiRequest.Dump): JSONObject {
        val hierarchy = dumpHierarchy()
        val filtered = hierarchy.nodes.filter { node ->
            (!request.clickableOnly || node.clickable || node.longClickable) &&
                (request.filter == null || node.matchesFilter(request.filter))
        }
        val shown = filtered.take(request.limit)
        return command("uiautomator dump")
            .put("rotation", hierarchy.rotation ?: JSONObject.NULL)
            .put("totalNodes", hierarchy.totalNodes)
            .put("matched", filtered.size)
            .put("returned", shown.size)
            .put("truncated", hierarchy.truncated || !hierarchy.xmlComplete || filtered.size > shown.size)
            .put("nodes", JSONArray(shown.map { it.toJson() }))
    }

    internal suspend fun current(): TopActivity {
        val script =
            "top=\$(dumpsys activity activities | grep -E 'topResumedActivity=' | head -n 1)\n" +
                "if [ -z \"\$top\" ]; then top=\$(dumpsys window | grep -E 'mCurrentFocus=|mFocusedApp=' | head -n 2); fi\n" +
                "printf '%s\\n' \"\$top\""
        val out = shell.exec(script).out
        return parseTopActivity(out)
            ?: throw IllegalStateException("could not read the top activity from dumpsys: ${out.trim().take(200)}")
    }

    private suspend fun currentResult(): JSONObject {
        val top = current()
        return command("dumpsys activity activities")
            .put("package", top.packageName)
            .put("activity", top.activity)
            .put("component", top.component)
    }

    private suspend fun tapResult(request: UiRequest.Tap): JSONObject {
        if (request.x != null && request.y != null) {
            shell.exec("input tap ${request.x} ${request.y}")
            return command("input tap").put("x", request.x).put("y", request.y).put("dispatched", true)
        }
        val hierarchy = dumpHierarchy()
        val node = findUiNode(hierarchy, request.selector, requireBounds = true)
            ?: throw IllegalStateException(
                "no tappable UI node matches ${request.selector.describe()} " +
                    "(${hierarchy.nodes.size} nodes on screen; call device.ui dump to inspect)",
            )
        val bounds = node.bounds!!
        shell.exec("input tap ${bounds.centerX} ${bounds.centerY}")
        return command("input tap")
            .put("x", bounds.centerX).put("y", bounds.centerY)
            .put("node", node.toJson())
            .put("dispatched", true)
    }

    private suspend fun waitResult(request: UiRequest.Wait): JSONObject {
        val start = System.nanoTime()
        var attempts = 0
        var lastError: String? = null
        while (true) {
            attempts++
            val hierarchy = runCatching { dumpHierarchy() }.getOrElse { e ->
                lastError = e.message ?: e.javaClass.simpleName
                null
            }
            val node = hierarchy?.let { findUiNode(it, request.selector) }
            if (node != null) {
                return command("uiautomator dump")
                    .put("found", true)
                    .put("attempts", attempts)
                    .put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
                    .put("node", node.toJson())
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            if (elapsedMs >= request.timeoutMs) {
                val suffix = lastError?.let { "; last dump error: $it" }.orEmpty()
                throw IllegalStateException(
                    "timed out after ${request.timeoutMs} ms waiting for ${request.selector.describe()} " +
                        "($attempts attempts$suffix)",
                )
            }
            delay(request.intervalMs)
        }
    }
}

internal fun registerDeviceUiTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val shell = PrivilegedShell(bridge)

    add(
        "device.ui",
        "device",
        "Drive the Android UI",
        "Fixed verbs over `uiautomator dump` and `input`, so an agent can read and operate whatever app is in front without per-app hardcoding. `dump` returns a bounded node list with bounds and centers (optional filter, clickableOnly, limit); `current` reports the top resumed activity; `tap` hits x/y or the center of the first node matching selector fields (text, desc, id, package, clickable; clickable nodes win); `swipe` drags between coordinates for durationMs; `text` types into the focused field; `key` sends a keycode or KEYCODE_NAME; `wait` polls a selector until it appears or timeoutMs expires. Reads run unsigned; tap, swipe, text and key ask first.",
        objectSchema(
            JSONObject()
                .put("verb", stringProperty("The UI verb.", UI_VERBS))
                .put("text", stringProperty("Selector: case-insensitive substring of node text."))
                .put("desc", stringProperty("Selector: case-insensitive substring of content-desc."))
                .put("id", stringProperty("Selector: resource-id, full or short form like settings_action_bar."))
                .put("package", stringProperty("Selector: exact package name of the node."))
                .put("clickable", booleanProperty("Selector: match only clickable (true) or non-clickable (false) nodes."))
                .put("filter", stringProperty("dump: case-insensitive substring across text, desc, id, hint, class and package."))
                .put("clickableOnly", booleanProperty("dump: keep only clickable or long-clickable nodes.", false))
                .put("limit", integerProperty("dump: maximum nodes returned, 1 to 1000 (default 150).", 150))
                .put("x", integerProperty("tap: screen x in pixels, 0 to 10000 (requires y)."))
                .put("y", integerProperty("tap: screen y in pixels, 0 to 10000 (requires x)."))
                .put("x1", integerProperty("swipe: start x."))
                .put("y1", integerProperty("swipe: start y."))
                .put("x2", integerProperty("swipe: end x."))
                .put("y2", integerProperty("swipe: end y."))
                .put("durationMs", integerProperty("swipe: gesture duration in ms, 50 to 10000 (default 300).", 300))
                .put("value", stringProperty("text: string to type, 1 to 500 characters; spaces are encoded for input text."))
                .put("key", stringProperty("key: numeric keycode or KEYCODE_NAME like KEYCODE_HOME or BACK."))
                .put("timeoutMs", integerProperty("wait: maximum wait in ms, 100 to 60000 (default 5000).", 5_000))
                .put("intervalMs", integerProperty("wait: poll interval in ms, 50 to 5000 (default 300).", 300)),
            required = listOf("verb"),
        ),
        destructive = false,
        escalates = { args -> uiEscalates(args) },
        requires = ToolRequirement(privilege = true),
    ) { args, _ ->
        UiController(shell).run(parseUiRequest(args))
    }
}
