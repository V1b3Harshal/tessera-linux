// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.daryan.tessera.container.X11Server
import com.daryan.tessera.core.XWindow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.daryan.tessera.ui.DesktopShell
import com.daryan.tessera.ui.DesktopShortcut
import com.daryan.tessera.container.LinuxNotifier
import com.daryan.tessera.ui.GameControlsPrefs
import kotlinx.coroutines.launch
import com.daryan.tessera.ui.X11Overlay
import com.daryan.tessera.ui.theme.LauncherTheme
import com.termux.x11.MainActivity
import com.termux.x11.input.InputStub
import com.daryan.tessera.desktop.CastController
import com.daryan.tessera.desktop.CastState
import com.daryan.tessera.input.MouseButton
import com.daryan.tessera.x11.BackAction
import com.daryan.tessera.x11.ScaleRestart
import com.daryan.tessera.x11.TouchMode
import com.daryan.tessera.x11.UsbEntry
import com.daryan.tessera.x11.X11Back
import com.daryan.tessera.x11.X11Input
import com.daryan.tessera.core.X11Scale

/**
 * A GUI app's window: Termux:X11's tagged window (X server connection, touch and keyboard
 * handling) with our Material 3 controls laid over it instead of its own toolbar.
 *
 * An app's first main window is shown by the session's own window. Each further one (Firefox's
 * Library, a second browser window) gets an X11Window of its own, in its own task, named by
 * [windowId] in the intent data; all of them share the session's X server, and whichever is in
 * front brings its X window forward.
 */
class X11Window : MainActivity.MainActivityTagged() {
    private var lastTouch = 0L
    /** A desktop's title bars waiting to be redrawn for a new scale; see setScale. */
    private var rescale: kotlinx.coroutines.Job? = null
    /** The cast to another display, while there is one; the phone is its trackpad meanwhile. */
    private val castController: CastController by lazy {
        CastController(this, { lorieView.setKeyboardVisible(false) }, { setProxyKeyboard(false) })
    }
    /** Where the phone's keyboard types while casting; see [KeyboardProxy]. */
    private val keyboardProxy by lazy { KeyboardProxy(this) { castController.view } }
    private var proxyKeyboardShown = false
    /** Where input goes: the cast picture's view while casting, else this window's own. */
    private val input get() = castController.view ?: lorieView
    private val container get() = (application as LauncherApplication).container
    private val windowId get() = X11Server.windowId(intent?.data)
    private val sessionTag get() = intent?.data?.let { it.host ?: it.toString() }
    /** The app this window shows, for its own settings such as [X11Scale]. */
    private val appId get() = sessionTag?.let { container.sessions.forWindowTag(it) }?.app?.id

