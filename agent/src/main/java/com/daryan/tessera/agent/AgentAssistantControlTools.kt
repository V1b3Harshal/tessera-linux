// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject

private fun nullableStringProperty(description: String): JSONObject =
    JSONObject().put("type", JSONArray().put("string").put("null")).put("description", description)

private fun voicePatchSchema(): JSONObject = objectSchema(
    JSONObject()
        .put("ttsEngine", nullableStringProperty("TextToSpeech engine package name, or null for the system default. List installed engines with voice.options."))
        .put("recognitionService", nullableStringProperty("Speech recognition service package/component, or null for the system default. List installed services with voice.options."))
        .put("language", nullableStringProperty("BCP-47 language tag such as en-US or hi-IN, or null to follow the phone."))
        .put("rate", numberProperty("Speech rate, 0.5 to 2.0.", 1.0))
        .put("pitch", numberProperty("Voice pitch, 0.5 to 2.0.", 1.0))
        .put("preferOffline", booleanProperty("Prefer on-device speech recognition."))
        .put("autoSpeak", booleanProperty("Speak assistant replies aloud automatically."))
        .put("ttsProvider", nullableStringProperty("Cloud TTS provider id configured with voice.providers.set, or 'system'/null for the Android TextToSpeech default."))
        .put("ttsVoice", nullableStringProperty("Optional TTS voice name passed to the provider template as {{voice}}, or null to use the provider's language voice map or defaultVoice."))
        .put("sttProvider", nullableStringProperty("Cloud STT provider id configured with voice.providers.set, or 'system'/null for the Android recognition service default."))
        .put("sttLanguage", nullableStringProperty("Optional BCP-47 language hint passed to the STT template as {{language}}, or null to let the provider's defaultLanguage apply.")),
)

private fun livePatchSchema(): JSONObject = objectSchema(
    JSONObject()
        .put("enabled", booleanProperty("Whether live voice behaviours are active."))
        .put("openMode", stringProperty("How the assistant opens: auto, text or voice.", ASSISTANT_OPEN_MODES, "auto"))
        .put("autoListen", booleanProperty("Start listening automatically when the assistant opens."))
        .put("continuous", booleanProperty("Listen again automatically after each reply until stopped.")),
)

private fun actionActor(call: AgentCall): String =
    call.sessionId?.takeIf { it.isNotBlank() }?.let { "harness:$it" } ?: "harness"

internal fun assistantRouteJson(route: AssistantRoute): JSONObject = JSONObject()
    .put("trigger", route.trigger)
    .put("needsPicker", route.needsPicker)
    .put("reason", route.reason)
    .put("agentId", route.agent?.id ?: JSONObject.NULL)
    .put("agentName", route.agent?.name ?: JSONObject.NULL)
    .put(
        "candidates",
        JSONArray().also { array ->
            route.candidates.forEach { agent ->
                array.put(JSONObject().put("id", agent.id).put("name", agent.name))
            }
        },
    )

private fun agentListJson(agents: List<AssistantAgent>): JSONArray =
    JSONArray().also { array -> agents.forEach { array.put(it.toJson()) } }

private fun triggerMapJson(triggers: Map<String, AssistantTrigger>): JSONObject =
    JSONObject().also { obj -> triggers.forEach { (id, trigger) -> obj.put(id, trigger.toJson()) } }

private fun routesJson(state: AssistantState): JSONObject {
    val names = LinkedHashSet<String>()
    names.addAll(ASSISTANT_TRIGGERS)
    names.addAll(state.triggers.keys)
    return JSONObject().also { obj ->
        names.forEach { trigger -> obj.put(trigger, assistantRouteJson(resolveAssistantRoute(state, trigger))) }
    }
}

/**
 * Shared control plane for the assistant host. Harnesses use these tools to manage the same
 * agents, settings, trigger routes, voice configuration and live mode the assistant screen edits.
 * Writes are approval-gated by the bridge unless the user has allowed the tool.
 */
