// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.daryan.tessera.core.TerminalSettings
import com.daryan.tessera.core.TerminalStyle
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import com.daryan.tessera.container.RunningSession
import com.daryan.tessera.core.WebLinks

/** Full-screen interactive terminal for one session. */
@Composable
fun TerminalScreen(
    session: RunningSession,
    onBack: () -> Unit,
    onStop: () -> Unit,
    setScreenListener: (String, (() -> Unit)?) -> Unit,
) {
    val terminal = session.terminal ?: return
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val density = LocalDensity.current
    val style by TerminalSettings.style.collectAsState()
    val textPx = remember(style.sizeDp, density) { with(density) { style.sizeDp.dp.roundToPx() } }
    val applied = remember { mutableStateOf<TerminalStyle?>(null) }
    val modifiers = remember { Modifiers() }
    var view by remember { mutableStateOf<TerminalView?>(null) }
    var link by remember { mutableStateOf<LinkTarget?>(null) }
    var header by rememberSaveable { mutableStateOf(true) }
    var keys by rememberSaveable { mutableStateOf(true) }

    DisposableEffect(session.session.id, view) {
        val v = view
        setScreenListener(session.session.id) { v?.onScreenUpdated() }
        onDispose { setScreenListener(session.session.id, null) }
    }

    // An emulator keeps a copy of the colours it started with, so a live one is reset and redrawn.
    LaunchedEffect(style.theme, view) {
        terminal.emulator?.mColors?.reset()
        view?.onScreenUpdated()
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color(style.theme.background))
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 2.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Color.White)
            }
            if (header) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .padding(end = 6.dp)
                                .size(7.dp)
                                .background(
                                    if (session.running) Color(0xFF66D97C) else Color.White.copy(alpha = 0.3f),
                                    CircleShape,
                                ),
                        )
                        Text(
                            session.app.name,
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                        )
                    }
                    Text(
                        session.title ?: if (session.running) session.backend else session.statusLabel,
                        color = Color.White.copy(alpha = 0.55f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
                if (session.running) {
                    // Two separate acts: put the terminal away, or end the session and its process.
                    IconButton(onClick = onBack) {
                        Icon(LauncherIcons.Minimize, "Minimize", tint = Color.White.copy(alpha = 0.8f))
                    }
                    IconButton(onClick = onStop) { Icon(Icons.Rounded.Close, "End session", tint = Color.White.copy(alpha = 0.8f)) }
                }
            } else {
                Text(
                    session.app.name,
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
            }
            IconButton(onClick = { header = !header }) {
                Icon(
                    if (header) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    if (header) "Hide header" else "Show header",
                    tint = Color.White.copy(alpha = 0.7f),
                )
            }
        }

        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { ctx ->
                val term = TerminalView(ctx, null).apply {
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setTextSize(textPx)
                    TerminalSettings.typeface(ctx)?.let { setTypeface(it) }
                    // Focus normally stays on the frame, which owns the IME (see TerminalKeyboardProxy),
                    // but the view must be focusable or long-press selection fails: startTextSelectionMode()
                    // bails out when requestFocus() returns false. It only takes focus while selecting.
                    isFocusable = true
                    isFocusableInTouchMode = true
                    attachSession(terminal)
                }
                // The soft keyboard is served by the frame, whose input connection is the
                // terminal's but labelled as text (not a password field) so voice typing works.
                val keyboard = TerminalKeyboardProxy(ctx) { term }
                term.setTerminalViewClient(ViewClient(term, modifiers, { keyboard }, { scale ->
                    TerminalSettings.setSize(context, TerminalSettings.style.value.sizeDp * scale)
                }, onLink = { url, x, y -> link = LinkTarget(url, x, y) }))
                applied.value = style
                view = term
                keyboard.apply {
                    addView(term, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                    post {
                        requestFocus()
                        ctx.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
                    }
                }
            },
            update = { frame ->
                val v = frame.getChildAt(0) as TerminalView
                if (v.currentSession !== terminal) v.attachSession(terminal)
                if (applied.value != style) {
                    v.setTextSize(textPx)
                    TerminalSettings.typeface(context)?.let { v.setTypeface(it) }
                    applied.value = style
                }
            },
        )

        ExtraKeys(
            modifiers,
            expanded = keys,
            onToggle = { keys = !keys },
            onKey = { code -> view?.let { sendKey(it, code) } },
            onText = { text -> view?.let { sendText(it, text) } },
        )
    }

    link?.let { target ->
        LinkSheet(
            url = target.url,
            onOpen = {
                com.daryan.tessera.core.WebLinks.open(context, target.url)
                link = null
            },
            onCopy = {
                context.getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Link", target.url))
                link = null
            },
            onShare = {
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, target.url)
                context.startActivity(Intent.createChooser(send, "Share link"))
                link = null
            },
            onSelect = {
                view?.let { v ->
                    val at = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, target.x, target.y, 0)
                    v.startTextSelectionMode(at)
                    at.recycle()
                }
                link = null
            },
            onDismiss = { link = null },
        )
    }
}

