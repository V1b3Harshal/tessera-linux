// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.browser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONTokener
import java.util.Collections
import kotlin.coroutines.resume

/**
 * The in-app surfaces an agent can drive, and the tab activity that owns them.
 *
 * Every tab in [WebSurfaceActivity] registers one [Surface]: a web UI or a Linux display. The
 * registry is keyed by the same tab id the user sees, so `web.*` calls name the tab they mean and
 * default to the active one. Tools are thin wrappers over these methods, so what an agent does is
 * exactly what a finger does.
 */
object WebBrowser {
    /** The live WebView of one tab, plus the actions only the activity can perform. */
    class Surface(
        val id: String,
        /** `web` for a local web UI, `display` for a noVNC Linux screen. */
        val kind: String,
        val view: WebView,
        val openExternal: (String) -> Unit,
        val close: () -> Unit,
        val activate: () -> Unit,
        /** The tab's own label; for a display there is no page title to read. */
        val title: () -> String,
        /** The page address the tab is on, read from its state on the main thread. */
        val url: () -> String,
        val zoomTo: suspend (scale: Float?, by: Float?, fit: Boolean) -> Float,
        val zoomNow: suspend () -> Float,
    ) {
        private val lines = ArrayDeque<String>()

        /** Counts finished page loads, so a tool can wait for the one it started. */
        @Volatile
        var loads: Int = 0
            private set

        fun pageFinished() {
            loads += 1
        }

        fun console(level: String, message: String, line: Int) {
            synchronized(lines) {
                if (lines.size >= 300) lines.removeFirst()
                lines.addLast("$level: $message" + if (line > 0) " @$line" else "")
            }
        }

        fun consoleLines(): List<String> = synchronized(lines) { lines.toList() }

        fun clearConsole() = synchronized(lines) { lines.clear() }
    }

    /** The calls only [WebSurfaceActivity] can answer: tabs live in its composition. */
    interface Host {
        /** Adds a tab and returns its id. Creation is posted on the main thread. */
        fun addTab(url: String, kind: String, title: String?, user: String?, pass: String?): String

        fun closeTab(id: String)

        fun activateTab(id: String)

        /** Brings the browser window to the front without adding a tab. */
        fun bringToFront()
    }

    @Volatile
    var host: Host? = null

    private val entries = Collections.synchronizedMap(LinkedHashMap<String, Surface>())

    @Volatile
    private var active: String? = null

    /** Last page a tool or the user navigated to, so a closed browser can be reopened there. */
    @Volatile
    var lastUrl: String? = null

    fun attach(surface: Surface) {
        entries[surface.id] = surface
        active = surface.id
        lastUrl = surface.view.url?.takeUnless { it.startsWith("chrome-error:") } ?: lastUrl
    }

    fun detach(surface: Surface) {
        entries.remove(surface.id)
        if (active == surface.id) active = all().lastOrNull()?.id
    }

    fun activate(id: String) {
        if (entries.containsKey(id)) active = id
    }

    fun isOpen(): Boolean = active != null && entries.containsKey(active)

    fun all(): List<Surface> = entries.values.toList()

    fun activeId(): String? = active

    /** The tab with [id], the active tab when [id] is null, or a clear error an agent can act on. */
    fun surface(id: String? = null): Surface {
        if (entries.isEmpty()) throw IllegalStateException("No browser is open. Call web.navigate with a URL first.")
        val chosen = id ?: active ?: entries.values.last().id
        return entries[chosen] ?: throw IllegalArgumentException(
            "No tab '$chosen'. Open tabs: ${all().joinToString { it.id }}",
        )
    }

    fun surfaceOrNull(id: String? = null): Surface? = runCatching { surface(id) }.getOrNull()

    /** Runs [block] on the main thread with the chosen tab's WebView. */
    suspend fun <T> onView(selected: Surface = surface(), block: suspend (Surface) -> T): T =
        withContext(Dispatchers.Main.immediate) { block(selected) }

    /**
     * Evaluates JavaScript and returns its value, decoded from the JSON string WebView hands
     * back. Strings come back as strings, objects as [org.json.JSONObject], null as null.
     */
    suspend fun eval(js: String, selected: Surface = surface()): Any? = onView(selected) { s ->
        val raw = suspendCancellableCoroutine { cont ->
            s.view.evaluateJavascript(js) { value -> cont.resume(value) }
        }
        runCatching { JSONTokener(raw).nextValue() }.getOrNull()
    }

