@file:OptIn(ExperimentalMaterial3Api::class)

// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin

/** One line of the conversation; answers are rewritten in place while they stream. */
internal data class AssistantMessage(
    val id: Long,
    val fromUser: Boolean,
    val agentName: String = "",
    val text: String = "",
    val streaming: Boolean = false,
    val failed: Boolean = false,
    val meta: String = "",
    val at: Long = System.currentTimeMillis(),
    val startedAt: Long = SystemClock.elapsedRealtime(),
)

private val speechLink = Regex("\\[([^]]+)]\\([^)]+\\)")

/** Strips Markdown syntax so spoken replies do not read symbols aloud. */
internal fun speechText(markdown: String): String {
    val blocks = MarkdownParser.parse(markdown)
    val parts = ArrayList<String>()
    for (block in blocks) {
        when (block) {
            is MarkdownBlock.Heading -> parts += block.text
            is MarkdownBlock.Paragraph -> parts += block.text
            is MarkdownBlock.Bullets -> block.items.forEach { parts += it }
            is MarkdownBlock.Numbered -> block.items.forEach { (_, item) -> parts += item }
            is MarkdownBlock.Quote -> parts += block.text
            is MarkdownBlock.Code -> parts += block.code
            is MarkdownBlock.Table -> {
                parts += block.header.joinToString(", ")
                block.rows.forEach { row -> parts += row.joinToString(", ") }
            }
            MarkdownBlock.Rule -> Unit
        }
    }
    return parts.joinToString("\n")
        .let { speechLink.replace(it, "$1") }
        .replace("**", "")
        .replace("__", "")
        .replace("~~", "")
        .replace("`", "")
        .replace("*", "")
        .replace("_", " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

private fun splitForSpeech(text: String, limit: Int = 3200): List<String> {
    val clean = text.trim()
    if (clean.isEmpty()) return emptyList()
    if (clean.length <= limit) return listOf(clean)
    val chunks = ArrayList<String>()
    var rest = clean
    while (rest.length > limit) {
        val window = rest.substring(0, limit)
        var cut = maxOf(
            window.lastIndexOf('\n'),
            window.lastIndexOf(". "),
            window.lastIndexOf("! "),
            window.lastIndexOf("? "),
        )
        if (cut < limit / 3) cut = window.lastIndexOf(' ')
        if (cut < limit / 2) cut = limit
        else if (cut < window.length - 1 && (window[cut] == '.' || window[cut] == '!' || window[cut] == '?')) cut += 1
        val piece = rest.substring(0, cut).trim()
        if (piece.isNotEmpty()) chunks += piece
        rest = rest.substring(cut).trimStart()
    }
    if (rest.isNotEmpty()) chunks += rest
    return chunks
}

/**
 * The phone-side assistant: picks the agent the shared store routes [trigger] to, takes typed
 * or spoken prompts, renders streamed answers as Markdown, and runs a full-screen live voice
 * loop. Profiles, routing, voice and history edits live behind the gear; the harness edits the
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
    val focusManager = LocalFocusManager.current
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
    var speechEpoch by remember { mutableStateOf(0) }
    var partialText by remember { mutableStateOf("") }
    var micLevel by remember { mutableStateOf(0f) }
    var errorBanner by remember { mutableStateOf<String?>(null) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var agentMenu by remember { mutableStateOf(false) }
    var liveMode by remember { mutableStateOf(false) }
    var autoStarted by rememberSaveable { mutableStateOf(false) }
    var listenRequest by remember { mutableStateOf(0) }
    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }
    val snackbarHostState = remember { SnackbarHostState() }

    val livePhase = when {
        listening -> LivePhase.Listening
        running -> LivePhase.Thinking
        speakingId != null -> LivePhase.Speaking
        else -> LivePhase.Idle
    }
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            info.totalItemsCount == 0 ||
                info.visibleItemsInfo.lastOrNull()?.index == info.totalItemsCount - 1
        }
    }

    // beginListening is declared after launchRun; the lambda lets launchRun start the next
    // live turn without a forward reference between the two local functions.
    var startListening: (() -> Unit)? = null

    fun notify(text: String) {
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text, duration = SnackbarDuration.Short)
        }
    }

    fun copyText(text: String, label: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        runCatching {
            clipboard?.setPrimaryClip(ClipData.newPlainText("Tessera assistant", text))
        }
        notify(label)
    }

    fun stopSpeaking() {
        if (speakingId == null) return
        speechEpoch++
        speakingId = null
        scope.launch { runCatching { runtime.stopVoice() } }
    }

    fun startSpeaking(messageId: Long, text: String, after: (() -> Unit)? = null) {
        val spoken = speechText(text)
        if (spoken.isBlank()) {
            after?.invoke()
            return
        }
        val epoch = speechEpoch + 1
        speechEpoch = epoch
        speakingId = messageId
        val chunks = splitForSpeech(spoken)
        scope.launch {
            var completed = true
            try {
                for (chunk in chunks) {
                    if (epoch != speechEpoch) {
                        completed = false
                        break
                    }
                    val outcome = runtime.speak(chunk, wait = true, timeoutSec = 180)
                    if (epoch != speechEpoch) {
                        completed = false
                        break
                    }
                    if (outcome.optBoolean("interrupted", false) || outcome.optBoolean("timedOut", false)) {
                        completed = false
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                completed = false
                withContext(Dispatchers.Main) {
                    if (epoch == speechEpoch) {
                        speakingId = null
                        errorBanner = e.message?.trim()?.ifBlank { null } ?: "Text-to-speech failed"
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (epoch == speechEpoch) {
                        speakingId = null
                        if (completed) after?.invoke()
                    }
                }
            }
        }
    }

    fun launchRun(agent: AssistantAgent, prompt: String, fromVoice: Boolean, addUser: Boolean) {
        if (running) return
        val mode = if (fromVoice && "voice" in agent.modes) "voice" else "text"
        val now = System.currentTimeMillis()
        if (addUser) {
            messages += AssistantMessage(id = nextId++, fromUser = true, text = prompt, at = now)
        }
        val answerId = nextId++
        messages += AssistantMessage(
            id = answerId,
            fromUser = false,
            agentName = agent.name,
            streaming = true,
            at = now,
            startedAt = SystemClock.elapsedRealtime(),
        )
        input = ""
        errorBanner = null
        running = true
        val runId = UUID.randomUUID().toString()
        currentRunId = runId
        val voice = settings.voice
        val live = settings.live
        val main = Handler(Looper.getMainLooper())
        val builder = StringBuilder()
        var lastPublish = 0L

        scope.launch {
            val result = try {
                runtime.run(agent.id, prompt, mode, trigger, runId) { chunk ->
                    val shouldPublish = synchronized(builder) {
                        builder.append(chunk.text)
                        val nowMs = SystemClock.elapsedRealtime()
                        if (nowMs - lastPublish >= 48L) {
                            lastPublish = nowMs
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldPublish) {
                        val snapshot = synchronized(builder) { builder.toString() }
                        main.post {
                            val index = messages.indexOfFirst { it.id == answerId }
                            if (index >= 0 && messages[index].streaming) {
                                messages[index] = messages[index].copy(text = snapshot)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = e.message?.trim().orEmpty().ifBlank { "The assistant could not run" }
                val index = messages.indexOfFirst { it.id == answerId }
                if (index >= 0) {
                    messages[index] = messages[index].copy(
                        text = reason,
                        streaming = false,
                        failed = true,
                        meta = formatElapsed(SystemClock.elapsedRealtime() - messages[index].startedAt),
                    )
                }
                running = false
                currentRunId = null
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
            val ok = result.ok && output.isNotBlank()
            val failed = !result.ok && !cancelled && output.isBlank()
            val index = messages.indexOfFirst { it.id == answerId }
            if (index >= 0) {
                messages[index] = messages[index].copy(
                    text = shown,
                    streaming = false,
                    failed = failed,
                    meta = runMeta(result),
                )
            }
            running = false
            currentRunId = null
            if (ok) {
                val shouldSpeak = liveMode || (fromVoice && voice.autoSpeak)
                if (shouldSpeak) {
                    startSpeaking(answerId, shown) {
                        if (liveMode) {
                            scope.launch {
                                delay(180)
                                if (liveMode && !running && !listening) startListening?.invoke()
                            }
                        } else if (fromVoice && live.enabled && live.continuous && !cancelled) {
                            listenRequest++
                        }
                    }
                } else if (liveMode && fromVoice) {
                    startListening?.invoke()
                }
            } else if (liveMode && fromVoice && cancelled) {
                startListening?.invoke()
            }
        }
    }

    fun beginListening() {
        if (listening || running) return
        val agent = active
        if (agent == null) {
            errorBanner = if (enabled.isEmpty()) "No assistants yet" else "Pick an assistant first"
            if (enabled.size > 1) pickerOpen = true
            return
        }
        errorBanner = null
        partialText = ""
        micLevel = 0f
        listening = true
        val wasSpeaking = speakingId != null
        if (wasSpeaking) {
            speechEpoch++
            speakingId = null
        }
        val timeout = if (liveMode) 20 else 15
        scope.launch {
            if (wasSpeaking) runCatching { runtime.stopVoice() }
            val outcome = try {
                runtime.listen(
                    timeoutSec = timeout,
                    onPartial = { text -> if (listening) partialText = text },
                    onRms = { rms -> if (listening) micLevel = (rms / 10f).coerceIn(0f, 1f) },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    listening = false
                    micLevel = 0f
                    errorBanner = e.message?.trim()?.ifBlank { null } ?: "Speech recognition failed"
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                listening = false
                micLevel = 0f
                val heard = outcome.optBoolean("heard", false)
                val text = outcome.optString("text").trim()
                if (heard && text.isNotEmpty()) {
                    partialText = ""
                    if (!running) launchRun(agent, text, fromVoice = true, addUser = true) else input = text
                } else {
                    val partial = outcome.optString("partial").trim()
                    val reason = outcome.optString("reason")
                    partialText = ""
                    when {
                        outcome.optBoolean("stopped", false) -> Unit
                        partial.isNotEmpty() -> input = partial
                        liveMode -> Unit
                        reason == "no_match" -> errorBanner = "Didn't catch that"
                        outcome.optBoolean("timedOut", false) -> errorBanner = "No speech heard"
                        reason.isNotBlank() -> errorBanner = "Speech recognition: ${reason.replace('_', ' ')}"
                    }
                }
            }
        }
    }
    startListening = { beginListening() }

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startListening?.invoke() else errorBanner = "Microphone permission is needed for voice input"
    }

    fun sendPrompt(raw: String, fromVoice: Boolean = false) {
        val prompt = raw.trim()
        if (prompt.isEmpty() || running) return
        val agent = active
        if (agent == null) {
            errorBanner = if (enabled.isEmpty()) "No assistants yet" else "Pick an assistant first"
            pickerOpen = enabled.size > 1
            return
        }
        launchRun(agent, prompt, fromVoice = fromVoice, addUser = true)
    }

    fun cancelRun() {
        val id = currentRunId ?: return
        scope.launch { runCatching { runtime.cancel(id) } }
    }

    fun retryMessage(message: AssistantMessage) {
        if (running || message.fromUser || message.id != messages.lastOrNull()?.id) return
        val index = messages.indexOfFirst { it.id == message.id }
        if (index <= 0) return
        val user = messages[index - 1]
        if (!user.fromUser) return
        val agent = active ?: return
        messages.removeAt(index)
        launchRun(agent, user.text, fromVoice = false, addUser = false)
    }

    fun speakMessage(message: AssistantMessage) {
        if (message.text.isBlank()) return
        if (speakingId == message.id) {
            stopSpeaking()
        } else {
            startSpeaking(message.id, message.text)
        }
    }

    fun newChat() {
        if (running) cancelRun()
        if (speakingId != null || listening) {
            speechEpoch++
            speakingId = null
            listening = false
            partialText = ""
            micLevel = 0f
            scope.launch { runCatching { runtime.stopVoice() } }
        }
        messages.clear()
        errorBanner = null
        input = ""
    }

    fun enterLive() {
        val agent = active
        if (agent == null) {
            errorBanner = if (enabled.isEmpty()) "No assistants yet" else "Pick an assistant first"
            if (enabled.size > 1) pickerOpen = true
            return
        }
        errorBanner = null
        focusManager.clearFocus()
        liveMode = true
        if (!settings.live.enabled) {
            scope.launch { runCatching { runtime.setLive(JSONObject().put("enabled", true)) } }
        }
        if (listening || running || speakingId != null) return
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            scope.launch {
                delay(250)
                if (liveMode && !listening && !running) beginListening()
            }
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun exitLive(toText: Boolean = false) {
        val hadVoice = listening || speakingId != null
        liveMode = false
        partialText = ""
        micLevel = 0f
        if (hadVoice) {
            speechEpoch++
            speakingId = null
            listening = false
            scope.launch { runCatching { runtime.stopVoice() } }
        }
        if (toText) {
            scope.launch {
                delay(160)
                if (!liveMode) runCatching { focusRequester.requestFocus() }
            }
        }
    }

    fun livePrimaryAction() {
        when {
            listening -> {
                listening = false
                partialText = ""
                micLevel = 0f
                scope.launch { runCatching { runtime.stopVoice() } }
            }
            running -> cancelRun()
            speakingId != null -> {
                speechEpoch++
                speakingId = null
                listening = false
                partialText = ""
                micLevel = 0f
                scope.launch {
                    runCatching { runtime.stopVoice() }
                    withContext(Dispatchers.Main) {
                        if (liveMode) beginListening()
                    }
                }
            }
            else -> {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (granted) beginListening() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    suspend fun scrollToLatest(animate: Boolean) {
        val lastIndex = messages.lastIndex
        if (lastIndex < 0) return
        var item = listState.layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIndex }
        if (item == null) {
            listState.animateScrollToItem(lastIndex)
            withFrameNanos { }
            item = listState.layoutInfo.visibleItemsInfo.lastOrNull { it.index == lastIndex }
        }
        item?.let { visible ->
            val delta = visible.offset + visible.size - listState.layoutInfo.viewportEndOffset
            if (delta > 0) {
                if (animate) listState.animateScrollBy(delta.toFloat())
                else listState.scrollBy(delta.toFloat())
            }
        }
    }

    // First open: honor live.openMode and live.autoListen, staying silent when live.enabled is off.
    LaunchedEffect(Unit) {
        if (!autoStarted && settings.live.enabled) {
            if (settings.live.openMode == "voice" && enabled.isNotEmpty() && !route.needsPicker) {
                autoStarted = true
                delay(300)
                enterLive()
            } else if (settings.live.openMode != "voice" && settings.live.autoListen && enabled.isNotEmpty()) {
                autoStarted = true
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
        val opensLive = settings.live.enabled && settings.live.openMode == "voice"
        if (!opensLive && !route.needsPicker) {
            delay(180)
            if (!liveMode) runCatching { focusRequester.requestFocus() }
        }
    }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            withFrameNanos { }
            scrollToLatest(animate = true)
        }
    }
    LaunchedEffect(messages.lastOrNull()?.id, messages.lastOrNull()?.text?.length, messages.lastOrNull()?.streaming) {
        val last = messages.lastOrNull() ?: return@LaunchedEffect
        if (last.streaming && atBottom) scrollToLatest(animate = false)
        if (!last.streaming && atBottom && messages.size > 1) scrollToLatest(animate = false)
    }
    val statusText = when {
        listening -> "Listening…"
        running -> "Thinking…"
        speakingId != null -> "Speaking…"
        active == null -> "No assistant selected"
        else -> "Ready"
    }
    val busy = listening || running || speakingId != null

    BackHandler(enabled = liveMode) { exitLive() }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                    navigationIcon = {
                        IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close assistant") }
                    },
                    title = {
                        Box {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { agentMenu = true }
                                    .padding(vertical = 2.dp),
                            ) {
                                AssistantAvatar(active?.name ?: "A", 34.dp)
                                Spacer(Modifier.width(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            active?.name ?: if (enabled.isEmpty()) "Assistant" else "Pick assistant",
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false),
                                        )
                                        Icon(
                                            Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text(
                                        statusText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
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
                                            { Icon(Icons.Rounded.Check, contentDescription = "Selected", modifier = Modifier.size(18.dp)) }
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
                        IconButton(
                            onClick = { newChat() },
                            enabled = messages.isNotEmpty() || running || listening || speakingId != null,
                        ) { Icon(Icons.Rounded.Add, "New chat") }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Rounded.Settings, "Assistants and voice")
                        }
                    },
                )
            },
            bottomBar = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        errorBanner?.let { banner ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                ) {
                                    Text(
                                        banner,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(onClick = { errorBanner = null }) {
                                        Icon(Icons.Rounded.Close, "Dismiss", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(26.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                            tonalElevation = 2.dp,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                Modifier.padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 4.dp),
                            ) {
                                if (listening) {
                                    ListeningStrip(
                                        partialText = partialText,
                                        micLevel = micLevel,
                                        onStop = {
                                            listening = false
                                            partialText = ""
                                            micLevel = 0f
                                            scope.launch { runCatching { runtime.stopVoice() } }
                                        },
                                    )
                                }
                                BasicTextField(
                                    value = input,
                                    onValueChange = { if (it.length <= 100_000) input = it },
                                    enabled = enabled.isNotEmpty(),
                                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    maxLines = 6,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(focusRequester)
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    keyboardOptions = KeyboardOptions(
                                        capitalization = KeyboardCapitalization.Sentences,
                                        imeAction = ImeAction.Send,
                                    ),
                                    keyboardActions = KeyboardActions(
                                        onSend = {
                                            if (input.isNotBlank() && !running && active != null) sendPrompt(input)
                                        },
                                    ),
                                    decorationBox = { innerTextField ->
                                        Box(Modifier.padding(vertical = 2.dp)) {
                                            if (input.isEmpty()) {
                                                Text(
                                                    text = when {
                                                        enabled.isEmpty() -> "Add an assistant to start"
                                                        running -> "Waiting for ${active?.name ?: "assistant"}…"
                                                        else -> "Message ${active?.name ?: "assistant"}…"
                                                    },
                                                    style = MaterialTheme.typography.bodyLarge,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                            innerTextField()
                                        }
                                    },
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    IconButton(
                                        onClick = {
                                            if (listening) {
                                                listening = false
                                                partialText = ""
                                                micLevel = 0f
                                                scope.launch { runCatching { runtime.stopVoice() } }
                                            } else {
                                                val granted = ContextCompat.checkSelfPermission(
                                                    context,
                                                    Manifest.permission.RECORD_AUDIO,
                                                ) == PackageManager.PERMISSION_GRANTED
                                                if (granted) beginListening()
                                                else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                                            }
                                        },
                                        enabled = enabled.isNotEmpty() && !running,
                                        modifier = Modifier.size(42.dp),
                                    ) {
                                        Icon(
                                            if (listening) LauncherIcons.Stop else LauncherIcons.Mic,
                                            contentDescription = if (listening) "Stop listening" else "Voice input",
                                            tint = if (listening) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(22.dp),
                                        )
                                    }
                                    Spacer(Modifier.width(2.dp))
                                    Surface(
                                        onClick = { enterLive() },
                                        enabled = enabled.isNotEmpty() && !running,
                                        shape = CircleShape,
                                        color = if (liveMode) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerHighest,
                                        contentColor = if (liveMode) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Icon(LauncherIcons.Waveform, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                "Live",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        }
                                    }
                                    Spacer(Modifier.weight(1f))
                                    if (running) {
                                        FilledIconButton(
                                            onClick = { cancelRun() },
                                            colors = IconButtonDefaults.filledIconButtonColors(
                                                containerColor = MaterialTheme.colorScheme.error,
                                                contentColor = MaterialTheme.colorScheme.onError,
                                            ),
                                        ) {
                                            Icon(LauncherIcons.Stop, "Stop generating")
                                        }
                                    } else {
                                        FilledIconButton(
                                            onClick = { sendPrompt(input) },
                                            enabled = input.isNotBlank() && active != null,
                                        ) {
                                            Icon(LauncherIcons.Send, "Send")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
        ) { padding ->
            Box(
                Modifier
                    .padding(padding)
                    .fillMaxSize(),
            ) {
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
                    messages.isEmpty() -> EmptyConversation(
                        agent = active,
                        onSuggestion = { sendPrompt(it) },
                    )
                    else -> LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(messages, key = { it.id }) { message ->
                            if (message.fromUser) {
                                UserMessageRow(message)
                            } else {
                                AssistantMessageRow(
                                    message = message,
                                    speaking = speakingId == message.id,
                                    isLast = message.id == messages.lastOrNull()?.id,
                                    onCopy = { copyText(message.text, "Copied") },
                                    onSpeak = { speakMessage(message) },
                                    onRetry = { retryMessage(message) },
                                    onCopyCode = { code -> copyText(code, "Code copied") },
                                )
                            }
                        }
                    }
                }
                if (!atBottom && messages.isNotEmpty() && !pickerOpen && enabled.isNotEmpty()) {
                    Surface(
                        onClick = { scope.launch { scrollToLatest(animate = true) } },
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        shadowElevation = 3.dp,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 12.dp, bottom = 10.dp),
                    ) {
                        Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.KeyboardArrowDown, "Scroll to latest")
                        }
                    }
                }
            }
        }
        if (liveMode) {
            val lastAssistant = messages.lastOrNull { !it.fromUser }
            AssistantLiveScreen(
                agentName = active?.name ?: "Assistant",
                phase = livePhase,
                partialText = partialText,
                micLevel = micLevel,
                lastUserText = messages.lastOrNull { it.fromUser }?.text.orEmpty(),
                lastAssistantText = lastAssistant?.text.orEmpty(),
                assistantStreaming = lastAssistant?.streaming == true,
                errorBanner = errorBanner,
                onDismissError = { errorBanner = null },
                onPrimaryAction = { livePrimaryAction() },
                onExitToText = { exitLive(toText = true) },
                onEnd = { exitLive() },
            )
        }
    }
}

@Composable
internal fun AssistantAvatar(name: String, size: Dp) {
    val colors = MaterialTheme.colorScheme
    val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(colors.primary, colors.tertiary))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            initial,
            color = colors.onPrimary,
            fontWeight = FontWeight.Bold,
            style = when {
                size >= 64.dp -> MaterialTheme.typography.headlineMedium
                size >= 44.dp -> MaterialTheme.typography.titleLarge
                size >= 30.dp -> MaterialTheme.typography.titleSmall
                else -> MaterialTheme.typography.labelMedium
            },
        )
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
        Spacer(Modifier.size(16.dp))
        Text("No assistants yet", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.size(8.dp))
        Text(
            "Create an agent here, or let a harness in Linux create one with assistant.agent.save. " +
                "Each agent is a command that runs inside the Linux guest.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(20.dp))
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
        Spacer(Modifier.size(4.dp))
        Text(
            "The trigger routes here to more than one agent. Pick one for this conversation.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(12.dp))
        candidates.forEach { agent ->
            OutlinedCard(
                onClick = { onPick(agent) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(14.dp),
                ) {
                    AssistantAvatar(agent.name, 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(agent.name, style = MaterialTheme.typography.titleMedium)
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
                            AssistantCommandLine.quote(agent.command),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (agent.id == activeId) {
                        Icon(Icons.Rounded.Check, "Selected", tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Spacer(Modifier.size(8.dp))
        TextButton(onClick = onOpenSettings, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Manage assistants")
        }
    }
}

@Composable
private fun EmptyConversation(agent: AssistantAgent?, onSuggestion: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    ) {
        AssistantAvatar(agent?.name ?: "A", 76.dp)
        Spacer(Modifier.size(16.dp))
        Text(
            agent?.name ?: "Assistant",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(6.dp))
        Text(
            agent?.description?.takeIf { it.isNotBlank() }
                ?: "Type below, or tap the microphone to speak. The agent runs in your Linux guest.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        Spacer(Modifier.size(22.dp))
        val suggestions = listOf("What can you do?", "Check the Linux guest", "Help me write a script")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            suggestions.forEach { prompt ->
                Surface(
                    onClick = { onSuggestion(prompt) },
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surfaceContainerLow,
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Icon(
                            LauncherIcons.Spark,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                            tint = colors.primary,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(prompt, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                    }
                }
            }
        }
    }
}

@Composable
private fun UserMessageRow(message: AssistantMessage) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Surface(
            shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp),
            color = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            SelectionContainer {
                Text(
                    message.text,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun AssistantMessageRow(
    message: AssistantMessage,
    speaking: Boolean,
    isLast: Boolean,
    onCopy: () -> Unit,
    onSpeak: () -> Unit,
    onRetry: () -> Unit,
    onCopyCode: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AssistantAvatar(message.agentName.ifBlank { "Assistant" }, 24.dp)
            Spacer(Modifier.width(6.dp))
            Text(
                message.agentName.ifBlank { "Assistant" },
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = colors.primary,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                formatMessageTime(message.at),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            Spacer(Modifier.weight(1f))
            if (message.streaming) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            }
        }
        Spacer(Modifier.size(6.dp))
        Surface(
            shape = RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp),
            color = if (message.failed) colors.errorContainer else colors.surfaceContainerLow,
            contentColor = if (message.failed) colors.onErrorContainer else colors.onSurface,
            border = BorderStroke(
                1.dp,
                (if (message.failed) colors.error else colors.outlineVariant).copy(alpha = 0.45f),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                when {
                    message.streaming && message.text.isEmpty() -> StreamingStatus(message.startedAt, "Working")
                    message.failed -> {
                        Row(verticalAlignment = Alignment.Top) {
                            Icon(
                                Icons.Rounded.Warning,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = colors.error,
                            )
                            Spacer(Modifier.width(8.dp))
                            SelectionContainer {
                                Text(
                                    message.text,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.onErrorContainer,
                                )
                            }
                        }
                    }
                    message.text.isNotEmpty() -> {
                        AssistantMarkdown(text = message.text, onCopyCode = onCopyCode)
                        if (message.streaming) {
                            Spacer(Modifier.size(8.dp))
                            StreamingStatus(message.startedAt, "Generating")
                        }
                    }
                }
            }
        }
        if (!message.streaming && message.text.isNotBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!message.failed) {
                    CompactAction(LauncherIcons.Copy, "Copy", onCopy)
                    CompactAction(
                        if (speaking) LauncherIcons.Stop else LauncherIcons.Speaker,
                        if (speaking) "Stop" else "Read aloud",
                        onSpeak,
                        active = speaking,
                    )
                }
                if (isLast) {
                    CompactAction(Icons.Rounded.Refresh, "Retry", onRetry)
                }
                Spacer(Modifier.weight(1f))
                if (message.meta.isNotBlank()) {
                    Text(
                        message.meta,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    active: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = if (active) colors.primary else colors.onSurfaceVariant,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (active) colors.primary else colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun StreamingStatus(startedAt: Long, prefix: String) {
    val elapsed by produceState(
        initialValue = SystemClock.elapsedRealtime() - startedAt,
        key1 = startedAt,
    ) {
        while (true) {
            value = SystemClock.elapsedRealtime() - startedAt
            delay(120)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        TypingDots(MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(8.dp))
        Text(
            "$prefix · ${formatElapsed(elapsed)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TypingDots(color: Color, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "typing-dots")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(3) { index ->
            val wave = (sin(phase * 2.0 * PI - index * 0.9) + 1.0) / 2.0
            val alpha = 0.25f + 0.75f * wave.toFloat()
            Box(
                Modifier
                    .size(6.dp)
                    .graphicsLayer { this.alpha = alpha }
                    .background(color, CircleShape),
            )
        }
    }
}

@Composable
private fun ListeningStrip(partialText: String, micLevel: Float, onStop: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 2.dp, bottom = 2.dp),
    ) {
        MiniWaveform(level = micLevel, color = colors.primary)
        Spacer(Modifier.width(8.dp))
        Text(
            partialText.ifBlank { "Listening…" },
            style = MaterialTheme.typography.bodyMedium,
            color = if (partialText.isBlank()) colors.onSurfaceVariant else colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onStop, modifier = Modifier.size(30.dp)) {
            Icon(LauncherIcons.Stop, "Stop listening", modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun MiniWaveform(level: Float, color: Color) {
    val transition = rememberInfiniteTransition(label = "mini-wave")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "phase",
    )
    Canvas(Modifier.size(width = 22.dp, height = 16.dp)) {
        val bars = 4
        val barWidth = size.width / (bars * 2 - 1)
        val amplitude = level.coerceIn(0f, 1f)
        for (i in 0 until bars) {
            val wave = (sin(phase * 2.0 * PI + i * 1.1).toFloat() + 1f) / 2f
            val height = size.height * (0.20f + 0.80f * (0.25f + 0.75f * amplitude) * (0.40f + 0.60f * wave))
            val x = i * barWidth * 2f
            drawRoundRect(
                color = color,
                topLeft = Offset(x, (size.height - height) / 2f),
                size = Size(barWidth, height),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}

private fun formatMessageTime(at: Long): String =
    SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(at))

private fun formatElapsed(ms: Long): String {
    val seconds = ms / 1000.0
    return if (seconds >= 60) String.format(Locale.US, "%.1fm", seconds / 60)
    else String.format(Locale.US, "%.1fs", seconds)
}

private fun runMeta(result: AssistantRunResult): String {
    val parts = ArrayList<String>()
    if (result.cancelled) parts += "stopped"
    if (result.timedOut) parts += "timed out"
    if (result.truncated) parts += "output truncated"
    result.exitCode?.let { if (it != 0) parts += "exit $it" }
    if (result.durationMs > 0) {
        val seconds = result.durationMs / 1000.0
        parts += if (seconds >= 60) String.format(Locale.US, "%.1fm", seconds / 60)
        else String.format(Locale.US, "%.1fs", seconds)
    }
    return parts.joinToString(" · ")
}
