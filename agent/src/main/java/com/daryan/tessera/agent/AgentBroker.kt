// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.util.Log
import com.daryan.tessera.container.ContainerPaths
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a request means, apart from how it arrived. [AgentBridge] owns the socket, the client
 * threads and token authentication; it hands each parsed request here with the session it
 * already derived from the token. Kept apart so the protocol rules can be tested without I/O.
 */
/**
 * Arguments shown in the approval prompt. Sensitive tools keep their shape but secret-bearing
 * fields (API keys, passwords, tokens) are masked so credentials never appear on screen.
 */
internal fun approvalArguments(tool: AgentTool, arguments: JSONObject): String {
    val display = if (tool.sensitive) redactApprovalValue(arguments) as JSONObject else arguments
    // JSONObject escapes "/" as "\/"; a path reads better as it was written.
    return display.toString(2).replace("\\/", "/")
}

private val APPROVAL_SECRET_KEYS = setOf(
    "key", "apikey", "secret", "password", "passphrase", "token", "authorization", "credential", "credentials",
)

private fun isApprovalSecretField(name: String): Boolean {
    val normalized = name.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
    if (normalized in APPROVAL_SECRET_KEYS) return true
    return normalized.endsWith("password") || normalized.endsWith("passphrase") ||
        normalized.endsWith("secret") || normalized.endsWith("token") || normalized.endsWith("apikey")
}

internal fun redactApprovalValue(value: Any?): Any? = when (value) {
    is JSONObject -> {
        val copy = JSONObject()
        for (key in value.keys()) {
            val item = value.opt(key)
            copy.put(
                key,
                if (item != null && item != JSONObject.NULL && isApprovalSecretField(key)) "[redacted]"
                else redactApprovalValue(item),
            )
        }
        copy
    }
    is JSONArray -> {
        val copy = JSONArray()
        for (index in 0 until value.length()) copy.put(redactApprovalValue(value.opt(index)))
        copy
    }
    else -> value
}

internal class AgentBroker(private val bridge: AgentBridge) {
    suspend fun dispatch(request: JSONObject, session: String?): JSONObject {
        val id = request.opt("id")
        val method = request.optString("method")
        // A request without "api" is a v1 client: the field was not there when v1 shipped.
        (request.opt("api") as? Number)?.let { api ->
            preflightError(method, api.toInt(), null, false)?.let { return error(id, -32600, it) }
        }
        return try {
            when (method) {
                "hello" -> ok(id, hello())
                "ping" -> ok(id, JSONObject().put("ok", true).put("revision", bridge.registry.revision()))
                "tools/list" -> ok(id, bridge.registry.manifest(bridge.hiddenTools()))
                "tools/call" -> {
                    val params = request.optJSONObject("params") ?: JSONObject()
                    val name = params.optString("name")
                    val arguments = params.optJSONObject("arguments") ?: JSONObject()
                    preflightError(method, null, name, name in bridge.disabledTools())?.let {
                        return error(id, -32602, it)
                    }
                    val tool = bridge.registry.get(name)
                        ?: return error(id, -32601, "Unknown tool $name")
                    // What this phone can actually run, before the call reaches the handler.
                    bridge.profile.checkRequirement(tool.requires)?.let { unmet ->
                        return ok(
                            id,
                            toolError("${tool.name} is unavailable on this phone: ${unmet.reason}. ${unmet.fix}"),
                        )
                    }
                    // Elevation is per call: apps.launch is routine, but apps.launch root=true is not.
                    if (tool.destructive || tool.escalates(arguments)) {
                        approvalProblem(tool, arguments, session)?.let { return ok(id, toolError(it)) }
                    }
                    // A tool that throws is a tool result the model can read and retry from, not a
                    // broken JSON-RPC response the harness treats as the server falling over.
                    try {
                        val result = tool.handler(arguments, AgentCall(bridge.context, session, name))
                        ok(id, toolResult(result))
                    } catch (c: kotlinx.coroutines.CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        Log.w(AgentBridge.TAG, "tool failed: $name", t)
                        ok(id, toolError(t.message ?: t.toString()))
                    }
                }
                "resources/list" -> ok(id, JSONObject().put("resources", resources()))
                "resources/read" -> {
                    val uri = request.optJSONObject("params")?.optString("uri").orEmpty()
                    val text = readResource(uri, session)
                    ok(
                        id,
                        JSONObject().put(
                            "contents",
                            JSONArray().put(JSONObject().put("uri", uri).put("mimeType", "application/json").put("text", text)),
                        ),
                    )
                }
                "prompts/list" -> ok(id, JSONObject().put("prompts", AgentPrompts.list()))
                "prompts/get" -> {
                    val params = request.optJSONObject("params") ?: JSONObject()
                    val name = params.optString("name")
                    val prompt = AgentPrompts.get(name, params.optJSONObject("arguments") ?: JSONObject())
                        ?: return error(id, -32602, "Unknown prompt $name")
                    ok(id, prompt)
                }
                else -> error(id, -32601, "Unknown method $method")
            }
        } catch (t: Throwable) {
            Log.w(AgentBridge.TAG, "tool failed: $method", t)
            error(id, -32000, t.message ?: t.toString())
        }
    }