    /** The page as the user sees it: tab, URL, title, scroll position and document size. */
    suspend fun state(selected: Surface = surface()): Map<String, Any?> {
        val js = """
            (() => ({
              url: location.href,
              title: document.title,
              ready: document.readyState,
              scrollX: window.scrollX,
              scrollY: window.scrollY,
              width: Math.max(document.documentElement ? document.documentElement.scrollWidth : 0, window.innerWidth),
              height: Math.max(document.documentElement ? document.documentElement.scrollHeight : 0, window.innerHeight)
            }))()
        """.trimIndent()
        val value = eval(js, selected)
        val obj = value as? org.json.JSONObject
        // An error page's location is chrome-error://; report the URL that failed instead.
        val pageUrl = obj?.optString("url")?.takeIf { it.isNotBlank() && !it.startsWith("chrome-error:") }
        val zoom = runCatching { selected.zoomNow() }.getOrDefault(1f)
        return buildMap {
            put("tab", selected.id)
            put("kind", selected.kind)
            put("zoom", zoom)
            put("url", pageUrl ?: lastUrl ?: runCatching { onView(selected) { it.view.url } }.getOrNull())
            put("title", obj?.optString("title"))
            put("ready", obj?.optString("ready"))
            put("scrollX", obj?.optInt("scrollX"))
            put("scrollY", obj?.optInt("scrollY"))
            put("width", obj?.optInt("width"))
            put("height", obj?.optInt("height"))
        }
    }

    /**
     * A finger tap at view pixels (the same space as [screenshot]), for pages and noVNC alike.
     * A long hold becomes a long-press; noVNC sees the remote press for the same time.
     */
    suspend fun tap(selected: Surface = surface(), x: Float, y: Float, holdMs: Long = 40) = onView(selected) { s ->
        val v = s.view
        val start = SystemClock.uptimeMillis()
        val px = x.coerceIn(0f, (v.width - 1).coerceAtLeast(0).toFloat())
        val py = y.coerceIn(0f, (v.height - 1).coerceAtLeast(0).toFloat())
        dispatchTouch(v, MotionEvent.ACTION_DOWN, px, py, start, start)
        if (holdMs > 0) kotlinx.coroutines.delay(holdMs.coerceAtMost(5_000))
        dispatchTouch(v, MotionEvent.ACTION_UP, px, py, start, SystemClock.uptimeMillis())
    }

    /**
     * Drags one finger from one view pixel to another. A page scrolls, a noVNC screen pans or
     * drags, and a slow short drag acts like a human swipe rather than a fling.
     */
    suspend fun swipe(
        selected: Surface = surface(),
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = 240,
    ) = onView(selected) { s ->
        val v = s.view
        val maxX = (v.width - 1).coerceAtLeast(0).toFloat()
        val maxY = (v.height - 1).coerceAtLeast(0).toFloat()
        val x1 = fromX.coerceIn(0f, maxX)
        val y1 = fromY.coerceIn(0f, maxY)
        val x2 = toX.coerceIn(0f, maxX)
        val y2 = toY.coerceIn(0f, maxY)
        val duration = durationMs.coerceIn(1, 10_000)
        val steps = (duration / 16).coerceIn(1, 120).toInt()
        val start = SystemClock.uptimeMillis()
        dispatchTouch(v, MotionEvent.ACTION_DOWN, x1, y1, start, start)
        var last = start
        for (i in 1..steps) {
            kotlinx.coroutines.delay(duration / steps)
            val t = i.toFloat() / steps
            val at = start + duration * i / steps
            dispatchTouch(v, MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, start, at)
            last = at
        }
        dispatchTouch(v, MotionEvent.ACTION_UP, x2, y2, start, maxOf(last, SystemClock.uptimeMillis()))
    }

    private fun dispatchTouch(view: WebView, action: Int, x: Float, y: Float, downTime: Long, eventTime: Long) {
        val event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
        event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)
        view.dispatchTouchEvent(event)
        event.recycle()
    }

    /** A bitmap of the visible page, drawn on the main thread. */
    suspend fun screenshot(selected: Surface = surface()): Bitmap = onView(selected) { s ->
        val w = s.view.width.coerceAtLeast(1)
        val h = s.view.height.coerceAtLeast(1)
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap ->
            s.view.draw(Canvas(bitmap))
        }
    }

    /** Runs [script] once a selector matches; null [script] only waits for it. */
    suspend fun waitFor(
        selector: String,
        timeoutMs: Long,
        script: String? = null,
        selected: Surface = surface(),
    ): Boolean {
        val quoted = org.json.JSONObject.quote(selector)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = eval("!!document.querySelector($quoted)", selected) == true
            if (found) {
                if (script != null) eval(script, selected)
                return true
            }
            kotlinx.coroutines.delay(100)
        }
        return false
    }

    /** Waits until the page reports `document.readyState === "complete"`, or the timeout. */
    suspend fun awaitReady(selected: Surface = surface(), timeoutMs: Long = 10_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val ready = eval("document.readyState", selected) == "complete"
            if (ready) return true
            kotlinx.coroutines.delay(100)
        }
        return false
    }

    /**
     * Waits for the next page load to finish. [after] is the tab's load count before the
     * navigation was started, so a page that is still complete from before doesn't count.
     */
    suspend fun awaitLoad(selected: Surface, after: Int, timeoutMs: Long = 15_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (selected.loads > after) {
                if (eval("document.readyState", selected) == "complete") return true
            }
            kotlinx.coroutines.delay(100)
        }
        return false
    }

    /** Waits for [id] to appear in the registry, for a tab the activity is still creating. */
    suspend fun awaitSurface(id: String, timeoutMs: Long = 6_000): Surface {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            surfaceOrNull(id)?.let { return it }
            kotlinx.coroutines.delay(50)
        }
        throw IllegalStateException("Tab '$id' didn't open")
    }
}
