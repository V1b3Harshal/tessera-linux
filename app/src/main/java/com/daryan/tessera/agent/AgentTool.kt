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
    val destructive: Boolean = false,
    val handler: suspend (JSONObject, AgentCall) -> Any?,
)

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
