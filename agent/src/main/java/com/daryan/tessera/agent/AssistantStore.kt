// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal const val ASSISTANT_STATE_VERSION = 1
internal const val ASSISTANT_MAX_AGENTS = 64
internal const val ASSISTANT_MAX_TRIGGERS = 64
internal const val ASSISTANT_MAX_AUDIT = 200
internal const val ASSISTANT_MAX_WAKE_WORDS = 8
internal const val ASSISTANT_MAX_COMMAND_ARGS = 32
internal const val ASSISTANT_MAX_FILE_BYTES = 2 * 1024 * 1024L
internal val ASSISTANT_ID = Regex("^[a-z][a-z0-9_-]{0,47}$")
internal val ASSISTANT_ADAPTER_ID = Regex("^[a-z][a-z0-9_.-]{0,63}$")
internal val ASSISTANT_TRIGGER_ID = Regex("^[a-z][a-z0-9_.-]{0,40}$")
internal val ASSISTANT_WAKE_WORD = Regex("^[a-z0-9][a-z0-9 '-]{1,46}[a-z0-9]$")

internal val ASSISTANT_PROMPT_VIA = listOf("stdin", "arg")
internal val ASSISTANT_MODES = listOf("text", "voice")
internal val ASSISTANT_OPEN_MODES = listOf("auto", "text", "voice")
internal val ASSISTANT_TRIGGER_STRATEGIES = listOf("default", "last_used", "fixed", "picker")

/** Android entry points the assistant router knows how to resolve without a guest dependency. */
val ASSISTANT_TRIGGERS = listOf("assist_button", "assist_gesture", "shortcut", "widget", "headset")

data class AssistantAgent(
    val id: String,
    val name: String,
    val description: String = "",
    val adapter: String = "command",
    val command: List<String>,
    val promptVia: String = "stdin",
    val modes: List<String> = ASSISTANT_MODES,
    val enabled: Boolean = true,
    val timeoutSec: Int = 60,
    val wakeWords: List<String> = emptyList(),
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
)

data class AssistantVoiceSettings(
    val ttsEngine: String? = null,
    val recognitionService: String? = null,
    val language: String? = null,
    val rate: Double = 1.0,
    val pitch: Double = 1.0,
    val preferOffline: Boolean = false,
    val autoSpeak: Boolean = true,
    val ttsProvider: String = "system",
    val ttsVoice: String? = null,
    val sttProvider: String = "system",
    val sttLanguage: String? = null,
)

data class AssistantLiveSettings(
    val enabled: Boolean = true,
    val openMode: String = "auto",
    val autoListen: Boolean = false,
    val continuous: Boolean = false,
)

data class AssistantSettings(
    val defaultAgentId: String? = null,
    val voice: AssistantVoiceSettings = AssistantVoiceSettings(),
    val live: AssistantLiveSettings = AssistantLiveSettings(),
)

data class AssistantTrigger(
    val strategy: String = "default",
    val agentId: String? = null,
)

data class AssistantAuditEntry(
    val revision: Long,
    val at: Long,
    val actor: String,
    val action: String,
    val target: String,
    val summary: String,
)

data class AssistantState(
    val version: Int = ASSISTANT_STATE_VERSION,
    val revision: Long = 0,
    val agents: List<AssistantAgent> = emptyList(),
    val settings: AssistantSettings = AssistantSettings(),
    val triggers: Map<String, AssistantTrigger> = emptyMap(),
    val lastUsedAgentId: String? = null,
    val audit: List<AssistantAuditEntry> = emptyList(),
)

data class AssistantAdapter(
    val id: String,
    val name: String,
    val description: String = "",
    val command: List<String>,
    val promptVia: String = "stdin",
    val modes: List<String> = ASSISTANT_MODES,
)

data class AssistantRoute(
    val trigger: String,
    val agent: AssistantAgent?,
    val needsPicker: Boolean,
    val reason: String,
    val candidates: List<AssistantAgent> = emptyList(),
)

internal fun normalizeActor(actor: String): String {
    val clean = actor.trim().replace(Regex("\\s+"), " ")
    return when {
        clean.isEmpty() -> "unknown"
        clean.length <= 80 -> clean
        else -> clean.take(80)
    }
}

private fun requireText(value: String, key: String, max: Int): String {
    val clean = value.trim()
    if (clean.isEmpty()) throw IllegalArgumentException("$key is required")
    if (clean.length > max) throw IllegalArgumentException("$key must be at most $max characters")
    if (clean.any { it == '\u0000' || it == '\n' || it == '\r' }) {
        throw IllegalArgumentException("$key cannot contain control characters")
    }
    return clean
}

private fun optionalText(value: String?, key: String, max: Int): String {
    val clean = value?.trim().orEmpty()
    if (clean.length > max) throw IllegalArgumentException("$key must be at most $max characters")
    if (clean.any { it == '\u0000' || it == '\n' || it == '\r' }) {
        throw IllegalArgumentException("$key cannot contain control characters")
    }
    return clean
}

