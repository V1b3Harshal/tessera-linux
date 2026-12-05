// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.browser

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.daryan.tessera.LauncherApplication
import com.daryan.tessera.container.DisplayServer
import com.daryan.tessera.ui.LauncherIcons
import com.daryan.tessera.ui.theme.LauncherTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * The one surface for everything Tessera shows in a web view: an app's loopback web UI, or a
 * Linux display through noVNC. Both are the same engine and the same tab strip; only the controls
 * above the page differ (an address bar for the web, keys/clipboard/zoom for a display).
 *
 * Tabs keep their own WebView, so a harness UI stays logged in while another tab shows a
 * different app. Every tab registers a [WebBrowser.Surface] under the id the strip shows, which
 * is what lets `web.*` tools name a tab and drive exactly what the user sees.
 *
 * Displays are pages, not a native VNC client: x11vnc and websockify run inside Linux, and this
 * screen shows noVNC with the extra keys and pinch zoom a phone needs. Closing a tab only drops
 * the WebView; the display server and its programs keep running.
 */
class WebSurfaceActivity : ComponentActivity(), WebBrowser.Host {
    /** One tab: its WebView, its page state, and the registry entry agents use. */
    class TabState(
        val id: String,
        val kind: String,
        val view: WebView,
        title: String,
        url: String,
        val username: String?,
        val password: String?,
    ) {
        val title = mutableStateOf(title)
        val url = mutableStateOf(url)
        val loading = mutableStateOf(false)
        val progress = mutableIntStateOf(0)
        val error = mutableStateOf<String?>(null)
        val canBack = mutableStateOf(false)
        val canForward = mutableStateOf(false)
        val desktop = mutableStateOf(false)
        val zoom = mutableStateOf(1f)
        val editing = mutableStateOf(false)
        val field = mutableStateOf(TextFieldValue(url))
        val chrome = mutableStateOf(true)
        val focus = FocusRequester()
        var triedOtherHost = false
        lateinit var surface: WebBrowser.Surface
    }

