// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * One thing an agent can do with this phone, described the way MCP describes a tool.
 *
 * Tools are registered by providers, never listed anywhere else: the manifest an agent sees is
 * built from these objects at runtime, so a new feature becomes a new tool by registering it.
 * [handler] runs in the app process with the app's own rights; the bridge is only reachable
 * through a socket in the app's private storage.
 */
class AgentTool(
    val name: String,
    /** Grouping for humans and for generated skills; no behaviour depends on it. */
    val group: String,
    val title: String,
    val description: String,
    val input: JSONObject,
    val readOnly: Boolean = false,
    /**
     * Fails safe: a tool that is not declared a pure read is treated as destructive, so forgetting
     * the flag asks the user instead of silently letting an agent change the phone. A mutating
     * tool that is safe to run unsigned says `destructive = false` on purpose.
     */
    val destructive: Boolean = mutatingByDefault(readOnly),
    /**
     * Some calls are routine but become privilege elevation for particular arguments: launching
     * a saved-root app, or passing root=true. They need the same approval as a destructive tool,
     * computed from the arguments at call time, not from the tool's default classification.
     */
    val escalates: (JSONObject) -> Boolean = { false },
    /**
     * The narrowest authority this tool exercises: "files", "device", "session", "agent".
     * Descriptive only. It exists so a reviewer can audit what a build can reach without
     * reading every handler; nothing authorizes a call from it. Authorization stays
     * [readOnly], [destructive] and [escalates], which is what the bridge checks.
     * Blank means the tool's [group] is specific enough; read [effectiveCapability] instead.
     */
    val capability: String = "",
    /**
     * The call handles data the user would not want leaked: Wi-Fi credentials, clipboard text,
     * file contents. Also advisory: it marks what deserves redaction in logs and a closer look
     * in an approval prompt, and never widens or narrows what the tool may do.
     */
    val sensitive: Boolean = false,
    /** The sentence shown in the approval prompt; null keeps the generated copy. */
    val approval: String? = null,
    /**
     * What this phone must offer before the tool is listed or callable — a privileged backend,
     * root, a shell permission, a `cmd` service. Empty means the tool is always present.
     */
    val requires: ToolRequirement = ToolRequirement.None,
    val handler: suspend (JSONObject, AgentCall) -> Any?,
) {
    /** The capability to audit this tool under, falling back to its group. */
    val effectiveCapability: String get() = capability.ifBlank { group }

    /**
     * What the user is asked to allow. A provider writes [approval] when the generated line
     * would mislead; otherwise the first sentence of the description is the honest summary,
     * and keeping it derived means prompt copy cannot drift from the tool's own description.
     */
    fun approvalText(): String {
        approval?.takeIf { it.isNotBlank() }?.let { return it }
        val first = description.trim().substringBefore(". ").trim().trimEnd('.')
        return if (first.isEmpty()) title else "$title: $first"
    }
}

/**
 * The classification a tool gets when its provider does not say: only an explicit read is safe.
 * Kept as a named rule so a test can pin it; a mutating tool that needs no approval declares so.
 */
internal fun mutatingByDefault(readOnly: Boolean): Boolean = !readOnly

/**
 * Whether a call asks for a root identity: the argument when it is present, otherwise the
 * identity the app or shortcut is already saved with. A saved root runner must not be started
 * or rewritten without the same prompt an explicit `root = true` gets, so the rule is named
 * once here and pinned by a test instead of living in three lambdas.
 */
internal fun escalationRequested(explicitRoot: Boolean?, savedRoot: Boolean): Boolean =
    explicitRoot ?: savedRoot

/** What a handler knows about its caller. */
class AgentCall(
    val context: Context,
    /** The container session the call came from, when the harness passed it. */
    val sessionId: String?,
    val tool: String,
)

/** A JSON object with a required string, with the tool's name in the error. */
internal fun JSONObject.requireString(key: String): String =
    optString(key).takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("$key is required")

internal fun JSONObject.optionalString(key: String): String? =
    optString(key).takeIf { it.isNotBlank() }

internal fun JSONObject.requireObject(key: String): JSONObject =
    optJSONObject(key) ?: throw IllegalArgumentException("$key must be an object")

/** Converts Kotlin values (maps, lists, data classes' fields) into something org.json can hold. */
internal fun jsonOf(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is JSONObject, is JSONArray, is String, is Boolean, is Int, is Long, is Double, is Float -> value
    is Number -> value
    is Map<*, *> -> JSONObject().also { o ->
        value.forEach { (k, v) -> o.put(k.toString(), jsonOf(v)) }
    }
    is Iterable<*> -> JSONArray().also { a -> value.forEach { a.put(jsonOf(it)) } }
    is Array<*> -> JSONArray().also { a -> value.forEach { a.put(jsonOf(it)) } }
    is kotlinx.serialization.json.JsonElement -> value.toString()
    else -> value.toString()
}

/** `{"type":"object","properties":{...},"required":[...]}`, the schema shape MCP expects. */
internal fun objectSchema(properties: JSONObject, required: List<String> = emptyList()): JSONObject =
    JSONObject()
        .put("type", "object")
        .put("properties", properties)
        .put("additionalProperties", false)
        .apply { if (required.isNotEmpty()) put("required", JSONArray(required)) }

internal fun stringProperty(description: String, enum: List<String>? = null, default: String? = null): JSONObject =
    JSONObject().put("type", "string").put("description", description).apply {
        if (enum != null) put("enum", JSONArray(enum))
        if (default != null) put("default", default)
    }

internal fun booleanProperty(description: String, default: Boolean? = null): JSONObject =
    JSONObject().put("type", "boolean").put("description", description).apply {
        if (default != null) put("default", default)
    }

internal fun integerProperty(description: String, default: Int? = null): JSONObject =
    JSONObject().put("type", "integer").put("description", description).apply {
        if (default != null) put("default", default)
    }

internal fun arrayProperty(description: String, itemType: String = "string"): JSONObject =
    JSONObject().put("type", "array").put("description", description)
        .put("items", JSONObject().put("type", itemType))

internal fun numberProperty(description: String, default: Double? = null): JSONObject =
    JSONObject().put("type", "number").put("description", description).apply {
        if (default != null) put("default", default)
    }