internal fun validateAssistantId(raw: String): String {
    val id = raw.trim()
    if (!ASSISTANT_ID.matches(id)) {
        throw IllegalArgumentException("id must start with a lowercase letter and use a-z, 0-9, _ or - (at most 48 characters)")
    }
    return id
}

internal fun validateAssistantTriggerId(raw: String): String {
    val id = raw.trim().lowercase(Locale.ROOT)
    if (!ASSISTANT_TRIGGER_ID.matches(id)) {
        throw IllegalArgumentException("trigger must start with a lowercase letter and use a-z, 0-9, _, . or - (at most 41 characters)")
    }
    return id
}

internal fun validateAssistantCommand(raw: List<String>): List<String> {
    if (raw.isEmpty() || raw.size > ASSISTANT_MAX_COMMAND_ARGS) {
        throw IllegalArgumentException("command must contain 1 to $ASSISTANT_MAX_COMMAND_ARGS arguments")
    }
    val out = raw.mapIndexed { index, item ->
        if (item.isEmpty() || item.length > 512) {
            throw IllegalArgumentException("command[$index] must be 1 to 512 characters")
        }
        if (item.any { it == '\u0000' || it == '\n' || it == '\r' }) {
            throw IllegalArgumentException("command[$index] cannot contain control characters")
        }
        item
    }
    if (out.first().isBlank()) throw IllegalArgumentException("command[0] must name an executable")
    return out
}

internal fun validateAssistantWakeWords(raw: List<String>): List<String> {
    if (raw.size > ASSISTANT_MAX_WAKE_WORDS) {
        throw IllegalArgumentException("at most $ASSISTANT_MAX_WAKE_WORDS wake words per agent")
    }
    val out = LinkedHashSet<String>()
    raw.forEachIndexed { index, item ->
        val word = item.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        if (!ASSISTANT_WAKE_WORD.matches(word)) {
            throw IllegalArgumentException(
                "wakeWords[$index] must be 3 to 48 lowercase letters, digits, spaces, apostrophes or hyphens",
            )
        }
        if (!out.add(word)) throw IllegalArgumentException("wakeWords[$index] duplicates another wake word")
    }
    return out.toList()
}

internal fun validateAssistantAgent(raw: JSONObject, existing: AssistantAgent?, now: Long): AssistantAgent {
    val id = validateAssistantId(raw.requireString("id"))
    val name = requireText(raw.requireString("name"), "name", 80)
    val description = optionalText(raw.optionalString("description"), "description", 500)
    val adapter = (raw.optionalString("adapter") ?: "command").trim().lowercase(Locale.ROOT).also {
        if (!ASSISTANT_ADAPTER_ID.matches(it)) {
            throw IllegalArgumentException("adapter must be a lowercase identifier such as command")
        }
    }
    val commandArray = raw.optJSONArray("command")
        ?: throw IllegalArgumentException("command must be an array of strings")
    if (commandArray.length() > ASSISTANT_MAX_COMMAND_ARGS) {
        throw IllegalArgumentException("command must contain 1 to $ASSISTANT_MAX_COMMAND_ARGS arguments")
    }
    val commandRaw = ArrayList<String>(commandArray.length())
    for (i in 0 until commandArray.length()) {
        val item = commandArray.opt(i)
        if (item !is String) throw IllegalArgumentException("command[$i] must be a string")
        commandRaw += item
    }
    val command = validateAssistantCommand(commandRaw)
    val promptVia = (raw.optionalString("promptVia") ?: "stdin").trim().lowercase(Locale.ROOT).also {
        if (it !in ASSISTANT_PROMPT_VIA) {
            throw IllegalArgumentException("promptVia must be one of $ASSISTANT_PROMPT_VIA")
        }
    }
    val modesRaw = raw.optJSONArray("modes")
    val modes = when {
        modesRaw == null -> ASSISTANT_MODES
        else -> {
            val set = LinkedHashSet<String>()
            for (i in 0 until modesRaw.length()) {
                val item = modesRaw.opt(i)
                if (item !is String) throw IllegalArgumentException("modes[$i] must be a string")
                val mode = item.trim().lowercase(Locale.ROOT)
                if (mode !in ASSISTANT_MODES) throw IllegalArgumentException("modes must be a subset of $ASSISTANT_MODES")
                set += mode
            }
            if (set.isEmpty()) throw IllegalArgumentException("modes needs at least one of $ASSISTANT_MODES")
            ASSISTANT_MODES.filter { it in set }
        }
    }
    val enabled = if (raw.has("enabled")) {
        val value = raw.opt("enabled")
        if (value !is Boolean) throw IllegalArgumentException("enabled must be true or false")
        value
    } else {
        existing?.enabled ?: true
    }
    val timeoutSec = if (raw.has("timeoutSec")) {
        val value = raw.opt("timeoutSec")
        if (value !is Number) throw IllegalArgumentException("timeoutSec must be a number")
        value.toInt()
    } else {
        existing?.timeoutSec ?: 60
    }
    if (timeoutSec !in 5..300) throw IllegalArgumentException("timeoutSec must be 5 to 300")
    val wakeWords = if (raw.has("wakeWords")) {
        val array = raw.opt("wakeWords")
        if (array !is JSONArray) throw IllegalArgumentException("wakeWords must be an array of strings")
        val list = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val item = array.opt(i)
            if (item !is String) throw IllegalArgumentException("wakeWords[$i] must be a string")
            list += item
        }
        validateAssistantWakeWords(list)
    } else {
        existing?.wakeWords.orEmpty()
    }
    return AssistantAgent(
        id = id,
        name = name,
        description = description,
        adapter = adapter,
        command = command,
        promptVia = promptVia,
        modes = modes,
        enabled = enabled,
        timeoutSec = timeoutSec,
        wakeWords = wakeWords,
        createdAt = existing?.createdAt ?: now,
        updatedAt = now,
    )
}