/** Sticky Ctrl/Alt from the extra-keys row; consumed by the next key typed. */
private class Modifiers {
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)
}

private fun sendKey(view: TerminalView, keyCode: Int) {
    view.onKeyDown(keyCode, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
    view.onKeyUp(keyCode, KeyEvent(KeyEvent.ACTION_UP, keyCode))
}

/** Types a character or a control byte straight into the session (^C, |, ~). */
private fun sendText(view: TerminalView, text: String) {
    val session = view.currentSession ?: return
    val bytes = text.toByteArray(Charsets.UTF_8)
    session.write(bytes, 0, bytes.size)
}

private val Keys = listOf(
    "ESC" to KeyEvent.KEYCODE_ESCAPE, "TAB" to KeyEvent.KEYCODE_TAB,
    "←" to KeyEvent.KEYCODE_DPAD_LEFT, "↓" to KeyEvent.KEYCODE_DPAD_DOWN,
    "↑" to KeyEvent.KEYCODE_DPAD_UP, "→" to KeyEvent.KEYCODE_DPAD_RIGHT,
    "HOME" to KeyEvent.KEYCODE_MOVE_HOME, "END" to KeyEvent.KEYCODE_MOVE_END,
    "PGUP" to KeyEvent.KEYCODE_PAGE_UP, "PGDN" to KeyEvent.KEYCODE_PAGE_DOWN,
)

/** Everything an agent's TUI needs that a phone keyboard can't reach, plus the shell's own. */
private val Text = listOf(
    "^C" to "\u0003", "^D" to "\u0004", "^Z" to "\u001a", "^L" to "\u000c",
    "/" to "/", "|" to "|", "-" to "-", "~" to "~", "*" to "*", "\"" to "\"", "'" to "'", ":" to ":",
)

@Composable
private fun ExtraKeys(
    modifiers: Modifiers,
    expanded: Boolean,
    onToggle: () -> Unit,
    onKey: (Int) -> Unit,
    onText: (String) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Key(if (expanded) "⌄" else "⌃", toggled = !expanded) { onToggle() }
        Key("CTRL", toggled = modifiers.ctrl) { modifiers.ctrl = !modifiers.ctrl }
        Key("ALT", toggled = modifiers.alt) { modifiers.alt = !modifiers.alt }
        if (expanded) {
            Keys.forEach { (label, code) -> Key(label) { onKey(code) } }
            Text.forEach { (label, text) -> Key(label) { onText(text) } }
        } else {
            // The handful a phone keyboard can't reach; everything else is one tap away.
            listOf("ESC" to KeyEvent.KEYCODE_ESCAPE, "TAB" to KeyEvent.KEYCODE_TAB).forEach { (label, code) -> Key(label) { onKey(code) } }
            listOf("^C" to "\u0003", "^D" to "\u0004", "|" to "|", "~" to "~").forEach { (label, text) -> Key(label) { onText(text) } }
        }
    }
}

