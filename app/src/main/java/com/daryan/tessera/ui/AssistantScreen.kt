@file:OptIn(ExperimentalMaterial3Api::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.agent.AssistantAgent
import com.daryan.tessera.agent.AssistantCommandLine
import com.daryan.tessera.agent.AssistantRunResult
import com.daryan.tessera.agent.AssistantRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

/** One line of the conversation; the answer is rewritten in place while it streams. */
private data class AssistantMessage(
    val id: Long,
    val fromUser: Boolean,
    val agentName: String = "",
    val text: String = "",
    val streaming: Boolean = false,
    val failed: Boolean = false,
    val meta: String = "",
)

/**
 * The phone-side assistant: picks the agent the shared store routes [trigger] to, takes a typed
 * or spoken prompt, streams the guest agent's answer, and speaks it back when the input was
 * voice. Profiles, routing, voice and history edits live behind the gear; the harness edits the
 * same store through the `assistant.*` MCP tools.
 */
@Composable
fun AssistantScreen(
    runtime: AssistantRuntime,
    trigger: String,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by runtime.state.collectAsStateWithLifecycle()
    val settings = state.settings
    val enabled = remember(state.agents) { state.agents.filter { it.enabled } }
    val route = remember(state, trigger) { runtime.resolve(trigger) }

    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val active = enabled.firstOrNull { it.id == selectedId } ?: route.agent ?: enabled.singleOrNull()

    val messages = remember { mutableStateListOf<AssistantMessage>() }
    var nextId by remember { mutableStateOf(1L) }
    var input by rememberSaveable { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var currentRunId by remember { mutableStateOf<String?>(null) }
    var listening by remember { mutableStateOf(false) }
    var speakingId by remember { mutableStateOf<Long?>(null) }
    var errorBanner by remember { mutableStateOf<String?>(null) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var agentMenu by remember { mutableStateOf(false) }
    var autoStarted by rememberSaveable { mutableStateOf(false) }
    var listenRequest by remember { mutableStateOf(0) }
    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }

    fun sendPrompt(raw: String, fromVoice: Boolean = false) {
        val prompt = raw.trim()
        if (prompt.isEmpty() || running) return
        val agent = active
        if (agent == null) {
            errorBanner = if (enabled.isEmpty()) "No assistant agents yet" else "Pick an assistant first"
            pickerOpen = enabled.size > 1
            return
        }
        val mode = if (fromVoice && "voice" in agent.modes) "voice" else "text"
        val userId = nextId++
        messages += AssistantMessage(id = userId, fromUser = true, text = prompt)
        val answerId = nextId++
        messages += AssistantMessage(
            id = answerId,
            fromUser = false,
            agentName = agent.name,
            streaming = true,
        )
        input = ""
        errorBanner = null
        running = true
        val runId = UUID.randomUUID().toString()
        currentRunId = runId
        val voice = settings.voice
        val live = settings.live
        scope.launch(Dispatchers.IO) {
            val builder = StringBuilder()
            val main = Handler(Looper.getMainLooper())
            fun publish(
                streaming: Boolean,
                failed: Boolean = false,
                text: String = builder.toString(),
                meta: String = "",
            ) {
                main.post {
                    val index = messages.indexOfFirst { it.id == answerId }
                    if (index >= 0) {
                        messages[index] = messages[index].copy(
                            text = text,
                            streaming = streaming,
                            failed = failed,
                            meta = meta,
                        )
                    }
                }
            }
            val result = try {
                runtime.run(agent.id, prompt, mode, trigger, runId) { chunk ->
                    synchronized(builder) { builder.append(chunk.text) }
                    publish(streaming = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message?.trim().orEmpty().ifBlank { "The assistant could not run" }
                publish(streaming = false, failed = true, text = reason)
                main.post {
                    running = false
                    currentRunId = null
                }
                return@launch
            }
            val streamed = synchronized(builder) { builder.toString() }
            val output = result.output.ifBlank { streamed }.trim()
            val failure = result.error.ifBlank { result.stderr }.trim().ifBlank { "The agent failed" }
            val cancelled = result.cancelled
            val shown = when {
                output.isNotBlank() -> output
                cancelled -> "Stopped."
                else -> failure
            }
            publish(
                streaming = false,
                failed = !result.ok && !cancelled && output.isBlank(),
                text = shown,
                meta = runMeta(result),
            )
            val ok = result.ok && output.isNotBlank()
            main.post {
                running = false
                currentRunId = null
                if (ok && voice.autoSpeak && fromVoice) {
                    speakingId = answerId
                    scope.launch {
                        try {
                            runtime.speak(output, wait = true, timeoutSec = 120)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                errorBanner = e.message ?: "Text-to-speech failed"
                            }
                        } finally {
                            withContext(Dispatchers.Main) {
                                if (speakingId == answerId) speakingId = null
                            }
                        }
                        if (live.enabled && live.continuous && !cancelled) {
                            withContext(Dispatchers.Main) { listenRequest++ }
                        }
                    }
                }
            }
        }
    }

    fun beginListening() {
        if (listening || running) return
        if (active == null) {
            errorBanner = if (enabled.isEmpty()) "No assistant agents yet" else "Pick an assistant first"
            return
        }
        if (speakingId != null) {
            speakingId = null
            scope.launch { runCatching { runtime.stopVoice() } }
        }
        errorBanner = null
        listening = true
        scope.launch {
            val outcome = try {
                runtime.listen(timeoutSec = 15)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    listening = false
                    errorBanner = e.message?.trim()?.ifBlank { null } ?: "Speech recognition failed"
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                listening = false
                val heard = outcome.optBoolean("heard", false)
                val text = outcome.optString("text").trim()
                if (heard && text.isNotEmpty()) {
                    if (!running) sendPrompt(text, fromVoice = true) else input = text
                } else {
                    val partial = outcome.optString("partial").trim()
                    val reason = outcome.optString("reason")
                    when {
                        outcome.optBoolean("stopped", false) -> Unit
                        partial.isNotEmpty() -> input = partial
                        reason == "no_match" -> errorBanner = "Didn't catch that"
                        outcome.optBoolean("timedOut", false) -> errorBanner = "No speech heard"
                        reason.isNotBlank() -> errorBanner = "Speech recognition: ${reason.replace('_', ' ')}"
                    }
                }
            }
        }
    }

    fun speakMessage(message: AssistantMessage) {
        if (message.text.isBlank()) return
        if (speakingId == message.id) {
            speakingId = null
            scope.launch { runCatching { runtime.stopVoice() } }
            return
        }
        speakingId = message.id
        errorBanner = null
        scope.launch {
            try {
                runtime.speak(message.text, wait = true, timeoutSec = 120)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    errorBanner = e.message?.trim()?.ifBlank { null } ?: "Text-to-speech failed"
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (speakingId == message.id) speakingId = null
                }
            }
        }
    }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginListening() else errorBanner = "Microphone permission is needed for voice input"
    }

    // First open: honor live.openMode and live.autoListen, staying silent when live.enabled is off.
    LaunchedEffect(Unit) {
        if (!autoStarted && settings.live.enabled && (settings.live.openMode == "voice" || settings.live.autoListen)) {
            autoStarted = true
            if (enabled.isNotEmpty()) {
                delay(300)
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (granted) beginListening() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }
    LaunchedEffect(listenRequest) {
        if (listenRequest > 0) beginListening()
    }
    LaunchedEffect(route.needsPicker, enabled.size) {
        if (route.needsPicker && enabled.size > 1 && selectedId == null) pickerOpen = true
        if (enabled.size <= 1) pickerOpen = false
    }
    LaunchedEffect(Unit) {
        if (settings.live.openMode != "voice" && !route.needsPicker) {
            delay(180)
            runCatching { focusRequester.requestFocus() }
        }
    }
    LaunchedEffect(messages.size, messages.lastOrNull()?.text?.length) {
        if (messages.isNotEmpty()) {
            runCatching { listState.animateScrollToItem(messages.lastIndex) }
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close assistant") }
                    },
                    title = {
                        Box {
                            TextButton(
                                onClick = { agentMenu = true },
                                contentPadding = PaddingValues(horizontal = 8.dp),
                            ) {
                                Text(
                                    active?.name ?: if (enabled.isEmpty()) "Assistant" else "Pick assistant",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                Icon(
                                    Icons.Rounded.KeyboardArrowDown,
                                    null,
                                    modifier = Modifier.size(22.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            DropdownMenu(expanded = agentMenu, onDismissRequest = { agentMenu = false }) {
                                enabled.forEach { agent ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(agent.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                if (agent.description.isNotBlank()) {
                                                    Text(
                                                        agent.description,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                        },
                                        leadingIcon = if (agent.id == active?.id) {
                                            { Icon(Icons.Rounded.Check, "Selected") }
                                        } else null,
                                        onClick = {
                                            selectedId = agent.id
                                            pickerOpen = false
                                            agentMenu = false
                                        },
                                    )
                                }
                                if (enabled.isNotEmpty()) HorizontalDivider()
                                DropdownMenuItem(
                                    text = { Text("Manage assistants") },
                                    leadingIcon = { Icon(Icons.Rounded.Settings, null) },
                                    onClick = {
                                        agentMenu = false
                                        onOpenSettings()
                                    },
                                )
                            }
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = {
                                val id = currentRunId
                                if (running || listening || speakingId != null) {
                                    scope.launch {
                                        if (id != null) runCatching { runtime.cancel(id) }
                                        if (listening || speakingId != null) runCatching { runtime.stopVoice() }
                                    }
                                }
                                listening = false
                                speakingId = null
                                messages.clear()
                                errorBanner = null
                            },
                            enabled = messages.isNotEmpty() || running || speakingId != null || listening,
                        ) { Text("New") }
                        IconButton(onClick = onOpenSettings) { Icon(Icons.Rounded.Settings, "Assistants and voice") }
                    },
                )
            },
            bottomBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        errorBanner?.let { banner ->
                            Surface(
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                ) {
                                    Text(banner, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                    IconButton(onClick = { errorBanner = null }) {
                                        Icon(Icons.Rounded.Close, "Dismiss", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = input,
                                onValueChange = { if (it.length <= 100_000) input = it },
                                modifier = Modifier.weight(1f).focusRequester(focusRequester),
                                placeholder = { Text(if (enabled.isEmpty()) "Add an assistant to start" else "Ask ${active?.name ?: "an assistant"}…") },
                                maxLines = 5,
                                enabled = enabled.isNotEmpty(),
                                keyboardOptions = KeyboardOptions(
                                    capitalization = KeyboardCapitalization.Sentences,
                                    imeAction = ImeAction.Send,
                                ),
                                keyboardActions = KeyboardActions(onSend = { if (input.isNotBlank() && !running) sendPrompt(input) }),
                            )
                            IconButton(
                                onClick = {
                                    if (listening) {
                                        scope.launch { runCatching { runtime.stopVoice() } }
                                    } else {
                                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                            PackageManager.PERMISSION_GRANTED
                                        if (granted) beginListening() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                                enabled = enabled.isNotEmpty() && !running && !listening,
                                colors = if (listening) {
                                    IconButtonDefaults.filledIconButtonColors()
                                } else {
                                    IconButtonDefaults.iconButtonColors()
                                },
                            ) {
                                if (listening) {
                                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(LauncherIcons.Mic, "Voice input")
                                }
                            }
                            if (running) {
                                FilledIconButton(
                                    onClick = {
                                        val id = currentRunId
                                        if (id != null) scope.launch { runCatching { runtime.cancel(id) } }
                                    },
                                ) { Icon(Icons.Rounded.Close, "Stop") }
                            } else if (listening) {
                                FilledIconButton(onClick = { scope.launch { runCatching { runtime.stopVoice() } } }) {
                                    Icon(Icons.Rounded.Close, "Stop listening")
                                }
                            } else {
                                FilledIconButton(
                                    onClick = { sendPrompt(input) },
                                    enabled = input.isNotBlank() && active != null,
                                ) { Icon(LauncherIcons.Send, "Send") }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).fillMaxSize()) {
                when {
                    enabled.isEmpty() -> NoAgents(onOpenSettings)
                    pickerOpen -> AgentPicker(
                        candidates = if (route.candidates.isNotEmpty()) route.candidates else enabled,
                        activeId = active?.id,
                        onPick = {
                            selectedId = it.id
                            pickerOpen = false
                        },
                        onOpenSettings = onOpenSettings,
                    )
                    messages.isEmpty() -> EmptyConversation(active)
                    else -> LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(messages, key = { it.id }) { message ->
                            MessageRow(
                                message = message,
                                speaking = speakingId == message.id,
                                onSpeak = { speakMessage(message) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoAgents(onOpenSettings: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize().padding(32.dp),
    ) {
        Icon(LauncherIcons.Spark, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("No assistants yet", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Create an agent here, or let a harness in Linux create one with assistant.agent.save. " +
                "Each agent is a command that runs inside the Linux guest.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onOpenSettings) { Text("Open assistants") }
    }
}

@Composable
private fun AgentPicker(
    candidates: List<AssistantAgent>,
    activeId: String?,
    onPick: (AssistantAgent) -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Who should answer?", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(4.dp))
        Text(
            "The trigger routes here to more than one agent. Pick one for this conversation.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        candidates.forEach { agent ->
            OutlinedCard(
                onClick = { onPick(agent) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(16.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(agent.name, style = MaterialTheme.typography.titleMedium)
                        if (agent.description.isNotBlank()) {
                            Text(
                                agent.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            AssistantCommandLine.quote(agent.command),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (agent.id == activeId) Icon(Icons.Rounded.Check, "Selected", tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onOpenSettings, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Manage assistants")
        }
    }
}

@Composable
private fun EmptyConversation(agent: AssistantAgent?) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize().padding(32.dp),
    ) {
        Icon(LauncherIcons.Spark, null, Modifier.size(44.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text(agent?.name ?: "Assistant", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            agent?.description?.takeIf { it.isNotBlank() }
                ?: "Type below, or tap the microphone to speak. The agent runs in your Linux guest.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (agent != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                AssistantCommandLine.quote(agent.command),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MessageRow(message: AssistantMessage, speaking: Boolean, onSpeak: () -> Unit) {
    if (message.fromUser) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.fillMaxWidth(0.86f),
            ) {
                SelectionContainer {
                    Text(message.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(12.dp))
                }
            }
        }
        return
    }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    message.agentName.ifBlank { "Assistant" },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (message.streaming) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                }
            }
            Spacer(Modifier.height(4.dp))
            val color = if (message.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
            SelectionContainer {
                Text(
                    message.text.ifBlank { if (message.streaming) "Working…" else "" },
                    style = MaterialTheme.typography.bodyLarge,
                    color = color,
                )
            }
            if (!message.streaming && (message.text.isNotBlank() || message.meta.isNotBlank())) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    if (message.meta.isNotBlank()) {
                        Text(
                            message.meta,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    if (message.text.isNotBlank() && !message.failed) {
                        TextButton(onClick = onSpeak, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Icon(LauncherIcons.Speaker, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (speaking) "Stop" else "Read aloud", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}

private fun runMeta(result: AssistantRunResult): String {
    val parts = ArrayList<String>()
    if (result.cancelled) parts += "stopped"
    if (result.timedOut) parts += "timed out"
    if (result.truncated) parts += "output truncated"
    result.exitCode?.let { if (it != 0) parts += "exit $it" }
    if (result.durationMs > 0) {
        val seconds = result.durationMs / 1000.0
        parts += if (seconds >= 60) String.format(Locale.US, "%.1fm", seconds / 60) else String.format(Locale.US, "%.1fs", seconds)
    }
    return parts.joinToString(" · ")
}