internal fun validateVoiceSettingsPatch(current: AssistantVoiceSettings, patch: JSONObject): AssistantVoiceSettings {
    var next = current
    if (patch.has("ttsEngine")) {
        val value = patch.opt("ttsEngine")
        val clean = when {
            value == null || value == JSONObject.NULL -> null
            value is String -> optionalText(value, "voice.ttsEngine", 256).ifEmpty { null }
            else -> throw IllegalArgumentException("voice.ttsEngine must be a package name or null")
        }
        next = next.copy(ttsEngine = clean)
    }
    if (patch.has("recognitionService")) {
        val value = patch.opt("recognitionService")
        val clean = when {
            value == null || value == JSONObject.NULL -> null
            value is String -> optionalText(value, "voice.recognitionService", 320).ifEmpty { null }
            else -> throw IllegalArgumentException("voice.recognitionService must be a component name or null")
        }
        next = next.copy(recognitionService = clean)
    }
    if (patch.has("language")) {
        val value = patch.opt("language")
        val clean = when {
            value == null || value == JSONObject.NULL -> null
            value is String -> value.trim().ifEmpty { null }?.let(::parseVoiceLanguage)
            else -> throw IllegalArgumentException("voice.language must be a BCP-47 tag or null")
        }
        next = next.copy(language = clean)
    }
    if (patch.has("rate")) {
        val value = patch.opt("rate")
        if (value !is Number || !value.toDouble().isFinite() || value.toDouble() !in 0.5..2.0) {
            throw IllegalArgumentException("voice.rate must be a number between 0.5 and 2.0")
        }
        next = next.copy(rate = value.toDouble())
    }
    if (patch.has("pitch")) {
        val value = patch.opt("pitch")
        if (value !is Number || !value.toDouble().isFinite() || value.toDouble() !in 0.5..2.0) {
            throw IllegalArgumentException("voice.pitch must be a number between 0.5 and 2.0")
        }
        next = next.copy(pitch = value.toDouble())
    }
    if (patch.has("preferOffline")) {
        val value = patch.opt("preferOffline")
        if (value !is Boolean) throw IllegalArgumentException("voice.preferOffline must be true or false")
        next = next.copy(preferOffline = value)
    }
    if (patch.has("autoSpeak")) {
        val value = patch.opt("autoSpeak")
        if (value !is Boolean) throw IllegalArgumentException("voice.autoSpeak must be true or false")
        next = next.copy(autoSpeak = value)
    }
    for (key in listOf("ttsProvider", "sttProvider")) {
        if (!patch.has(key)) continue
        val provider = validateVoiceProviderSetting(patch.opt(key), "voice.$key")
        next = if (key == "ttsProvider") next.copy(ttsProvider = provider) else next.copy(sttProvider = provider)
    }
    if (patch.has("ttsVoice")) {
        val value = patch.opt("ttsVoice")
        val clean = when {
            value == null || value == JSONObject.NULL -> null
            value is String -> optionalText(value, "voice.ttsVoice", 128).ifEmpty { null }
            else -> throw IllegalArgumentException("voice.ttsVoice must be a voice name or null")
        }
        next = next.copy(ttsVoice = clean)
    }
    if (patch.has("sttLanguage")) {
        val value = patch.opt("sttLanguage")
        val clean = when {
            value == null || value == JSONObject.NULL -> null
            value is String -> value.trim().ifEmpty { null }?.let(::parseVoiceLanguage)
            else -> throw IllegalArgumentException("voice.sttLanguage must be a BCP-47 tag or null")
        }
        next = next.copy(sttLanguage = clean)
    }
    return next
}

