@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.agent.ASSISTANT_TRIGGERS
import com.daryan.tessera.agent.AssistantAdapter
import com.daryan.tessera.agent.AssistantAgent
import com.daryan.tessera.agent.AssistantCommandLine
import com.daryan.tessera.agent.AssistantRuntime
import com.daryan.tessera.ui.common.SwitchRow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Settings → Assistants & voice: the human face of the shared assistant store. Every control
 * writes through [AssistantRuntime] with actor "human", so edits show up under the same revision
 * and audit trail as the `assistant.*` MCP tools a harness calls.
 */
@Composable
fun AssistantSettingsScreen(runtime: AssistantRuntime, onClose: () -> Unit) {
    val state by runtime.state.collectAsStateWithLifecycle()
    val settings = state.settings
    val back = rememberBackSwipe(onBack = onClose)
    var editing by remember { mutableStateOf<AgentDraft?>(null) }
    var adapters by remember { mutableStateOf<List<AssistantAdapter>>(emptyList()) }
    var adaptersError by remember { mutableStateOf<String?>(null) }
    var voiceInfo by remember { mutableStateOf(JSONObject()) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<AssistantAgent?>(null) }

    LaunchedEffect(Unit) {
        runCatching { runtime.voiceOptions() }.onSuccess { voiceInfo = it }
        runCatching { runtime.adapters() }
            .onSuccess { adapters = it; adaptersError = null }
            .onFailure { adaptersError = it.message ?: "Could not discover guest adapters" }
    }

    fun apply(block: () -> Unit) {
        try {
            block()
            message = null
        } catch (e: Exception) {
            message = e.message ?: "Could not save"
        }
    }

    val draft = editing
    if (draft != null) {
        AgentEditorScreen(
            initial = draft,
            adapters = adapters,
            adaptersError = adaptersError,
            onCancel = { editing = null },
            onSave = { raw ->
                try {
                    runtime.saveAgent(raw)
                    editing = null
                    message = null
                    null
                } catch (e: Exception) {
                    e.message ?: "Could not save"
                }
            },
        )
        return
    }

    val enabled = state.agents.filter { it.enabled }
    Scaffold(
        modifier = Modifier.backSwipePage(back),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text("Assistants & voice") },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 40.dp),
        ) {
            message?.let { text ->
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(12.dp))
                        TextButton(onClick = { message = null }) { Text("Dismiss") }
                    }
                }
            }

            AssistantSection("Default") {
                Text(
                    "Which assistant answers when a trigger does not pick one itself. A harness can also change this with assistant.settings.update.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                ) {
                    FilterChip(
                        selected = settings.defaultAgentId == null,
                        onClick = {
                            apply { runtime.updateSettings(JSONObject().put("defaultAgentId", JSONObject.NULL)) }
                        },
                        label = { Text("Ask each time") },
                    )
                    enabled.forEach { agent ->
                        FilterChip(
                            selected = settings.defaultAgentId == agent.id,
                            onClick = {
                                apply { runtime.updateSettings(JSONObject().put("defaultAgentId", agent.id)) }
                            },
                            label = { Text(agent.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
                if (enabled.isEmpty()) {
                    Text(
                        "No enabled assistants yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            AssistantSection("Assistants") {
                if (adaptersError != null) {
                    Text(
                        "Guest adapter templates unavailable: $adaptersError",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                if (state.agents.isEmpty()) {
                    Text(
                        "No assistants yet. Each one is a profile naming a command that runs in your Linux guest; " +
                            "a harness can also create them with assistant.agent.save.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }
                state.agents.forEachIndexed { index, agent ->
                    if (index > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    AgentRow(
                        agent = agent,
                        isDefault = settings.defaultAgentId == agent.id,
                        onToggle = { checked ->
                            apply {
                                runtime.saveAgent(agentPayload(agent, enabled = checked))
                                if (!checked && settings.defaultAgentId == agent.id) {
                                    runtime.updateSettings(JSONObject().put("defaultAgentId", JSONObject.NULL))
                                }
                            }
                        },
                        onEdit = { editing = agent.toDraft() },
                        onDelete = { confirmDelete = agent },
                    )
                }
                Spacer(Modifier.height(8.dp))
                FilledTonalButton(
                    onClick = { editing = AgentDraft() },
                    modifier = Modifier.padding(horizontal = 8.dp),
                ) {
                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Add assistant")
                }
            }

            AssistantSection("Triggers") {
                Text(
                    "Where Android's assistant button, gestures, shortcuts, widgets and headsets send you. " +
                        "A route that falls back says so; harnesses can set routes with assistant.trigger.set.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
                val ids = (ASSISTANT_TRIGGERS + state.triggers.keys.filter { it !in ASSISTANT_TRIGGERS }).distinct()
                ids.forEachIndexed { index, trigger ->
                    if (index > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp))
                    TriggerCard(
                        runtime = runtime,
                        trigger = trigger,
                        state = state,
                        onApply = ::apply,
                    )
                }
            }

            AssistantSection("Voice") {
                val voice = settings.voice
                val engines = voiceInfo.stringList("ttsEngines")
                val defaultEngine = voiceInfo.stringOrNull("defaultTtsEngine")
                val recognizers = voiceInfo.stringList("recognitionServices")
                val defaultRecognition = voiceInfo.stringOrNull("recognitionService")
                val microphone = voiceInfo.optBoolean("microphonePermission", false)
                val recognitionAvailable = voiceInfo.optBoolean("recognitionAvailable", false)

                ChoiceRow(
                    title = "Text-to-speech engine",
                    detail = voice.ttsEngine ?: ("System default" + (defaultEngine?.let { " ($it)" } ?: "")),
                    options = buildList {
                        add("System default" + (defaultEngine?.let { " ($it)" } ?: "") to null)
                        engines.forEach { add(it to it) }
                    },
                    onSelect = { chosen ->
                        apply {
                            runtime.updateSettings(
                                JSONObject().put("voice", JSONObject().put("ttsEngine", chosen ?: JSONObject.NULL)),
                            )
                        }
                    },
                )
                ChoiceRow(
                    title = "Speech recognition service",
                    detail = voice.recognitionService?.let { shortComponent(it) }
                        ?: ("System default" + (defaultRecognition?.let { " (${shortComponent(it)})" } ?: "")),
                    options = buildList {
                        add("System default" + (defaultRecognition?.let { " (${shortComponent(it)})" } ?: "") to null)
                        recognizers.forEach { add(shortComponent(it) to it) }
                    },
                    onSelect = { chosen ->
                        apply {
                            runtime.updateSettings(
                                JSONObject().put("voice", JSONObject().put("recognitionService", chosen ?: JSONObject.NULL)),
                            )
                        }
                    },
                )
                Text(
                    when {
                        !microphone -> "Microphone permission not granted; voice input will ask for it."
                        !recognitionAvailable -> "No speech recognition service is available on this phone."
                        else -> "${engines.size} TTS engine(s), ${recognizers.size} recognition service(s) found."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )

                var languageText by remember(voice.language) { mutableStateOf(voice.language.orEmpty()) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    OutlinedTextField(
                        value = languageText,
                        onValueChange = { languageText = it },
                        label = { Text("Language (BCP-47, e.g. en-US)") },
                        placeholder = { Text("System default") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            val clean = languageText.trim().ifEmpty { null }
                            apply {
                                runtime.updateSettings(
                                    JSONObject().put("voice", JSONObject().put("language", clean ?: JSONObject.NULL)),
                                )
                            }
                        },
                        enabled = languageText.trim() != voice.language.orEmpty(),
                    ) { Text("Set") }
                }

                var rate by remember(voice.rate) { mutableStateOf(voice.rate.toFloat()) }
                Text(
                    "Speech rate · " + String.format(Locale.US, "%.2f", rate) + "×",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Slider(
                    value = rate,
                    onValueChange = { rate = it },
                    valueRange = 0.5f..2.0f,
                    onValueChangeFinished = {
                        apply {
                            runtime.updateSettings(JSONObject().put("voice", JSONObject().put("rate", rate.toDouble())))
                        }
                    },
                )
                var pitch by remember(voice.pitch) { mutableStateOf(voice.pitch.toFloat()) }
                Text(
                    "Pitch · " + String.format(Locale.US, "%.2f", pitch),
                    style = MaterialTheme.typography.labelLarge,
                )
                Slider(
                    value = pitch,
                    onValueChange = { pitch = it },
                    valueRange = 0.5f..2.0f,
                    onValueChangeFinished = {
                        apply {
                            runtime.updateSettings(JSONObject().put("voice", JSONObject().put("pitch", pitch.toDouble())))
                        }
                    },
                )
                SwitchRow(
                    "Prefer offline recognition",
                    "Use on-device speech recognition where the service supports it",
                    voice.preferOffline,
                    onChecked = { checked ->
                        apply {
                            runtime.updateSettings(JSONObject().put("voice", JSONObject().put("preferOffline", checked)))
                        }
                    },
                )
                SwitchRow(
                    "Speak replies to voice",
                    "When a prompt came from the microphone, read the answer aloud",
                    voice.autoSpeak,
                    onChecked = { checked ->
                        apply {
                            runtime.updateSettings(JSONObject().put("voice", JSONObject().put("autoSpeak", checked)))
                        }
                    },
                )
            }

            AssistantSection("Live and button") {
                val live = settings.live
                SwitchRow(
                    "Voice live mode",
                    "Off: keyboard and manual microphone only; auto listen and continuous voice stay off",
                    live.enabled,
                    onChecked = { checked ->
                        apply { runtime.setLive(JSONObject().put("enabled", checked)) }
                    },
                )
                Text(
                    "When the assistant opens",
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                    val modes = listOf("auto" to "Auto", "text" to "Text", "voice" to "Voice")
                    modes.forEachIndexed { index, (value, label) ->
                        SegmentedButton(
                            selected = live.openMode == value,
                            onClick = {
                                apply { runtime.setLive(JSONObject().put("openMode", value)) }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                        ) { Text(label, maxLines = 1) }
                    }
                }
                Text(
                    when (live.openMode) {
                        "voice" -> "Opens listening; speech goes to the agent and the reply is spoken back."
                        "text" -> "Opens on the keyboard, replies stay on screen."
                        else -> "Opens on the keyboard, and listens when Auto listen is on."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
                SwitchRow(
                    "Auto listen",
                    "Start listening as soon as the assistant opens",
                    live.autoListen,
                    onChecked = { checked ->
                        apply { runtime.setLive(JSONObject().put("autoListen", checked)) }
                    },
                )
                SwitchRow(
                    "Continuous voice",
                    "After speaking a voice reply, listen again for the next prompt",
                    live.continuous,
                    onChecked = { checked ->
                        apply { runtime.setLive(JSONObject().put("continuous", checked)) }
                    },
                )
            }

            AssistantSection("Who changed what") {
                if (state.audit.isEmpty()) {
                    Text(
                        "Nothing yet. Human edits and harness calls through assistant.* both land here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                } else {
                    state.audit.asReversed().take(30).forEachIndexed { index, entry ->
                        if (index > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                            Text(
                                entry.action + (if (entry.target.isNotBlank()) " · ${entry.target}" else ""),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            if (entry.summary.isNotBlank()) {
                                Text(
                                    entry.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Text(
                                "${entry.actor} · rev ${entry.revision} · " +
                                    DateUtils.getRelativeTimeSpanString(entry.at),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    confirmDelete?.let { agent ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete ${agent.name}?") },
            text = { Text("The profile is removed from the shared store. Routes that named it fall back.") },
            confirmButton = {
                TextButton(onClick = {
                    apply { runtime.deleteAgent(agent.id) }
                    confirmDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun AssistantSection(title: String, content: @Composable () -> Unit) {
    Spacer(Modifier.height(16.dp))
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
    )
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) { content() }
    }
}

@Composable
private fun AgentRow(
    agent: AssistantAgent,
    isDefault: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable { onEdit() }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(agent.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (isDefault) {
                    Spacer(Modifier.width(8.dp))
                    Text("default", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                if (!agent.enabled) {
                    Spacer(Modifier.width(8.dp))
                    Text("off", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (agent.description.isNotBlank()) {
                Text(
                    agent.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                "${agent.id} · ${AssistantCommandLine.quote(agent.command)}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${agent.promptVia} prompt · ${agent.modes.joinToString("/")} · ${agent.timeoutSec}s" +
                    if (agent.wakeWords.isNotEmpty()) " · wake: ${agent.wakeWords.joinToString(", ")}" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = agent.enabled, onCheckedChange = onToggle)
        IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, "Delete ${agent.name}") }
    }
    Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onEdit) { Text("Edit") }
    }
}

@Composable
private fun TriggerCard(
    runtime: AssistantRuntime,
    trigger: String,
    state: com.daryan.tessera.agent.AssistantState,
    onApply: (() -> Unit) -> Unit,
) {
    val config = state.triggers[trigger]
    val route = runtime.resolve(trigger)
    val strategy = config?.strategy ?: "default"
    val enabled = state.agents.filter { it.enabled }
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(triggerTitle(trigger), style = MaterialTheme.typography.titleMedium)
        Text(
            (if (route.agent != null) "Answers as ${route.agent?.name}" else if (route.needsPicker) "Shows the picker" else "No assistant") +
                " · ${route.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        ) {
            listOf(
                "default" to "Default",
                "last_used" to "Last used",
                "fixed" to "Fixed",
                "picker" to "Picker",
            ).forEach { (value, label) ->
                FilterChip(
                    selected = strategy == value,
                    onClick = {
                        if (value == "fixed") {
                            val chosen = config?.agentId ?: state.settings.defaultAgentId ?: enabled.firstOrNull()?.id
                            if (chosen == null) {
                                onApply { throw IllegalArgumentException("Add or enable an assistant before fixing a trigger") }
                            } else {
                                onApply { runtime.setTrigger(trigger, "fixed", chosen) }
                            }
                        } else {
                            onApply { runtime.setTrigger(trigger, value, null) }
                        }
                    },
                    label = { Text(label) },
                )
            }
        }
        if (strategy == "fixed") {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 2.dp),
            ) {
                enabled.forEach { agent ->
                    FilterChip(
                        selected = config?.agentId == agent.id,
                        onClick = { onApply { runtime.setTrigger(trigger, "fixed", agent.id) } },
                        label = { Text(agent.name) },
                    )
                }
            }
        }
        if (config != null) {
            TextButton(onClick = { onApply { runtime.clearTrigger(trigger) } }) { Text("Reset to default") }
        }
    }
}

@Composable
private fun ChoiceRow(
    title: String,
    detail: String,
    options: List<Pair<String, String?>>,
    onSelect: (String?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = { Text(detail, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            trailingContent = { Icon(Icons.Rounded.KeyboardArrowDown, "Choose") },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.clickable { open = true },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (label, value) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        open = false
                        onSelect(value)
                    },
                )
            }
        }
    }
}

@Composable
private fun AgentEditorScreen(
    initial: AgentDraft,
    adapters: List<AssistantAdapter>,
    adaptersError: String?,
    onCancel: () -> Unit,
    onSave: (JSONObject) -> String?,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    val back = rememberBackSwipe(onBack = onCancel)
    val isNew = initial.originalId == null
    val templates = adapters.ifEmpty {
        listOf(
            AssistantAdapter(
                id = "command",
                name = "Command",
                description = "Runs the agent command in the Linux guest with the prompt on stdin or as an argument.",
                command = emptyList(),
                promptVia = "stdin",
                modes = listOf("text", "voice"),
            ),
        )
    }
    val selectedAdapter = templates.firstOrNull { it.id == draft.adapter }
    Scaffold(
        modifier = Modifier.backSwipePage(back),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = { Text(if (isNew) "New assistant" else "Edit ${initial.name}") },
                navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") } },
                actions = {
                    TextButton(onClick = {
                        error = try {
                            onSave(draftJson(draft))
                        } catch (e: Exception) {
                            e.message ?: "Could not save"
                        }
                    }) { Text("Save") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            error?.let { text ->
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
                }
            }
            Text(
                "Template",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (adaptersError != null) {
                Text(
                    "Guest templates unavailable: $adaptersError",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            ) {
                templates.forEach { adapter ->
                    FilterChip(
                        selected = draft.adapter == adapter.id,
                        onClick = {
                            draft = draft.copy(
                                adapter = adapter.id,
                                commandLine = if (adapter.command.isNotEmpty()) {
                                    AssistantCommandLine.quote(adapter.command)
                                } else {
                                    draft.commandLine
                                },
                                promptVia = adapter.promptVia,
                                modes = adapter.modes.toSet(),
                            )
                        },
                        label = { Text(adapter.name) },
                    )
                }
            }
            if (selectedAdapter != null && selectedAdapter.description.isNotBlank()) {
                Text(
                    selectedAdapter.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = draft.id,
                onValueChange = { if (isNew) draft = draft.copy(id = it) },
                label = { Text("Id") },
                supportingText = { Text("Lowercase letters, digits, _ or -; starts with a letter") },
                singleLine = true,
                enabled = isNew,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.name,
                onValueChange = { draft = draft.copy(name = it) },
                label = { Text("Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.description,
                onValueChange = { draft = draft.copy(description = it) },
                label = { Text("Description (optional)") },
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.commandLine,
                onValueChange = { draft = draft.copy(commandLine = it) },
                label = { Text("Command in the Linux guest") },
                supportingText = { Text("Argv, quoted like a shell line but run without a shell") },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
            )
            Text("Prompt delivery", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("stdin" to "On stdin", "arg" to "As last argument").forEachIndexed { index, (value, label) ->
                    SegmentedButton(
                        selected = draft.promptVia == value,
                        onClick = { draft = draft.copy(promptVia = value) },
                        shape = SegmentedButtonDefaults.itemShape(index, 2),
                    ) { Text(label, maxLines = 1) }
                }
            }
            Text("Modes", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("text" to "Text", "voice" to "Voice").forEach { (value, label) ->
                    FilterChip(
                        selected = value in draft.modes,
                        onClick = {
                            val next = if (value in draft.modes) draft.modes - value else draft.modes + value
                            draft = draft.copy(modes = next)
                        },
                        label = { Text(label) },
                    )
                }
            }
            OutlinedTextField(
                value = draft.timeoutSec,
                onValueChange = { draft = draft.copy(timeoutSec = it.filter(Char::isDigit).take(3)) },
                label = { Text("Timeout (seconds, 5–300)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.wakeWords,
                onValueChange = { draft = draft.copy(wakeWords = it) },
                label = { Text("Wake words (optional)") },
                supportingText = { Text("Comma separated; reserved for wake word, unique per agent") },
                modifier = Modifier.fillMaxWidth(),
            )
            SwitchRow(
                "Enabled",
                "Available to triggers and the picker",
                draft.enabled,
                onChecked = { checked -> draft = draft.copy(enabled = checked) },
            )
            Button(
                onClick = {
                    error = try {
                        onSave(draftJson(draft))
                    } catch (e: Exception) {
                        e.message ?: "Could not save"
                    }
                },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) { Text("Save assistant") }
        }
    }
}

private data class AgentDraft(
    val originalId: String? = null,
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val adapter: String = "command",
    val commandLine: String = "",
    val promptVia: String = "stdin",
    val modes: Set<String> = setOf("text", "voice"),
    val timeoutSec: String = "60",
    val wakeWords: String = "",
    val enabled: Boolean = true,
)

private fun AssistantAgent.toDraft(): AgentDraft = AgentDraft(
    originalId = id,
    id = id,
    name = name,
    description = description,
    adapter = adapter,
    commandLine = AssistantCommandLine.quote(command),
    promptVia = promptVia,
    modes = modes.toSet(),
    timeoutSec = timeoutSec.toString(),
    wakeWords = wakeWords.joinToString(", "),
    enabled = enabled,
)

private fun draftJson(draft: AgentDraft): JSONObject {
    val command = AssistantCommandLine.split(draft.commandLine)
    val timeout = draft.timeoutSec.trim().toIntOrNull() ?: -1
    val modes = listOf("text", "voice").filter { it in draft.modes }
    val wake = draft.wakeWords.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    return JSONObject()
        .put("id", draft.id.trim())
        .put("name", draft.name.trim())
        .put("description", draft.description.trim())
        .put("adapter", draft.adapter.trim().ifEmpty { "command" })
        .put("command", JSONArray(command))
        .put("promptVia", draft.promptVia)
        .put("modes", JSONArray(modes))
        .put("enabled", draft.enabled)
        .put("timeoutSec", timeout)
        .put("wakeWords", JSONArray(wake))
}

private fun agentPayload(agent: AssistantAgent, enabled: Boolean): JSONObject = JSONObject()
    .put("id", agent.id)
    .put("name", agent.name)
    .put("description", agent.description)
    .put("adapter", agent.adapter)
    .put("command", JSONArray(agent.command))
    .put("promptVia", agent.promptVia)
    .put("modes", JSONArray(agent.modes))
    .put("enabled", enabled)
    .put("timeoutSec", agent.timeoutSec)
    .put("wakeWords", JSONArray(agent.wakeWords))

private fun triggerTitle(id: String): String = when (id) {
    "assist_button" -> "Assistant button"
    "assist_gesture" -> "Assistant gesture"
    "shortcut" -> "Launcher shortcut"
    "widget" -> "Home widget"
    "headset" -> "Headset assistant key"
    else -> id.replace('_', ' ').replaceFirstChar { it.uppercase(Locale.ROOT) }
}

private fun JSONObject.stringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

private fun JSONObject.stringList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    val out = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
        val value = array.optString(i).trim()
        if (value.isNotEmpty() && value !in out) out += value
    }
    return out
}

private fun shortComponent(value: String): String = value.substringAfterLast('/').ifBlank { value }