    private val tabs = mutableStateListOf<TabState>()
    private var activeId by mutableStateOf<String?>(null)
    private var counter = 0
    private var pendingFile: ValueCallback<Array<Uri>>? = null

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = pendingFile
        pendingFile = null
        callback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
    }

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        WebBrowser.host = this

        val kind = intent.getStringExtra(EXTRA_KIND) ?: KIND_WEB
        val url = intent.getStringExtra(EXTRA_URL) ?: if (kind == KIND_DISPLAY) defaultDisplayUrl() else "about:blank"
        val title = intent.getStringExtra(EXTRA_TITLE) ?: if (kind == KIND_DISPLAY) "Display" else "Web UI"
        val user = intent.getStringExtra(EXTRA_USER)
        val password = intent.getStringExtra(EXTRA_PASSWORD)
        createTab(nextId(), url, kind, title, user, password, edit = url == "about:blank")

        val approvals = (application as LauncherApplication).container.agent.approvals
        setContent {
            LauncherTheme(systemBars = true) {
                Box {
                    SurfaceScreen(this@WebSurfaceActivity, tabs, activeId)
                    com.daryan.tessera.ui.AgentApprovalHost(approvals)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A second open request reaching the one window: add it as a tab instead of losing it.
        val kind = intent.getStringExtra(EXTRA_KIND) ?: KIND_WEB
        val url = intent.getStringExtra(EXTRA_URL) ?: if (kind == KIND_DISPLAY) defaultDisplayUrl() else "about:blank"
        val id = addTab(url, kind, intent.getStringExtra(EXTRA_TITLE), intent.getStringExtra(EXTRA_USER), intent.getStringExtra(EXTRA_PASSWORD))
        setActive(id)
    }

    // ---- Tabs ------------------------------------------------------------------------------

    private fun nextId(): String = "t${++counter}"

    private fun createTab(
        id: String,
        url: String,
        kind: String,
        title: String,
        user: String?,
        password: String?,
        edit: Boolean = false,
    ) {
        if (tabs.any { it.id == id }) return
        val view = WebView(this)
        val tab = TabState(id, kind, view, title, url, user, password)
        configure(tab)
        tabs.add(tab)
        setActive(id)
        if (edit) {
            tab.editing.value = true
            tab.field.value = TextFieldValue("", TextRange(0))
        }
        when (kind) {
            KIND_DISPLAY -> {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                loadWhenSized(view, url)
            }
            else -> view.loadUrl(url)
        }
    }

    fun setActive(id: String) {
        if (tabs.none { it.id == id }) return
        activeId = id
        WebBrowser.activate(id)
    }

    /** Closes a tab, or the window when it was the last one. */
    fun closeTabNow(id: String) {
        val index = tabs.indexOfFirst { it.id == id }
        if (index < 0) return
        val tab = tabs.removeAt(index)
        WebBrowser.detach(tab.surface)
        (tab.view.parent as? ViewGroup)?.removeView(tab.view)
        tab.view.destroy()
        if (activeId == id) {
            val next = tabs.getOrNull(index.coerceAtMost(tabs.lastIndex)) ?: tabs.lastOrNull()
            if (next == null) {
                finish()
                return
            }
            setActive(next.id)
        }
        updateKeepAwake()
    }

    /**
     * Puts the browser away without closing a tab: the window leaves the screen, and every tab
     * keeps running, so Sessions still lists them and the page is where it was.
     */
    fun minimize() {
        moveTaskToBack(true)
    }

    private fun updateKeepAwake() {
        if (tabs.any { it.kind == KIND_DISPLAY }) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---- WebView setup ---------------------------------------------------------------------

    private fun configure(tab: TabState) {
        val view = tab.view
        val display = tab.kind == KIND_DISPLAY
        view.setBackgroundColor(if (display) Color.BLACK else android.graphics.Color.TRANSPARENT)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = !display
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            builtInZoomControls = !display
            displayZoomControls = false
            setSupportZoom(!display)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }
        val surface = WebBrowser.Surface(
            id = tab.id,
            kind = tab.kind,
            view = view,
            openExternal = { target -> openExternally(target) },
            close = { closeTabNow(tab.id) },
            activate = { setActive(tab.id) },
            title = { tab.title.value },
            url = { tab.url.value },
            zoomTo = { scale, by, fit -> zoomTab(tab, scale, by, fit) },
            zoomNow = { zoomNow(tab) },
        )
        tab.surface = surface
        WebBrowser.attach(surface)

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val target = request.url
                if (display || isLocal(target.host)) return false
                openExternally(target.toString())
                return true
            }

            override fun onPageStarted(view: WebView, page: String?, favicon: android.graphics.Bitmap?) {
                tab.loading.value = true
                tab.progress.intValue = 0
                tab.error.value = null
                tab.url.value = page ?: tab.url.value
                WebBrowser.lastUrl = tab.url.value
                refreshNav(tab)
            }

            override fun onPageFinished(view: WebView, page: String) {
                tab.loading.value = false
                tab.progress.intValue = 100
                // An error page also finishes; keep the error visible over it.
                tab.url.value = page.takeUnless { it.startsWith("chrome-error:") } ?: tab.url.value
                WebBrowser.lastUrl = tab.url.value
                surface.pageFinished()
                if (!display) view.title?.takeIf { it.isNotBlank() }?.let { tab.title.value = it }
                refreshNav(tab)
                if (display) {
                    injectDisplay(view)
                    // noVNC builds its UI after the page reports finished; ask again once it has.
                    view.postDelayed({ injectDisplay(view) }, 1_200)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                refreshNav(tab)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, problem: WebResourceError) {
                if (!request.isForMainFrame) {
                    android.util.Log.w("TesseraWeb", "subresource ${request.url}: ${problem.description}")
                    return
                }
                // A server bound to IPv6 only (Python's http.server) refuses 127.0.0.1,
                // and one bound to IPv4 only refuses [::1]: try the other once.
                if (!display && !tab.triedOtherHost &&
                    problem.errorCode in setOf(WebViewClient.ERROR_CONNECT, WebViewClient.ERROR_HOST_LOOKUP)
                ) {
                    tab.triedOtherHost = true
                    flipHost(request.url.toString())?.let { view.loadUrl(it); return }
                }
                tab.loading.value = false
                tab.url.value = request.url.toString()
                WebBrowser.lastUrl = tab.url.value
                tab.error.value = problem.description.toString()
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String,
                realm: String,
            ) {
                if (tab.username != null && tab.password != null) handler.proceed(tab.username, tab.password)
                else handler.cancel()
            }

            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                tab.error.value = "The page's process stopped"
                tab.loading.value = false
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                surface.console(message.messageLevel().name, message.message(), message.lineNumber())
                android.util.Log.d("TesseraWeb", "console ${message.messageLevel()} ${message.message()} @${message.lineNumber()}")
                return true
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                tab.progress.intValue = newProgress
                if (newProgress >= 100) tab.loading.value = false
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (display) return
                title?.takeIf { it.isNotBlank() }?.let { tab.title.value = it }
            }

            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                pendingFile?.onReceiveValue(null)
                pendingFile = callback
                val pick = params.createIntent()
                runCatching { filePicker.launch(pick) }
                    .onFailure { pendingFile = null; callback.onReceiveValue(null) }
                return true
            }
        }
        view.setDownloadListener { link, userAgent, contentDisposition, mimeType, _ ->
            val request = DownloadManager.Request(Uri.parse(link))
                .setMimeType(mimeType)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    URLUtil.guessFileName(link, contentDisposition, mimeType),
                )
            userAgent?.let { request.addRequestHeader("User-Agent", it) }
            CookieManager.getInstance().getCookie(link)?.let { request.addRequestHeader("Cookie", it) }
            runCatching {
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            }.onFailure { openExternally(link) }
        }
    }

    private fun refreshNav(tab: TabState) {
        tab.canBack.value = tab.view.canGoBack()
        tab.canForward.value = tab.view.canGoForward()
        tab.view.url?.takeUnless { it.startsWith("chrome-error:") }?.let {
            tab.url.value = it
            WebBrowser.lastUrl = it
            if (tab.kind == KIND_WEB) BrowserHistory.record(this, it)
        }
    }

    private fun injectDisplay(view: WebView) {
        view.evaluateJavascript(HIDE_CONTROLS, null)
        view.evaluateJavascript(FIT_TO_VIEW, null)
        view.evaluateJavascript(DISPLAY_ZOOM_JS, null)
    }

    // ---- Actions the chrome calls ----------------------------------------------------------

    fun go(tab: TabState, target: String) {
        val next = normalizeUrl(target, tab.url.value) ?: return
        val host = runCatching { Uri.parse(next).host }.getOrNull()
        tab.editing.value = false
        if (!isLocal(host)) {
            openExternally(next)
            tab.field.value = TextFieldValue(tab.url.value)
            return
        }
        tab.error.value = null
        tab.loading.value = true
        tab.view.loadUrl(next)
        tab.field.value = TextFieldValue(next)
    }

    fun newTab() {
        createTab(nextId(), "about:blank", KIND_WEB, "New tab", null, null, edit = true)
    }

    fun setDesktop(tab: TabState, value: Boolean) {
        tab.desktop.value = value
        tab.view.settings.userAgentString = if (value) DESKTOP_UA else null
        tab.view.reload()
    }

    /** Puts the tab's address on the launcher as its own tile. */
    fun saveAsTile(tab: TabState) {
        val url = tab.url.value.takeIf { it.isNotBlank() && it != "about:blank" } ?: return
        val store = (application as LauncherApplication).container.shortcuts
        val name = tab.title.value.takeIf { it.isNotBlank() } ?: runCatching { Uri.parse(url).host }.getOrNull() ?: "Web page"
        val shortcut = com.daryan.tessera.Shortcut(
            id = "",
            name = name.take(40),
            command = "",
            kind = com.daryan.tessera.Shortcut.KIND_URL,
            target = url,
            icon = "globe",
        ).let { it.copy(id = com.daryan.tessera.Shortcut.newId(it.name, store.shortcuts.value.map { s -> s.id })) }
        store.save(shortcut)
        Toast.makeText(this, "Saved \"${shortcut.name}\" to the home screen", Toast.LENGTH_SHORT).show()
    }

    fun copyLink(tab: TabState) {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("URL", tab.url.value))
    }

    fun openExternally(target: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target))) }
            .onFailure {
                if (it is ActivityNotFoundException) {
                    Toast.makeText(this, "No browser can open this link", Toast.LENGTH_SHORT).show()
                }
            }
    }

    // ---- Zoom ------------------------------------------------------------------------------

    /** Zoom a tab. Displays zoom by the fit multiplier; web pages use WebView's page zoom. */
    suspend fun zoomTab(tab: TabState, scale: Float?, by: Float?, fit: Boolean): Float {
        if (tab.kind == KIND_DISPLAY) {
            val command = when {
                fit -> "__tesseraZoom&&__tesseraZoom.fit()"
                scale != null -> "__tesseraZoom&&__tesseraZoom.set(${scale.coerceIn(1f, 8f)})"
                by != null -> "__tesseraZoom&&__tesseraZoom.by(${by})"
                else -> null
            }
            if (command == null) return zoomNow(tab)
            withContext(Dispatchers.Main.immediate) { tab.view.evaluateJavascript(command, null) }
            delay(120)
            return zoomNow(tab)
        }
        return withContext(Dispatchers.Main.immediate) {
            val current = tab.zoom.value.coerceAtLeast(0.25f)
            val target = when {
                fit -> 1f
                scale != null -> scale
                by != null -> current * by
                else -> current
            }.coerceIn(0.25f, 3f)
            tab.view.zoomBy(target / current)
            tab.zoom.value = target
            target
        }
    }

    /** Chrome's +/−/Fit buttons: the same zoom the page's pinch gesture uses. */
    fun zoom(tab: TabState, scale: Float? = null, by: Float? = null, fit: Boolean = false) {
        lifecycleScope.launch { zoomTab(tab, scale, by, fit) }
    }

    private suspend fun zoomNow(tab: TabState): Float {
        if (tab.kind != KIND_DISPLAY) return tab.zoom.value
        val value = withContext(Dispatchers.Main.immediate) {
            evalNumber(tab.view, "window.__tesseraZoom?__tesseraZoom.factor():1")
        }
        if (value > 0f) tab.zoom.value = value
        return value
    }

    // ---- WebBrowser.Host -------------------------------------------------------------------

    override fun addTab(url: String, kind: String, title: String?, user: String?, pass: String?): String {
        val id = nextId()
        main.post {
            createTab(
                id,
                url,
                kind,
                title ?: if (kind == KIND_DISPLAY) "Display" else "Web UI",
                user,
                pass,
                edit = kind == KIND_WEB && url == "about:blank",
            )
        }
        return id
    }

    override fun closeTab(id: String) {
        main.post { closeTabNow(id) }
    }

    override fun activateTab(id: String) {
        main.post { setActive(id) }
    }

    override fun bringToFront() {
        main.post {
            startActivity(Intent(this, WebSurfaceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }

    // ---- Lifecycle -------------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        tabs.forEach { it.view.onResume() }
    }

    override fun onPause() {
        tabs.forEach { it.view.onPause() }
        super.onPause()
    }

    override fun onDestroy() {
        if (WebBrowser.host === this) WebBrowser.host = null
        tabs.forEach {
            WebBrowser.detach(it.surface)
            (it.view.parent as? ViewGroup)?.removeView(it.view)
            it.view.destroy()
        }
        tabs.clear()
        super.onDestroy()
    }

    // ---- Helpers ---------------------------------------------------------------------------

    /** Loads [url] only after the view is attached and laid out at a non-zero size. */
    private fun loadWhenSized(view: WebView, url: String) {
        var done = false
        fun attempt() {
            if (done || view.width <= 0 || view.height <= 0) return
            done = true
            view.loadUrl(url)
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post { attempt() }
            }

            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        view.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (view.width > 0 && view.height > 0) {
                    view.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    attempt()
                }
            }
        })
        view.post { attempt() }
    }

    companion object {
        const val KIND_WEB = "web"
        const val KIND_DISPLAY = "display"

        private const val EXTRA_URL = "web-url"
        private const val EXTRA_KIND = "web-kind"
        private const val EXTRA_TITLE = "web-title"
        private const val EXTRA_USER = "web-user"
        private const val EXTRA_PASSWORD = "web-password"

        /** The noVNC page the app opens when a caller has no URL to give. */
        fun defaultDisplayUrl(): String = DisplayServer.url(DisplayServer.FIRST_PORT)

        /** Opens a loopback web UI; returns the new tab id when the browser is already open. */
        fun openWeb(context: Context, url: String, title: String? = null, user: String? = null, pass: String? = null): String? =
            open(context, url, KIND_WEB, title, user, pass)

        /** Opens a Linux display; returns the new tab id when the browser is already open. */
        fun openDisplay(context: Context, url: String? = null, title: String? = null): String? =
            open(context, url ?: defaultDisplayUrl(), KIND_DISPLAY, title, null, null)

        private fun open(context: Context, url: String, kind: String, title: String?, user: String?, pass: String?): String? {
            WebBrowser.host?.let { host ->
                val id = host.addTab(url, kind, title, user, pass)
                host.bringToFront()
                return id
            }
            val intent = Intent(context, WebSurfaceActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_KIND, kind)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_USER, user)
                .putExtra(EXTRA_PASSWORD, pass)
            // Its own task, always: Minimize puts the browser away without taking the launcher
            // (and the tabs) with it, and Back returns to the launcher.
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return null
        }
    }
}

