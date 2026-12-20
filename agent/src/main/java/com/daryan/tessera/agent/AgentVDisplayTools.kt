// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.container.Privilege
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** The fixed verbs `device.vdisplay` dispatches through. */
internal val VDISPLAY_VERBS = listOf(
    "create", "launch", "tree", "tap", "swipe", "text", "key", "wait", "shot", "release", "list",
)

/**
 * One validated `device.vdisplay` call. Parsing is pure so the tool and the JVM tests agree on
 * what each verb accepts before any binder call is made. Display 0 is refused here, in
 * [Privilege], and again inside the privileged service: it is the user's own screen.
 */
internal sealed interface VDisplayRequest {
    val verb: String

    data class Create(val width: Int, val height: Int, val density: Int) : VDisplayRequest {
        override val verb = "create"
    }

    data class Launch(val display: Int, val component: String) : VDisplayRequest {
        override val verb = "launch"
    }

    data class Tree(
        val display: Int,
        val filter: String?,
        val clickableOnly: Boolean,
        val limit: Int,
        val timeoutMs: Long,
    ) : VDisplayRequest {
        override val verb = "tree"
    }

    data class Tap(val display: Int, val selector: UiSelector, val x: Int?, val y: Int?) : VDisplayRequest {
        override val verb = "tap"
    }

    data class Swipe(
        val display: Int,
        val x1: Int,
        val y1: Int,
        val x2: Int,
        val y2: Int,
        val durationMs: Int,
    ) : VDisplayRequest {
        override val verb = "swipe"
    }

    data class Text(val display: Int, val value: String) : VDisplayRequest {
        override val verb = "text"
    }

    data class Key(val display: Int, val key: String) : VDisplayRequest {
        override val verb = "key"
    }

    data class Wait(
        val display: Int,
        val selector: UiSelector,
        val timeoutMs: Long,
        val intervalMs: Long,
    ) : VDisplayRequest {
        override val verb = "wait"
    }

    data class Shot(val display: Int, val maxDim: Int, val path: String?) : VDisplayRequest {
        override val verb = "shot"
    }

    data class Release(val display: Int) : VDisplayRequest {
        override val verb = "release"
    }

    data object ListDisplays : VDisplayRequest {
        override val verb = "list"
    }
}

/** Reads the display id argument and refuses 0, negative and non-integer ids before any call. */
internal fun requireVDisplayId(args: JSONObject, key: String = "display"): Int {
    if (!args.has(key)) {
        throw IllegalArgumentException("$key is required: pass the positive display id returned by device.vdisplay create")
    }
    val raw = args.opt(key)
    if (raw !is Number) throw IllegalArgumentException("$key must be a number")
    val id = raw.toDouble()
    if (id != id.toInt().toDouble() || id < 1 || id > 100_000) {
        if (id == 0.0) {
            throw IllegalArgumentException(
                "display 0 refused: it is the user's screen; only a positive id returned by device.vdisplay create is accepted",
            )
        }
        throw IllegalArgumentException("$key must be a positive virtual-display id returned by create")
    }
    return id.toInt()
}

