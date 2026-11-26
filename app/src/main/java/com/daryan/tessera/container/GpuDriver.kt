// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import android.content.Context
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import java.io.File

/**
 * Hardware graphics for GUI apps: our own Mesa builds (scripts/gpu/build-mesa.sh) with Turnip
 * on Adreno phones (/dev/kgsl-3d0) or PanVK on ARM Mali phones (/dev/mali0), both Vulkan
 * drivers, and Zink giving OpenGL on top of them. It lives apart from the distro's Mesa, in
 * [GUEST_DIR], and apps are pointed at it through their environment ([BASE_ENV]), so turning it off
 * is just not doing that.
 */
object GpuDriver {
    const val GUEST_DIR = "/opt/tessera-gpu"
    /** Adreno's GPU device; world-readable and writable, so apps need no group for it. */
    const val KGSL = "/dev/kgsl-3d0"
    /** Mali's kbase device, likewise world-readable and writable on stock BSPs. */
    const val MALI = "/dev/mali0"
    private const val TAG = "GpuDriver"
    private const val PREFS = "launcher"
    private const val KEY_DRIVER = "gpu_driver"

    /** The user's choice; [GpuDriverKind.AUTO] follows the phone. */
    @Volatile
    var selection: GpuDriverKind = GpuDriverKind.AUTO
        private set

    /** Whether the app can open a GPU's device node; both nodes are world-writable on stock BSPs. */
    private fun readable(node: String) = File(node).canRead()

    /** The driver in use, or null when the chosen one's device node isn't there or can't be opened. */
    fun active(): GpuDriverKind? = when (selection) {
        GpuDriverKind.AUTO -> when {
            readable(MALI) -> GpuDriverKind.MALI
            readable(KGSL) -> GpuDriverKind.ADRENO
            else -> null
        }
        else -> selection.takeIf { readable(nodeFor(it)) }
    }

    /** Whether the phone exposes either GPU, so the driver picker is worth showing. */
    fun anyNode(): Boolean = readable(MALI) || readable(KGSL)

    fun nodeFor(kind: GpuDriverKind): String = if (kind == GpuDriverKind.MALI) MALI else KGSL

    fun deviceNode(): String = nodeFor(active() ?: if (selection == GpuDriverKind.MALI) GpuDriverKind.MALI else GpuDriverKind.ADRENO)

