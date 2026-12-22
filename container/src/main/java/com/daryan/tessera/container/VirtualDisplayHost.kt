// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.VirtualDisplayConfig
import android.media.Image
import android.media.ImageReader
import android.os.Binder
import android.os.Bundle
import android.os.HandlerThread
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * The virtual-display side of [PrivilegedService]: creates a private display on the platform's
 * `IDisplayManager` binder with an `ImageReader` surface, launches and drives apps on it through
 * accessibility and `IInputManager`, captures frames, and releases it.
 *
 * Every piece of state lives in the privileged service process because the platform ties a virtual
 * display to the binder that created it; the app only holds the returned display id. Display 0 is
 * the user's own screen and is refused by every operation here, not just at the tool edge.
 *
 * The transaction codes are resolved from each platform's `Stub` class instead of being hardcoded,
 * and the binder calls are the ones AOSP's own `DisplayManagerGlobal` / `InputManagerGlobal` make;
 * the shell-style binder recipes follow Shizuku-Next (Apache-2.0, see THIRD_PARTY_NOTICES).
 */
internal class VirtualDisplayHost {
    private val lock = Any()
    private val displays = LinkedHashMap<Int, OwnedDisplay>()
    private var automation: UiAutomation? = null
    private var displayApi: DisplayApi? = null
    private var inputApi: InputApi? = null

    init {
        ensureMainLooper()
        exemptHiddenApis()
    }

    // ---- public operations (binder entry points) -------------------------------------------