    /**
     * Whether this destructive call may run, or the reason it may not. Read-only tools never
     * come here. The user's policy wins over the tool's own `destructive` hint: a tool they set
     * to Allow runs without a prompt, one they set to Deny never runs, and Ask waits for the UI.
     */
    private suspend fun approvalProblem(tool: AgentTool, arguments: JSONObject, session: String?): String? {
        val permissions = bridge.permissions
        when (permissions.access(tool.name)) {
            ToolAccess.DENY -> return "${tool.name} is blocked in Tessera \u2192 Agent permissions"
            ToolAccess.ALLOW -> return null
            ToolAccess.ASK -> Unit
        }
        if (permissions.isGrantedForSession(tool.name)) return null
        val request = ApprovalRequest(
            id = APPROVALS.incrementAndGet().toLong(),
            tool = tool.name,
            title = tool.title,
            description = tool.description,
            arguments = approvalArguments(tool, arguments),
            sessionId = session,
        )
        bridge.approvals.ask(request)
        val decision = try {
            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { request.answer.await() }
        } finally {
            bridge.approvals.done(request)
        }
        return when (decision) {
            ApprovalDecision.ONCE -> null
            ApprovalDecision.SESSION -> {
                permissions.grantSession(tool.name)
                null
            }
            ApprovalDecision.ALWAYS -> {
                permissions.setAccess(tool.name, ToolAccess.ALLOW)
                null
            }
            ApprovalDecision.DENY, null -> "The user did not allow ${tool.name}"
        }
    }

    fun hello(): JSONObject = JSONObject()
        .put("protocol", PROTOCOL)
        .put("api", API_VERSION)
        .put("revision", bridge.registry.revision())
        .put("version", bridge.versionName())
        .put("guestDir", ContainerPaths.AGENT_GUEST)
        .put("tools", bridge.registry.toolsJson(bridge.hiddenTools()))
        .put("unavailable", unavailableJson(bridge.unavailableTools()))
        .put("resources", resources())
        .put("instructions", bridge.registry.instructions(disabled = bridge.hiddenTools()))
        .put("config", bridge.config())
        .put("state", bridge.stateText().take(MAX_STATE))

    private fun resources(): JSONArray = JSONArray().apply {
        put(resource("tessera://state", "Phone state", "How this phone and its Linux system are set up right now."))
        put(resource("tessera://capabilities", "Capabilities", "Every tool this Tessera build exposes, with its schema."))
        put(resource("tessera://profile", "Device profile", "What this phone answered: build, privilege, cmd services, features, shell permissions, default handlers, and the tools it cannot run."))
        put(resource("tessera://changelog", "Changelog", "Tools added or changed, newest first, since earlier runs."))
        put(resource("tessera://apps", "Apps", "Launchable Linux apps and shortcuts, with their permissions."))
        put(resource("tessera://info", "Info", "Tessera version, Android version, privilege and backend."))
        put(resource("tessera://doctor", "Doctor", "The live setup check: bridge, guest, displays, harnesses, Android killers."))
        for (pkg in listAppCards(bridge)) {
            put(resource("tessera://app/$pkg", "App card: $pkg", "Capability card scanned by apps.mcpfy for $pkg: metadata, launcher, activities, services, receivers, providers and intents discovered on this phone."))
        }
    }

