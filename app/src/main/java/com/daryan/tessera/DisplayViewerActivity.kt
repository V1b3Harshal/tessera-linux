// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.daryan.tessera.ui.theme.LauncherTheme
import org.json.JSONObject
import org.json.JSONTokener

/**
 * A Linux display in its own window: the visual side of what an agent is doing, or a screen the
 * user asked to see. It is a plain web surface on purpose, so it is not tied to one viewer: the
 * default is noVNC on loopback, and any page a display server offers works.
 *
 * It behaves like a terminal window: closing it only closes the window. The display server and
 * whatever runs on it keep going, and Open in Sessions brings the screen back.
 *
 * Touch is the pointer (tap clicks, drag moves, two fingers scroll), the terminal's own keyboard
 * is one button away, and the bar under the title adds the keys a phone keyboard lacks: Esc,
 * Tab, modifiers and the arrow keys.
 */
class DisplayViewerActivity : ComponentActivity() {

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val url = intent.getStringExtra(EXTRA_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_URL
        val title = intent.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: "Display"

        setContent {
            LauncherTheme {
                var web by remember { mutableStateOf<WebView?>(null) }
                var ctrl by remember { mutableStateOf(false) }
                var alt by remember { mutableStateOf(false) }
                var shift by remember { mutableStateOf(false) }
                // The clipboard dialog's text; null while it's closed.
                var clipboard by remember { mutableStateOf<String?>(null) }
                // Back returns to Tessera; the display server stays up for the next Open.
                BackHandler { finish() }
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back")
                                }
                                Text(
                                    title,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { showKeyboard(web) }) { Text("Keys") }
                                TextButton(onClick = { readRemoteClipboard(web) { text -> clipboard = text } }) {
                                    Text("Clip")
                                }
                                IconButton(onClick = { web?.reload() }) {
                                    Icon(Icons.Rounded.Refresh, "Reload")
                                }
                                IconButton(onClick = { finish() }) {
                                    Icon(Icons.Rounded.Close, "Close")
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Key("Esc", ctrl, alt, shift, web, "Escape", "Escape", 27)
                                Key("Tab", ctrl, alt, shift, web, "Tab", "Tab", 9)
                                ModifierKey("Ctrl", ctrl) { ctrl = !ctrl }
                                ModifierKey("Alt", alt) { alt = !alt }
                                ModifierKey("Shift", shift) { shift = !shift }
                                Key("←", ctrl, alt, shift, web, "ArrowLeft", "ArrowLeft", 37)
                                Key("↑", ctrl, alt, shift, web, "ArrowUp", "ArrowUp", 38)
                                Key("↓", ctrl, alt, shift, web, "ArrowDown", "ArrowDown", 40)
                                Key("→", ctrl, alt, shift, web, "ArrowRight", "ArrowRight", 39)
                            }
                        }
                    }
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.mediaPlaybackRequiresUserGesture = false
                                settings.useWideViewPort = true
                                settings.loadWithOverviewMode = true
                                webViewClient = object : WebViewClient() {
                                    override fun onPageFinished(view: WebView, url: String) {
                                        // Our toolbar replaces noVNC's floating control-panel handle.
                                        view.evaluateJavascript(HIDE_CONTROLS, null)
                                    }
                                }
                                webChromeClient = WebChromeClient()
                                loadUrl(url)
                                web = this
                            }
                        },
                    )
                }
                clipboard?.let { remote ->
                    var text by remember(remote) { mutableStateOf(remote) }
                    AlertDialog(
                        onDismissRequest = { clipboard = null },
                        title = { Text("Clipboard") },
                        text = {
                            Column {
                                Text(
                                    "Text copied on the Linux screen lands here; what you type or " +
                                        "paste here goes to the screen.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedTextField(
                                    value = text,
                                    onValueChange = { text = it },
                                    label = { Text("Text") },
                                    minLines = 3,
                                    maxLines = 8,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                TextButton(onClick = { text = phoneClipboard() }) {
                                    Text("Paste from phone")
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                sendToRemote(web, text)
                                clipboard = null
                            }) { Text("Send") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                copyToPhone(text)
                                clipboard = null
                            }) { Text("Copy") }
                        },
                    )
                }
            }
        }
    }

    /** The phone's clipboard as text, for the clipboard dialog's "Paste from phone". */
    private fun phoneClipboard(): String = runCatching {
        getSystemService(ClipboardManager::class.java)
            ?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
    }.getOrNull().orEmpty()

    private fun copyToPhone(text: String) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Tessera display", text))
    }

    /** What the remote screen last copied; noVNC keeps it in its hidden clipboard field. */
    private fun readRemoteClipboard(web: WebView?, done: (String) -> Unit) {
        if (web == null) return done("")
        web.evaluateJavascript(
            "(function(){var e=document.getElementById('noVNC_clipboard_text');" +
                "return e?e.value:'';})()",
        ) { raw ->
            done(runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull().orEmpty())
        }
    }

    /** Sets noVNC's clipboard field and fires its change handler, which sends it to the screen. */
    private fun sendToRemote(web: WebView?, text: String) {
        if (web == null) return
        web.evaluateJavascript(
            "(function(){var e=document.getElementById('noVNC_clipboard_text');" +
                "if(!e)return false;e.value=${JSONObject.quote(text)};" +
                "e.dispatchEvent(new Event('change',{bubbles:true}));return true;})()",
            null,
        )
    }

    /** One key of the bar: sends it to the remote screen, with the modifiers that are armed. */
    @Composable
    private fun Key(
        label: String,
        ctrl: Boolean,
        alt: Boolean,
        shift: Boolean,
        web: WebView?,
        key: String,
        code: String,
        keyCode: Int,
    ) {
        TextButton(onClick = { sendKey(web, key, code, keyCode, ctrl, alt, shift) }) { Text(label) }
    }

    @Composable
    private fun ModifierKey(label: String, on: Boolean, flip: () -> Unit) {
        TextButton(
            onClick = flip,
            colors = androidx.compose.material3.ButtonDefaults.textButtonColors(
                containerColor = if (on) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                contentColor = if (on) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.primary,
            ),
        ) { Text(label) }
    }

    /** Focuses noVNC's hidden keyboard field (or the page) and raises Android's keyboard. */
    private fun showKeyboard(web: WebView?) {
        if (web == null) return
        web.requestFocus()
        web.evaluateJavascript(
            "(function(){var e=document.getElementById('noVNC_keyboardinput');" +
                "if(e){e.focus();return 'keyboard';}" +
                "var c=document.querySelector('canvas');if(c){c.focus();return 'canvas';}return 'none';})()",
            null,
        )
        val imm = getSystemService(InputMethodManager::class.java)
        web.postDelayed({ imm.showSoftInput(web, InputMethodManager.SHOW_IMPLICIT) }, 150)
    }

    /**
     * Sends one key through noVNC's keyboard field, with armed modifiers pressed around it: the
     * remote X server applies a modifier only while its keysym is held, so it is sent down first.
     */
    private fun sendKey(
        web: WebView?,
        key: String,
        code: String,
        keyCode: Int,
        ctrl: Boolean,
        alt: Boolean,
        shift: Boolean,
    ) {
        if (web == null) return
        val js = buildString {
            append("(function(){")
            append("var t=document.getElementById('noVNC_keyboardinput');")
            append("if(!t)return false;t.focus();")
            append("function k(ev,c,kc){var e=new KeyboardEvent(ev,{key:c,code:c,bubbles:true,cancelable:true});")
            append("Object.defineProperty(e,'keyCode',{get:function(){return kc}});")
            append("Object.defineProperty(e,'which',{get:function(){return kc}});")
            append("t.dispatchEvent(e);}")
            if (ctrl) append("k('keydown','ControlLeft',17);")
            if (alt) append("k('keydown','AltLeft',18);")
            if (shift) append("k('keydown','ShiftLeft',16);")
            append("k('keydown','$code',$keyCode);k('keyup','$code',$keyCode);")
            if (shift) append("k('keyup','ShiftLeft',16);")
            if (alt) append("k('keyup','AltLeft',18);")
            if (ctrl) append("k('keyup','ControlLeft',17);")
            append("return true;})()")
        }
        web.evaluateJavascript(js, null)
    }

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_TITLE = "title"

        /** noVNC's page, proxied to the loopback VNC server the Linux side starts. */
        const val DEFAULT_URL =
            "http://127.0.0.1:6080/vnc.html?autoconnect=1&resize=scale&reconnect=1&show_dot=true"

        /** Hides noVNC's own floating tab; the toolbar above covers its useful parts. */
        private const val HIDE_CONTROLS =
            "(function(){if(document.getElementById('tessera-css'))return;" +
                "var s=document.createElement('style');s.id='tessera-css';" +
                "s.textContent='#noVNC_control_bar_handle,#noVNC_control_bar_hint{display:none!important}';" +
                "document.head.appendChild(s);})()"

        /**
         * Opens the viewer in Tessera's own task when a screen sends it, so Back lands in the
         * app. From an Activity it stays in that task, which is what makes it behave like a
         * terminal window rather than a separate app.
         */
        fun open(context: Context, url: String? = null, title: String? = null) {
            val intent = Intent(context, DisplayViewerActivity::class.java)
                .putExtra(EXTRA_URL, url ?: DEFAULT_URL)
                .putExtra(EXTRA_TITLE, title)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