    /** Reads the saved choice; called once at startup, before anything uses the driver. */
    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DRIVER, GpuDriverKind.AUTO.name) ?: GpuDriverKind.AUTO.name
        selection = runCatching { GpuDriverKind.valueOf(saved) }.getOrDefault(GpuDriverKind.AUTO)
    }

    /** Saves the choice for the next start; takes effect for apps started from now on. */
    fun select(context: Context, kind: GpuDriverKind) {
        selection = kind
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DRIVER, kind.name).apply()
    }

    /**
     * What makes apps use it. Frames reach the X server as plain images: Termux:X11's DRI3
     * hangs Mesa (see LIBGL_DRI3_DISABLE), so GLX goes through Zink's Kopper "DRI2" path and
     * Vulkan presents in software ("sw"), without SysV shared memory, which Android doesn't
     * have ("noshm": with it, presenting dies of SIGBUS). Checked on an Adreno 740: glxgears
     * at ~240 fps, Firefox and HandBrake (GTK 4, EGL) drawing. Turnip's own options come from
     * the app's [GpuFix]es; see [env].
     */
    private val BASE_ENV = mapOf(
        "LD_LIBRARY_PATH" to "$GUEST_DIR/lib",
        "__GLX_VENDOR_LIBRARY_NAME" to "mesa",
        "__EGL_VENDOR_LIBRARY_FILENAMES" to "$GUEST_DIR/share/glvnd/egl_vendor.d/50_mesa.json",
        "LIBGL_DRIVERS_PATH" to "$GUEST_DIR/lib/dri",
        "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
        "GALLIUM_DRIVER" to "zink",
        "MESA_VK_WSI_DEBUG" to "sw,noshm",
        "LIBGL_KOPPER_DRI2" to "1",
    )

    /** What makes an app use the driver, with [fixes] for its drawing bugs. */
    fun env(fixes: Set<GpuFix>): Map<String, String> {
        val mali = active() == GpuDriverKind.MALI
        val icd = if (mali) {
            "$GUEST_DIR/share/vulkan/icd.d/panfrost_icd.aarch64.json"
        } else {
            "$GUEST_DIR/share/vulkan/icd.d/freedreno_icd.aarch64.json"
        }
        val extra = if (mali) {
            mapOf(
                // PanVK still calls Bifrost/Valhall support experimental; without this it refuses to start.
                "PAN_I_WANT_A_BROKEN_VULKAN_DRIVER" to "1",
                "PAN_MESA_DEBUG" to "sync",
            )
        } else {
            mapOf("TU_DEBUG" to (listOf("noconform") + fixes.map { it.tuDebug }).joinToString(","))
        }
        return BASE_ENV + ("VK_ICD_FILENAMES" to icd) + extra
    }

    private val turnipBundle = OptBundle(GUEST_DIR, "gpu/mesa-turnip.tgz", "gpu/VERSION", TAG)
    private val panvkBundle = OptBundle(GUEST_DIR, "gpu/mesa-panvk.tgz", "gpu/VERSION-panvk", TAG)
    private fun bundle(kind: GpuDriverKind) = if (kind == GpuDriverKind.MALI) panvkBundle else turnipBundle

    /**
     * Whether this build carries the chosen driver and the phone has the GPU it needs, which the
     * app can open, of a model it knows. An Adreno it doesn't (an Adreno 710, #20) gets no Vulkan
     * device, so Zink has nothing to draw with and every GL app shows a black window; software
     * drawing works.
     */
    fun available(context: Context): Boolean {
        val kind = active() ?: return false
        return bundle(kind).available(context) && (kind == GpuDriverKind.MALI || supports(renderer(context)))
    }

    /**
     * The Adreno models with 700 and 800 numbers that the bundled Mesa's Turnip has (Mesa 26.2:
     * src/freedreno/common/freedreno_devices.py); others in those series are newer than it.
     * Older series are left alone: Turnip has nearly all of them, under names that don't always
     * match Android's (Android's 662 is Mesa's 644).
     */
    private val TURNIP_7XX_8XX = setOf(702, 704, 725, 730, 735, 740, 750, 810, 829, 830, 840)

    /** Whether Turnip drives the GPU Android names [renderer] ("Adreno (TM) 740"); true when unknown. */
    internal fun supports(renderer: String?): Boolean {
        val model = renderer?.let { Regex("""Adreno\D{0,8}?(\d{3})(?!\d)""").find(it) }?.groupValues?.get(1)?.toInt() ?: return true
        return model !in 700..899 || model in TURNIP_7XX_8XX
    }

    /** What the diagnostics say about the GPU. */
    fun describe(context: Context): String {
        val kind = active()
        if (kind == null) {
            return if (selection == GpuDriverKind.AUTO) {
                "no GPU this app can open (no readable $KGSL or $MALI)"
            } else {
                "${selection.label} selected, but ${nodeFor(selection)} can't be opened"
            }
        }
        val name = renderer(context) ?: if (kind == GpuDriverKind.MALI) "Mali GPU" else "Adreno, model unknown"
        if (kind == GpuDriverKind.MALI) return "$name (PanVK kbase)"
        return if (supports(name)) name else "$name, which this build's GPU driver doesn't support yet"
    }

    @Volatile private var cachedRenderer: String? = null

    /**
     * The GPU's name, from Android's OpenGL ES ("Adreno (TM) 710"), or null if it can't be read.
     * Asked once per system build: it takes an EGL context.
     */
    fun renderer(context: Context): String? {
        cachedRenderer?.let { return it.ifEmpty { null } }
        val prefs = context.getSharedPreferences(TAG, Context.MODE_PRIVATE)
        val key = "renderer:${android.os.Build.FINGERPRINT}"
        val name = prefs.getString(key, null) ?: (probeRenderer() ?: "").also { prefs.edit().putString(key, it).apply() }
        cachedRenderer = name
        return name.ifEmpty { null }
    }

    /** On a thread of its own, so no context current on the caller's (Termux:X11's) is touched. */
    private fun probeRenderer(): String? {
        var name: String? = null
        val t = Thread({ name = runCatching(::eglRenderer).onFailure { android.util.Log.w(TAG, "reading the GPU's name", it) }.getOrNull() }, "gpu-probe")
        t.start()
        t.join(5000)
        return name
    }

    private fun eglRenderer(): String? {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) return null
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attrs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0) return null
        val config = configs[0] ?: return null
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (context == EGL14.EGL_NO_CONTEXT) return null
        val surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        try {
            if (surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) return null
            return GLES20.glGetString(GLES20.GL_RENDERER)
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            EGL14.eglDestroyContext(display, context)
            // Not eglTerminate: the display is the whole process's, and Termux:X11 draws with it.
        }
    }

    /** Whether this build's driver is unpacked in [rootfs], ready to use. */
    fun installed(context: Context, rootfs: File): Boolean {
        val kind = active() ?: return false
        return available(context) && bundle(kind).installed(context, rootfs)
    }

    /** Unpacks the driver into [rootfs]; see [OptBundle.install]. */
    fun install(context: Context, rootfs: File): Boolean =
        active()?.let { bundle(it).install(context, rootfs) } ?: false

    /** Whether this build's driver is in the chroot system; known once [installAsRoot] ran. */
    fun installedAsRoot(context: Context): Boolean {
        val kind = active() ?: return false
        return available(context) && bundle(kind).installedAsRoot(context)
    }

    /** Unpacks the driver into the chroot system; see [OptBundle.installAsRoot]. */
    fun installAsRoot(context: Context, rootfs: File, su: String): Boolean =
        active()?.let { bundle(it).installAsRoot(context, rootfs, su) } ?: false
}

/** Which hardware driver apps use; Auto follows the phone's GPU. */
enum class GpuDriverKind(val label: String) {
    AUTO("Auto"),
    ADRENO("Adreno"),
    MALI("Mali"),
}

/**
 * Workarounds for drawing bugs in the driver, chosen per app from its Graphics fixes menu. Each
 * is a Turnip option (TU_DEBUG); [default] ones are on until the user turns them off.
 */
enum class GpuFix(val tuDebug: String, val default: Boolean) {
    /**
     * UBWC, Adreno's framebuffer compression, off. With it, some frames of Chromium-based apps
     * (VS Code) reach the window with only every sixth 16x16 block drawn, the rest black, until
     * the next frame. Costs memory bandwidth.
     */
    NO_COMPRESSION("noubwc", true),

    /** Draws straight to memory instead of in tiles (GMEM), for parts drawn wrong or missing. */
    DIRECT_RENDERING("sysmem", false),

    /** Flushes caches and waits after every draw, for flicker and half-drawn frames. Slow. */
    SYNC_DRAWS("flushall,syncdraw", false),
}
