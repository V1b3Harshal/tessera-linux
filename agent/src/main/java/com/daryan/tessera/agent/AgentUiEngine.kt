// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure parsing and validation for `device.ui`: the Android uiautomator XML hierarchy, the
 * selectors a wait uses, the top resumed activity from dumpsys, and the input validators.
 * Kept without Android calls so every rule is pinned by JVM tests.
 */

internal data class UiBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun toJson(): JSONArray = JSONArray().put(left).put(top).put(right).put(bottom)
}

internal data class UiNode(
    val text: String,
    val desc: String,
    val resourceId: String,
    val className: String,
    val packageName: String,
    val hint: String,
    val bounds: UiBounds?,
    val clickable: Boolean,
    val longClickable: Boolean,
    val scrollable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val focused: Boolean,
    val selected: Boolean,
    val password: Boolean,
    val editable: Boolean = false,
) {
    /** Compact MCP shape: keep what an agent needs to choose a target, drop fields that are empty or false. */
    fun toJson(ref: Int? = null): JSONObject = JSONObject().apply {
        if (ref != null) put("ref", ref)
        if (text.isNotEmpty()) put("text", text)
        if (desc.isNotEmpty()) put("desc", desc)
        if (resourceId.isNotEmpty()) put("id", resourceId)
        if (hint.isNotEmpty()) put("hint", hint)
        if (className.isNotEmpty()) put("class", className)
        if (packageName.isNotEmpty()) put("package", packageName)
        bounds?.let {
            put("bounds", it.toJson())
            put("center", JSONArray().put(it.centerX).put(it.centerY))
        }
        if (clickable) put("clickable", true)
        if (longClickable) put("longClickable", true)
        if (scrollable) put("scrollable", true)
        if (checkable) put("checked", checked)
        if (!enabled) put("enabled", false)
        if (focused) put("focused", true)
        if (selected) put("selected", true)
        if (password) put("password", true)
        if (editable) put("editable", true)
    }

    fun matchesFilter(filter: String): Boolean =
        text.contains(filter, ignoreCase = true) ||
            desc.contains(filter, ignoreCase = true) ||
            resourceId.contains(filter, ignoreCase = true) ||
            hint.contains(filter, ignoreCase = true) ||
            className.contains(filter, ignoreCase = true) ||
            packageName.contains(filter, ignoreCase = true)
}

internal data class UiHierarchy(
    val rotation: Int?,
    val nodes: List<UiNode>,
    val totalNodes: Int,
    /** False when the XML stopped before `</hierarchy>` (read cap cut it mid-document). */
    val xmlComplete: Boolean = true,
) {
    val truncated: Boolean get() = totalNodes > nodes.size
}

/**
 * Parses the XML `uiautomator dump` writes: a flat list of `<node ...>` tags inside `<hierarchy>`.
 * Input is bounded and attribute values are XML-decoded; malformed nodes are skipped rather than
 * throwing so one odd attribute cannot hide the rest of the screen.
 */
