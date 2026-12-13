// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.desktop

import android.app.Activity
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.drawable.toBitmap
import com.daryan.tessera.container.DesktopEvent
import com.daryan.tessera.container.DesktopItem
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.container.RunningSession
import com.daryan.tessera.container.SessionManager
import com.daryan.tessera.container.X11Server
import com.daryan.tessera.ui.DesktopActions
import com.daryan.tessera.ui.DesktopShortcut
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/**
 * A desktop session's taskbar, Start menu, icons and background: what [DesktopActions] asks of
 * the window, answered from the session and a few files instead of from the activity.
 *
 * The window keeps the Android side it alone can do (the picture picker, the X view's focus, the
 * window flags); everything a desktop *is* lives here, so the shell's taps and the helper's
 * events meet in one place.
 */
internal class DesktopController(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val tag: () -> String?,
    private val appId: () -> String?,
    private val sessions: SessionManager,
    private val launcherApps: StateFlow<List<PermissionManifest>>,
    /** The Compose shell over the X view, for taps from the X pointer to reach its dock. */
    private val shellView: () -> View?,
    private val host: Host,
) : DesktopActions {
    /** The parts of the window only the activity has: its controls, focus and file picker. */
    interface Host {
        fun toggleKeyboard()
        fun keepFullscreen()
        fun returnFocus()
        fun scale(): Int
        fun setScale(percent: Int?)
        fun openPermissions(appId: String?)
        fun close(sessionId: String?)
        /** Android's picture picker, for the desktop background. */
        fun openWallpaperPicker()
    }

    private val wallpaper = WallpaperStore(activity.filesDir)

    /** The desktop shell's part of a mouse, from [mouseArea], in the shell's pixels. */
    @Volatile private var shellMouse = false
    @Volatile private var mouseDock = androidx.compose.ui.geometry.Rect.Zero
    @Volatile private var mouseEverywhere = false

    /** Whether the shell has asked for any of the mouse at all. */
    val shellActive: Boolean get() = shellMouse

    /** Whether a point in the shell's pixels is over the part it asked for. */
    fun shellHas(x: Float, y: Float): Boolean =
        shellMouse && (mouseEverywhere || mouseDock.contains(Offset(x, y)))

    /** A picture from Android's picker, if it could be read and saved. */
    fun onWallpaperPicked(uri: Uri?) {
        uri ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { activity.contentResolver.openInputStream(uri)?.let(wallpaper::save) ?: false }.getOrDefault(false)
            }
            if (!ok) Toast.makeText(activity, "Couldn't use that picture", Toast.LENGTH_SHORT).show()
        }
    }

    override val session: StateFlow<RunningSession?> = sessions.sessions
        .map { list -> list.firstOrNull { X11Server.windowTag(it.session) == tag() } }
        .stateIn(scope, SharingStarted.Eagerly, tag()?.let { sessions.forWindowTag(it) })
    override val apps: StateFlow<List<PermissionManifest>> get() = launcherApps
    private val id get() = session.value?.session?.id
    private val desktop get() = id?.let { sessions.desktop(it) }
    private val prefs = activity.getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE)
    private fun list(key: String) = prefs.getString(key, null)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
    private fun keep(key: String, ids: List<String>) = prefs.edit().putString(key, ids.joinToString("\n")).apply()

    // A new desktop's dock starts empty: apps join it as they open, and stay when pinned.
    override val pins = MutableStateFlow(list(KEY_PINS))

    override fun setPinned(appId: String, pinned: Boolean) {
        pins.value = if (pinned) (pins.value - appId) + appId else pins.value - appId
        keep(KEY_PINS, pins.value)
    }

    override val recent = MutableStateFlow(list(KEY_RECENT))
    override val lastOpen: List<String> = list(KEY_LAST_OPEN)

    override fun rememberOpen(appIds: List<String>) {
        if (appIds.isNotEmpty()) keep(KEY_LAST_OPEN, appIds)
    }

    /** Command-line apps get a terminal of their own in the desktop. */
    private fun argv(app: PermissionManifest) = if (app.gui) app.exec else listOf("x-terminal-emulator", "-e") + app.exec

    override fun launch(app: PermissionManifest): Boolean = when {
        app.flatpak != null -> id?.let { sessions.launchFlatpakInDesktop(it, app) } ?: false
        else -> desktop?.launch(argv(app)) ?: false
    }.also { ok ->
        if (ok) {
            recent.value = (listOf(app.id) + (recent.value - app.id)).take(RECENT_COUNT)
            keep(KEY_RECENT, recent.value)
        }
    }

    override fun openTerminal(): Boolean = desktop?.launch(listOf("x-terminal-emulator")) ?: false

    // The file manager the desktop has, at home; xdg-open finds it.
    // Thunar, the desktop's file manager; whatever opens folders where it isn't installed.
    override fun openFiles(): Boolean = desktop?.launch(
        listOf("sh", "-c", "command -v thunar >/dev/null && exec thunar \"\$HOME\"; exec xdg-open \"\$HOME\""),
    ) ?: false

    override fun makeFolder(): Boolean = desktop?.makeFolder("New folder") ?: false

    private fun items(): List<DesktopItem> = session.value?.desktopItems.orEmpty()

    override fun open(item: DesktopItem) { desktop?.open(item.path) }

    // A Flathub app's shortcut opens through Tessera (by its id), which gives it its root;
    // run from inside Linux, it says so.
    override fun addToDesktop(app: PermissionManifest): Boolean = desktop?.addShortcut(
        app.id, app.name,
        if (app.flatpak != null) listOf("echo", "${app.name} opens from Tessera's desktop") else argv(app),
    ) ?: false

    override fun removeFromDesktop(item: DesktopItem) { desktop?.remove(item.path) }

    override suspend fun importDropped(uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        val desktop = desktop ?: return@withContext 0
        uris.count { uri ->
            runCatching {
                val name = activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: uri.lastPathSegment ?: "Dropped file"
                activity.contentResolver.openInputStream(uri)!!.use { desktop.import(name, it) }
            }.getOrDefault(false)
        }
    }

    override fun activate(windowId: Long) { id?.let { sessions.activateWindow(it, windowId) } }
    override fun minimize(windowId: Long) { id?.let { sessions.minimizeWindow(it, windowId) } }
    override fun toggleMaximize(windowId: Long) { id?.let { sessions.toggleMaximizeWindow(it, windowId) } }
    override fun snap(windowId: Long, left: Boolean) { id?.let { sessions.snapWindow(it, windowId, left) } }
    override fun close(windowId: Long) { id?.let { sessions.closeWindow(it, windowId) } }
    override fun showWorkspace(n: Int) { id?.let { sessions.showWorkspace(it, n) } }
    override fun moveToWorkspace(windowId: Long, n: Int) { id?.let { sessions.moveToWorkspace(it, windowId, n) } }
    override fun reserve(left: Boolean, px: Int): Boolean = desktop?.reserve(left, px) ?: false

    override fun mouseArea(dock: androidx.compose.ui.geometry.Rect, everything: Boolean) {
        mouseDock = dock
        if (everything != mouseEverywhere || !shellMouse) desktop?.cover(everything)
        mouseEverywhere = everything
        shellMouse = true
    }

    override val customWallpaper: StateFlow<Boolean> get() = wallpaper.custom
    override val wallpaperVersion: StateFlow<Int> get() = wallpaper.version

    override fun pickWallpaper() {
        runCatching { host.openWallpaperPicker() }
    }

    override fun usePhoneWallpaper() {
        wallpaper.clear()
    }

    /** The background as last read (the user's picture or the phone's wallpaper), and why. */
    private var background: Pair<String, Bitmap?>? = null
    /** The background as the desktop's helper has it, for the icons to be laid over; and for which screen. */
    private var sent: Pair<String, Bitmap>? = null

    override suspend fun wallpaper(
        width: Int,
        height: Int,
        top: Int,
        bottom: Int,
        icons: Bitmap?,
        places: Map<String, Rect>,
        viewWidth: Int,
        viewHeight: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        val desktop = desktop ?: return@withContext false
        // The user's own picture, else the phone's wallpaper (reading it takes the storage
        // permission), else a gradient in the theme's colors.
        val key = "${id}:${wallpaper.version.value}:${width}x$height:$top:$bottom"
        val picture = background?.takeIf { it.first == key }?.second ?: run {
            val read = wallpaper.load(width, height) ?: runCatching {
                @Suppress("MissingPermission")
                WallpaperManager.getInstance(activity).drawable?.toBitmap()
            }.getOrNull()
            background = key to read
            read
        }
        // The whole screen only when the background changed; the icons are a strip of it.
        val paper = sent?.takeIf { it.first == key }?.second
            ?: desktop.paper(picture ?: gradientWallpaper(top, bottom), width, height)?.also { fresh ->
                sent?.second?.recycle()
                sent = key to fresh
            }
            ?: return@withContext false
        // A picture of the view may come as a hardware bitmap, which a canvas can't draw.
        val overlay = icons?.copy(Bitmap.Config.ARGB_8888, false)
        val sx = width.toFloat() / viewWidth.coerceAtLeast(1)
        val sy = height.toFloat() / viewHeight.coerceAtLeast(1)
        val spots = places.mapValues { (_, r) ->
            Rect((r.left * sx).toInt(), (r.top * sy).toInt(), (r.right * sx).toInt(), (r.bottom * sy).toInt())
        }
        // Where the icons are, and a little more for their labels' shadows.
        val area = spots.values.fold(null as Rect?) { acc, r -> acc?.apply { union(r) } ?: Rect(r) }
            ?.apply { inset(-(8 * sx).toInt(), -(8 * sy).toInt()) }
        desktop.icons(paper, overlay, area, spots).also { overlay?.recycle() }
    }

    override val iconMenu = MutableStateFlow<DesktopEvent?>(null)

    override fun dismissIconMenu() { iconMenu.value = null }

    /**
     * A tap on a desktop icon (opened here, so Flathub apps get their root), a menu
     * request, or a tap the X screen's own pointer made in the dock's room: the dock
     * gets it as a touch where it was.
     */
    fun onIconEvent(event: DesktopEvent) {
        if (event.dock) return tapDock(event.x, event.y)
        if (event.menu) {
            iconMenu.value = event
            return
        }
        val item = items().firstOrNull { it.path == event.path } ?: return
        val app = apps.value.firstOrNull { it.id == item.app }.takeIf { item.isShortcut }
        if (app != null) launch(app) else open(item)
    }

    private fun tapDock(x: Int, y: Int) {
        val view = shellView() ?: return
        val screen = session.value?.windows?.screen?.takeIf { it.size == 2 && it[0] > 0 } ?: return
        val ratio = view.width.toFloat() / screen[0]
        val at = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val e = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, x * ratio, y * ratio, 0)
            e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            view.dispatchTouchEvent(e)
            e.recycle()
        }
    }

    override val shortcuts = kotlinx.coroutines.flow.MutableSharedFlow<DesktopShortcut>(extraBufferCapacity = 4)

    override fun toggleKeyboard() = host.toggleKeyboard()
    override fun keepFullscreen() = host.keepFullscreen()
    override fun returnFocus() = host.returnFocus()
    override fun scale(): Int = host.scale()
    override fun setScale(percent: Int?) = host.setScale(percent)
    override fun openSettings() { host.openPermissions(appId()) }
    override fun end() = host.close(id)}

private const val DESKTOP_PREFS = "desktop"
private const val KEY_PINS = "dock_pins"
private const val KEY_RECENT = "recent_apps"
private const val KEY_LAST_OPEN = "last_open"
private const val RECENT_COUNT = 6
/** A soft gradient for a desktop's background, where the phone's wallpaper can't be read. */
private fun gradientWallpaper(top: Int, bottom: Int): Bitmap =
    Bitmap.createBitmap(270, 540, Bitmap.Config.ARGB_8888).also { b ->
Canvas(b).drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 0f, 540f, top, bottom, Shader.TileMode.CLAMP) })
    }