internal fun registerAssistantControlTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val store = bridge.assistantStore
    val runtime = bridge.assistant

    add(
        "assistant.agents.list",
        "assistant",
        "List assistant agents",
        "Lists every configured assistant agent profile with its command, modes, enabled state, timeout, wake words and timestamps, plus the shared revision, default agent and last used agent.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val state = store.snapshot()
        JSONObject()
            .put("revision", state.revision)
            .put("defaultAgentId", state.settings.defaultAgentId ?: JSONObject.NULL)
            .put("lastUsedAgentId", state.lastUsedAgentId ?: JSONObject.NULL)
            .put("agents", agentListJson(state.agents))
            .put("audit", JSONArray().also { array -> state.audit.takeLast(20).forEach { array.put(it.toJson()) } })
    }

    add(
        "assistant.agent.save",
        "assistant",
        "Create or update an assistant agent",
        "Creates a new assistant agent profile or updates an existing one by id. The agent runs `command` inside the Linux guest with the user's prompt sent on stdin (promptVia=stdin) or appended as the final argument (promptVia=arg). Set `adapter=command` for a direct command; list templates with assistant.adapters.list. Modes are text and/or voice; wakeWords are stored for future wake detection and must be unique across agents. Pass all fields you want to keep when updating.",
        objectSchema(
            JSONObject()
                .put("id", stringProperty("Agent id: lowercase letter start, a-z 0-9 _ or - (at most 48 characters)."))
                .put("name", stringProperty("Short display name (1 to 80 characters)."))
                .put("description", stringProperty("Optional description shown in the picker."))
                .put("adapter", stringProperty("Adapter id, default command.", default = "command"))
                .put("command", arrayProperty("Command argv run inside the Linux guest: 1 to 32 arguments, each at most 512 characters."))
                .put("promptVia", stringProperty("How the prompt is delivered: stdin or arg.", ASSISTANT_PROMPT_VIA, "stdin"))
                .put("modes", arrayProperty("Supported modes: subset of text and voice."))
                .put("enabled", booleanProperty("Whether the agent can be launched and routed to.", true))
                .put("timeoutSec", integerProperty("Run timeout in seconds, 5 to 300 (default 60).", 60))
                .put("wakeWords", arrayProperty("Optional wake phrases reserved for this agent (3 to 48 lowercase letters, digits, spaces, apostrophes or hyphens; unique across agents).")),
            required = listOf("id", "name", "command"),
        ),
        approval = "Create or change an assistant agent profile and the command it runs in the Linux guest",
    ) { args, call ->
        val allowed = setOf(
            "id", "name", "description", "adapter", "command", "promptVia", "modes",
            "enabled", "timeoutSec", "wakeWords",
        )
        args.keys().asSequence().firstOrNull { it !in allowed }?.let {
            throw IllegalArgumentException("unknown field $it")
        }
        val saved = store.saveAgent(args, actionActor(call))
        JSONObject()
            .put("saved", true)
            .put("revision", store.snapshot().revision)
            .put("agent", saved.toJson())
    }

    add(
        "assistant.agent.delete",
        "assistant",
        "Delete an assistant agent",
        "Deletes an assistant agent profile by id. Fixed trigger routes and the default agent pointing at it are reset to default routing.",
        objectSchema(
            JSONObject().put("id", stringProperty("Agent id to delete.")),
            required = listOf("id"),
        ),
        approval = "Delete an assistant agent profile",
    ) { args, call ->
        val id = args.requireString("id")
        val next = store.deleteAgent(id, actionActor(call))
        JSONObject().put("deleted", true).put("id", id).put("revision", next.revision)
    }

    add(
        "assistant.settings.get",
        "assistant",
        "Get assistant settings",
        "Returns the assistant's default agent, voice settings (engine, recognition service, language, rate, pitch, preferOffline, autoSpeak, ttsProvider, ttsVoice, sttProvider, sttLanguage) and live settings (enabled, openMode, autoListen, continuous) with the shared revision.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val state = store.snapshot()
        JSONObject()
            .put("revision", state.revision)
            .put("settings", state.settings.toJson())
            .put("lastUsedAgentId", state.lastUsedAgentId ?: JSONObject.NULL)
    }

    add(
        "assistant.settings.update",
        "assistant",
        "Update assistant settings",
        "Updates the assistant's default agent, voice settings and/or live settings. Only the fields passed change. defaultAgentId must name an enabled agent or be null; voice and live are partial objects (call voice.options to see installed voice engines and services).",
        objectSchema(
            JSONObject()
                .put("defaultAgentId", nullableStringProperty("Default enabled agent id, or null to clear."))
                .put("voice", voicePatchSchema())
                .put("live", livePatchSchema()),
        ),
        approval = "Change shared assistant settings (default agent, voice engine or live behaviour)",
    ) { args, call ->
        val saved = store.updateSettings(args, actionActor(call))
        JSONObject()
            .put("updated", true)
            .put("revision", store.snapshot().revision)
            .put("settings", saved.toJson())
    }

    add(
        "assistant.triggers.list",
        "assistant",
        "List assistant trigger routes",
        "Lists configured trigger routes and resolves every known trigger (assist_button, assist_gesture, shortcut, widget, headset) plus configured ids: the chosen agent, whether a picker is needed, the reason, and picker candidates.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val state = store.snapshot()
        JSONObject()
            .put("revision", state.revision)
            .put("triggers", triggerMapJson(state.triggers))
            .put("routes", routesJson(state))
    }

    add(
        "assistant.trigger.set",
        "assistant",
        "Route an assistant trigger",
        "Sets how a trigger launches the assistant: default (default agent, single agent, else picker), last_used (last used agent, else default), picker (always choose, or the single agent when only one is enabled), or fixed to one enabled agentId. Unknown trigger ids are stored and fall back to assist_button when routed.",
        objectSchema(
            JSONObject()
                .put("trigger", stringProperty("Trigger id such as assist_button, assist_gesture, shortcut, widget or headset."))
                .put("strategy", stringProperty("Routing strategy.", ASSISTANT_TRIGGER_STRATEGIES))
                .put("agentId", nullableStringProperty("Agent id when strategy is fixed; omit or null otherwise.")),
            required = listOf("trigger", "strategy"),
        ),
        approval = "Change how an assistant trigger chooses an agent",
    ) { args, call ->
        val trigger = args.requireString("trigger")
        val strategy = args.requireString("strategy")
        val agentId = if (args.has("agentId") && !args.isNull("agentId")) args.optString("agentId") else null
        store.setTrigger(trigger, strategy, agentId, actionActor(call))
        val state = store.snapshot()
        JSONObject()
            .put("updated", true)
            .put("revision", state.revision)
            .put("trigger", validateAssistantTriggerId(trigger))
            .put("route", assistantRouteJson(resolveAssistantRoute(state, trigger)))
    }

    add(
        "assistant.trigger.clear",
        "assistant",
        "Reset an assistant trigger route",
        "Removes a custom route for a trigger so it follows default routing again.",
        objectSchema(
            JSONObject().put("trigger", stringProperty("Trigger id to reset.")),
            required = listOf("trigger"),
        ),
        approval = "Reset an assistant trigger to default routing",
    ) { args, call ->
        val trigger = args.requireString("trigger")
        val next = store.clearTrigger(trigger, actionActor(call))
        JSONObject()
            .put("cleared", true)
            .put("revision", next.revision)
            .put("trigger", validateAssistantTriggerId(trigger))
            .put("route", assistantRouteJson(resolveAssistantRoute(next, trigger)))
    }

    add(
        "assistant.live.get",
        "assistant",
        "Get assistant live mode",
        "Returns the assistant live settings: whether live behaviours are enabled, the open mode (auto, text or voice), whether listening starts on open, and whether it listens again after each reply.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val state = store.snapshot()
        JSONObject()
            .put("revision", state.revision)
            .put("live", state.settings.live.toJson())
    }

    add(
        "assistant.live.set",
        "assistant",
        "Set assistant live mode",
        "Changes one or more live settings: enabled, openMode (auto, text or voice), autoListen (start listening when the assistant opens) and continuous (listen again after each reply until stopped). Only the fields passed change.",
        livePatchSchema(),
        approval = "Change shared assistant live mode settings",
    ) { args, call ->
        val saved = store.setLive(args, actionActor(call))
        JSONObject()
            .put("updated", true)
            .put("revision", store.snapshot().revision)
            .put("live", saved.toJson())
    }

    add(
        "assistant.adapters.list",
        "assistant",
        "List guest assistant adapters",
        "Discovers adapter templates from the Linux guest (`/run/tessera/assistant-adapters`, `~/.config/tessera/assistant/adapters` and `/etc/tessera/assistant/adapters`) plus the built-in command adapter. Each adapter has an id, name, description, example command, promptVia and supported modes; use its fields when saving an agent with assistant.agent.save.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val adapters = runtime.adapters()
        JSONObject()
            .put("count", adapters.size)
            .put("adapters", JSONArray().also { array -> adapters.forEach { array.put(it.toJson()) } })
    }
}