internal fun parseUiHierarchy(xml: String, maxNodes: Int = 1_000): UiHierarchy {
    val rotation = Regex("""<hierarchy[^>]*\brotation="(-?\d+)"""").find(xml)?.groupValues?.get(1)?.toIntOrNull()
    val tag = Regex("""<node\b([^>]*)>""")
    val attr = Regex("""([A-Za-z0-9_:-]+)="([^"]*)"""")
    val boundsPattern = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
    val nodes = ArrayList<UiNode>()
    var total = 0
    for (match in tag.findAll(xml)) {
        total++
        if (nodes.size >= maxNodes) continue
        val attrs = LinkedHashMap<String, String>()
        for (a in attr.findAll(match.groupValues[1])) {
            attrs[a.groupValues[1]] = decodeXmlEntities(a.groupValues[2])
        }
        val bounds = boundsPattern.find(attrs["bounds"].orEmpty())?.let { m ->
            UiBounds(
                m.groupValues[1].toIntOrNull() ?: return@let null,
                m.groupValues[2].toIntOrNull() ?: return@let null,
                m.groupValues[3].toIntOrNull() ?: return@let null,
                m.groupValues[4].toIntOrNull() ?: return@let null,
            )
        }
        nodes += UiNode(
            text = attrs["text"].orEmpty().take(MAX_TEXT),
            desc = attrs["content-desc"].orEmpty().take(MAX_TEXT),
            resourceId = attrs["resource-id"].orEmpty().take(MAX_ID),
            className = attrs["class"].orEmpty().take(MAX_ID),
            packageName = attrs["package"].orEmpty().take(MAX_ID),
            hint = attrs["hint"].orEmpty().take(MAX_TEXT),
            bounds = bounds,
            clickable = attrs["clickable"] == "true",
            longClickable = attrs["long-clickable"] == "true",
            scrollable = attrs["scrollable"] == "true",
            checkable = attrs["checkable"] == "true",
            checked = attrs["checked"] == "true",
            enabled = attrs["enabled"] != "false",
            focused = attrs["focused"] == "true",
            selected = attrs["selected"] == "true",
            password = attrs["password"] == "true",
            editable = attrs["editable"] == "true",
        )
    }
    return UiHierarchy(rotation, nodes, total, xmlComplete = xml.contains("</hierarchy>"))
}

/** First node matching [selector], preferring clickable matches and nodes with bounds. */
internal fun findUiNode(hierarchy: UiHierarchy, selector: UiSelector, requireBounds: Boolean = false): UiNode? {
    if (selector.ref != null) {
        val node = hierarchy.nodes.getOrNull(selector.ref - 1) ?: return null
        if (!selector.matches(node) || (requireBounds && node.bounds == null)) return null
        return node
    }
    val matches = hierarchy.nodes.filter { node ->
        selector.matches(node) && (!requireBounds || node.bounds != null)
    }
    return matches.firstOrNull { it.clickable } ?: matches.firstOrNull()
}

/** Position of [node] in the hierarchy plus one: the ref a dump returns and a later selector uses. */
internal fun refOf(hierarchy: UiHierarchy, node: UiNode): Int? {
    val index = hierarchy.nodes.indexOfFirst { it === node }
    return if (index >= 0) index + 1 else null
}

/** A stable signature of what is on screen, for telling whether an action changed it. */
internal fun hierarchySignature(hierarchy: UiHierarchy): String = buildString {
    append(hierarchy.rotation ?: "-")
    append('|')
    for (node in hierarchy.nodes) {
        append(node.text).append('\u001f')
        append(node.desc).append('\u001f')
        append(node.resourceId).append('\u001f')
        append(node.packageName).append('\u001f')
        append(node.checked).append('\u001f')
        append(node.bounds?.toJson()?.toString() ?: "").append('\u001e')
    }
}

/**
 * The deepest node whose bounds contain the point, if it is not [target] and not inside it.
 * A clickable target whose centre belongs to an unrelated window (a keyboard, a dialog) is
 * reported as covered instead of being tapped blind. Only nodes drawn after the target in the
 * hierarchy (later siblings, overlays, other windows) can cover it; ancestors appear earlier.
 */
internal fun occluderAt(hierarchy: UiHierarchy, target: UiNode): UiNode? {
    val bounds = target.bounds ?: return null
    val targetIndex = hierarchy.nodes.indexOfFirst { it === target }
    if (targetIndex < 0) return null
    val x = bounds.centerX
    val y = bounds.centerY
    var hit: UiNode? = null
    for (i in targetIndex + 1 until hierarchy.nodes.size) {
        val node = hierarchy.nodes[i]
        val b = node.bounds ?: continue
        if (b.right <= b.left || b.bottom <= b.top) continue
        if (x < b.left || x > b.right || y < b.top || y > b.bottom) continue
        val insideTarget = b.left >= bounds.left && b.top >= bounds.top && b.right <= bounds.right && b.bottom <= bounds.bottom
        if (insideTarget) continue
        val foreign = node.packageName.isNotEmpty() && node.packageName != target.packageName
        if (!node.clickable && !node.longClickable && !node.scrollable && !foreign) continue
        hit = node
    }
    return hit
}

/** Scroll gesture points inside [area] (or a default 1080x1920 when the hierarchy gave none). */
internal fun scrollPoints(area: UiBounds?, direction: String, amount: Double): IntArray {
    val box = area ?: UiBounds(0, 0, 1080, 1920)
    val width = (box.right - box.left).coerceAtLeast(1)
    val height = (box.bottom - box.top).coerceAtLeast(1)
    val fraction = amount.coerceIn(0.1, 0.9)
    return when (direction) {
        "up" -> {
            val x = box.left + width / 2
            val start = box.top + (height * 0.25).toInt()
            val end = box.top + (height * (0.25 + 0.5 * fraction)).toInt()
            intArrayOf(x, start, x, end)
        }
        "down" -> {
            val x = box.left + width / 2
            val start = box.top + (height * 0.75).toInt()
            val end = box.top + (height * (0.75 - 0.5 * fraction)).toInt()
            intArrayOf(x, start, x, end)
        }
        "right" -> {
            val y = box.top + height / 2
            val start = box.left + (width * 0.25).toInt()
            val end = box.left + (width * (0.25 + 0.5 * fraction)).toInt()
            intArrayOf(start, y, end, y)
        }
        else -> {
            val y = box.top + height / 2
            val start = box.left + (width * 0.75).toInt()
            val end = box.left + (width * (0.75 - 0.5 * fraction)).toInt()
            intArrayOf(start, y, end, y)
        }
    }
}

/** Named system buttons: live uses input keyevent or cmd statusbar; vdisplay uses the keycode. */
internal val NAMED_PRESSES = listOf("back", "home", "recents", "notifications", "quick_settings")

internal fun keyCodeForPress(name: String): String? = when (name.lowercase()) {
    "back" -> "KEYCODE_BACK"
    "home" -> "KEYCODE_HOME"
    "recents" -> "KEYCODE_APP_SWITCH"
    "notifications" -> "KEYCODE_NOTIFICATION"
    else -> null
}

/**
 * Last hierarchy read per screen key ("live" or "display:<id>"), so a ref returned by dump/tree
 * resolves until the next read and a stale one is refused instead of hitting an old position.
 */
internal object UiSnapshots {
    private data class Entry(val hierarchy: UiHierarchy, val at: Long)
    private val entries = HashMap<String, Entry>()
    private const val TTL_MS = 120_000L

    fun put(key: String, hierarchy: UiHierarchy) {
        synchronized(this) { entries[key] = Entry(hierarchy, System.currentTimeMillis()) }
    }

    fun get(key: String): UiHierarchy? = synchronized(this) {
        val entry = entries[key] ?: return null
        if (System.currentTimeMillis() - entry.at > TTL_MS) {
            entries.remove(key)
            return null
        }
        entry.hierarchy
    }

    fun clear(key: String) {
        synchronized(this) { entries.remove(key) }
    }
}

internal fun decodeXmlEntities(text: String): String {
    if ('&' !in text) return text
    val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'")
    return Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""").replace(text) { match ->
        val body = match.groupValues[1]
        when {
            body.startsWith("#x", ignoreCase = true) ->
                body.substring(2).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) } ?: match.value
            body.startsWith("#") ->
                body.substring(1).toIntOrNull()?.takeIf { Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) } ?: match.value
            else -> named[body] ?: match.value
        }
    }
}

/** A wait target: every present field must match; `text` and `desc` are case-insensitive substrings. */
internal data class UiSelector(
    val text: String? = null,
    val desc: String? = null,
    val resourceId: String? = null,
    val packageName: String? = null,
    val clickable: Boolean? = null,
    val ref: Int? = null,
) {
    val isEmpty: Boolean
        get() = text == null && desc == null && resourceId == null && packageName == null && clickable == null && ref == null

    fun matches(node: UiNode): Boolean {
        if (text != null && !node.text.contains(text, ignoreCase = true)) return false
        if (desc != null && !node.desc.contains(desc, ignoreCase = true)) return false
        if (resourceId != null && !resourceIdMatches(node.resourceId, resourceId)) return false
        if (packageName != null && node.packageName != packageName) return false
        if (clickable != null && node.clickable != clickable) return false
        return true
    }

    fun describe(): String = buildList {
        ref?.let { add("ref=$it") }
        text?.let { add("text~\"$it\"") }
        desc?.let { add("desc~\"$it\"") }
        resourceId?.let { add("id=$it") }
        packageName?.let { add("package=$it") }
        clickable?.let { add("clickable=$it") }
    }.joinToString(" ")
}

internal fun resourceIdMatches(actual: String, wanted: String): Boolean {
    val clean = wanted.trim()
    if (clean.isEmpty() || actual.isEmpty()) return false
    return actual == clean ||
        actual == "id/$clean" ||
        actual.endsWith(":id/$clean") ||
        actual.endsWith(":$clean")
}

internal data class TopActivity(val packageName: String, val activity: String, val component: String)

/** Reads the top resumed activity from `dumpsys activity activities` or `dumpsys window` output. */
internal fun parseTopActivity(text: String): TopActivity? {
    val lines = text.lineSequence().map { it.trim() }
    val ordered = listOf("topResumedActivity=", "mResumedActivity=", "ResumedActivity:", "mCurrentFocus=", "mFocusedApp=")
    val pattern = Regex("""\b([A-Za-z][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)""")
    for (marker in ordered) {
        val line = lines.firstOrNull { it.contains(marker) } ?: continue
        val match = pattern.find(line) ?: continue
        val pkg = match.groupValues[1]
        val raw = match.groupValues[2]
        if (pkg == "android" && raw.startsWith("util")) continue
        val activity = if (raw.startsWith(".")) pkg + raw else raw
        return TopActivity(pkg, activity, "$pkg/$raw")
    }
    return null
}

internal fun normalizeKey(raw: String): String {
    val key = raw.trim()
    if (key.isEmpty() || key.length > 48 || !Regex("""[A-Za-z0-9_]+""").matches(key)) {
        throw IllegalArgumentException("key must be a numeric keycode or KEYCODE_NAME like KEYCODE_HOME")
    }
    if (key.all { it.isDigit() }) {
        if (key.length > 4) throw IllegalArgumentException("key code is out of range")
        return key
    }
    val upper = key.uppercase()
    return if (upper.startsWith("KEYCODE_")) upper else "KEYCODE_$upper"
}

internal fun requireCoordinate(value: Int, name: String): Int {
    if (value !in 0..10_000) throw IllegalArgumentException("$name must be 0 to 10000")
    return value
}

internal fun validateInputText(raw: String): String {
    if (raw.isEmpty() || raw.length > 500) throw IllegalArgumentException("text must be 1 to 500 characters")
    val bad = raw.firstOrNull { it == '\u0000' || it == '\n' || it == '\r' || (it < ' ' && it != '\t') || it == '\u007f' }
    if (bad != null) throw IllegalArgumentException("text cannot contain control characters")
    return raw
}

/** `input text` reads `%s` as a space; encode spaces so one shell argument carries the whole string. */
internal fun encodeInputText(raw: String): String = validateInputText(raw).replace(" ", "%s")

/** Decides whether a `device.ui` call changes the screen and so needs the usual approval. */
internal fun uiEscalates(args: JSONObject): Boolean =
    args.optString("verb").lowercase() in
        setOf("tap", "long_press", "swipe", "scroll", "text", "key", "press", "find", "collect")

internal val SCROLL_DIRECTIONS = listOf("up", "down", "left", "right")

internal fun selectorField(args: JSONObject, key: String, max: Int): String? =
    args.optionalString(key)?.also {
        if (it.length > max) throw IllegalArgumentException("$key must be at most $max characters")
    }

internal fun directionField(args: JSONObject): String =
    (args.optionalString("direction") ?: "down").lowercase().also {
        if (it !in SCROLL_DIRECTIONS) throw IllegalArgumentException("direction must be one of $SCROLL_DIRECTIONS")
    }

/** Tessera's own package; device.ui must never read or drive its windows. */
internal const val SELF_UI_PACKAGE = "com.daryan.tessera"
internal const val SELF_UI_REFUSAL =
    "device.ui refuses to read or drive Tessera's own windows; leave Tessera or target another app"

internal fun isSelfUiPackage(packageName: String, selfPackage: String = SELF_UI_PACKAGE): Boolean =
    packageName.trim() == selfPackage

internal fun requireNotSelfUiPackage(packageName: String, selfPackage: String = SELF_UI_PACKAGE) {
    if (isSelfUiPackage(packageName, selfPackage)) throw IllegalArgumentException(SELF_UI_REFUSAL)
}

/** Pure pre-parse/runtime check for selectors or app filters that explicitly target Tessera. */
internal fun uiRequestTargetsSelf(request: UiRequest, selfPackage: String = SELF_UI_PACKAGE): Boolean = when (request) {
    is UiRequest.Tap -> request.selector.packageName?.let { isSelfUiPackage(it, selfPackage) } == true
    is UiRequest.LongPress -> request.selector.packageName?.let { isSelfUiPackage(it, selfPackage) } == true
    is UiRequest.Scroll -> request.container.packageName?.let { isSelfUiPackage(it, selfPackage) } == true
    is UiRequest.Wait -> request.selector.packageName?.let { isSelfUiPackage(it, selfPackage) } == true
    is UiRequest.WaitFor ->
        request.selector.packageName?.let { isSelfUiPackage(it, selfPackage) } == true ||
            request.app?.let { isSelfUiPackage(it, selfPackage) } == true
    is UiRequest.Find -> request.selector.packageName?.let { isSelfUiPackage(it, selfPackage) } == true
    else -> false
}

internal fun hierarchyTouchesSelf(hierarchy: UiHierarchy, selfPackage: String = SELF_UI_PACKAGE): Boolean =
    hierarchy.nodes.any { isSelfUiPackage(it.packageName, selfPackage) }

internal data class WaitForSpec(
    val selector: UiSelector,
    val gone: String?,
    val app: String?,
    val settled: Boolean,
    val timeoutMs: Long,
    val intervalMs: Long,
    val settleMs: Long,
)

internal fun parseWaitForSpec(args: JSONObject, defaultTimeoutMs: Long = 10_000): WaitForSpec {
    val selector = selectorFrom(args)
    val gone = selectorField(args, "gone", 200)
    val app = args.optionalString("app")?.let(::requirePackageName)?.also { requireNotSelfUiPackage(it) }
    val settled = args.optBoolean("settled", false)
    if (selector.isEmpty && gone == null && app == null && !settled) {
        throw IllegalArgumentException("wait_for needs at least one condition: selector fields, gone, app or settled")
    }
    return WaitForSpec(
        selector = selector,
        gone = gone,
        app = app,
        settled = settled,
        timeoutMs = args.optLong("timeoutMs", defaultTimeoutMs).also {
            if (it !in 100..60_000) throw IllegalArgumentException("timeoutMs must be 100 to 60000")
        },
        intervalMs = args.optLong("intervalMs", 300).also {
            if (it !in 50..5_000) throw IllegalArgumentException("intervalMs must be 50 to 5000")
        },
        settleMs = args.optLong("settleMs", 500).also {
            if (it !in 100..5_000) throw IllegalArgumentException("settleMs must be 100 to 5000")
        },
    )
}

internal data class FindSpec(val selector: UiSelector, val direction: String, val maxScrolls: Int)

internal fun parseFindSpec(args: JSONObject): FindSpec {
    val selector = selectorFrom(args)
    if (selector.isEmpty) throw IllegalArgumentException("find needs a selector (text, desc, id, package, clickable)")
    return FindSpec(
        selector = selector,
        direction = directionField(args),
        maxScrolls = args.optInt("maxScrolls", 8).also {
            if (it !in 1..20) throw IllegalArgumentException("maxScrolls must be 1 to 20")
        },
    )
}

internal data class CollectSpec(val direction: String, val maxScrolls: Int, val maxChars: Int)

internal fun parseCollectSpec(args: JSONObject): CollectSpec = CollectSpec(
    direction = directionField(args),
    maxScrolls = args.optInt("maxScrolls", 8).also {
        if (it !in 1..20) throw IllegalArgumentException("maxScrolls must be 1 to 20")
    },
    maxChars = args.optInt("maxChars", 4_000).also {
        if (it !in 100..20_000) throw IllegalArgumentException("maxChars must be 100 to 20000")
    },
)

internal fun parseLongPressDuration(args: JSONObject): Int =
    args.optInt("durationMs", 600).also {
        if (it !in 100..10_000) throw IllegalArgumentException("durationMs must be 100 to 10000")
    }

/** Bounds of every node on screen, or null when the hierarchy gave none. */
internal fun screenBoundsOf(hierarchy: UiHierarchy): UiBounds? {
    var left = Int.MAX_VALUE
    var top = Int.MAX_VALUE
    var right = Int.MIN_VALUE
    var bottom = Int.MIN_VALUE
    for (node in hierarchy.nodes) {
        val b = node.bounds ?: continue
        left = minOf(left, b.left)
        top = minOf(top, b.top)
        right = maxOf(right, b.right)
        bottom = maxOf(bottom, b.bottom)
    }
    return if (left < right && top < bottom) UiBounds(left, top, right, bottom) else null
}

/** Package with the most nodes in the hierarchy, ignoring system UI chrome. */
internal fun dominantPackageOf(hierarchy: UiHierarchy): String? {
    val counts = HashMap<String, Int>()
    for (node in hierarchy.nodes) {
        val pkg = node.packageName
        if (pkg.isEmpty() || pkg == "android" || pkg == "com.android.systemui") continue
        counts[pkg] = (counts[pkg] ?: 0) + 1
    }
    return counts.maxByOrNull { it.value }?.key
}

private const val MAX_TEXT = 600
private const val MAX_ID = 240