@Composable
private fun Key(label: String, toggled: Boolean = false, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val bg by animateColorAsState(
        if (toggled) c.primary else Color.White.copy(alpha = 0.08f),
        MaterialTheme.motionScheme.fastEffectsSpec(), label = "key",
    )
    Surface(onClick = onClick, shape = CircleShape, color = bg, contentColor = if (toggled) c.onPrimary else Color.White) {
        Text(
            label,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.widthIn(min = 44.dp).height(36.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** A URL under a tap or long press, with the point that found it. */
private data class LinkTarget(val url: String, val x: Float, val y: Float)

/** A URL starting at a scheme, or www.; trailing punctuation belongs to the sentence, not it. */
private val LINK = Regex("""(?i)\b(?:https?://|ftp://|file://|mailto:|www\.)[^\s<>"'`]+""")

private fun urlIn(word: String): String? = LINK.find(word)?.value
    ?.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}', '\'', '"')
    ?.takeIf { it.isNotEmpty() }

/** Linux terminals' link menu: open it, copy or share the address, or select the text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinkSheet(
    url: String,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onSelect: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
            Text("Link", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            SelectionContainer {
                Text(
                    url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(12.dp))
            SheetAction("Open in browser", LauncherIcons.Globe, onOpen)
            SheetAction("Copy link", LauncherIcons.Copy, onCopy)
            SheetAction("Share link", Icons.Rounded.Share, onShare)
            SheetAction("Select text", LauncherIcons.SelectAll, onSelect)
        }
    }
}

@Composable
private fun SheetAction(label: String, icon: ImageVector, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(vertical = 12.dp),
        ) {
            Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Text(label, style = MaterialTheme.typography.bodyLarge)
        }
    }
}

/** Minimal TerminalViewClient: keyboard on tap, pinch to zoom, sticky modifiers, links. */
private class ViewClient(
    private val view: TerminalView,
    private val modifiers: Modifiers,
    private val keyboard: () -> TerminalKeyboardProxy?,
    private val onZoom: (Float) -> Unit,
    private val onLink: (url: String, x: Float, y: Float) -> Unit,
) : TerminalViewClient {
    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            onZoom(scale)
            return 1f
        }
        return scale
    }

    override fun onSingleTapUp(e: MotionEvent?) {
        // With mouse tracking a tap belongs to the TUI; a long press still offers the link.
        if (e != null && view.mEmulator?.isMouseTrackingActive == false) {
            linkAt(e)?.let { url ->
                onLink(url, e.x, e.y)
                return
            }
        }
        val target = keyboard() ?: view
        target.requestFocus()
        view.context.getSystemService(InputMethodManager::class.java).showSoftInput(target, 0)
    }

    /** The URL on the cell under [e], including a wrapped line. */
    private fun linkAt(e: MotionEvent): String? {
        val emulator = view.mEmulator ?: return null
        val point = view.getColumnAndRow(e, true)
        val word = runCatching { emulator.screen.getWordAtLocation(point[0], point[1]) }.getOrNull()
        return word?.let(::urlIn)
    }

    override fun shouldBackButtonBeMappedToEscape() = false
    override fun shouldEnforceCharBasedInput() = true
    override fun shouldUseCtrlSpaceWorkaround() = false
    override fun isTerminalViewSelected() = true
    override fun copyModeChanged(copyMode: Boolean) {
        // Selection needs focus on the terminal; hand it back to the frame so the IME
        // keeps using the proxy connection (voice typing) once selection ends.
        if (!copyMode) keyboard()?.requestFocus()
    }
    override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?) = false
    override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
    override fun onLongPress(event: MotionEvent?): Boolean {
        val e = event ?: return false
        val url = linkAt(e) ?: return false
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onLink(url, e.x, e.y)
        return true
    }

    // Read once per key, then released, like Termux's extra keys.
    override fun readControlKey() = modifiers.ctrl.also { if (it) modifiers.ctrl = false }
    override fun readAltKey() = modifiers.alt.also { if (it) modifiers.alt = false }
    override fun readShiftKey() = false
    override fun readFnKey() = false

    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?) = false
    override fun onEmulatorSet() {}

    override fun logError(tag: String?, message: String?) {}
    override fun logWarn(tag: String?, message: String?) {}
    override fun logInfo(tag: String?, message: String?) {}
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
    override fun logStackTrace(tag: String?, e: Exception?) {}
}