internal fun validateLiveSettingsPatch(current: AssistantLiveSettings, patch: JSONObject): AssistantLiveSettings {
    var next = current
    if (patch.has("enabled")) {
        val value = patch.opt("enabled")
        if (value !is Boolean) throw IllegalArgumentException("live.enabled must be true or false")
        next = next.copy(enabled = value)
    }
    if (patch.has("openMode")) {
        val value = patch.opt("openMode")
        if (value !is String) throw IllegalArgumentException("live.openMode must be one of $ASSISTANT_OPEN_MODES")
        val mode = value.trim().lowercase(Locale.ROOT)
        if (mode !in ASSISTANT_OPEN_MODES) throw IllegalArgumentException("live.openMode must be one of $ASSISTANT_OPEN_MODES")
        next = next.copy(openMode = mode)
    }
    if (patch.has("autoListen")) {
        val value = patch.opt("autoListen")
        if (value !is Boolean) throw IllegalArgumentException("live.autoListen must be true or false")
        next = next.copy(autoListen = value)
    }
    if (patch.has("continuous")) {
        val value = patch.opt("continuous")
        if (value !is Boolean) throw IllegalArgumentException("live.continuous must be true or false")
        next = next.copy(continuous = value)
    }
    return next
}

public object AssistantCommandLine {
    /**
     * Splits a shell-like command line into argv without invoking a shell. Quotes and backslash
     * escapes group an argument; control characters are refused when the profile is saved.
     */
    fun split(line: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var started = false
        for (ch in line) {
            if (escaped) {
                current.append(ch)
                escaped = false
                started = true
                continue
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true
                started = true
                continue
            }
            if (quote != null) {
                if (ch == quote) quote = null else current.append(ch)
                started = true
                continue
            }
            when {
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    started = true
                }
                ch.isWhitespace() -> {
                    if (started) {
                        out += current.toString()
                        current.clear()
                        started = false
                    }
                }
                else -> {
                    current.append(ch)
                    started = true
                }
            }
        }
        if (escaped) throw IllegalArgumentException("command line ends with a dangling backslash")
        if (quote != null) throw IllegalArgumentException("command line has an unclosed quote")
        if (started) out += current.toString()
        return out
    }

    fun quote(args: List<String>): String = args.joinToString(" ") { arg ->
        if (arg.isNotEmpty() && arg.all { it.isLetterOrDigit() || it in "_-./:=@%+" }) arg
        else "'" + arg.replace("'", "'\\''") + "'"
    }
}

private fun agentJson(agent: AssistantAgent): JSONObject = JSONObject()
    .put("id", agent.id)
    .put("name", agent.name)
    .put("description", agent.description)
    .put("adapter", agent.adapter)
    .put("command", JSONArray(agent.command))
    .put("promptVia", agent.promptVia)
    .put("modes", JSONArray(agent.modes))
    .put("enabled", agent.enabled)
    .put("timeoutSec", agent.timeoutSec)
    .put("wakeWords", JSONArray(agent.wakeWords))
    .put("createdAt", agent.createdAt)
    .put("updatedAt", agent.updatedAt)

internal fun voiceJson(voice: AssistantVoiceSettings): JSONObject = JSONObject()
    .put("ttsEngine", voice.ttsEngine ?: JSONObject.NULL)
    .put("recognitionService", voice.recognitionService ?: JSONObject.NULL)
    .put("language", voice.language ?: JSONObject.NULL)
    .put("rate", voice.rate)
    .put("pitch", voice.pitch)
    .put("preferOffline", voice.preferOffline)
    .put("autoSpeak", voice.autoSpeak)
    .put("ttsProvider", voice.ttsProvider)
    .put("ttsVoice", voice.ttsVoice ?: JSONObject.NULL)
    .put("sttProvider", voice.sttProvider)
    .put("sttLanguage", voice.sttLanguage ?: JSONObject.NULL)

private fun liveJson(live: AssistantLiveSettings): JSONObject = JSONObject()
    .put("enabled", live.enabled)
    .put("openMode", live.openMode)
    .put("autoListen", live.autoListen)
    .put("continuous", live.continuous)

private fun settingsJson(settings: AssistantSettings): JSONObject = JSONObject()
    .put("defaultAgentId", settings.defaultAgentId ?: JSONObject.NULL)
    .put("voice", voiceJson(settings.voice))
    .put("live", liveJson(settings.live))

internal fun AssistantSettings.toJson(): JSONObject = settingsJson(this)
internal fun AssistantLiveSettings.toJson(): JSONObject = liveJson(this)

private fun triggerJson(trigger: AssistantTrigger): JSONObject = JSONObject()
    .put("strategy", trigger.strategy)
    .put("agentId", trigger.agentId ?: JSONObject.NULL)