// ---- Compose -------------------------------------------------------------------------------

@Composable
private fun SurfaceScreen(activity: WebSurfaceActivity, tabs: List<WebSurfaceActivity.TabState>, activeId: String?) {
    val tab = tabs.firstOrNull { it.id == activeId } ?: tabs.firstOrNull() ?: return
    val display = tab.kind == WebSurfaceActivity.KIND_DISPLAY
    val c = MaterialTheme.colorScheme
    val showTabs = remember { mutableStateOf(false) }

    BackHandler {
        when {
            tab.editing.value -> {
                tab.editing.value = false
                tab.field.value = TextFieldValue(tab.url.value)
            }
            tab.view.canGoBack() -> tab.view.goBack()
            // Back puts the window away rather than discarding every tab. Closing a tab has its
            // own button, and closing the last one ends the browser.
            else -> activity.minimize()
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(c.surface)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        if (tab.chrome.value) WebChrome(activity, tab, tabs.size) { showTabs.value = true }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            // Only the active tab is attached; the others keep their page in memory.
            key(tab.id) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        (tab.view.parent as? ViewGroup)?.removeView(tab.view)
                        tab.view
                    },
                    update = { view ->
                        val wanted = if (tab.desktop.value) DESKTOP_UA else null
                        if (view.settings.userAgentString != wanted) view.settings.userAgentString = wanted
                    },
                    onRelease = { /* keep the WebView; the tab still exists */ },
                )
            }

            if (tab.loading.value) {
                LinearProgressIndicator(
                    progress = { (tab.progress.intValue.coerceIn(0, 100) / 100f).takeIf { it > 0f } ?: 0f },
                    modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),
                )
            }

            if (!tab.chrome.value) {
                Surface(
                    onClick = { tab.chrome.value = true },
                    shape = CircleShape,
                    color = c.surfaceContainerHigh.copy(alpha = 0.92f),
                    shadowElevation = 4.dp,
                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                ) {
                    Icon(
                        if (display) LauncherIcons.Monitor else LauncherIcons.Globe,
                        "Show toolbar",
                        modifier = Modifier.padding(10.dp).size(20.dp),
                        tint = c.onSurfaceVariant,
                    )
                }
            }

            tab.error.value?.let { message ->
                Surface(color = c.surface, modifier = Modifier.fillMaxSize()) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize().padding(32.dp),
                    ) {
                        Icon(
                            if (display) LauncherIcons.Monitor else LauncherIcons.Globe,
                            null,
                            modifier = Modifier.size(48.dp),
                            tint = c.error,
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(if (display) "The display didn't load" else "Couldn't load this page", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text(
                            message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(20.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                tab.error.value = null
                                tab.loading.value = true
                                tab.view.loadUrl(tab.url.value)
                            }) { Text("Try again") }
                            TextButton(onClick = { activity.openExternally(tab.url.value) }) { Text("Open in browser") }
                        }
                    }
                }
            }

            if (display) {
                // The page owns pinch zoom; poll it so the indicator follows the gesture.
                LaunchedEffect(tab.id) {
                    while (true) {
                        tab.view.evaluateJavascript("window.__tesseraZoom?__tesseraZoom.factor():0") { raw ->
                            val value = runCatching { JSONTokener(raw).nextValue() as? Double }.getOrNull() ?: 0.0
                            if (value > 0) tab.zoom.value = value.toFloat()
                        }
                        delay(700)
                    }
                }
                // Only appears once the screen is larger than fit, so it costs no space normally.
                if (tab.zoom.value > 1.02f) {
                    Surface(
                        onClick = { activity.zoom(tab, fit = true) },
                        shape = RoundedCornerShape(50),
                        color = c.surfaceContainerHigh.copy(alpha = 0.92f),
                        shadowElevation = 4.dp,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                    ) {
                        Text(
                            "${(tab.zoom.value * 100).toInt()}%  ·  Fit",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        )
                    }
                }
            }
        }
    }

    if (showTabs.value) {
        TabSwitcher(activity, tabs, tab.id) { showTabs.value = false }
    }
}