internal fun parseVDisplayRequest(args: JSONObject): VDisplayRequest {
    val verb = args.optString("verb").trim().lowercase()
    return when (verb) {
        "create" -> {
            val width = args.optInt("width", 1080)
            val height = args.optInt("height", 1920)
            val density = args.optInt("density", 420)
            if (width !in 240..2400) throw IllegalArgumentException("width must be 240 to 2400 pixels")
            if (height !in 240..3840) throw IllegalArgumentException("height must be 240 to 3840 pixels")
            if (density !in 120..640) throw IllegalArgumentException("density must be 120 to 640 dpi")
            if (width.toLong() * height > 4_000_000L) {
                throw IllegalArgumentException("width x height must stay within 4000000 pixels")
            }
            VDisplayRequest.Create(width, height, density)
        }
        "launch" -> VDisplayRequest.Launch(
            display = requireVDisplayId(args),
            component = validateVDisplayComponent(args.requireString("component")),
        )
        "tree" -> VDisplayRequest.Tree(
            display = requireVDisplayId(args),
            filter = args.optionalString("filter")?.also {
                if (it.length > 200) throw IllegalArgumentException("filter must be at most 200 characters")
            },
            clickableOnly = args.optBoolean("clickableOnly", false),
            limit = args.optInt("limit", 150).also {
                if (it !in 1..1_000) throw IllegalArgumentException("limit must be 1 to 1000")
            },
            timeoutMs = args.optLong("timeoutMs", 5_000).also {
                if (it !in 100..15_000) throw IllegalArgumentException("timeoutMs must be 100 to 15000")
            },
        )
        "tap" -> {
            val display = requireVDisplayId(args)
            val selector = selectorFrom(args)
            val hasX = args.has("x")
            val hasY = args.has("y")
            if (hasX || hasY) {
                if (!hasX || !hasY) throw IllegalArgumentException("tap at a point needs both x and y")
                if (!selector.isEmpty) {
                    throw IllegalArgumentException("tap takes either x and y or selector fields, not both")
                }
                VDisplayRequest.Tap(
                    display = display,
                    selector = UiSelector(),
                    x = requireCoordinate(args.optInt("x", -1), "x"),
                    y = requireCoordinate(args.optInt("y", -1), "y"),
                )
            } else {
                if (selector.isEmpty) {
                    throw IllegalArgumentException("tap needs x and y, or a selector (text, desc, id, package, clickable)")
                }
                VDisplayRequest.Tap(display, selector, null, null)
            }
        }
        "swipe" -> VDisplayRequest.Swipe(
            display = requireVDisplayId(args),
            x1 = requireCoordinate(requireDisplayInt(args, "x1"), "x1"),
            y1 = requireCoordinate(requireDisplayInt(args, "y1"), "y1"),
            x2 = requireCoordinate(requireDisplayInt(args, "x2"), "x2"),
            y2 = requireCoordinate(requireDisplayInt(args, "y2"), "y2"),
            durationMs = args.optInt("durationMs", 300).also {
                if (it !in 50..10_000) throw IllegalArgumentException("durationMs must be 50 to 10000")
            },
        )
        "text" -> VDisplayRequest.Text(
            display = requireVDisplayId(args),
            value = validateInputText(args.requireString("value")),
        )
        "key" -> VDisplayRequest.Key(
            display = requireVDisplayId(args),
            key = normalizeKey(args.requireString("key")),
        )
        "wait" -> {
            val display = requireVDisplayId(args)
            val selector = selectorFrom(args)
            if (selector.isEmpty) {
                throw IllegalArgumentException("wait needs a selector (text, desc, id, package, clickable)")
            }
            VDisplayRequest.Wait(
                display = display,
                selector = selector,
                timeoutMs = args.optLong("timeoutMs", 5_000).also {
                    if (it !in 100..60_000) throw IllegalArgumentException("timeoutMs must be 100 to 60000")
                },
                intervalMs = args.optLong("intervalMs", 300).also {
                    if (it !in 50..5_000) throw IllegalArgumentException("intervalMs must be 50 to 5000")
                },
            )
        }
        "shot" -> VDisplayRequest.Shot(
            display = requireVDisplayId(args),
            maxDim = args.optInt("maxDim", 1_280).also {
                if (it !in 240..2400) throw IllegalArgumentException("maxDim must be 240 to 2400")
            },
            path = args.optionalString("path")?.also {
                if (it.length > 400) throw IllegalArgumentException("path must be at most 400 characters")
                if (!it.startsWith("/")) throw IllegalArgumentException("path must be absolute")
            },
        )
        "release" -> VDisplayRequest.Release(requireVDisplayId(args))
        "list" -> VDisplayRequest.ListDisplays
        else -> throw IllegalArgumentException("verb must be one of $VDISPLAY_VERBS")
    }
}