    /**
     * Sizes the app's X screen at its own scale, if it has one. Its windows share that screen,
     * so each applies the app's scale when it comes to the front.
     */
    private fun applyScale() {
        // At full resolution the app enlarges itself (it started that way), and the screen is the
        // window's own size until the slider stretches it for now.
        val session = sessionTag?.let { container.sessions.forWindowTag(it) }
        session?.session?.uiScale?.let { uiScale ->
            val live = container.sessions.liveScale(session.session.id) ?: uiScale
            return lorieView.setScaleOverride(X11Scale.screenOverride(live, uiScale))
        }
        lorieView.setScaleOverride(appId?.let { X11Scale.forApp(this, it) } ?: 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Our floating button replaces Termux:X11's extra-keys bar.
        toggleExtraKeys(false, false)
        val container = (application as LauncherApplication).container
        // Behind everything, a pixel wide: only there to take the keyboard while casting.
        addContentView(keyboardProxy, ViewGroup.LayoutParams(1, 1))
        val compose = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                LauncherTheme {
                    val session = intent?.data?.let { container.sessions.forWindowTag(it.host ?: it.toString()) }
                    Box(Modifier.fillMaxSize()) {
                        // A desktop has its own taskbar under the window panel.
                        if (session?.app?.desktop == true) DesktopShell(desktop)
                        X11Overlay(session = session, actions = actions)
                        // Agent prompts belong over the Linux window, not in the launcher.
                        com.daryan.tessera.ui.AgentApprovalHost(container.agent.approvals)
                    }
                }
            }
        }
        addContentView(
            ShellFrame(this).also { shell = it }.apply {
                addView(compose, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            },
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        showCursorOnTop()
        applyScale()
        followSession()
        followFocus()
        castController.followDisplays()
        usb.start()
        followDesktopIcons()
        desktopFullscreen()
        takeNotificationAction(intent)
    }

    /** A desktop's icon taps and menus, as its helper hears them on the desktop window. */
    private fun followDesktopIcons() {
        if (!isDesktop) return
        val actions = desktop
        lifecycleScope.launch {
            container.sessions.desktopEvents.collect { (sessionId, event) ->
                if (sessionId == actions.session.value?.session?.id) actions.onIconEvent(event)
            }
        }
    }

    private val isDesktop get() = sessionTag?.let { container.sessions.forWindowTag(it) }?.app?.desktop == true

    /**
     * A desktop takes the whole screen, under the camera cutout too, whatever the display
     * setting says: its dock has the clock and battery, and a swipe from an edge brings the
     * phone's bars back for a moment. Termux:X11 applies its own setting on resume and on every
     * focus change, so this follows it each time.
     */
    private fun desktopFullscreen() {
        if (!isDesktop) return
        WindowCompat.setDecorFitsSystemWindows(window, false)
        findViewById<android.widget.FrameLayout>(android.R.id.content).getChildAt(0)?.let { content ->
            if (content.fitsSystemWindows) {
                content.fitsSystemWindows = false
                ViewCompat.requestApplyInsets(content)
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val cutout = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (window.attributes.layoutInDisplayCutoutMode != cutout) {
                window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = cutout }
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) desktopFullscreen()
    }

    override fun onDestroy() {
        castController.destroy()
        usb.stop()
        super.onDestroy()
    }

    /** The USB devices this window's app may share; started with the window, stopped with it. */
    private val usb by lazy { com.daryan.tessera.x11.UsbTracker(this, { sessionTag }, container) }

    private fun setProxyKeyboard(visible: Boolean) {
        val imm = getSystemService(InputMethodManager::class.java)
        proxyKeyboardShown = visible
        if (visible) {
            keyboardProxy.requestFocus()
            imm.restartInput(keyboardProxy)
            imm.showSoftInput(keyboardProxy, 0)
        } else {
            imm.hideSoftInputFromWindow(keyboardProxy.windowToken, 0)
        }
    }

    /** While in front, opens and closes the keyboard as the app's focus enters and leaves text fields. */
    private fun followFocus() {
        val tag = sessionTag ?: return
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                container.sessions.focusChanges.collect { (sessionId, text) ->
                    if (container.sessions.byId(sessionId)?.let { X11Server.windowTag(it.session) } == tag) onFocusChanged(text)
                }
            }
        }
    }

    /** True once this window ended because its X window was already gone: nothing is left to close. */
    var endedWithItsWindow = false
        private set

    /** Ends with what it shows: the session, or for a window of its own, that X window. */
    private fun followSession() {
        val tag = sessionTag ?: return
        val id = windowId
        lifecycleScope.launch {
            container.sessions.sessions
                .map { list -> list.firstOrNull { X11Server.windowTag(it.session) == tag } }
                .distinctUntilChanged()
                .collect { s ->
                    val gone = s == null || !s.running || (id != null && s.windows.main.none { it.id == id })
                    // Every window of the session, not just the one Termux:X11's stop finds by tag.
                    if (gone) {
                        endedWithItsWindow = true
                        return@collect finishAndRemoveTask()
                    }
                    val title = s?.windows?.windows?.firstOrNull { it.id == id }?.title
                    if (id != null && s != null && !title.isNullOrBlank()) brandForRecents(this@X11Window, s, container, title)
                }
        }
    }