@Composable
private fun TabSwitcher(
    activity: WebSurfaceActivity,
    tabs: List<WebSurfaceActivity.TabState>,
    activeId: String,
    onDismiss: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    BackHandler(onBack = onDismiss)
    Surface(color = c.surface, modifier = Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().height(56.dp).padding(start = 20.dp, end = 8.dp),
            ) {
                Text("Tabs", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { activity.newTab() }) { Icon(Icons.Rounded.Add, "New tab") }
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "Done") }
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(160.dp),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(tabs, key = { it.id }) { item ->
                    TabCard(
                        tab = item,
                        active = item.id == activeId,
                        onOpen = { activity.setActive(item.id); onDismiss() },
                        onClose = { activity.closeTabNow(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TabCard(
    tab: WebSurfaceActivity.TabState,
    active: Boolean,
    onOpen: () -> Unit,
    onClose: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val display = tab.kind == WebSurfaceActivity.KIND_DISPLAY
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(18.dp),
        color = if (active) c.secondaryContainer else c.surfaceContainerHigh,
        contentColor = if (active) c.onSecondaryContainer else c.onSurface,
        modifier = Modifier.fillMaxWidth().height(112.dp),
    ) {
        Column(Modifier.fillMaxSize().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (display) LauncherIcons.Monitor else LauncherIcons.Globe,
                    null,
                    modifier = Modifier.size(16.dp),
                    tint = if (active) c.onSecondaryContainer else c.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(30.dp)
                        .clickable(onClick = onClose),
                ) {
                    Icon(Icons.Rounded.Close, "Close tab", modifier = Modifier.size(15.dp))
                }
            }
            Spacer(Modifier.height(2.dp))
            Text(
                tab.title.value.ifBlank { if (display) "Display" else "New tab" },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.weight(1f))
            Text(
                if (display) "Display" else tab.url.value,
                style = MaterialTheme.typography.labelSmall,
                color = if (active) c.onSecondaryContainer.copy(alpha = 0.7f) else c.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun WebChrome(
    activity: WebSurfaceActivity,
    tab: WebSurfaceActivity.TabState,
    tabCount: Int,
    onShowTabs: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val history = remember { mutableStateOf(BrowserHistory.list(context)) }
    LaunchedEffect(tab.editing.value) {
        if (tab.editing.value) {
            tab.field.value = TextFieldValue(tab.url.value, TextRange(0, tab.url.value.length))
            tab.focus.requestFocus()
            history.value = BrowserHistory.list(context)
        }
    }
    LaunchedEffect(tab.url.value, tab.editing.value) {
        if (!tab.editing.value) tab.field.value = TextFieldValue(tab.url.value)
    }

    Surface(tonalElevation = 2.dp, color = c.surfaceContainer) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 2.dp),
            ) {
                IconButton(onClick = {
                    if (tab.view.canGoBack()) tab.view.goBack() else activity.minimize()
                }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
                IconButton(onClick = { tab.view.goForward() }, enabled = tab.canForward.value) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowForward, "Forward")
                }
                Surface(
                    shape = CircleShape,
                    color = c.surfaceContainerHighest,
                    modifier = Modifier.weight(1f).height(40.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.width(12.dp))
                        Icon(
                            if (tab.kind == WebSurfaceActivity.KIND_DISPLAY) LauncherIcons.Monitor else LauncherIcons.Globe,
                            null,
                            modifier = Modifier.size(16.dp),
                            tint = c.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                        if (tab.editing.value) {
                            BasicTextField(
                                value = tab.field.value,
                                onValueChange = { tab.field.value = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = c.onSurface),
                                cursorBrush = SolidColor(c.primary),
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Uri,
                                    imeAction = ImeAction.Go,
                                ),
                                keyboardActions = KeyboardActions(onGo = { activity.go(tab, tab.field.value.text) }),
                                modifier = Modifier.weight(1f).focusRequester(tab.focus),
                            )
                        } else {
                            val display = tab.kind == WebSurfaceActivity.KIND_DISPLAY
                            Text(
                                if (display) tab.title.value else tab.url.value,
                                style = MaterialTheme.typography.bodyMedium,
                                color = c.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .then(if (display) Modifier else Modifier.clickable { tab.editing.value = true }),
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                        if (tab.editing.value) {
                            TextButton(onClick = { activity.go(tab, tab.field.value.text) }) { Text("Go") }
                        } else {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(30.dp)
                                    .clickable {
                                        if (tab.loading.value) tab.view.stopLoading() else tab.view.reload()
                                    },
                            ) {
                                Icon(
                                    if (tab.loading.value) Icons.Rounded.Close else Icons.Rounded.Refresh,
                                    if (tab.loading.value) "Stop" else "Reload",
                                    modifier = Modifier.size(18.dp),
                                    tint = c.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                }
                Spacer(Modifier.width(4.dp))
                TabCount(count = tabCount, onClick = onShowTabs)
                IconButton(onClick = { activity.minimize() }) {
                    Icon(LauncherIcons.Minimize, "Minimize", modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = { activity.closeTabNow(tab.id) }) {
                    Icon(Icons.Rounded.Close, "Close tab", modifier = Modifier.size(20.dp))
                }
                WebOverflowMenu(
                    tab = tab,
                    display = tab.kind == WebSurfaceActivity.KIND_DISPLAY,
                    onCopy = { activity.copyLink(tab) },
                    onSaveTile = { activity.saveAsTile(tab) },
                    onExternal = { activity.openExternally(tab.url.value) },
                    onDesktop = { activity.setDesktop(tab, it) },
                    onHide = { tab.chrome.value = false },
                    onNewTab = { activity.newTab() },
                    onHistoryCleared = { history.value = emptyList() },
                    onClose = { activity.closeTabNow(tab.id) },
                )
            }
            if (tab.editing.value && tab.kind != WebSurfaceActivity.KIND_DISPLAY) {
                AddressTray(
                    history = history.value,
                    query = tab.field.value.text,
                    onScheme = { scheme ->
                        val text = tab.field.value.text.trim().removePrefix("http://").removePrefix("https://")
                        tab.field.value = TextFieldValue(scheme + text, TextRange(scheme.length + text.length))
                    },
                    onPick = { url ->
                        tab.field.value = TextFieldValue(url)
                        activity.go(tab, url)
                    },
                    onClear = {
                        BrowserHistory.clear(context)
                        history.value = emptyList()
                    },
                )
            }
        }
    }
}

/**
 * Under the address while it is being typed in: the two schemes as one-tap prefixes, and the
 * pages this browser loaded before, filtered by what has been typed.
 */
@Composable
private fun AddressTray(
    history: List<String>,
    query: String,
    onScheme: (String) -> Unit,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val text = query.trim().removePrefix("http://").removePrefix("https://")
    val shown = history.filter { it != "about:blank" && (text.isBlank() || it.contains(text, true)) }.take(6)
    Column(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onScheme("http://") }) { Text("http://") }
            TextButton(onClick = { onScheme("https://") }) { Text("https://") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onClear, enabled = history.isNotEmpty()) { Text("Clear history") }
        }
        shown.forEach { url ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onPick(url) }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
            ) {
                Icon(
                    LauncherIcons.History,
                    null,
                    modifier = Modifier.size(16.dp),
                    tint = c.onSurfaceVariant,
                )
                Spacer(Modifier.width(10.dp))
                Text(url, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun TabCount(count: Int, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = c.surfaceContainerHighest,
        modifier = Modifier.size(width = 34.dp, height = 34.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                count.toString(),
                style = MaterialTheme.typography.titleSmall,
                color = c.onSurface,
            )
        }
    }
}

@Composable
private fun WebOverflowMenu(
    tab: WebSurfaceActivity.TabState,
    display: Boolean,
    onCopy: () -> Unit,
    onSaveTile: () -> Unit,
    onExternal: () -> Unit,
    onDesktop: (Boolean) -> Unit,
    onHide: () -> Unit,
    onNewTab: () -> Unit,
    onHistoryCleared: () -> Unit,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Rounded.MoreVert, "More") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text("New tab") },
                leadingIcon = { Icon(Icons.Rounded.Add, null) },
                onClick = { open = false; onNewTab() },
            )
            DropdownMenuItem(
                text = { Text("Copy link") },
                leadingIcon = { Icon(LauncherIcons.Link, null) },
                onClick = { open = false; onCopy() },
            )
            DropdownMenuItem(
                text = { Text("Save as home tile") },
                leadingIcon = { Icon(Icons.Rounded.Add, null) },
                onClick = { open = false; onSaveTile() },
                enabled = !display && tab.url.value != "about:blank" && tab.url.value.isNotBlank(),
            )
            DropdownMenuItem(
                text = { Text("Open in browser") },
                leadingIcon = { Icon(Icons.Rounded.Share, null) },
                onClick = { open = false; onExternal() },
            )
            DropdownMenuItem(
                text = { Text("Desktop site") },
                leadingIcon = {
                    if (tab.desktop.value) Icon(Icons.Rounded.Check, null)
                    else Icon(LauncherIcons.Monitor, null)
                },
                onClick = { open = false; onDesktop(!tab.desktop.value) },
                enabled = !display,
            )
            DropdownMenuItem(
                text = { Text("Hide toolbar") },
                leadingIcon = { Icon(LauncherIcons.Scale, null) },
                onClick = { open = false; onHide() },
            )
            DropdownMenuItem(
                text = { Text("Clear history") },
                leadingIcon = { Icon(LauncherIcons.History, null) },
                onClick = { open = false; BrowserHistory.clear(context); onHistoryCleared() },
            )
            DropdownMenuItem(
                text = { Text("Close tab") },
                leadingIcon = { Icon(Icons.Rounded.Close, null) },
                onClick = { open = false; onClose() },
            )
        }
    }
}

