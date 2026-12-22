// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

const val ASSISTANT_MAX_PROMPT_CHARS = 100_000

/** One streamed piece of an assistant agent's output. */
data class AssistantChunk(val stream: String, val text: String)

/** The finished result of one assistant agent run in the Linux guest. */
data class AssistantRunResult(
    val ok: Boolean,
    val agentId: String,
    val runId: String,
    val output: String,
    val error: String,
    val stderr: String = "",
    val exitCode: Int? = null,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
    val truncated: Boolean = false,
    val durationMs: Long = 0,
)

/**
 * The app-side face of the assistant host: one shared profile/settings/trigger store, the
 * guest assistant daemon that runs configured agent commands, and the phone's discovered voice
 * engines. Harnesses reach the same store through the `assistant.*` MCP tools.
 */
class AssistantRuntime internal constructor(private val bridge: AgentBridge) {
    private val store: AssistantStore get() = bridge.assistantStore

    val state: StateFlow<AssistantState> get() = store.state

    fun snapshot(): AssistantState = store.snapshot()

    fun resolve(trigger: String): AssistantRoute = resolveAssistantRoute(snapshot(), trigger)

    fun saveAgent(raw: JSONObject, actor: String = "human"): AssistantAgent = store.saveAgent(raw, actor)

    fun deleteAgent(id: String, actor: String = "human"): AssistantState = store.deleteAgent(id, actor)

    fun updateSettings(patch: JSONObject, actor: String = "human"): AssistantSettings =
        store.updateSettings(patch, actor)

    fun setLive(patch: JSONObject, actor: String = "human"): AssistantLiveSettings =
        store.setLive(patch, actor)

    fun setTrigger(trigger: String, strategy: String, agentId: String?, actor: String = "human"): AssistantTrigger =
        store.setTrigger(trigger, strategy, agentId, actor)

    fun clearTrigger(trigger: String, actor: String = "human"): AssistantState =
        store.clearTrigger(trigger, actor)

    fun markUsed(agentId: String, actor: String = "human"): AssistantState = store.markUsed(agentId, actor)

    /** Adapter templates discovered inside the Linux guest (plus the generic `command` one). */
    suspend fun adapters(): List<AssistantAdapter> {
        val discovered = AssistantDaemon.adapters(bridge)
        if (discovered.any { it.id == COMMAND_ADAPTER.id }) return discovered
        return listOf(COMMAND_ADAPTER) + discovered
    }

    suspend fun daemonStatus(): JSONObject = AssistantDaemon.status(bridge)