private fun auditJson(entry: AssistantAuditEntry): JSONObject = JSONObject()
    .put("revision", entry.revision)
    .put("at", entry.at)
    .put("actor", entry.actor)
    .put("action", entry.action)
    .put("target", entry.target)
    .put("summary", entry.summary)

internal fun AssistantAgent.toJson(): JSONObject = agentJson(this)
internal fun AssistantTrigger.toJson(): JSONObject = triggerJson(this)
internal fun AssistantAuditEntry.toJson(): JSONObject = auditJson(this)
internal fun AssistantAdapter.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("name", name)
    .put("description", description)
    .put("command", JSONArray(command))
    .put("promptVia", promptVia)
    .put("modes", JSONArray(modes))

internal fun AssistantState.toJson(): JSONObject = JSONObject()
    .put("version", version)
    .put("revision", revision)
    .put("agents", JSONArray(agents.map(::agentJson)))
    .put("settings", settingsJson(settings))
    .put("triggers", JSONObject().also { obj -> triggers.forEach { (id, trigger) -> obj.put(id, triggerJson(trigger)) } })
    .put("lastUsedAgentId", lastUsedAgentId ?: JSONObject.NULL)
    .put("audit", JSONArray(audit.map(::auditJson)))

internal fun AssistantState.agent(id: String?): AssistantAgent? =
    id?.let { wanted -> agents.firstOrNull { it.id == wanted } }

internal fun AssistantState.enabledAgents(): List<AssistantAgent> = agents.filter { it.enabled }

private fun parseAudit(raw: JSONArray?): List<AssistantAuditEntry> {
    if (raw == null) return emptyList()
    val out = ArrayList<AssistantAuditEntry>()
    val start = (raw.length() - ASSISTANT_MAX_AUDIT).coerceAtLeast(0)
    for (i in start until raw.length()) {
        val item = raw.optJSONObject(i) ?: continue
        out += AssistantAuditEntry(
            revision = item.optLong("revision", 0),
            at = item.optLong("at", 0),
            actor = normalizeActor(item.optString("actor", "unknown")),
            action = item.optString("action", "unknown").take(48),
            target = item.optString("target", "").take(80),
            summary = item.optString("summary", "").take(240),
        )
    }
    return out
}

