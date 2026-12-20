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
    fun toJson(): JSONObject = JSONObject().apply {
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
    val matches = hierarchy.nodes.filter { node ->
        selector.matches(node) && (!requireBounds || node.bounds != null)
    }
    return matches.firstOrNull { it.clickable } ?: matches.firstOrNull()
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
) {
    val isEmpty: Boolean
        get() = text == null && desc == null && resourceId == null && packageName == null && clickable == null

    fun matches(node: UiNode): Boolean {
        if (text != null && !node.text.contains(text, ignoreCase = true)) return false
        if (desc != null && !node.desc.contains(desc, ignoreCase = true)) return false
        if (resourceId != null && !resourceIdMatches(node.resourceId, resourceId)) return false
        if (packageName != null && node.packageName != packageName) return false
        if (clickable != null && node.clickable != clickable) return false
        return true
    }

    fun describe(): String = buildList {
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
    args.optString("verb").lowercase() in setOf("tap", "swipe", "text", "key")

private const val MAX_TEXT = 600
private const val MAX_ID = 240