    /**
     * Runs one configured agent with [prompt] in the chosen mode. The agent must exist, be
     * enabled and list [mode]; the call is marked as the last used agent in the shared store.
     */
    suspend fun run(
        agentId: String,
        prompt: String,
        mode: String,
        trigger: String? = null,
        runId: String = UUID.randomUUID().toString(),
        onChunk: ((AssistantChunk) -> Unit)? = null,
    ): AssistantRunResult {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) throw IllegalArgumentException("prompt is required")
        if (cleanPrompt.length > ASSISTANT_MAX_PROMPT_CHARS) {
            throw IllegalArgumentException("prompt must be at most $ASSISTANT_MAX_PROMPT_CHARS characters")
        }
        val cleanMode = mode.trim().lowercase(Locale.ROOT)
        if (cleanMode !in ASSISTANT_MODES) {
            throw IllegalArgumentException("mode must be one of $ASSISTANT_MODES")
        }
        val state = snapshot()
        val id = validateAssistantId(agentId)
        val agent = state.agent(id) ?: throw IllegalArgumentException("unknown assistant agent $id")
        if (!agent.enabled) throw IllegalArgumentException("assistant agent $id is disabled")
        if (cleanMode !in agent.modes) {
            throw IllegalArgumentException("assistant agent $id does not support $cleanMode mode")
        }
        markUsed(agent.id)
        val cleanTrigger = trigger?.let { runCatching { validateAssistantTriggerId(it) }.getOrNull() }
        val request = JSONObject()
            .put("id", 4)
            .put("op", "run")
            .put("runId", runId)
            .put("prompt", cleanPrompt)
            .put("mode", cleanMode)
            .put("trigger", cleanTrigger ?: "")
            .put(
                "agent",
                JSONObject()
                    .put("id", agent.id)
                    .put("command", JSONArray(agent.command))
                    .put("promptVia", agent.promptVia)
                    .put("modes", JSONArray(agent.modes))
                    .put("timeoutSec", agent.timeoutSec),
            )
        AssistantDaemon.ensure(bridge)
        val result = AssistantDaemon.request(
            bridge = bridge,
            payload = request,
            timeoutMs = (agent.timeoutSec + 20) * 1000,
            onEvent = { event ->
                if (event.optString("event") == "chunk") {
                    val text = event.optString("text")
                    if (text.isNotEmpty()) onChunk?.invoke(AssistantChunk(event.optString("stream", "stdout"), text))
                }
            },
        )
        return AssistantRunResult(
            ok = result.optBoolean("ok", false),
            agentId = result.optString("agentId", agent.id).ifBlank { agent.id },
            runId = result.optString("runId", runId).ifBlank { runId },
            output = result.optString("output", ""),
            error = result.optString("error", ""),
            stderr = result.optString("stderr", ""),
            exitCode = if (result.has("exitCode") && !result.isNull("exitCode")) result.optInt("exitCode") else null,
            timedOut = result.optBoolean("timedOut", false),
            cancelled = result.optBoolean("cancelled", false),
            truncated = result.optBoolean("truncated", false),
            durationMs = result.optLong("durationMs", 0L),
        )
    }

    suspend fun cancel(runId: String): Boolean = AssistantDaemon.cancel(bridge, runId)

    suspend fun speak(text: String, wait: Boolean = true, timeoutSec: Int = 60): JSONObject {
        val settings = snapshot().settings.voice
        val request = parseVoiceSpeak(
            JSONObject()
                .put("text", text)
                .put("wait", wait)
                .put("timeoutSec", timeoutSec)
                .apply {
                    settings.language?.let { put("language", it) }
                    put("rate", settings.rate)
                    put("pitch", settings.pitch)
                },
        )
        return bridge.voice.speakConfigured(request, settings)
    }

    suspend fun listen(
        timeoutSec: Int = 15,
        language: String? = null,
        onPartial: ((String) -> Unit)? = null,
        onRms: ((Float) -> Unit)? = null,
    ): JSONObject {
        val settings = snapshot().settings.voice
        val request = parseVoiceListen(
            JSONObject()
                .put("timeoutSec", timeoutSec)
                .put("preferOffline", settings.preferOffline)
                .apply {
                    val chosen = language ?: settings.language
                    if (chosen != null) put("language", chosen)
                },
        )
        return bridge.voice.listenConfigured(request, settings, onPartial, onRms)
    }

    suspend fun stopVoice(): JSONObject = bridge.voice.stop()

    /** Discovered Android engines plus the configured and effective assistant voice values. */
    fun voiceOptions(): JSONObject {
        val status = bridge.voice.status()
        val configured = snapshot().settings.voice
        val effective = JSONObject()
            .put("ttsEngine", configured.ttsEngine ?: status.opt("defaultTtsEngine") ?: JSONObject.NULL)
            .put("recognitionService", configured.recognitionService ?: status.opt("recognitionService") ?: JSONObject.NULL)
            .put("language", configured.language ?: Locale.getDefault().toLanguageTag())
            .put("rate", configured.rate)
            .put("pitch", configured.pitch)
            .put("preferOffline", configured.preferOffline)
            .put("autoSpeak", configured.autoSpeak)
            .put("ttsProvider", configured.ttsProvider)
            .put("ttsVoice", configured.ttsVoice ?: JSONObject.NULL)
            .put("sttProvider", configured.sttProvider)
            .put("sttLanguage", configured.sttLanguage ?: JSONObject.NULL)
        return status.put("configured", voiceJson(configured)).put("effective", effective)
    }

    private companion object {
        val COMMAND_ADAPTER = AssistantAdapter(
            id = "command",
            name = "Command",
            description = "Runs the agent command in the Linux guest with the prompt on stdin or as an argument.",
            command = emptyList(),
            promptVia = "stdin",
            modes = ASSISTANT_MODES,
        )
    }
}