private fun parseStoredState(raw: JSONObject): AssistantState {
    if (raw.optInt("version", ASSISTANT_STATE_VERSION) != ASSISTANT_STATE_VERSION) {
        throw IllegalArgumentException("unsupported assistant state version")
    }
    val agents = ArrayList<AssistantAgent>()
    val seenAgents = HashSet<String>()
    raw.optJSONArray("agents")?.let { array ->
        for (i in 0 until minOf(array.length(), ASSISTANT_MAX_AGENTS * 2)) {
            val item = array.optJSONObject(i) ?: continue
            val agent = runCatching {
                validateAssistantAgent(item, existing = null, now = item.optLong("updatedAt", 0))
            }.getOrNull() ?: continue
            if (seenAgents.add(agent.id)) agents += agent
            if (agents.size >= ASSISTANT_MAX_AGENTS) break
        }
    }
    val voiceRaw = raw.optJSONObject("settings")?.optJSONObject("voice")
    val voice = runCatching {
        validateVoiceSettingsPatch(AssistantVoiceSettings(), voiceRaw ?: JSONObject())
    }.getOrDefault(AssistantVoiceSettings())
    val liveRaw = raw.optJSONObject("settings")?.optJSONObject("live")
    val live = runCatching {
        validateLiveSettingsPatch(AssistantLiveSettings(), liveRaw ?: JSONObject())
    }.getOrDefault(AssistantLiveSettings())
    var defaultAgentId = raw.optJSONObject("settings")?.let { settings ->
        if (!settings.has("defaultAgentId") || settings.isNull("defaultAgentId")) null
        else settings.optString("defaultAgentId").takeIf { it.isNotBlank() }
    }
    if (agents.none { it.id == defaultAgentId }) defaultAgentId = null
    val triggers = LinkedHashMap<String, AssistantTrigger>()
    raw.optJSONObject("triggers")?.let { obj ->
        for (key in obj.keys()) {
            if (triggers.size >= ASSISTANT_MAX_TRIGGERS) break
            val id = runCatching { validateAssistantTriggerId(key) }.getOrNull() ?: continue
            val item = obj.optJSONObject(key) ?: continue
            val strategy = item.optString("strategy", "default").trim().lowercase(Locale.ROOT)
            if (strategy !in ASSISTANT_TRIGGER_STRATEGIES) continue
            val agentId = if (item.has("agentId") && !item.isNull("agentId")) {
                item.optString("agentId").trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            if (strategy == "fixed" && agents.none { it.id == agentId }) continue
            if (strategy != "fixed" && agentId != null) continue
            triggers[id] = AssistantTrigger(strategy, agentId)
        }
    }
    val lastUsed = raw.let { if (it.has("lastUsedAgentId") && !it.isNull("lastUsedAgentId")) it.optString("lastUsedAgentId") else null }
        ?.takeIf { id -> agents.any { it.id == id } }
    return AssistantState(
        version = ASSISTANT_STATE_VERSION,
        revision = raw.optLong("revision", 0).coerceAtLeast(0),
        agents = agents,
        settings = AssistantSettings(defaultAgentId = defaultAgentId, voice = voice, live = live),
        triggers = triggers,
        lastUsedAgentId = lastUsed,
        audit = parseAudit(raw.optJSONArray("audit")),
    )
}

/**
 * The single shared assistant control plane: agents, settings, trigger routing and last use.
 * Human edits from the assistant UI and harness edits through `assistant.*` MCP tools both
 * land here, under one lock, with a revision and a bounded audit trail. Guest processes never
 * write this file; it lives in the app's private state directory.
 */
class AssistantStore(private val file: File) {
    private val lock = Any()
    private val _state: MutableStateFlow<AssistantState>
    val state: StateFlow<AssistantState>

    init {
        val loaded = load()
        _state = MutableStateFlow(loaded)
        state = _state
    }

    fun snapshot(): AssistantState = _state.value

    private fun load(): AssistantState {
        if (!file.isFile || file.length() > ASSISTANT_MAX_FILE_BYTES) return AssistantState()
        val raw = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return AssistantState()
        return runCatching { parseStoredState(raw) }.getOrNull() ?: AssistantState()
    }

    private fun write(next: AssistantState) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        val text = next.toJson().toString(2)
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
        _state.value = next
    }

    private fun auditEntry(
        revision: Long,
        actor: String,
        action: String,
        target: String,
        summary: String,
    ) = AssistantAuditEntry(
        revision = revision,
        at = System.currentTimeMillis(),
        actor = normalizeActor(actor),
        action = action.take(48),
        target = target.take(80),
        summary = summary.take(240),
    )

    private fun appendAudit(current: List<AssistantAuditEntry>, entry: AssistantAuditEntry): List<AssistantAuditEntry> =
        (current + entry).takeLast(ASSISTANT_MAX_AUDIT)

    private fun checkWakeWordCollisions(agents: List<AssistantAgent>, candidate: AssistantAgent) {
        if (candidate.wakeWords.isEmpty()) return
        val owners = HashMap<String, String>()
        for (agent in agents) {
            if (agent.id == candidate.id) continue
            for (word in agent.wakeWords) owners[word] = agent.id
        }
        for (word in candidate.wakeWords) {
            val owner = owners[word]
            if (owner != null) {
                throw IllegalArgumentException("wake word \"$word\" is already assigned to agent $owner")
            }
        }
    }

    fun saveAgent(raw: JSONObject, actor: String): AssistantAgent = synchronized(lock) {
        val current = snapshot()
        val id = validateAssistantId(raw.requireString("id"))
        val existing = current.agents.firstOrNull { it.id == id }
        if (existing == null && current.agents.size >= ASSISTANT_MAX_AGENTS) {
            throw IllegalArgumentException("at most $ASSISTANT_MAX_AGENTS assistant agents")
        }
        val now = System.currentTimeMillis()
        val candidate = validateAssistantAgent(raw, existing, now)
        checkWakeWordCollisions(current.agents, candidate)
        val agents = if (existing == null) {
            current.agents + candidate
        } else {
            current.agents.map { if (it.id == id) candidate else it }
        }
        val revision = current.revision + 1
        val action = if (existing == null) "agent.create" else "agent.update"
        val next = current.copy(
            revision = revision,
            agents = agents,
            audit = appendAudit(
                current.audit,
                auditEntry(revision, actor, action, id, "${candidate.name}: ${AssistantCommandLine.quote(candidate.command)}"),
            ),
        )
        write(next)
        candidate
    }

    fun deleteAgent(id: String, actor: String): AssistantState = synchronized(lock) {
        val current = snapshot()
        val clean = validateAssistantId(id)
        val existing = current.agents.firstOrNull { it.id == clean }
            ?: throw IllegalArgumentException("unknown assistant agent $clean")
        val agents = current.agents.filterNot { it.id == clean }
        val triggers = current.triggers.mapValues { (_, trigger) ->
            if (trigger.agentId == clean) AssistantTrigger(strategy = "default", agentId = null) else trigger
        }
        val settings = if (current.settings.defaultAgentId == clean) {
            current.settings.copy(defaultAgentId = null)
        } else {
            current.settings
        }
        val lastUsed = current.lastUsedAgentId.takeIf { it != clean }
        val revision = current.revision + 1
        val next = current.copy(
            revision = revision,
            agents = agents,
            settings = settings,
            triggers = triggers,
            lastUsedAgentId = lastUsed,
            audit = appendAudit(current.audit, auditEntry(revision, actor, "agent.delete", clean, "removed ${existing.name}")),
        )
        write(next)
        next
    }

    fun updateSettings(raw: JSONObject, actor: String): AssistantSettings = synchronized(lock) {
        val current = snapshot()
        val allowed = setOf("defaultAgentId", "voice", "live")
        val keys = raw.keys().asSequence().toSet()
        keys.firstOrNull { it !in allowed }?.let {
            throw IllegalArgumentException("unknown settings field $it (allowed: defaultAgentId, voice, live)")
        }
        var settings = current.settings
        if (raw.has("defaultAgentId")) {
            val value = raw.opt("defaultAgentId")
            val id = when {
                value == null || value == JSONObject.NULL -> null
                value is String -> value.trim().ifEmpty { null }
                else -> throw IllegalArgumentException("defaultAgentId must be an agent id or null")
            }
            if (id != null) {
                val agent = current.agent(id) ?: throw IllegalArgumentException("unknown assistant agent $id")
                if (!agent.enabled) throw IllegalArgumentException("default agent $id is disabled")
                settings = settings.copy(defaultAgentId = id)
            } else {
                settings = settings.copy(defaultAgentId = null)
            }
        }
        if (raw.has("voice")) {
            val patch = raw.optJSONObject("voice") ?: throw IllegalArgumentException("voice must be an object")
            settings = settings.copy(voice = validateVoiceSettingsPatch(settings.voice, patch))
        }
        if (raw.has("live")) {
            val patch = raw.optJSONObject("live") ?: throw IllegalArgumentException("live must be an object")
            settings = settings.copy(live = validateLiveSettingsPatch(settings.live, patch))
        }
        if (settings == current.settings) return@synchronized current.settings
        val revision = current.revision + 1
        val next = current.copy(
            revision = revision,
            settings = settings,
            audit = appendAudit(current.audit, auditEntry(revision, actor, "settings.update", "settings", describeSettingsChange(raw))),
        )
        write(next)
        settings
    }

    private fun describeSettingsChange(raw: JSONObject): String = buildList {
        if (raw.has("defaultAgentId")) add("defaultAgentId=${raw.opt("defaultAgentId")}")
        if (raw.has("voice")) add("voice") else if (raw.has("live")) add("live")
    }.joinToString(", ").ifEmpty { "settings" }

    fun setLive(patch: JSONObject, actor: String): AssistantLiveSettings =
        updateSettings(JSONObject().put("live", patch), actor).live

    fun setTrigger(trigger: String, strategy: String, agentId: String?, actor: String): AssistantTrigger = synchronized(lock) {
        val current = snapshot()
        val id = validateAssistantTriggerId(trigger)
        val cleanStrategy = strategy.trim().lowercase(Locale.ROOT)
        if (cleanStrategy !in ASSISTANT_TRIGGER_STRATEGIES) {
            throw IllegalArgumentException("strategy must be one of $ASSISTANT_TRIGGER_STRATEGIES")
        }
        val cleanAgent = when (cleanStrategy) {
            "fixed" -> {
                val wanted = agentId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalArgumentException("fixed triggers need agentId")
                val agent = current.agent(wanted) ?: throw IllegalArgumentException("unknown assistant agent $wanted")
                if (!agent.enabled) throw IllegalArgumentException("assistant agent $wanted is disabled")
                agent.id
            }
            else -> {
                if (!agentId.isNullOrBlank()) {
                    throw IllegalArgumentException("agentId is only valid when strategy is fixed")
                }
                null
            }
        }
        if (current.triggers.size >= ASSISTANT_MAX_TRIGGERS && id !in current.triggers) {
            throw IllegalArgumentException("at most $ASSISTANT_MAX_TRIGGERS trigger routes")
        }
        val route = AssistantTrigger(cleanStrategy, cleanAgent)
        val triggers = LinkedHashMap(current.triggers).apply { put(id, route) }
        val revision = current.revision + 1
        val next = current.copy(
            revision = revision,
            triggers = triggers,
            audit = appendAudit(
                current.audit,
                auditEntry(revision, actor, "trigger.set", id, "$cleanStrategy${cleanAgent?.let { " -> $it" }.orEmpty()}"),
            ),
        )
        write(next)
        route
    }

    fun clearTrigger(trigger: String, actor: String): AssistantState = synchronized(lock) {
        val current = snapshot()
        val id = validateAssistantTriggerId(trigger)
        if (id !in current.triggers) return@synchronized current
        val revision = current.revision + 1
        val next = current.copy(
            revision = revision,
            triggers = current.triggers - id,
            audit = appendAudit(current.audit, auditEntry(revision, actor, "trigger.clear", id, "reset to default routing")),
        )
        write(next)
        next
    }

    fun markUsed(agentId: String, actor: String): AssistantState = synchronized(lock) {
        val current = snapshot()
        val id = validateAssistantId(agentId)
        val agent = current.agent(id) ?: throw IllegalArgumentException("unknown assistant agent $id")
        if (!agent.enabled) throw IllegalArgumentException("assistant agent $id is disabled")
        if (current.lastUsedAgentId == id) return@synchronized current
        val revision = current.revision + 1
        val next = current.copy(
            revision = revision,
            lastUsedAgentId = id,
            audit = appendAudit(current.audit, auditEntry(revision, actor, "agent.use", id, agent.name)),
        )
        write(next)
        next
    }
}