    /** Creates and immediately releases a tiny virtual display so `device.profile` can report support. */
    fun probe(): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val width = PROBE_WIDTH
            val height = PROBE_HEIGHT
            val density = PROBE_DENSITY
            val created = createLocked(width, height, density)
            displays[created.id] = created
            val id = created.id
            try {
                releaseLocked(id)
            } catch (t: Throwable) {
                // Cleanup after a successful create must still remove local ownership.
                displays.remove(id)
                runCatching { created.reader.close() }
                throw t
            }
            ok {
                putInt(KEY_DISPLAY, id)
                putInt(KEY_WIDTH, width)
                putInt(KEY_HEIGHT, height)
                putInt(KEY_DENSITY, density)
                putBoolean(KEY_RELEASED, true)
            }
        }
    }

    fun create(width: Int, height: Int, density: Int): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            validateSize(width, height, density)
            val created = createLocked(width, height, density)
            displays[created.id] = created
            ok {
                putInt(KEY_DISPLAY, created.id)
                putInt(KEY_WIDTH, created.width)
                putInt(KEY_HEIGHT, created.height)
                putInt(KEY_DENSITY, created.density)
            }
        }
    }

    fun launch(displayId: Int, rawComponent: String): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            val component = resolveComponent(rawComponent)
            val targetPackage = component.substringBefore('/')
            val before = readDisplayTops()
            val existing = readDisplayTasks().firstOrNull {
                it.displayId == display.id && it.packageName == targetPackage
            }
            var resumed = false
            var resumedTask = 0
            var previousTop = ""
            var merged = ""
            var delivered = false
            var resumeRoute = ""
            if (existing != null) {
                previousTop = existing.component
                val routes = ArrayList<String>()
                if (resumeTaskToFront(existing.taskId, display.id)) routes += "startActivityFromRecents"
                routes += "am stack move-task ${existing.taskId} ${existing.rootTaskId}"
                for (route in routes) {
                    if (route.startsWith("am ")) {
                        val move = runCommand(
                            "/system/bin/am", "stack", "move-task",
                            existing.taskId.toString(), existing.rootTaskId.toString(), "true",
                        )
                        val moveText = (move.out + move.err).trim()
                        if (move.code != 0 || START_FAILURE.containsMatchIn(moveText)) continue
                    }
                    if (waitForTop(display.id, component, RESUME_TIMEOUT_MS)) {
                        resumed = true
                        resumedTask = existing.taskId
                        resumeRoute = route
                        merged = "resumed existing task ${existing.taskId} on display ${display.id} via $route at $previousTop"
                        break
                    }
                }
            }
            if (!resumed) {
                val result = runCommand("/system/bin/am", "start", "--display", display.id.toString(), "-n", component)
                merged = (result.out + result.err).trim()
                if (result.code != 0 || START_FAILURE.containsMatchIn(merged)) {
                    throw IllegalStateException("am start failed (exit ${result.code}): ${merged.ifEmpty { "no output" }.take(500)}")
                }
                delivered = DELIVERED_TO_TOP.containsMatchIn(merged)
                waitForTop(display.id, component, PLACEMENT_TIMEOUT_MS)
            }
            val top = topForDisplay(display.id)
            val placed = top != null && (topMatchesComponent(top, component) || delivered || resumed)
            val after = readDisplayTops()
            ok {
                putInt(KEY_DISPLAY, display.id)
                putString(KEY_COMPONENT, component)
                putBoolean(KEY_PLACED, placed)
                putBoolean(KEY_RESUMED, resumed)
                putInt(KEY_RESUMED_TASK, resumedTask)
                putString(KEY_PREVIOUS_TOP, previousTop)
                putString(KEY_TOP, top.orEmpty())
                putString(KEY_ROUTE, if (resumed) resumeRoute else "am start --display")
                putString(KEY_DISPLAY0_BEFORE, before[0].orEmpty())
                putString(KEY_DISPLAY0_AFTER, after[0].orEmpty())
                putString(KEY_OUTPUT, merged.take(1_000))
            }
        }
    }

    fun tree(displayId: Int, maxNodes: Int, timeoutMs: Int): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            val cap = maxNodes.coerceIn(1, MAX_TREE_NODES)
            val timeout = timeoutMs.coerceIn(50, MAX_TREE_TIMEOUT_MS)
            val auto = automationLocked()
            val start = SystemClock.elapsedRealtime()
            var roots: List<AccessibilityNodeInfo> = emptyList()
            while (true) {
                val all = runCatching { auto.getWindowsOnAllDisplays() }.getOrNull()
                val windows: List<AccessibilityWindowInfo>? = all?.get(display.id)
                if (windows != null && windows.isNotEmpty()) {
                    val collected = ArrayList<AccessibilityNodeInfo>(windows.size)
                    for (window in windows) {
                        val root = runCatching { window.root }.getOrNull()
                        if (root != null) collected += root
                    }
                    if (collected.isNotEmpty()) {
                        roots = collected
                        break
                    }
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                if (elapsed >= timeout) break
                SystemClock.sleep(minOf(120L, timeout - elapsed))
            }
            if (roots.isEmpty()) {
                throw IllegalStateException(
                    "no accessibility window appeared on display ${display.id} within ${timeout}ms; " +
                        "the app may still be starting, launch it first or retry with a longer timeoutMs",
                )
            }
            val build = StringBuilder(4096)
            build.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"0\">")
            val count = IntArray(1)
            try {
                for (root in roots) walkNode(root, 0, build, count, cap)
            } finally {
                roots.forEach { runCatching { it.recycle() } }
            }
            build.append("</hierarchy>")
            ok {
                putInt(KEY_DISPLAY, display.id)
                putString(KEY_XML, build.toString())
                putInt(KEY_WINDOWS, roots.size)
                putLong(KEY_WAITED_MS, SystemClock.elapsedRealtime() - start)
            }
        }
    }

    fun tap(displayId: Int, x: Int, y: Int): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            requireInside(display, x, y)
            tapLocked(display, x.toFloat(), y.toFloat())
            ok {
                putInt(KEY_DISPLAY, display.id)
                putInt(KEY_X, x)
                putInt(KEY_Y, y)
                putBoolean(KEY_DISPATCHED, true)
            }
        }
    }

    fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Bundle =
        synchronized(lock) {
            guarded {
                requireServiceIdentity()
                val display = ownedLocked(displayId)
                requireInside(display, x1, y1)
                requireInside(display, x2, y2)
                val duration = durationMs.coerceIn(50, 10_000)
                swipeLocked(display, x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), duration)
                ok {
                    putInt(KEY_DISPLAY, display.id)
                    putInt(KEY_X1, x1)
                    putInt(KEY_Y1, y1)
                    putInt(KEY_X2, x2)
                    putInt(KEY_Y2, y2)
                    putInt(KEY_DURATION_MS, duration)
                    putBoolean(KEY_DISPATCHED, true)
                }
            }
        }

    fun text(displayId: Int, raw: String): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            val value = validateText(raw)
            val auto = automationLocked()
            val node = findEditableNode(auto, display.id, TEXT_FOCUS_WAIT_MS)
            if (node != null) {
                var applied = false
                try {
                    applied = setTextLocked(node, value)
                } finally {
                    runCatching { node.recycle() }
                }
                if (applied) {
                    return@guarded ok {
                        putInt(KEY_DISPLAY, display.id)
                        putString(KEY_ROUTE, "UiAutomation ACTION_SET_TEXT")
                        putBoolean(KEY_DISPATCHED, true)
                        putInt(KEY_LENGTH, value.length)
                    }
                }
            }
            typeByKeyEventsLocked(display.id, value)
            ok {
                putInt(KEY_DISPLAY, display.id)
                putString(KEY_ROUTE, "IInputManager key events")
                putBoolean(KEY_DISPATCHED, true)
                putInt(KEY_LENGTH, value.length)
            }
        }
    }

    fun key(displayId: Int, keyCode: Int): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            if (keyCode !in 1..MAX_KEY_CODE) throw IllegalArgumentException("keyCode must be 1 to $MAX_KEY_CODE")
            val name = keyEventName(keyCode)
            val failures = ArrayList<String>()
            // 1. Direct binder injection through IInputManager.
            var directError = ""
            var dispatched = runCatching {
                val input = inputApiLocked()
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                val okDown = injectLocked(down, display.id, input)
                SystemClock.sleep(30)
                val up = KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                val okUp = injectLocked(up, display.id, input)
                if (!okDown || !okUp) {
                    directError = "direct injection was refused (down=$okDown up=$okUp)"
                    false
                } else {
                    true
                }
            }.getOrElse { error ->
                directError = error.message ?: error.javaClass.simpleName
                false
            }
            var route = "IInputManager.injectInputEvent"
            if (!dispatched) {
                failures += directError
                // 2. `input -d DISPLAY keyevent NAME` runs in the service's shell/root identity.
                val viaInput = runCommand("/system/bin/input", "-d", display.id.toString(), "keyevent", name)
                val inputText = (viaInput.out + viaInput.err).trim()
                if (viaInput.code == 0 && !INPUT_FAILURE.containsMatchIn(inputText)) {
                    dispatched = true
                    route = "input -d ${display.id} keyevent $name"
                } else {
                    failures += "input -d ${display.id} keyevent $name failed (exit ${viaInput.code}): " +
                        inputText.ifEmpty { "no output" }.take(240)
                }
            }
            // 3. HOME can always be expressed as the launcher intent on that display.
            if (!dispatched && keyCode == KeyEvent.KEYCODE_HOME) {
                val home = runCommand(
                    "/system/bin/am", "start", "--display", display.id.toString(),
                    "-a", "android.intent.action.MAIN", "-c", "android.intent.category.HOME",
                )
                val homeText = (home.out + home.err).trim()
                if (home.code == 0 && !START_FAILURE.containsMatchIn(homeText)) {
                    dispatched = true
                    route = "am start --display ${display.id} HOME intent"
                } else {
                    failures += "HOME intent failed (exit ${home.code}): " +
                        homeText.ifEmpty { "no output" }.take(240)
                }
            }
            if (!dispatched) {
                throw IllegalStateException(
                    "couldn't send $name ($keyCode) to display ${display.id}: " +
                        failures.joinToString("; ") +
                        ". Try device.vdisplay press home, dismiss, or launch the app again.",
                )
            }
            ok {
                putInt(KEY_DISPLAY, display.id)
                putInt(KEY_KEY_CODE, keyCode)
                putString(KEY_ROUTE, route)
                putBoolean(KEY_DISPATCHED, true)
            }
        }
    }

    /** Force-stops [rawPackage], or every app task on the owned display when it is blank. */
    fun closeApp(displayId: Int, rawPackage: String): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            val requested = rawPackage.trim()
            if (requested.isNotEmpty() && !PACKAGE_PATTERN.matches(requested)) {
                throw IllegalArgumentException("package must be an Android package name, e.g. com.android.settings")
            }
            val targets = LinkedHashSet<String>()
            if (requested.isNotEmpty()) {
                targets += requested
            } else {
                for (task in readDisplayTasks()) {
                    if (task.displayId == display.id) targets += task.packageName
                }
                if (targets.isEmpty()) {
                    topForDisplay(display.id)?.let { line ->
                        COMPONENT_IN_LINE.find(line)?.let { targets += it.groupValues[1] }
                    }
                }
            }
            if (targets.isEmpty()) {
                throw IllegalStateException(
                    "no app task is running on display ${display.id}; launch an app there first or pass package",
                )
            }
            val outputs = ArrayList<String>()
            for (pkg in targets) {
                val result = runCommand("/system/bin/am", "force-stop", pkg)
                val text = (result.out + result.err).trim()
                if (result.code != 0 || START_FAILURE.containsMatchIn(text)) {
                    throw IllegalStateException(
                        "am force-stop $pkg failed (exit ${result.code}): ${text.ifEmpty { "no output" }.take(400)}",
                    )
                }
                if (text.isNotEmpty()) outputs += "$pkg: ${text.take(200)}"
            }
            val deadline = SystemClock.elapsedRealtime() + CLOSE_TIMEOUT_MS
            var remainingTop: String? = topForDisplay(display.id)
            while (true) {
                val pkg = remainingTop?.let { line ->
                    COMPONENT_IN_LINE.find(line)?.groupValues?.get(1)
                }
                if (pkg == null || pkg !in targets) break
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                SystemClock.sleep(minOf(120L, remaining))
                remainingTop = topForDisplay(display.id)
            }
            val remainingPkg = remainingTop?.let { line -> COMPONENT_IN_LINE.find(line)?.groupValues?.get(1) }
            val stopped = remainingPkg == null || remainingPkg !in targets
            ok {
                putInt(KEY_DISPLAY, display.id)
                putStringArray(KEY_PACKAGES, targets.toTypedArray())
                putBoolean(KEY_STOPPED, stopped)
                putString(KEY_TOP, remainingTop.orEmpty())
                putString(KEY_OUTPUT, outputs.joinToString("; ").take(1_000))
            }
        }
    }

    fun screenshot(displayId: Int, maxDim: Int): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val display = ownedLocked(displayId)
            val limit = maxDim.coerceIn(MIN_SHOT_DIM, MAX_SHOT_DIM)
            val image = acquireLatestLocked(display.reader, FRAME_WAIT_MS)
                ?: throw IllegalStateException("no frame arrived from display ${display.id} within ${FRAME_WAIT_MS}ms")
            try {
                val width = image.width
                val height = image.height
                val tight = copyTightRgba(image)
                val luma = meanLuma(tight)
                var bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(tight))
                val longest = maxOf(width, height)
                if (longest > limit) {
                    val scale = limit.toFloat() / longest
                    val nw = (width * scale).toInt().coerceAtLeast(1)
                    val nh = (height * scale).toInt().coerceAtLeast(1)
                    val scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
                    if (scaled !== bitmap) {
                        bitmap.recycle()
                        bitmap = scaled
                    }
                }
                var png = compressPng(bitmap)
                while (png.size > MAX_PNG_BYTES && maxOf(bitmap.width, bitmap.height) > MIN_SHOT_DIM) {
                    val nw = (bitmap.width * 0.75f).toInt().coerceAtLeast(MIN_SHOT_DIM)
                    val nh = (bitmap.height * 0.75f).toInt().coerceAtLeast(MIN_SHOT_DIM)
                    if (nw >= bitmap.width && nh >= bitmap.height) break
                    val scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
                    if (scaled !== bitmap) bitmap.recycle()
                    bitmap = scaled
                    png = compressPng(bitmap)
                }
                val outWidth = bitmap.width
                val outHeight = bitmap.height
                bitmap.recycle()
                if (png.size > MAX_PNG_BYTES) {
                    throw IllegalStateException(
                        "screenshot PNG is ${png.size} bytes (cap $MAX_PNG_BYTES); lower maxDim or capture a simpler screen",
                    )
                }
                ok {
                    putInt(KEY_DISPLAY, display.id)
                    putByteArray(KEY_PNG, png)
                    putInt(KEY_WIDTH, outWidth)
                    putInt(KEY_HEIGHT, outHeight)
                    putInt(KEY_BYTES, png.size)
                    putInt(KEY_LUMA, luma)
                    putBoolean(KEY_SCALED, outWidth != width || outHeight != height)
                }
            } finally {
                runCatching { image.close() }
            }
        }
    }

    fun release(displayId: Int): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            if (displayId <= 0) throw IllegalArgumentException(refusalMessage(displayId))
            releaseLocked(displayId)
            ok {
                putInt(KEY_DISPLAY, displayId)
                putBoolean(KEY_RELEASED, true)
            }
        }
    }

    fun list(): Bundle = synchronized(lock) {
        guarded {
            requireServiceIdentity()
            val lines = displays.values.map { "${it.id}\t${it.width}\t${it.height}\t${it.density}" }
            ok { putStringArray(KEY_LINES, lines.toTypedArray()) }
        }
    }

    /** Releases everything this service owns; called before the privileged process exits. */
    fun closeAll() = synchronized(lock) {
        displays.keys.toList().forEach { id -> runCatching { releaseLocked(id) } }
        displays.clear()
        automation?.let { auto ->
            runCatching {
                UiAutomation::class.java.getDeclaredMethod("disconnect")
                    .apply { isAccessible = true }
                    .invoke(auto)
            }
        }
        automation = null
    }

    // ---- display creation / release --------------------------------------------------------

    private data class DisplayApi(val binder: IBinder, val createCode: Int, val releaseCode: Int)
    private data class InputApi(val binder: IBinder, val injectCode: Int)

    private class OwnedDisplay(
        val id: Int,
        val reader: ImageReader,
        val callback: IBinder,
        val width: Int,
        val height: Int,
        val density: Int,
    )

    /**
     * Stands in for `IVirtualDisplayCallback`: the platform only needs a binder token and keeps
     * the display alive as long as this local binder does. Held by [OwnedDisplay].
     */
    private class Callback : Binder(), IInterface {
        init {
            attachInterface(this, VIRTUAL_DISPLAY_CALLBACK)
        }

        override fun asBinder(): IBinder = this
    }

    private fun displayApiLocked(): DisplayApi {
        displayApi?.let { return it }
        exemptHiddenApis()
        val binder = serviceBinder("display") ?: error("the display service is not registered on this phone")
        val stub = Class.forName("android.hardware.display.IDisplayManager\$Stub")
        val create = staticInt(stub, "TRANSACTION_createVirtualDisplay")
        val release = staticInt(stub, "TRANSACTION_releaseVirtualDisplay")
        return DisplayApi(binder, create, release).also { displayApi = it }
    }

    private fun inputApiLocked(): InputApi {
        inputApi?.let { return it }
        exemptHiddenApis()
        val binder = serviceBinder("input") ?: error("the input service is not registered on this phone")
        val stub = Class.forName("android.hardware.input.IInputManager\$Stub")
        val inject = staticInt(stub, "TRANSACTION_injectInputEvent")
        return InputApi(binder, inject).also { inputApi = it }
    }

    private fun staticInt(stub: Class<*>, fieldName: String): Int {
        val field = stub.getDeclaredField(fieldName)
        field.isAccessible = true
        return field.getInt(null)
    }

    private fun createLocked(width: Int, height: Int, density: Int): OwnedDisplay {
        val api = displayApiLocked()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        try {
            val config = VirtualDisplayConfig.Builder(DISPLAY_NAME, width, height, density)
                .setFlags(VIRTUAL_DISPLAY_FLAGS)
                .setSurface(reader.surface)
                .build()
            val callback = Callback()
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(DISPLAY_MANAGER)
                data.writeTypedObject(config, 0)
                data.writeStrongBinder(callback)
                data.writeStrongBinder(null)
                data.writeString(packageNameForService())
                if (!api.binder.transact(api.createCode, data, reply, 0)) {
                    error("the display service did not answer createVirtualDisplay")
                }
                reply.readException()
                val id = reply.readInt()
                if (id <= 0) {
                    throw IllegalStateException(
                        "IDisplayManager returned display id $id; refusing to use a non-virtual display",
                    )
                }
                return OwnedDisplay(id, reader, callback, width, height, density)
            } finally {
                data.recycle()
                reply.recycle()
            }
        } catch (t: Throwable) {
            runCatching { reader.close() }
            throw t
        }
    }

    private fun releaseLocked(id: Int) {
        if (id <= 0) throw IllegalArgumentException(refusalMessage(id))
        val owned = displays.remove(id) ?: throw IllegalArgumentException(
            "display $id is not a virtual display owned by this Tessera service" +
                activeSuffix(),
        )
        val api = displayApiLocked()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DISPLAY_MANAGER)
            data.writeStrongBinder(owned.callback)
            if (!api.binder.transact(api.releaseCode, data, reply, 0)) {
                error("the display service did not answer releaseVirtualDisplay")
            }
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
            runCatching { owned.reader.close() }
        }
    }

    private fun ownedLocked(id: Int): OwnedDisplay {
        if (id <= 0) throw IllegalArgumentException(refusalMessage(id))
        return displays[id] ?: throw IllegalArgumentException(
            "display $id is not a virtual display owned by this Tessera service" + activeSuffix(),
        )
    }

    private fun activeSuffix(): String =
        displays.keys.sorted().joinToString(prefix = " (active: ", postfix = ")").ifEmpty { " (active: none)" }

    private fun refusalMessage(id: Int): String =
        "display $id refused: only Tessera virtual-display ids (> 0) are accepted; display 0 is the user's screen"

    private fun requireServiceIdentity() {
        // Root and the adb shell identity are the only callers allowed to create displays; both
        // map to a package name the platform accepts for the trust flags this host requests.
        packageNameForService()
    }

    private fun packageNameForService(): String = when (Process.myUid()) {
        0, 2000 -> "com.android.shell"
        1000 -> "android"
        else -> throw SecurityException(
            "virtual displays need root or the adb shell identity; this service runs as uid ${Process.myUid()}",
        )
    }

    private fun validateSize(width: Int, height: Int, density: Int) {
        if (width !in MIN_WIDTH..MAX_WIDTH) {
            throw IllegalArgumentException("width must be $MIN_WIDTH to $MAX_WIDTH pixels")
        }
        if (height !in MIN_HEIGHT..MAX_HEIGHT) {
            throw IllegalArgumentException("height must be $MIN_HEIGHT to $MAX_HEIGHT pixels")
        }
        if (density !in MIN_DENSITY..MAX_DENSITY) {
            throw IllegalArgumentException("density must be $MIN_DENSITY to $MAX_DENSITY dpi")
        }
        if (width.toLong() * height > MAX_PIXELS) {
            throw IllegalArgumentException("width x height must stay within $MAX_PIXELS pixels")
        }
    }

    // ---- launch and placement verification -------------------------------------------------

    private data class CommandResult(val code: Int, val out: String, val err: String)

    private fun resolveComponent(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty() || value.length > 200) throw IllegalArgumentException("component must be 1 to 200 characters")
        if ('/' in value) {
            if (!COMPONENT_PATTERN.matches(value)) {
                throw IllegalArgumentException("component must be package/activity, e.g. com.android.settings/.Settings")
            }
            return normalizeComponent(value)
        }
        if (!PACKAGE_PATTERN.matches(value)) {
            throw IllegalArgumentException("component must be a package name or package/activity")
        }
        val resolved = runCommand(
            "/system/bin/cmd", "package", "resolve-activity", "--brief", value,
        )
        val line = resolved.out.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.contains('/') && !it.startsWith("priority=") && !it.startsWith("No ") }
        if (line == null || !COMPONENT_PATTERN.matches(line)) {
            throw IllegalArgumentException(
                "no launcher activity resolved for package $value: " +
                    (resolved.err.ifBlank { resolved.out }).trim().take(300),
            )
        }
        return normalizeComponent(line)
    }

    private fun normalizeComponent(component: String): String {
        val pkg = component.substringBefore('/')
        val activity = component.substringAfter('/')
        val full = when {
            activity.startsWith('.') -> pkg + activity
            '.' !in activity -> "$pkg.$activity"
            else -> activity
        }
        return "$pkg/$full"
    }

    private fun topMatchesComponent(topLine: String, component: String): Boolean {
        val match = COMPONENT_IN_LINE.find(topLine) ?: return false
        val found = normalizeComponent("${match.groupValues[1]}/${match.groupValues[2]}")
        if (found == component) return true
        // An app relaunched on a display may restore its own sub-activity rather than the
        // entry point that was requested; same package on top still means it was placed there.
        return found.substringBefore('/') == component.substringBefore('/')
    }

    private fun waitForTop(displayId: Int, component: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val top = topForDisplay(displayId)
            if (top != null && topMatchesComponent(top, component)) return true
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            SystemClock.sleep(minOf(120L, remaining))
        }
    }

    private fun keyEventName(keyCode: Int): String =
        runCatching { KeyEvent.keyCodeToString(keyCode) }
            .getOrNull()
            ?.takeIf { it.startsWith("KEYCODE_") }
            ?: keyCode.toString()

    private data class DisplayTask(
        val taskId: Int,
        val rootTaskId: Int,
        val displayId: Int,
        val packageName: String,
        val component: String,
        val visible: Boolean,
    )

    private fun topForDisplay(displayId: Int): String? = readDisplayTops()[displayId]

    /** Tasks per display from `am stack list`; used to resume or close what already runs there. */
    private fun readDisplayTasks(): List<DisplayTask> {
        val result = runCommand("/system/bin/am", "stack", "list")
        if (result.out.isBlank()) return emptyList()
        val tasks = ArrayList<DisplayTask>()
        var rootTaskId: Int? = null
        var displayId: Int? = null
        for (raw in result.out.lineSequence()) {
            val line = raw.trim()
            val header = ROOT_TASK_HEADER.find(line)
            if (header != null) {
                rootTaskId = header.groupValues[1].toIntOrNull()
                displayId = header.groupValues[2].toIntOrNull()
                continue
            }
            val task = TASK_LINE.find(line) ?: continue
            val root = rootTaskId ?: continue
            val display = displayId ?: continue
            val taskId = task.groupValues[1].toIntOrNull() ?: continue
            if (taskId <= 0) continue
            val component = task.groupValues[2].trim()
            val pkg = component.substringBefore('/')
            if (pkg.isEmpty() || !PACKAGE_PATTERN.matches(pkg)) continue
            tasks += DisplayTask(taskId, root, display, pkg, component, line.contains("visible=true"))
        }
        return tasks
    }

    /**
     * Brings an existing task on an owned display to the front through
     * `IActivityTaskManager.startActivityFromRecents`, which resumes that task instead of starting
     * its launcher activity again (the launcher path replays the splash and loses the open screen).
     */
    private fun resumeTaskToFront(taskId: Int, displayId: Int): Boolean = runCatching {
        exemptHiddenApis()
        val binder = serviceBinder("activity_task") ?: error("the activity_task service is not registered")
        val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
        val manager = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("the activity_task binder could not be wrapped")
        val method = manager.javaClass.methods.firstOrNull {
            it.name == "startActivityFromRecents" && it.parameterTypes.size == 2
        } ?: error("this platform has no startActivityFromRecents")
        val options = android.app.ActivityOptions.makeBasic().apply { launchDisplayId = displayId }
        val bundle = options.toBundle()
        val second = method.parameterTypes[1]
        val arg: Any? = if (second == Bundle::class.java) {
            bundle
        } else {
            val fromBundle = runCatching {
                second.getDeclaredMethod("fromBundle", Bundle::class.java)
            }.getOrNull() ?: second.methods.firstOrNull {
                it.name == "fromBundle" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Bundle::class.java
            }
            fromBundle?.apply { isAccessible = true }?.invoke(null, bundle)
        }
        method.isAccessible = true
        val code = method.invoke(manager, taskId, arg) as? Int ?: -1
        code == 0
    }.getOrDefault(false)

    /** Top resumed activity per display id, read from `dumpsys activity activities`. */
    private fun readDisplayTops(): Map<Int, String> {
        val result = runCommand("/system/bin/dumpsys", "activity", "activities")
        if (result.out.isBlank()) return emptyMap()
        val out = HashMap<Int, String>()
        var current: Int? = null
        for (raw in result.out.lineSequence()) {
            val line = raw.trim()
            val header = DISPLAY_HEADER.find(line)
            if (header != null) {
                current = header.groupValues[1].toIntOrNull()
                continue
            }
            val display = current ?: continue
            if (line.startsWith("topResumedActivity=") && display !in out) {
                out[display] = line.take(300)
            }
        }
        return out
    }

    private fun runCommand(vararg argv: String): CommandResult {
        val process = try {
            ProcessBuilder(*argv).apply {
                environment()["PATH"] = PATH
                environment()["HOME"] = "/"
            }.start()
        } catch (e: Exception) {
            return CommandResult(127, "", e.message ?: "couldn't start ${argv.firstOrNull().orEmpty()}")
        }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val drainOut = Thread { drainBounded(process.inputStream, out) }.apply { isDaemon = true; start() }
        val drainErr = Thread { drainBounded(process.errorStream, err) }.apply { isDaemon = true; start() }
        val finished = try {
            process.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            false
        }
        if (!finished) process.destroyForcibly()
        drainOut.join(1_000)
        drainErr.join(1_000)
        return CommandResult(
            if (finished) process.exitValue() else 124,
            out.toString("UTF-8"),
            err.toString("UTF-8"),
        )
    }

    private fun drainBounded(input: InputStream, into: ByteArrayOutputStream) {
        val buffer = ByteArray(8_192)
        var kept = 0
        try {
            input.use {
                while (true) {
                    val n = it.read(buffer)
                    if (n < 0) return
                    if (kept < COMMAND_CAP) {
                        val take = minOf(n, COMMAND_CAP - kept)
                        into.write(buffer, 0, take)
                        kept += take
                    }
                }
            }
        } catch (_: java.io.IOException) {
            // Process closed its pipe; what was captured is enough to parse or report.
        }
    }

    // ---- accessibility ---------------------------------------------------------------------

    private fun ensureMainLooper() {
        if (Looper.getMainLooper() == null) {
            runCatching { Looper.prepareMainLooper() }
        }
    }

    private fun automationLocked(): UiAutomation {
        automation?.let { return it }
        ensureMainLooper()
        exemptHiddenApis()
        val thread = HandlerThread("tessera-vdisplay-ui").apply { start() }
        val connectionClass = Class.forName("android.app.UiAutomationConnection")
        val connection = connectionClass.getDeclaredConstructor().newInstance()
        val iConnection = Class.forName("android.app.IUiAutomationConnection")
        val ctor = UiAutomation::class.java.getDeclaredConstructor(Looper::class.java, iConnection)
        ctor.isAccessible = true
        val auto = ctor.newInstance(thread.looper, connection)
        try {
            UiAutomation::class.java.getDeclaredMethod("connect").apply { isAccessible = true }.invoke(auto)
            val info = auto.serviceInfo ?: AccessibilityServiceInfo()
            info.flags = info.flags or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            auto.serviceInfo = info
        } catch (t: Throwable) {
            runCatching { thread.quitSafely() }
            throw IllegalStateException("couldn't connect accessibility automation: ${t.message ?: t.javaClass.simpleName}")
        }
        automation = auto
        return auto
    }

    private fun walkNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: StringBuilder,
        count: IntArray,
        maxNodes: Int,
    ) {
        if (count[0] >= maxNodes || depth > MAX_TREE_DEPTH) return
        runCatching { node.refresh() }
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        val text = safeText(node.text).trim()
        val desc = safeText(node.contentDescription).trim()
        val resourceId = runCatching { node.viewIdResourceName }.getOrNull().orEmpty()
        val className = safeText(node.className)
        val packageName = safeText(node.packageName)
        val clickable = runCatching { node.isClickable }.getOrDefault(false)
        val longClickable = runCatching { node.isLongClickable }.getOrDefault(false)
        val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
        val checkable = runCatching { node.isCheckable }.getOrDefault(false)
        val checked = runCatching { node.isChecked }.getOrDefault(false)
        val editable = runCatching { node.isEditable }.getOrDefault(false)
        val enabled = runCatching { node.isEnabled }.getOrDefault(true)
        val focusable = runCatching { node.isFocusable }.getOrDefault(false)
        val focused = runCatching { node.isFocused }.getOrDefault(false)
        val selected = runCatching { node.isSelected }.getOrDefault(false)
        val password = runCatching { node.isPassword }.getOrDefault(false)
        val visible = rect.width() > 0 && rect.height() > 0
        val useful = text.isNotEmpty() || desc.isNotEmpty() || clickable || longClickable ||
            scrollable || checkable || editable || focused
        if (useful && visible) {
            count[0]++
            out.append("<node")
            if (text.isNotEmpty()) out.append(" text=\"").append(xmlAttr(text.take(MAX_TEXT))).append('"')
            if (resourceId.isNotEmpty()) out.append(" resource-id=\"").append(xmlAttr(resourceId.take(MAX_ID))).append('"')
            if (className.isNotEmpty()) out.append(" class=\"").append(xmlAttr(className.take(160))).append('"')
            if (packageName.isNotEmpty()) out.append(" package=\"").append(xmlAttr(packageName.take(120))).append('"')
            if (desc.isNotEmpty()) out.append(" content-desc=\"").append(xmlAttr(desc.take(MAX_TEXT))).append('"')
            out.append(" checkable=\"").append(checkable).append("\" checked=\"").append(checked).append('"')
            out.append(" clickable=\"").append(clickable).append("\" enabled=\"").append(enabled).append('"')
            out.append(" focusable=\"").append(focusable).append("\" focused=\"").append(focused).append('"')
            out.append(" scrollable=\"").append(scrollable).append("\" long-clickable=\"").append(longClickable).append('"')
            out.append(" password=\"").append(password).append("\" selected=\"").append(selected).append('"')
            out.append(" editable=\"").append(editable).append('"')
            out.append(" bounds=\"[").append(rect.left).append(',').append(rect.top).append("][")
                .append(rect.right).append(',').append(rect.bottom).append("]\" />")
        }
        val children = runCatching { node.childCount }.getOrDefault(0).coerceIn(0, MAX_TREE_CHILDREN)
        for (i in 0 until children) {
            if (count[0] >= maxNodes) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                walkNode(child, depth + 1, out, count, maxNodes)
            } finally {
                runCatching { child.recycle() }
            }
        }
    }

    private fun safeText(value: CharSequence?): String = value?.toString().orEmpty()

    private fun xmlAttr(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\n', '\r', '\t' -> append(' ')
                else -> if (ch >= ' ') append(ch)
            }
        }
    }

    private fun findEditableNode(auto: UiAutomation, displayId: Int, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val all = runCatching { auto.getWindowsOnAllDisplays() }.getOrNull()
            val windows = all?.get(displayId)
            if (windows != null && windows.isNotEmpty()) {
                for (window in windows) {
                    val root = runCatching { window.root }.getOrNull() ?: continue
                    val found = ArrayList<AccessibilityNodeInfo>()
                    collectEditable(root, 0, found, IntArray(1))
                    if (found.isNotEmpty()) {
                        val chosen = found.firstOrNull { runCatching { it.isFocused }.getOrDefault(false) } ?: found.first()
                        found.forEach { if (it !== chosen) runCatching { it.recycle() } }
                        return chosen
                    }
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            SystemClock.sleep(100)
        }
    }

    private fun collectEditable(
        node: AccessibilityNodeInfo,
        depth: Int,
        out: MutableList<AccessibilityNodeInfo>,
        count: IntArray,
    ) {
        if (depth > MAX_TREE_DEPTH || count[0] >= MAX_EDITABLE_SCAN) {
            runCatching { node.recycle() }
            return
        }
        count[0]++
        val editable = runCatching { node.isEditable }.getOrDefault(false)
        if (editable) out += node
        val children = runCatching { node.childCount }.getOrDefault(0).coerceIn(0, MAX_TREE_CHILDREN)
        for (i in 0 until children) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectEditable(child, depth + 1, out, count)
        }
        if (!editable) runCatching { node.recycle() }
    }

    private fun setTextLocked(node: AccessibilityNodeInfo, value: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        val first = runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (first) return true
        // Some fields only accept text once focused; click it and try once more.
        val focused = runCatching { node.isFocused }.getOrDefault(false)
        if (!focused) {
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            SystemClock.sleep(120)
            return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        }
        return false
    }

    private fun validateText(raw: String): String {
        if (raw.isEmpty() || raw.length > MAX_TEXT_INPUT) {
            throw IllegalArgumentException("value must be 1 to $MAX_TEXT_INPUT characters")
        }
        val bad = raw.firstOrNull { it == '\u0000' || it == '\n' || it == '\r' || (it < ' ' && it != '\t') || it == '\u007f' }
        if (bad != null) throw IllegalArgumentException("value cannot contain control characters")
        return raw
    }

    private fun typeByKeyEventsLocked(displayId: Int, value: String) {
        val map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val input = inputApiLocked()
        for (ch in value) {
            val events = map.getEvents(charArrayOf(ch))
            if (events == null || events.isEmpty()) {
                throw IllegalStateException(
                    "no editable field accepted text and U+%04X has no virtual-keyboard mapping; tap the field first".format(ch.code),
                )
            }
            for (event in events) {
                event.source = InputDevice.SOURCE_KEYBOARD
                if (!injectLocked(event, displayId, input)) {
                    throw IllegalStateException("input service refused a text key event for U+%04X".format(ch.code))
                }
            }
            SystemClock.sleep(12)
        }
    }

    // ---- input injection -------------------------------------------------------------------

    private fun inputEventLocation(): java.lang.reflect.Method {
        val method = InputEvent::class.java.getDeclaredMethod("setDisplayId", Int::class.javaPrimitiveType)
        method.isAccessible = true
        return method
    }

    private fun injectLocked(event: InputEvent, displayId: Int, api: InputApi): Boolean {
        if (displayId <= 0) throw IllegalArgumentException(refusalMessage(displayId))
        inputEventLocation().invoke(event, displayId)
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(INPUT_MANAGER)
            data.writeInt(1)
            event.writeToParcel(data, 0)
            data.writeInt(INJECT_MODE_WAIT_FOR_FINISH)
            if (!api.binder.transact(api.injectCode, data, reply, 0)) {
                error("the input service did not answer injectInputEvent")
            }
            reply.readException()
            return reply.readInt() != 0
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun requireInside(display: OwnedDisplay, x: Int, y: Int) {
        if (x !in 0 until display.width || y !in 0 until display.height) {
            throw IllegalArgumentException(
                "($x,$y) is outside display ${display.id} bounds ${display.width}x${display.height}",
            )
        }
    }

    private fun tapLocked(display: OwnedDisplay, x: Float, y: Float) {
        val api = inputApiLocked()
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val downOk = try {
            injectLocked(down, display.id, api)
        } finally {
            down.recycle()
        }
        SystemClock.sleep(40)
        val upAt = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(now, upAt, MotionEvent.ACTION_UP, x, y, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val upOk = try {
            injectLocked(up, display.id, api)
        } finally {
            up.recycle()
        }
        if (!downOk || !upOk) throw IllegalStateException("input service refused tap at ($x,$y) (down=$downOk up=$upOk)")
    }

    private fun swipeLocked(display: OwnedDisplay, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) {
        val api = inputApiLocked()
        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val downOk = try {
            injectLocked(down, display.id, api)
        } finally {
            down.recycle()
        }
        if (!downOk) throw IllegalStateException("input service refused swipe start at ($x1,$y1)")
        val steps = (durationMs / 16).coerceIn(4, 30)
        val stepSleep = (durationMs.toLong() / steps).coerceAtLeast(1L)
        for (step in 1..steps) {
            SystemClock.sleep(stepSleep)
            val fraction = step.toFloat() / steps
            val x = x1 + (x2 - x1) * fraction
            val y = y1 + (y2 - y1) * fraction
            val move = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val ok = try {
                injectLocked(move, display.id, api)
            } finally {
                move.recycle()
            }
            if (!ok) throw IllegalStateException("input service refused swipe move at ($x,$y)")
        }
        val upAt = SystemClock.uptimeMillis()
        val up = MotionEvent.obtain(downTime, upAt, MotionEvent.ACTION_UP, x2, y2, 0).apply {
            source = InputDevice.SOURCE_TOUCHSCREEN
        }
        val upOk = try {
            injectLocked(up, display.id, api)
        } finally {
            up.recycle()
        }
        if (!upOk) throw IllegalStateException("input service refused swipe end at ($x2,$y2)")
    }

    // ---- screenshot ------------------------------------------------------------------------

    private fun acquireLatestLocked(reader: ImageReader, timeoutMs: Long): Image? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val image = runCatching { reader.acquireLatestImage() }.getOrNull()
            if (image != null) return image
            if (SystemClock.elapsedRealtime() >= deadline) return null
            SystemClock.sleep(50)
        }
    }

    private fun copyTightRgba(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride.coerceAtLeast(4)
        val tight = ByteArray(width * height * 4)
        if (pixelStride == 4) {
            val row = ByteArray(rowStride)
            buffer.position(0)
            for (y in 0 until height) {
                val len = minOf(rowStride, buffer.remaining())
                if (len <= 0) break
                buffer.get(row, 0, len)
                System.arraycopy(row, 0, tight, y * width * 4, minOf(len, width * 4))
            }
        } else {
            buffer.position(0)
            val pixel = ByteArray(pixelStride)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    if (buffer.remaining() < pixelStride) break
                    buffer.get(pixel, 0, pixelStride)
                    val offset = (y * width + x) * 4
                    tight[offset] = pixel[0]
                    tight[offset + 1] = pixel[1]
                    tight[offset + 2] = pixel[2]
                    tight[offset + 3] = pixel[3]
                }
            }
        }
        return tight
    }

    private fun meanLuma(tight: ByteArray): Int {
        val pixels = tight.size / 4
        if (pixels == 0) return 0
        val step = maxOf(1, pixels / 4096)
        var sum = 0L
        var samples = 0
        var p = 0
        while (p < pixels) {
            val i = p * 4
            sum += ((tight[i].toInt() and 0xff) + (tight[i + 1].toInt() and 0xff) + (tight[i + 2].toInt() and 0xff)) / 3
            samples++
            p += step
        }
        return if (samples == 0) 0 else (sum / samples).toInt()
    }

    private fun compressPng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
            throw IllegalStateException("PNG compression failed")
        }
        return out.toByteArray()
    }

    // ---- bundle helpers --------------------------------------------------------------------

    private inline fun guarded(block: () -> Bundle): Bundle =
        try {
            block()
        } catch (t: Throwable) {
            Bundle().apply {
                putBoolean(KEY_OK, false)
                putInt(KEY_UID, Process.myUid())
                putString(KEY_ERR, (t.message ?: t.javaClass.simpleName).take(600))
            }
        }

    private fun ok(block: Bundle.() -> Unit): Bundle = Bundle().apply {
        putBoolean(KEY_OK, true)
        putInt(KEY_UID, Process.myUid())
        block()
    }

    companion object {
        const val KEY_OK = "ok"
        const val KEY_ERR = "err"
        const val KEY_UID = "uid"
        const val KEY_DISPLAY = "display"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_DENSITY = "density"
        const val KEY_RELEASED = "released"
        const val KEY_COMPONENT = "component"
        const val KEY_PLACED = "placed"
        const val KEY_RESUMED = "resumed"
        const val KEY_RESUMED_TASK = "resumedTask"
        const val KEY_PREVIOUS_TOP = "previousTop"
        const val KEY_TOP = "top"
        const val KEY_DISPLAY0_BEFORE = "display0_before"
        const val KEY_DISPLAY0_AFTER = "display0_after"
        const val KEY_OUTPUT = "output"
        const val KEY_PACKAGES = "packages"
        const val KEY_STOPPED = "stopped"
        const val KEY_XML = "xml"
        const val KEY_WINDOWS = "windows"
        const val KEY_WAITED_MS = "waitedMs"
        const val KEY_X = "x"
        const val KEY_Y = "y"
        const val KEY_X1 = "x1"
        const val KEY_Y1 = "y1"
        const val KEY_X2 = "x2"
        const val KEY_Y2 = "y2"
        const val KEY_DURATION_MS = "durationMs"
        const val KEY_DISPATCHED = "dispatched"
        const val KEY_ROUTE = "route"
        const val KEY_LENGTH = "length"
        const val KEY_KEY_CODE = "keyCode"
        const val KEY_PNG = "png"
        const val KEY_BYTES = "bytes"
        const val KEY_LUMA = "luma"
        const val KEY_SCALED = "scaled"
        const val KEY_LINES = "lines"

        /** Public | OwnContentOnly | SupportsTouch | Trusted | AlwaysUnlocked (0x1449). */
        const val VIRTUAL_DISPLAY_FLAGS = 0x1 or 0x40 or 0x400 or 0x1000 or 0x8
        private const val DISPLAY_NAME = "TesseraVirtualDisplay"
        private const val DISPLAY_MANAGER = "android.hardware.display.IDisplayManager"
        private const val INPUT_MANAGER = "android.hardware.input.IInputManager"
        private const val VIRTUAL_DISPLAY_CALLBACK = "android.hardware.display.IVirtualDisplayCallback"

        private const val MIN_WIDTH = 240
        private const val MAX_WIDTH = 2_400
        private const val MIN_HEIGHT = 240
        private const val MAX_HEIGHT = 3_840
        private const val MIN_DENSITY = 120
        private const val MAX_DENSITY = 640
        private const val MAX_PIXELS = 4_000_000L
        private const val PROBE_WIDTH = 320
        private const val PROBE_HEIGHT = 240
        private const val PROBE_DENSITY = 160

        private const val MAX_TREE_NODES = 1_000
        private const val MAX_TREE_DEPTH = 24
        private const val MAX_TREE_CHILDREN = 80
        private const val MAX_TREE_TIMEOUT_MS = 15_000
        private const val MAX_EDITABLE_SCAN = 400
        private const val MAX_TEXT = 200
        private const val MAX_ID = 240
        private const val MAX_TEXT_INPUT = 500
        private const val TEXT_FOCUS_WAIT_MS = 1_200L

        private const val MIN_SHOT_DIM = 240
        private const val MAX_SHOT_DIM = 2_400
        private const val MAX_PNG_BYTES = 450_000
        private const val FRAME_WAIT_MS = 2_500L

        private const val INJECT_MODE_WAIT_FOR_FINISH = 2
        private const val MAX_KEY_CODE = 1_000
        private const val PLACEMENT_TIMEOUT_MS = 2_500L
        private const val RESUME_TIMEOUT_MS = 1_200L
        private const val CLOSE_TIMEOUT_MS = 1_500L
        private const val COMMAND_TIMEOUT_MS = 15_000L
        private const val COMMAND_CAP = 512 * 1024
        private const val PATH =
            "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:" +
                "/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin"

        private val PACKAGE_PATTERN = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+""")
        private val COMPONENT_PATTERN = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+""")
        private val COMPONENT_IN_LINE = Regex("""([A-Za-z][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)""")
        private val DISPLAY_HEADER = Regex("""^Display #(\d+)\b""")
        private val ROOT_TASK_HEADER = Regex("""^RootTask id=(\d+)\b.*\bdisplayId=(\d+)\b""")
        private val TASK_LINE = Regex("""^taskId=(\d+):\s+(\S+)""")
        private val START_FAILURE = Regex("""(?m)^(Error|java\.|android\.|SecurityException|Permission Denial)""")
        private val INPUT_FAILURE = Regex("""(?im)(Exception|Error:|Usage:|Unknown|Permission Denial|Unable to)""")
        private val DELIVERED_TO_TOP = Regex("""intent has been delivered to currently running top-most instance""")
    }
}