private fun requireDisplayInt(args: JSONObject, key: String): Int {
    if (!args.has(key)) throw IllegalArgumentException("$key is required")
    val value = args.opt(key)
    if (value !is Number) throw IllegalArgumentException("$key must be a number")
    return value.toInt()
}

private fun validateVDisplayComponent(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty() || value.length > 200) {
        throw IllegalArgumentException("component must be 1 to 200 characters")
    }
    val pattern = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+(/[A-Za-z0-9_.$]+)?""")
    if (!pattern.matches(value)) {
        throw IllegalArgumentException("component must be an Android package or package/activity")
    }
    return value
}

/** Verbs that change phone state or drive an app ask for the usual approval; reads and cleanup do not. */
internal fun vdisplayEscalates(args: JSONObject): Boolean =
    args.optString("verb").trim().lowercase() in setOf("create", "launch", "tap", "swipe", "text", "key")

/**
 * Runs validated [VDisplayRequest]s through the Shizuku privileged service and reports the
 * route and the Shizuku identity that ran them.
 */
internal class VDisplayController(private val bridge: AgentBridge) {
    private data class LoadedTree(
        val hierarchy: UiHierarchy,
        val windows: Int,
        val waitedMs: Long,
    )

    suspend fun run(request: VDisplayRequest): JSONObject = when (request) {
        is VDisplayRequest.Create -> create(request)
        is VDisplayRequest.Launch -> launch(request)
        is VDisplayRequest.Tree -> tree(request)
        is VDisplayRequest.Tap -> tap(request)
        is VDisplayRequest.Swipe -> swipe(request)
        is VDisplayRequest.Text -> text(request)
        is VDisplayRequest.Key -> key(request)
        is VDisplayRequest.Wait -> wait(request)
        is VDisplayRequest.Shot -> shot(request)
        is VDisplayRequest.Release -> release(request)
        VDisplayRequest.ListDisplays -> list()
    }

    private fun base(route: String): JSONObject = JSONObject()
        .put("route", route)
        .put("identity", identity())

    private fun identity(): String = when (Privilege.status(bridge.context, null).shizuku) {
        Privilege.ShizukuState.Root -> "shizuku:uid0"
        Privilege.ShizukuState.Shell -> "shizuku:uid2000"
        else -> "none"
    }

    private fun <T> unwrap(outcome: Privilege.BinderOutcome<T>): T =
        outcome.value ?: throw IllegalStateException(outcome.error ?: "the virtual display service did not answer")

    private suspend fun create(request: VDisplayRequest.Create): JSONObject {
        val info = unwrap(Privilege.vdisplayCreate(bridge.context, request.width, request.height, request.density))
        return base("IDisplayManager.createVirtualDisplay")
            .put("display", info.display)
            .put("width", info.width)
            .put("height", info.height)
            .put("density", info.density)
    }

    private suspend fun launch(request: VDisplayRequest.Launch): JSONObject {
        val result = unwrap(Privilege.vdisplayLaunch(bridge.context, request.display, request.component))
        return base("am start --display + dumpsys activity activities")
            .put("display", result.display)
            .put("component", result.component)
            .put("placed", result.placed)
            .put("top", result.top.ifEmpty { JSONObject.NULL })
            .put("display0Before", result.display0Before.ifEmpty { JSONObject.NULL })
            .put("display0After", result.display0After.ifEmpty { JSONObject.NULL })
            .put("output", result.output)
    }

    private suspend fun loadTree(display: Int, timeoutMs: Int): LoadedTree {
        val tree = unwrap(Privilege.vdisplayTree(bridge.context, display, 1_000, timeoutMs))
        return LoadedTree(
            hierarchy = parseUiHierarchy(tree.xml, 1_000),
            windows = tree.windows,
            waitedMs = tree.waitedMs,
        )
    }

    private suspend fun tree(request: VDisplayRequest.Tree): JSONObject {
        val loaded = loadTree(request.display, request.timeoutMs.toInt())
        val hierarchy = loaded.hierarchy
        val filtered = hierarchy.nodes.filter { node ->
            (!request.clickableOnly || node.clickable || node.longClickable) &&
                (request.filter == null || node.matchesFilter(request.filter))
        }
        val shown = filtered.take(request.limit)
        return base("UiAutomation.getWindowsOnAllDisplays")
            .put("display", request.display)
            .put("windows", loaded.windows)
            .put("waitedMs", loaded.waitedMs)
            .put("rotation", hierarchy.rotation ?: JSONObject.NULL)
            .put("totalNodes", hierarchy.totalNodes)
            .put("matched", filtered.size)
            .put("returned", shown.size)
            .put("truncated", hierarchy.truncated || !hierarchy.xmlComplete || filtered.size > shown.size)
            .put("nodes", JSONArray(shown.map { it.toJson() }))
    }

    private suspend fun tap(request: VDisplayRequest.Tap): JSONObject {
        if (request.x != null && request.y != null) {
            unwrap(Privilege.vdisplayTap(bridge.context, request.display, request.x, request.y))
            return base("IInputManager.injectInputEvent")
                .put("display", request.display)
                .put("x", request.x)
                .put("y", request.y)
                .put("dispatched", true)
        }
        val loaded = loadTree(request.display, TAP_TREE_TIMEOUT_MS)
        val node = findUiNode(loaded.hierarchy, request.selector, requireBounds = true)
            ?: throw IllegalStateException(
                "no tappable node matches ${request.selector.describe()} on display ${request.display} " +
                    "(${loaded.hierarchy.nodes.size} nodes on screen; call device.vdisplay tree to inspect)",
            )
        val bounds = node.bounds!!
        unwrap(Privilege.vdisplayTap(bridge.context, request.display, bounds.centerX, bounds.centerY))
        return base("IInputManager.injectInputEvent")
            .put("display", request.display)
            .put("x", bounds.centerX)
            .put("y", bounds.centerY)
            .put("node", node.toJson())
            .put("dispatched", true)
    }

    private suspend fun swipe(request: VDisplayRequest.Swipe): JSONObject {
        unwrap(
            Privilege.vdisplaySwipe(
                bridge.context,
                request.display,
                request.x1,
                request.y1,
                request.x2,
                request.y2,
                request.durationMs,
            ),
        )
        return base("IInputManager.injectInputEvent")
            .put("display", request.display)
            .put("x1", request.x1).put("y1", request.y1)
            .put("x2", request.x2).put("y2", request.y2)
            .put("durationMs", request.durationMs)
            .put("dispatched", true)
    }

    private suspend fun text(request: VDisplayRequest.Text): JSONObject {
        val result = unwrap(Privilege.vdisplayText(bridge.context, request.display, request.value))
        return base("PrivilegedService.vdisplayText (${result.route})")
            .put("display", request.display)
            .put("length", result.length)
            .put("dispatched", true)
    }

    private suspend fun key(request: VDisplayRequest.Key): JSONObject {
        val code = resolveKeyCode(request.key)
        unwrap(Privilege.vdisplayKey(bridge.context, request.display, code))
        return base("IInputManager.injectInputEvent")
            .put("display", request.display)
            .put("keyCode", code)
            .put("dispatched", true)
    }

    private suspend fun wait(request: VDisplayRequest.Wait): JSONObject {
        val start = System.nanoTime()
        var attempts = 0
        var lastError: String? = null
        while (true) {
            attempts++
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            val remaining = request.timeoutMs - elapsedMs
            val callTimeout = remaining.coerceIn(200L, 2_000L).toInt()
            val hierarchy = try {
                loadTree(request.display, callTimeout).hierarchy
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
                null
            }
            val node = hierarchy?.let { findUiNode(it, request.selector) }
            if (node != null) {
                return base("UiAutomation.getWindowsOnAllDisplays")
                    .put("display", request.display)
                    .put("found", true)
                    .put("attempts", attempts)
                    .put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
                    .put("node", node.toJson())
            }
            val elapsed = (System.nanoTime() - start) / 1_000_000
            if (elapsed >= request.timeoutMs) {
                val suffix = lastError?.let { "; last tree error: $it" }.orEmpty()
                throw IllegalStateException(
                    "timed out after ${request.timeoutMs} ms waiting for ${request.selector.describe()} " +
                        "on display ${request.display} ($attempts attempts$suffix)",
                )
            }
            delay(minOf(request.intervalMs, request.timeoutMs - elapsed).coerceAtLeast(1L))
        }
    }

    private suspend fun shot(request: VDisplayRequest.Shot): JSONObject {
        val capture = unwrap(Privilege.vdisplayScreenshot(bridge.context, request.display, request.maxDim))
        val file = shotFile(request.display, request.path)
        try {
            file.parentFile?.mkdirs()
            file.writeBytes(capture.png)
        } catch (e: Exception) {
            throw IllegalStateException(
                "couldn't write screenshot to ${file.path}: ${e.message ?: e.javaClass.simpleName}. " +
                    "Grant storage access in Settings › Apps › Tessera › Permissions › Files and media.",
            )
        }
        return base("ImageReader RGBA_8888 + PNG")
            .put("display", request.display)
            .put("path", file.path)
            .put("width", capture.width)
            .put("height", capture.height)
            .put("bytes", capture.png.size)
            .put("luma", capture.luma)
            .put("scaled", capture.scaled)
            .put("saved", true)
    }

    private suspend fun release(request: VDisplayRequest.Release): JSONObject {
        val released = unwrap(Privilege.vdisplayRelease(bridge.context, request.display))
        return base("IDisplayManager.releaseVirtualDisplay")
            .put("display", request.display)
            .put("released", released)
    }

    private suspend fun list(): JSONObject {
        val displays = unwrap(Privilege.vdisplayList(bridge.context))
        return base("PrivilegedService.vdisplayList")
            .put("count", displays.size)
            .put(
                "displays",
                JSONArray().also { out ->
                    displays.forEach { info ->
                        out.put(
                            JSONObject()
                                .put("display", info.display)
                                .put("width", info.width)
                                .put("height", info.height)
                                .put("density", info.density),
                        )
                    }
                },
            )
    }

    private fun shotFile(display: Int, raw: String?): File {
        val file = if (raw != null) File(raw) else File("/sdcard/Download", "tessera-vdisplay-$display.png")
        if (!file.isAbsolute) throw IllegalArgumentException("path must be absolute")
        val canonical = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
        val roots = listOf(
            "/sdcard",
            "/storage/emulated/0",
            "/storage/self/primary",
            bridge.container.diagnostics.dir.path,
        ).map { runCatching { File(it).canonicalPath }.getOrDefault(it) }
        val allowed = roots.any { root -> canonical.path == root || canonical.path.startsWith("$root/") }
        if (!allowed) {
            throw IllegalArgumentException("path must be in shared storage (/sdcard/...) or Tessera's diagnostics folder")
        }
        return canonical
    }

    private fun resolveKeyCode(key: String): Int {
        val code = if (key.all { it.isDigit() }) {
            key.toIntOrNull() ?: -1
        } else {
            runCatching { android.view.KeyEvent.keyCodeFromString(key) }.getOrDefault(-1)
        }
        if (code !in 1..1_000) throw IllegalArgumentException("unknown key $key; use a keycode or KEYCODE_NAME")
        return code
    }

    companion object {
        private const val TAP_TREE_TIMEOUT_MS = 3_000
    }
}

internal fun registerVDisplayTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    add(
        "device.vdisplay",
        "device",
        "Drive an app on a virtual display",
        "Creates a private virtual display inside the privileged service and drives an app on it without touching the user's screen (display 0 is refused for every verb). " +
            "`create` allocates a virtual display (width, height, density defaults 1080x1920 at 420 dpi) and returns a positive id; `launch` starts a package or package/activity on that display with `am start --display` and reports whether it became the top resumed activity there; " +
            "`tree` returns compact accessibility nodes with bounds and centers (filter, clickableOnly, limit, timeoutMs); `tap` hits x/y or the center of the first node matching selector fields (text, desc, id, package, clickable), `swipe` drags between points, `text` sets the focused editable field, `key` sends a keycode or KEYCODE_NAME; " +
            "`wait` polls a selector until it appears; `shot` saves a PNG screenshot under shared storage and returns its path, size and luma (maxDim, path); `release` frees a display created by this service and `list` shows active ones. " +
            "Every result names the route and Shizuku identity that ran it.",
        objectSchema(
            JSONObject()
                .put("verb", stringProperty("The virtual-display verb.", VDISPLAY_VERBS))
                .put("display", integerProperty("Display id returned by create (> 0); display 0 is refused."))
                .put("width", integerProperty("create: width in pixels, 240 to 2400 (default 1080).", 1080))
                .put("height", integerProperty("create: height in pixels, 240 to 3840 (default 1920).", 1920))
                .put("density", integerProperty("create: density in dpi, 120 to 640 (default 420).", 420))
                .put("component", stringProperty("launch: Android package or package/activity."))
                .put("filter", stringProperty("tree: case-insensitive substring across text, desc, id, class and package."))
                .put("clickableOnly", booleanProperty("tree: keep only clickable or long-clickable nodes.", false))
                .put("limit", integerProperty("tree: maximum nodes returned, 1 to 1000 (default 150).", 150))
                .put("text", stringProperty("tap/wait: selector, case-insensitive substring of node text."))
                .put("desc", stringProperty("tap/wait: selector, case-insensitive substring of content-desc."))
                .put("id", stringProperty("tap/wait: selector, resource-id full or short form."))
                .put("package", stringProperty("tap/wait: selector, exact package name of the node."))
                .put("clickable", booleanProperty("tap/wait: selector, match clickable (true) or non-clickable (false) nodes."))
                .put("x", integerProperty("tap: x in display pixels."))
                .put("y", integerProperty("tap: y in display pixels (requires x)."))
                .put("x1", integerProperty("swipe: start x."))
                .put("y1", integerProperty("swipe: start y."))
                .put("x2", integerProperty("swipe: end x."))
                .put("y2", integerProperty("swipe: end y."))
                .put("durationMs", integerProperty("swipe: gesture duration in ms, 50 to 10000 (default 300).", 300))
                .put("value", stringProperty("text: string to set on the focused editable field, 1 to 500 characters."))
                .put("key", stringProperty("key: numeric keycode or KEYCODE_NAME like KEYCODE_HOME or BACK."))
                .put("timeoutMs", integerProperty("tree/wait: timeout in ms (tree 100 to 15000, wait 100 to 60000; default 5000).", 5_000))
                .put("intervalMs", integerProperty("wait: poll interval in ms, 50 to 5000 (default 300).", 300))
                .put("maxDim", integerProperty("shot: longest PNG edge in pixels, 240 to 2400 (default 1280).", 1_280))
                .put("path", stringProperty("shot: absolute output path in shared storage (default /sdcard/Download/tessera-vdisplay-<display>.png).")),
            required = listOf("verb"),
        ),
        destructive = false,
        escalates = { args -> vdisplayEscalates(args) },
        requires = ToolRequirement(privilege = true, shizuku = true, virtualDisplay = true),
    ) { args, _ ->
        VDisplayController(bridge).run(parseVDisplayRequest(args))
    }
}