private suspend fun evalNumber(view: WebView, js: String): Float {
    val raw = suspendCancellableCoroutine { cont ->
        view.evaluateJavascript(js) { value -> cont.resume(value) }
    }
    val number = runCatching { JSONTokener(raw).nextValue() as? Number }.getOrNull()
    return number?.toFloat() ?: 0f
}

// ---- URL helpers ---------------------------------------------------------------------------

/** The same URL on the other loopback address, for a server that binds only one family. */
private fun flipHost(url: String): String? = when {
    "://127.0.0.1" in url -> url.replace("://127.0.0.1", "://[::1]")
    "://[::1]" in url -> url.replace("://[::1]", "://127.0.0.1")
    "://localhost" in url -> url.replace("://localhost", "://127.0.0.1")
    else -> null
}

private fun isLocal(host: String?): Boolean =
    host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"

/** The typed text as a URL, or null when it can't be one. A bare host gets http://. */
private fun normalizeUrl(input: String, base: String?): String? {
    val text = input.trim()
    if (text.isEmpty()) return null
    if (text.startsWith("http://") || text.startsWith("https://")) return text
    if (text.startsWith("/")) {
        val origin = base?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (origin?.scheme == null || origin.host == null) return null
        return "${origin.scheme}://${origin.host}" + (origin.port.takeIf { it > 0 }?.let { ":$it" } ?: "") + text
    }
    if ("://" in text) return null
    return "http://$text"
}