/** Pure trigger routing: fixed agent, explicit picker, last used, or the default agent. */
internal fun resolveAssistantRoute(state: AssistantState, trigger: String): AssistantRoute {
    val normalized = runCatching { validateAssistantTriggerId(trigger) }.getOrDefault("assist_button")
    val triggerId = normalized.takeIf { it in ASSISTANT_TRIGGERS } ?: "assist_button"
    val enabled = state.enabledAgents()
    val config = state.triggers[triggerId] ?: AssistantTrigger()
    if (enabled.isEmpty()) {
        return AssistantRoute(triggerId, null, needsPicker = false, reason = "no_agents")
    }
    val only = enabled.singleOrNull()
    fun fallback(reasonPrefix: String): AssistantRoute {
        val configured = enabled.firstOrNull { it.id == state.settings.defaultAgentId }
        if (configured != null) return AssistantRoute(triggerId, configured, false, "$reasonPrefix->default", enabled)
        if (only != null) return AssistantRoute(triggerId, only, false, "$reasonPrefix->single", enabled)
        return AssistantRoute(triggerId, null, needsPicker = true, reason = "$reasonPrefix->picker", candidates = enabled)
    }
    return when (config.strategy) {
        "fixed" -> {
            val fixed = enabled.firstOrNull { it.id == config.agentId }
            if (fixed != null) AssistantRoute(triggerId, fixed, false, "fixed", enabled)
            else fallback("fixed_unavailable")
        }
        "picker" -> {
            if (only != null) AssistantRoute(triggerId, only, false, "single", enabled)
            else AssistantRoute(triggerId, null, needsPicker = true, reason = "picker", candidates = enabled)
        }
        "last_used" -> {
            val last = enabled.firstOrNull { it.id == state.lastUsedAgentId }
            if (last != null) AssistantRoute(triggerId, last, false, "last_used", enabled)
            else fallback("last_used_unavailable")
        }
        else -> {
            val configured = enabled.firstOrNull { it.id == state.settings.defaultAgentId }
            when {
                configured != null -> AssistantRoute(triggerId, configured, false, "default", enabled)
                only != null -> AssistantRoute(triggerId, only, false, "single", enabled)
                else -> AssistantRoute(triggerId, null, needsPicker = true, reason = "no_default", candidates = enabled)
            }
        }
    }
}