    private fun resource(uri: String, name: String, description: String) = JSONObject()
        .put("uri", uri)
        .put("name", name)
        .put("description", description)
        .put("mimeType", "application/json")

    private suspend fun readResource(uri: String, session: String?): String = when (uri) {
        "tessera://state" -> bridge.stateText()
        "tessera://capabilities" -> bridge.registry.manifest(bridge.hiddenTools()).toString(2)
        "tessera://profile" -> bridge.profileText()
        "tessera://changelog" -> bridge.changelog().toString(2)
        "tessera://apps" -> callForResource("apps.list", JSONObject(), session)
        "tessera://info" -> callForResource("tessera.info", JSONObject(), session)
        "tessera://doctor" -> callForResource("tessera.doctor", JSONObject(), session)
        else -> when {
            uri.startsWith("tessera://app/") ->
                readAppCard(bridge, uri.removePrefix("tessera://app/")).toString(2)
            else -> throw IllegalArgumentException("Unknown resource $uri")
        }
    }

    private suspend fun callForResource(name: String, args: JSONObject, session: String?): String {
        val tool = bridge.registry.get(name) ?: throw IllegalArgumentException("Unknown tool $name")
        return jsonOf(tool.handler(args, AgentCall(bridge.context, session, name))).toString()
    }

    companion object {
        private const val PROTOCOL = 1

        /**
         * The Agent API this build speaks. Separate from [PROTOCOL]: the transport framing can
         * stay still while the request and result shapes change, and a shim built against an
         * older app has to learn it is talking to a newer one before it sends a call.
         */
        const val API_VERSION = 1

        /** A client may ask for any API this build still answers: v1 up to [API_VERSION]. */
        fun apiCompatible(clientApi: Int): Boolean = clientApi in 1..API_VERSION

        /** Why [clientApi] cannot be served, or null when it can. */
        fun apiMismatch(clientApi: Int): String? = when {
            apiCompatible(clientApi) -> null
            clientApi < 1 -> "Agent API $clientApi is not valid; this Tessera speaks 1..$API_VERSION"
            else -> "Agent API $clientApi is newer than this Tessera, which speaks 1..$API_VERSION; update Tessera"
        }

        /**
         * The refusals that need no registry or socket: an API this build cannot serve, or a
         * tool the user turned off. Pure so it can be tested on the JVM; [dispatch] calls it at
         * the same points the checks always ran. Unknown methods and tools stay [dispatch]'s
         * job because they need the registry.
         */
        fun preflightError(method: String, api: Int?, name: String?, disabled: Boolean): String? {
            api?.let { apiMismatch(it)?.let { message -> return message } }
            if (method == "tools/call" && disabled) return "$name is turned off in Tessera's agent config"
            return null
        }

        fun ok(id: Any?, result: JSONObject): JSONObject =
            JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)

        /** The bridge's inner envelope for a tool result: the shim turns it into MCP content. */
        fun toolResult(value: Any?): JSONObject =
            JSONObject().put("result", jsonOf(value)).put("isError", false)

        /** A tool that refused or failed: a readable result with isError, never a protocol error. */
        fun toolError(message: String): JSONObject =
            JSONObject().put("result", message).put("isError", true)

        fun error(id: Any?, code: Int, message: String): JSONObject =
            JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
                .put("error", JSONObject().put("code", code).put("message", message))

        private const val MAX_STATE = 24_000

        /** How long an approval prompt waits before the call is refused. */
        private const val APPROVAL_TIMEOUT_MS = 180_000L
        private val APPROVALS = AtomicInteger(4200)
    }
}