private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

/** Hides noVNC's own floating tab; the toolbar above covers its useful parts. */
private const val HIDE_CONTROLS =
    "(function(){if(document.getElementById('tessera-css'))return;" +
        "var s=document.createElement('style');s.id='tessera-css';" +
        "s.textContent='#noVNC_control_bar_handle,#noVNC_control_bar_hint{display:none!important}" +
        "::-webkit-scrollbar{display:none!important}';" +
        "document.head.appendChild(s);})()"

/**
 * Gives the document a real pixel height while it is loaded, then fires resize so noVNC
 * recreates and sizes its canvas. Without this the page's `height:100%` resolves to 0.
 */
private const val FIT_TO_VIEW =
    "(function(){function f(){var h=window.innerHeight||0;if(h<=0)return;" +
        "document.documentElement.style.setProperty('height',h+'px','important');" +
        "if(document.body)document.body.style.setProperty('height',h+'px','important');" +
        "var c=document.getElementById('noVNC_container');" +
        "if(c)c.style.setProperty('height',h+'px','important');" +
        "window.dispatchEvent(new Event('resize'));}" +
        "f();setTimeout(f,250);setTimeout(f,1000);" +
        "if(!window.__tesseraFit){window.__tesseraFit=1;" +
        "window.addEventListener('resize',function(){setTimeout(f,50);});}})()"