internal fun parseAssistantAdapter(raw: JSONObject): AssistantAdapter {
    val id = raw.requireString("id").trim().lowercase(Locale.ROOT).also {
        if (!ASSISTANT_ADAPTER_ID.matches(it)) throw IllegalArgumentException("bad adapter id")
    }
    val name = raw.optString("name", "").trim().take(80).ifEmpty { id }
    val description = raw.optString("description", "").trim().take(500)
    val commandRaw = raw.optJSONArray("command")
        ?: throw IllegalArgumentException("adapter command must be an array")
    if (commandRaw.length() > ASSISTANT_MAX_COMMAND_ARGS) throw IllegalArgumentException("adapter command too long")
    val list = ArrayList<String>(commandRaw.length())
    for (i in 0 until commandRaw.length()) {
        val item = commandRaw.opt(i)
        if (item !is String) throw IllegalArgumentException("adapter command[$i] must be a string")
        list += item
    }
    val command = validateAssistantCommand(list)
    val promptVia = raw.optString("promptVia", "stdin").trim().lowercase(Locale.ROOT).also {
        if (it !in ASSISTANT_PROMPT_VIA) throw IllegalArgumentException("bad adapter promptVia")
    }
    val modesArray = raw.optJSONArray("modes")
    val modes = if (modesArray == null) {
        ASSISTANT_MODES
    } else {
        val set = LinkedHashSet<String>()
        for (i in 0 until modesArray.length()) {
            val mode = (modesArray.opt(i) as? String)?.trim()?.lowercase(Locale.ROOT) ?: continue
            if (mode in ASSISTANT_MODES) set += mode
        }
        if (set.isEmpty()) throw IllegalArgumentException("bad adapter modes")
        ASSISTANT_MODES.filter { it in set }
    }
    return AssistantAdapter(id, name, description, command, promptVia, modes)
}