    /**
     * Split screen and floating windows keep several windows resumed, so turning to another of
     * them resumes nothing; it still has to show its X window, as [onResume] does.
     */
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) showOwnXWindow()
    }

    /** In front now: show our X window on the shared screen, at the app's scale. */
    private fun showOwnXWindow() {
        val session = sessionTag?.let { container.sessions.forWindowTag(it) } ?: return
        container.sessions.windowFor(session.session.id, windowId)?.let { container.sessions.activateWindow(session.session.id, it) }
        applyScale()
    }

    override fun onResume() {
        super.onResume()
        sessionTag?.let { container.sessions.forWindowTag(it) } ?: return
        showOwnXWindow()
        X11Input.apply(this, appId)
        // Termux:X11 focuses its own view on resume; while casting, typing goes to the cast.
        if (castController.view != null) keyboardProxy.requestFocus()
        usb.refresh()
        desktopFullscreen()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_UP) lastTouch = SystemClock.uptimeMillis()
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE)) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) mouseOnShell = shellHas(ev)
            if (mouseOnShell) {
                toShell(ev) { s, e -> s.dispatchTouchEvent(e) }
                pointerFollows(ev)
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) mouseOnShell = false
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * A mouse over the desktop's dock (or over the Start menu or the overview) is the dock's
     * alone. Android hands the X view the same mouse as well, and its button press, which comes
     * apart from the touch, clicked what lay under the dock, or the dock a second time through
     * the desktop helper's taps in the dock's room (#22). The X screen only hears where the
     * pointer is, so its cursor, drawn above the dock ([CursorLayer]), goes on following.
     */
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.isFromSource(InputDevice.SOURCE_MOUSE) && desktop.shellActive) {
            if (mouseOnShell || shellHas(ev)) {
                hoverOnShell = true
                toShell(ev) { s, e -> s.dispatchGenericMotionEvent(e) }
                pointerFollows(ev)
                return true
            }
            if (hoverOnShell) {
                // Out of the dock: let it know, so nothing there stays hovered.
                hoverOnShell = false
                toShell(ev) { s, e ->
                    e.action = MotionEvent.ACTION_HOVER_EXIT
                    s.dispatchGenericMotionEvent(e)
                }
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    /** A mouse press began over the shell, which gets the rest of it. */
    private var mouseOnShell = false
    private var hoverOnShell = false
    private val shellAt = IntArray(2)

    /** Whether [ev] (in the window's pixels) is over the shell's part. */
    private fun shellHas(ev: MotionEvent): Boolean {
        val view = shell ?: return false
        view.getLocationInWindow(shellAt)
        return desktop.shellHas(ev.x - shellAt[0], ev.y - shellAt[1])
    }

    /** Moves the X pointer to where [ev] (in the window's pixels) is, and nothing else. */
    private fun pointerFollows(ev: MotionEvent) {
        if (castController.view != null) return
        lorieView.getLocationInWindow(shellAt)
        lorieView.movePointerToView(ev.x - shellAt[0], ev.y - shellAt[1])
    }

    /** Hands [send] a copy of [ev] in [shell]'s pixels. */
    private inline fun toShell(ev: MotionEvent, send: (android.view.View, MotionEvent) -> Unit) {
        val view = shell ?: return
        view.getLocationInWindow(shellAt)
        val e = MotionEvent.obtain(ev)
        e.offsetLocation(-shellAt[0].toFloat(), -shellAt[1].toFloat())
        send(view, e)
        e.recycle()
    }

    /**
     * Holds the shell's views. In a desktop it asks for no pointer icon anywhere: the X screen's
     * own cursor is the one pointer, over the windows and over the dock alike ([CursorLayer]),
     * and Android's arrow beside it made two (#22).
     */
    private inner class ShellFrame(context: Context) : android.widget.FrameLayout(context) {
        override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): android.view.PointerIcon? =
            if (cursorLayer != null) android.view.PointerIcon.getSystemIcon(context, android.view.PointerIcon.TYPE_NULL)
            else super.onResolvePointerIcon(event, pointerIndex)
    }

    /** The X cursor of a desktop, above everything in the window; null for a single app, whose X screen draws its own. */
    private var cursorLayer: CursorLayer? = null

    /**
     * A desktop's X cursor is drawn here, in a layer over the whole window, instead of into the
     * X screen under the dock, the Start menu and the overview: it stays in sight wherever it
     * goes, in its real shape, without anything having to tell where it is.
     */
    private fun showCursorOnTop() {
        if (cursorLayer != null || !isDesktop) return
        val layer = CursorLayer(this).also { cursorLayer = it }
        addContentView(layer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        lorieView.setCursorOverlay(object : com.termux.x11.LorieView.CursorListener {
            private val at = IntArray(2)
            private val own = IntArray(2)

            override fun onCursorMoved(x: Float, y: Float, scale: Float, visible: Boolean) {
                lorieView.getLocationInWindow(at)
                layer.getLocationInWindow(own)
                // Hidden while the app is cast: the X screen is on the other display then.
                layer.place(x + at[0] - own[0], y + at[1] - own[1], scale, visible && castController.view == null)
            }

            override fun onCursorImage(image: android.graphics.Bitmap?, hotX: Int, hotY: Int) = layer.image(image, hotX, hotY)
        })
    }

    /** Draws one picture, the X cursor, where it was last put. Takes no input: touches go through to what's under it. */
    private class CursorLayer(context: Context) : android.view.View(context) {
        private var image: android.graphics.Bitmap? = null
        private var hotX = 0
        private var hotY = 0
        private var x = 0f
        private var y = 0f
        private var scale = 1f
        private var shown = false
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val to = android.graphics.RectF()

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun image(bitmap: android.graphics.Bitmap?, hotX: Int, hotY: Int) {
            image = bitmap
            this.hotX = hotX
            this.hotY = hotY
            invalidate()
        }

        fun place(x: Float, y: Float, scale: Float, visible: Boolean) {
            if (x == this.x && y == this.y && scale == this.scale && visible == shown) return
            this.x = x
            this.y = y
            this.scale = scale
            shown = visible
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean = false

        override fun onDraw(canvas: android.graphics.Canvas) {
            val bitmap = image?.takeIf { shown } ?: return
            val left = x - hotX * scale
            val top = y - hotY * scale
            to.set(left, top, left + bitmap.width * scale, top + bitmap.height * scale)
            canvas.drawBitmap(bitmap, null, to, paint)
        }
    }

    /**
     * The app's focus moved into ([text]) or out of a text field: show or hide the keyboard,
     * as a native app would. Only right after a tap, so an app focusing a field by itself (a
     * browser's address bar at startup) doesn't throw the keyboard up unasked.
     */
    private fun onFocusChanged(text: Boolean) {
        if (SystemClock.uptimeMillis() - lastTouch > TAP_WINDOW_MS) return
        val hardKeyboard = resources.configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        if (text && hardKeyboard) return
        if (castController.view != null) setProxyKeyboard(text) else lorieView.setKeyboardVisible(text)
    }

    /**
     * What a desktop session's taskbar, Start menu and icons do. The window keeps only what it
     * alone can: focus, flags, the X view and Android's file pickers.
     */
    private val desktop: com.daryan.tessera.desktop.DesktopController by lazy {
        com.daryan.tessera.desktop.DesktopController(
            activity = this,
            scope = lifecycleScope,
            tag = { sessionTag },
            appId = { appId },
            sessions = container.sessions,
            launcherApps = container.launcherApps,
            shellView = { shell },
            host = object : com.daryan.tessera.desktop.DesktopController.Host {
                override fun toggleKeyboard() {
                    if (castController.view != null) setProxyKeyboard(!proxyKeyboardShown) else toggleKeyboardVisibility()
                }

                override fun keepFullscreen() = desktopFullscreen()

                override fun returnFocus() {
                    if (castController.view == null) lorieView.requestFocus()
                }

                override fun scale(): Int = actions.scale()

                override fun setScale(percent: Int?) = actions.setScale(percent)

                override fun openPermissions(appId: String?) {
                    appId?.let(actions::openPermissions)
                }

                override fun close(sessionId: String?) = actions.close(sessionId)

                override fun openWallpaperPicker() {
                    runCatching { pickWallpaper.launch("image/*") }
                }
            },
        )
    }

    private val pickWallpaper: androidx.activity.result.ActivityResultLauncher<String> = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        desktop.onWallpaperPicked(uri)
    }

    /** The desktop's shell over the X view, for taps from the X screen's pointer to reach its dock. */
    private var shell: android.view.View? = null

    /**
     * A hardware keyboard's Super key, as on a desktop: alone, the Start menu; with the arrows,
     * snapping (left, right), maximizing (up) and minimizing (down) the focused window; with D,
     * the desktop; with Tab, every window. It stays out of Linux's way otherwise.
     */
    private var superAlone = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isDesktop && desktopKey(event)) return true
        if (backKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    /** What the press of Back now held was sent as, so its release goes the same way. */
    private var backSent: BackAction? = null

    /**
     * The phone's Back as a key for the app, when the app has asked for one (#40). A keyboard
     * that's up takes Back before this sees it, and closes; so does a panel or menu over the app
     * (a BackHandler). A mouse's Back stays the right-click Termux:X11 makes it.
     */
    private fun backKey(e: KeyEvent): Boolean {
        if (e.keyCode != KeyEvent.KEYCODE_BACK) return false
        if (e.action == KeyEvent.ACTION_UP) {
            val sent = backSent ?: return false
            backSent = null
            sendBack(sent, false)
            return true
        }
        if (e.action != KeyEvent.ACTION_DOWN) return false
        if (e.repeatCount > 0) return backSent != null
        if (e.isFromSource(InputDevice.SOURCE_MOUSE) || castController.view != null || !lorieView.connected()) return false
        if (onBackPressedDispatcher.hasEnabledCallbacks()) return false
        val action = appId?.let { X11Back.forApp(this, it) } ?: return false
        if (action == BackAction.KEYBOARD) return false
        backSent = action
        sendBack(action, true)
        return true
    }

    private fun sendBack(action: BackAction, down: Boolean) {
        when (action) {
            BackAction.ESCAPE -> lorieView.sendKeyEvent(0, KeyEvent.KEYCODE_ESCAPE, down)
            // Linux's KEY_BACK (158), which X knows as XF86Back.
            BackAction.BROWSER_BACK -> lorieView.sendKeyEvent(158, 0, down)
            BackAction.KEYBOARD -> Unit
        }
    }

    private fun desktopKey(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_META_LEFT || e.keyCode == KeyEvent.KEYCODE_META_RIGHT) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) superAlone = true
            else if (e.action == KeyEvent.ACTION_UP && superAlone) {
                superAlone = false
                desktop.shortcuts.tryEmit(DesktopShortcut.START)
            }
            return true
        }
        if (!e.isMetaPressed) return false
        superAlone = false
        if (e.action != KeyEvent.ACTION_DOWN) return true
        val windows = desktop.session.value?.windows ?: return true
        val active = windows.active.takeIf { a -> windows.main.any { it.id == a } }
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> active?.let { desktop.snap(it, left = true) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> active?.let { desktop.snap(it, left = false) }
            KeyEvent.KEYCODE_DPAD_UP -> active?.let(desktop::toggleMaximize)
            KeyEvent.KEYCODE_DPAD_DOWN -> active?.let(desktop::minimize)
            KeyEvent.KEYCODE_D -> desktop.shortcuts.tryEmit(DesktopShortcut.SHOW_DESKTOP)
            KeyEvent.KEYCODE_TAB -> desktop.shortcuts.tryEmit(DesktopShortcut.OVERVIEW)
            else -> return false
        }
        return true
    }

    /** A tap on a Linux notification, or one of its buttons: the app hears which. */
    private fun takeNotificationAction(intent: Intent?) {
        val action = intent?.getStringExtra(LinuxNotifier.ACTION_EXTRA) ?: return
        val id = intent.getIntExtra(LinuxNotifier.ID_EXTRA, -1)
        intent.removeExtra(LinuxNotifier.ACTION_EXTRA)
        val session = sessionTag?.let { container.sessions.forWindowTag(it) } ?: return
        if (id >= 0) container.sessions.notificationAction(session.session.id, id, action)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeNotificationAction(intent)
    }

    /** What the floating button can do to this window and its app. */
    private val actions = object : X11Actions {
        override fun toggleKeyboard() {
            if (castController.view != null) setProxyKeyboard(!proxyKeyboardShown) else toggleKeyboardVisibility()
        }

        override fun click(button: MouseButton) {
            // Relative (0, 0): click where the pointer already is, i.e. where you last touched.
            input.sendMouseEvent(0f, 0f, button.stub, true, true)
            input.sendMouseEvent(0f, 0f, button.stub, false, true)
        }

        override fun press(button: MouseButton, down: Boolean) = input.sendMouseEvent(0f, 0f, button.stub, down, true)

        override fun move(dx: Float, dy: Float) = input.sendMouseEvent(dx, dy, InputStub.BUTTON_UNDEFINED, false, true)

        override fun scroll(dx: Float, dy: Float) = input.sendMouseWheelEvent(dx, dy)

        override fun keys(vararg keyCodes: Int) {
            // Press in order, release in reverse: Ctrl+C is Ctrl down, C down, C up, Ctrl up.
            keyCodes.forEach { input.sendKeyEvent(0, it, true) }
            keyCodes.reversed().forEach { input.sendKeyEvent(0, it, false) }
        }

        override fun key(keyCode: Int, down: Boolean) {
            input.sendKeyEvent(0, keyCode, down)
        }

        override fun backAction(): BackAction = appId?.let { X11Back.forApp(this@X11Window, it) } ?: BackAction.KEYBOARD

        override fun setBackAction(action: BackAction) {
            appId?.let { X11Back.set(this@X11Window, it, action) }
        }

        override fun gameControls(): Boolean = appId?.let { GameControlsPrefs.on(this@X11Window, it) } ?: false

        override fun setGameControls(on: Boolean) {
            appId?.let { GameControlsPrefs.set(this@X11Window, it, on) }
        }

        override val cast: StateFlow<CastState?> get() = castController.state
        override val castTargets: StateFlow<List<CastTarget>> get() = castController.targets
        override fun startCast(displayId: Int) = castController.startCast(displayId)
        override fun stopCast() = castController.endCast()

        override fun wirelessDisplays() {
            // Android's own cast screen connects wireless displays; once connected, they're listed.
            val tries = listOf(Intent("android.settings.CAST_SETTINGS"), Intent(Settings.ACTION_WIRELESS_SETTINGS))
            tries.firstOrNull { runCatching { startActivity(it) }.isSuccess }
        }

        override fun windows(): List<XWindow> =
            sessionTag?.let { container.sessions.forWindowTag(it) }?.windows?.main.orEmpty()

        override fun showWindow(id: Long) {
            val session = sessionTag?.let { container.sessions.forWindowTag(it) } ?: return
            container.sessions.activateWindow(session.session.id, id)
        }

        override val usbDevices: StateFlow<List<UsbEntry>> get() = usb.devices

        override fun setTouchMode(mode: TouchMode) {
            appId?.let { X11Input.setForApp(this@X11Window, it, mode) } ?: X11Input.setMode(this@X11Window, mode)
        }

        override fun ownTouchMode(): Boolean = appId?.let { X11Input.forApp(this@X11Window, it) } != null

        override fun resetTouchMode() {
            appId?.let { X11Input.setForApp(this@X11Window, it, null) }
        }

        override fun touchMode(): TouchMode = X11Input.mode(this@X11Window)

        override fun setLongPressRightClick(on: Boolean) = X11Input.setLongPressRightClick(this@X11Window, on)

        override fun longPressRightClick(): Boolean = X11Input.longPressRightClick(this@X11Window)

        override fun scale(): Int {
            val session = sessionTag?.let { container.sessions.forWindowTag(it) }
            session?.session?.uiScale?.let { return container.sessions.liveScale(session.session.id) ?: it }
            return appId?.let { X11Scale.forApp(this@X11Window, it) } ?: X11Scale.default(this@X11Window)
        }

        override fun defaultScale(): Int = X11Scale.default(this@X11Window)

        override fun setScale(percent: Int?) {
            val id = appId ?: return
            val session = sessionTag?.let { container.sessions.forWindowTag(it) }
            // At full resolution the slider is only for now: keeping a size is applying it.
            if (session?.session?.uiScale != null) {
                container.sessions.setLiveScale(session.session.id, percent)
                applyScale()
                return
            }
            X11Scale.set(this@X11Window, id, percent)
            applyScale()
            // A desktop's title bars are drawn in X pixels: redrawn for the new scale once the
            // slider rests, they keep their size on the phone.
            if (session?.app?.desktop == true) {
                rescale?.cancel()
                rescale = lifecycleScope.launch {
                    kotlinx.coroutines.delay(400)
                    container.sessions.rescaleDesktop(session.session.id)
                }
            }
        }

        override fun runningUiScale(): Int? = sessionTag?.let { container.sessions.forWindowTag(it) }?.session?.uiScale

        override fun restartAtScale(percent: Int, how: ScaleRestart) {
            val running = sessionTag?.let { container.sessions.forWindowTag(it) } ?: return
            val id = running.app.id
            if (how != ScaleRestart.THIS_SESSION) {
                X11Scale.set(this@X11Window, id, percent)
                X11Scale.setFullResolution(this@X11Window, id, how == ScaleRestart.ALWAYS)
            }
            // The application's context: this window closes with its session.
            val app = application
            container.sessions.restart(running.session.id, percent.takeIf { how == ScaleRestart.THIS_SESSION }) {
                app.startActivity(
                    Intent(app, com.daryan.tessera.MainActivity::class.java)
                        .setAction(com.daryan.tessera.MainActivity.ACTION_LAUNCH_APP)
                        .putExtra(com.daryan.tessera.MainActivity.EXTRA_APP_ID, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }

        override fun openPermissions(appId: String) {
            (application as LauncherApplication).container.showAppRequests.value = appId
            startActivity(Intent(this@X11Window, com.daryan.tessera.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        override fun brightnessBehind(area: Rect, result: (Float) -> Unit) {
            val view = lorieView
            // Only for what's on the phone, while it's in front and drawing.
            if (cast != null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            if (view.width == 0 || !view.holder.surface.isValid) return
            val at = IntArray(2).also(view::getLocationInWindow)
            val src = Rect(area).apply { offset(-at[0], -at[1]) }
            if (!src.intersect(0, 0, view.width, view.height)) return
            // A few pixels are enough: the copy is scaled down to fit.
            val sample = Bitmap.createBitmap(4, 12, Bitmap.Config.ARGB_8888)
            PixelCopy.request(view, src, sample, { status ->
                val brightness = if (status == PixelCopy.SUCCESS) luminance(sample) else null
                brightness?.let(result)
                sample.recycle()
            }, Handler(Looper.getMainLooper()))
        }

        override fun displaySettings() {
            startActivity(Intent().setClassName(this@X11Window, "com.termux.x11.LoriePreferences"))
        }

        override fun close(sessionId: String?) {
            val id = windowId
            if (id != null && sessionId != null) {
                // Just this window, the way its own close button would; the task follows.
                container.sessions.closeWindow(sessionId, id)
                return
            }
            sessionId?.let { container.sessions.stop(it) }
            finishAndRemoveTask()
        }
    }
}

private const val TAP_WINDOW_MS = 1500L



/**
 * Average perceived brightness of [bitmap], 0 (black) to 1 (white); null when it holds nothing
 * to go by. A copy of a surface whose pixels carry no alpha comes back fully transparent, with
 * its colors gone, which would read as black.
 */
private fun luminance(bitmap: Bitmap): Float? {
    val pixels = IntArray(bitmap.width * bitmap.height).also { bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height) }
    if (pixels.all { it ushr 24 == 0 }) return null
    return pixels.map { c ->
        (0.2126f * (c shr 16 and 0xff) + 0.7152f * (c shr 8 and 0xff) + 0.0722f * (c and 0xff)) / 255f
    }.average().toFloat()
}

/**
 * What an X11 window's side menu and the trackpad can ask of the session. The pointer and
 * keyboard half is [InputSink], shared with the sinks that drive a PC over USB or Bluetooth, so
 * the trackpad works the same against any of them.
 */
interface X11Actions : com.daryan.tessera.input.InputSink {
    fun toggleKeyboard()
    /** The cast in progress, or null; while there is one, the phone is a trackpad. */
    val cast: StateFlow<CastState?>
    /** Displays there are to cast to, as they come and go. */
    val castTargets: StateFlow<List<CastTarget>>
    fun startCast(displayId: Int)
    fun stopCast()
    /** Opens Android's screen for connecting a wireless display. */
    fun wirelessDisplays()
    /** The app's own windows, to pick which one the cast shows. */
    fun windows(): List<XWindow>
    fun showWindow(id: Long)
    val usbDevices: StateFlow<List<UsbEntry>>
    /** Sets how fingers drive this app, which keeps it as its own ([X11Input.forApp]). */
    fun setTouchMode(mode: TouchMode)
    fun touchMode(): TouchMode
    /** Whether this app has a mode of its own, rather than the one every app starts with. */
    fun ownTouchMode(): Boolean
    /** Back to the mode of apps without their own. */
    fun resetTouchMode()
    fun setLongPressRightClick(on: Boolean)
    fun longPressRightClick(): Boolean
    /** What the phone's Back button does in this app ([X11Back]); kept per app. */
    fun backAction(): BackAction
    fun setBackAction(action: BackAction)
    /** Whether the app shows [com.daryan.tessera.ui.GameControls]; kept per app. */
    fun gameControls(): Boolean
    fun setGameControls(on: Boolean)
    /** The app's scale in percent ([X11Scale]), and the one it would have without its own. */
    fun scale(): Int
    fun defaultScale(): Int
    /**
     * Resizes the app's screen to [percent] at once; null resets it. It keeps the size for the
     * app, except at full resolution, where it lasts until the app closes unless [restartAtScale]
     * applies it.
     */
    fun setScale(percent: Int?)
    /** The interface scale the running app started with at full resolution, or null when stretched. */
    fun runningUiScale(): Int?
    /** Closes the app and starts it again at [percent], the way [how] says. */
    fun restartAtScale(percent: Int, how: ScaleRestart)
    fun openPermissions(appId: String)
    fun displaySettings()
    fun close(sessionId: String?)
    /**
     * How bright the app's picture is in [area] (window pixels), 0 to 1, given to [result] when
     * it's known; nothing comes back while the picture isn't on the phone.
     */
    fun brightnessBehind(area: Rect, result: (Float) -> Unit)

    companion object {
        /** Key combinations the button offers, in Android key codes. */
        val SHORTCUTS = listOf(
            "Esc" to intArrayOf(KeyEvent.KEYCODE_ESCAPE),
            "Enter" to intArrayOf(KeyEvent.KEYCODE_ENTER),
            "Tab" to intArrayOf(KeyEvent.KEYCODE_TAB),
            "Ctrl+C" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_C),
            "Ctrl+V" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_V),
            "Ctrl+Z" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_Z),
            "Ctrl+A" to intArrayOf(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_A),
            "Alt+Tab" to intArrayOf(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_TAB),
            "Alt+F4" to intArrayOf(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_F4),
            "F11" to intArrayOf(KeyEvent.KEYCODE_F11),
            "←" to intArrayOf(KeyEvent.KEYCODE_DPAD_LEFT),
            "→" to intArrayOf(KeyEvent.KEYCODE_DPAD_RIGHT),
            "↑" to intArrayOf(KeyEvent.KEYCODE_DPAD_UP),
            "↓" to intArrayOf(KeyEvent.KEYCODE_DPAD_DOWN),
        )
    }
}