/**
 * Touch behaviour for noVNC, without native VNC code.
 *
 * Pinch scales noVNC's canvas through its own Display scale, so taps still land on the right
 * pixel. Once zoomed, one finger drags the viewport, and two fingers zoom around their midpoint.
 * A tap also raises Android's keyboard: noVNC types through a hidden input, and the remote screen
 * cannot tell us when a text field has focus.
 *
 * noVNC's local cursor is hidden because this is a touch surface, not a mouse.
 */
private const val DISPLAY_ZOOM_JS = """
(function(){
  if (window.__tesseraZoom) return 'ok';
  var last = 1;
  // noVNC's UI lives in an ES module, so it is not a global. Import the same module the page
  // used: module instances are shared, and this gives us the live RFB object.
  function loadUI(){
    if (window.__tesseraUI || window.__tesseraUILoading) return;
    window.__tesseraUILoading = true;
    import(new URL('app/ui.js', location.href).href).then(function(m){
      window.__tesseraUI = m.default;
      window.__tesseraUILoading = false;
    }).catch(function(){ window.__tesseraUILoading = false; });
  }
  loadUI();
  function ui(){ return window.__tesseraUI; }
  function rfb(){ var u=ui(); return u && u.rfb; }
  function scr(){ var r=rfb(); return r && r._screen; }
  function cvs(){ var r=rfb(); return r && r._canvas; }
  function dsp(){ var r=rfb(); return r && r._display; }
  function fit(){
    var d=dsp(), s=scr();
    if(!d||!s||!d._viewportLoc) return 1;
    var r=s.getBoundingClientRect(), vp=d._viewportLoc;
    if(!vp.w||!vp.h||!r.width||!r.height) return 1;
    return Math.min(r.width/vp.w, r.height/vp.h);
  }
  function zoom(){ var d=dsp(); return d && d._scale ? d._scale : 1; }
  function factor(){ var f=fit(); return f>0 ? zoom()/f : 1; }
  function apply(f, ax, ay, fx, fy){
    var r=rfb(), d=dsp(), c=cvs(), s=scr();
    if(!r||!d||!c||!s) return 1;
    f = Math.max(1, Math.min(8, f));
    var old = zoom();
    var cr = c.getBoundingClientRect();
    if (fx === null || fx === undefined) {
      fx = (ax - cr.left) / old;
      fy = (ay - cr.top) / old;
    }
    if (r.scaleViewport) r.scaleViewport = false;
    d._rescale(fit() * f);
    var cr2 = c.getBoundingClientRect();
    s.scrollLeft += (cr2.left + fx * zoom()) - ax;
    s.scrollTop  += (cr2.top  + fy * zoom()) - ay;
    last = f;
    return factor();
  }
  window.__tesseraZoom = {
    factor: factor,
    fit: function(){
      var r=rfb(), s=scr();
      if(!r) return 1;
      r.scaleViewport = true;
      if(s){ s.scrollLeft = 0; s.scrollTop = 0; }
      last = 1;
      return factor();
    },
    set: function(f){
      var s=scr();
      if(!s) return 1;
      var r=s.getBoundingClientRect();
      return apply(f, r.left + r.width / 2, r.top + r.height / 2, null, null);
    },
    by: function(m){ return window.__tesseraZoom.set(factor() * m); }
  };

  // Keys and text for an agent: noVNC sends X11 keysyms, so no keyboard UI is involved.
  window.__tesseraInput = {
    press: function(keysym){
      var r=rfb();
      if (!r) return 0;
      r.sendKey(keysym);
      return 1;
    },
    down: function(keysym){ var r=rfb(); if(r) r.sendKey(keysym, null, true); return r ? 1 : 0; },
    up: function(keysym){ var r=rfb(); if(r) r.sendKey(keysym, null, false); return r ? 1 : 0; },
    type: function(text){
      var r=rfb();
      if (!r) return 0;
      for (var i=0;i<text.length;i++) r.sendKey(text.charCodeAt(i));
      return text.length;
    }
  };

  // Touch: two fingers zoom/pan, one finger pans once zoomed, a tap still clicks the remote.
  var g = null, pan = null;
  function dist(t){ var dx=t[0].clientX-t[1].clientX, dy=t[0].clientY-t[1].clientY; return Math.sqrt(dx*dx+dy*dy); }
  function mid(t){ return { x:(t[0].clientX+t[1].clientX)/2, y:(t[0].clientY+t[1].clientY)/2 }; }
  function start(e){
    if (e.touches.length === 2) {
      if (!rfb() || !dsp()) return;
      var m = mid(e.touches), c = cvs(), cr = c.getBoundingClientRect(), z = zoom();
      g = { d: dist(e.touches), f: factor(), fx: (m.x - cr.left) / z, fy: (m.y - cr.top) / z };
      pan = null;
      e.preventDefault(); e.stopPropagation();
    } else if (e.touches.length === 1 && factor() > 1.01) {
      var t = e.touches[0];
      pan = { x: t.clientX, y: t.clientY, moved: false };
    }
  }
  function move(e){
    if (g && e.touches.length === 2) {
      var m = mid(e.touches);
      apply(g.f * dist(e.touches) / g.d, m.x, m.y, g.fx, g.fy);
      e.preventDefault(); e.stopPropagation();
      return;
    }
    if (!pan || e.touches.length !== 1) return;
    var t = e.touches[0], s = scr();
    var dx = pan.x - t.clientX, dy = pan.y - t.clientY;
    if (!pan.moved && Math.sqrt(dx*dx + dy*dy) < 8) return;
    pan.moved = true;
    if (s) { s.scrollLeft += dx; s.scrollTop += dy; }
    pan.x = t.clientX; pan.y = t.clientY;
    e.preventDefault(); e.stopPropagation();
  }
  function end(e){
    if (g && e.touches.length < 2) g = null;
    if (pan) {
      var moved = pan.moved;
      pan = null;
      if (moved) { e.preventDefault(); e.stopPropagation(); }
    }
  }
  document.addEventListener('touchstart', start, {capture:true, passive:false});
  document.addEventListener('touchmove', move, {capture:true, passive:false});
  document.addEventListener('touchend', end, {capture:true, passive:false});
  document.addEventListener('touchcancel', end, {capture:true, passive:false});

  // A short tap on the screen raises Android's keyboard for the hidden noVNC input.
  var tap = null;
  function showKeyboard(){
    var u = ui();
    if (!u) return;
    var btn = document.getElementById('noVNC_keyboard_button');
    if (btn && btn.classList.contains('noVNC_selected')) return;
    if (u.showVirtualKeyboard) u.showVirtualKeyboard();
  }
  document.addEventListener('touchstart', function(e){
    if (e.touches.length !== 1) { tap = null; return; }
    var t = e.touches[0];
    tap = { x: t.clientX, y: t.clientY, at: Date.now() };
  }, {capture:true, passive:true});
  document.addEventListener('touchmove', function(e){
    if (!tap || e.touches.length !== 1) { tap = null; return; }
    var t = e.touches[0];
    if (Math.abs(t.clientX - tap.x) > 14 || Math.abs(t.clientY - tap.y) > 14) tap = null;
  }, {capture:true, passive:true});
  document.addEventListener('touchend', function(e){
    if (!tap) return;
    var t = e.changedTouches && e.changedTouches[0];
    var ok = t && Date.now() - tap.at < 450 &&
      Math.abs(t.clientX - tap.x) < 14 && Math.abs(t.clientY - tap.y) < 14;
    tap = null;
    if (ok) setTimeout(showKeyboard, 80);
  }, {capture:true, passive:true});

  // Touch surface: hide noVNC's local cursor.
  setInterval(function(){
    var r = rfb();
    if (r && r._cursor && r._cursor._canvas) r._cursor._canvas.style.display = 'none';
  }, 500);

  window.addEventListener('resize', function(){
    // noVNC resets its scale on resize; put ours back once its handler has run.
    setTimeout(function(){ if (last > 1.001) window.__tesseraZoom.set(last); }, 150);
  });
  return 'ok';
})()
"""
