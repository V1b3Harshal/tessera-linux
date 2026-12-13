// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.daryan.tessera.core.PermissionManifest
import com.daryan.tessera.core.Permissions

/**
 * The Kotlin half of the launch plan: what a session's environment says before any shell runs.
 * The guest scripts read these names; a rename here without one there is a silently broken
 * session, so the names are pinned and the shapes are checked.
 */
class LaunchEnvTest {
    private fun app(
        exec: List<String> = listOf("/usr/bin/xterm"),
        gui: Boolean = false,
        cwd: String? = null,
        permissions: Permissions = Permissions(),
    ) = PermissionManifest(id = "test.app", name = "Test", exec = exec, gui = gui, cwd = cwd, permissions = permissions)

    private fun session(
        id: String = "s3",
        display: Int? = null,
        gpu: Boolean = false,
        theme: Boolean = false,
        flatpak: Boolean = false,
        composite: Boolean = false,
        uiScale: Int? = null,
        adb: String? = null,
        androidLinks: Boolean = false,
    ) = Session(
        id = id, display = display, gpu = gpu, theme = theme, flatpak = flatpak,
        composite = composite, uiScale = uiScale, adb = adb, androidLinks = androidLinks,
    )

    @Test fun `the marker variables the task manager finds processes by keep their names`() {
        assertEquals("LAUNCHER_SESSION", SESSION_ENV)
        assertEquals("TESSERA_HELPER", HELPER_ENV)
    }

    @Test fun `an ordinary session runs as user, in the home, with its own runtime`() {
        val env = guestEnv(app(), session())
        assertEquals("s3", env[SESSION_ENV])
        assertEquals("/home/user", env["HOME"])
        assertEquals("user", env["USER"])
        assertEquals("user", env["LOGNAME"])
        assertEquals("/bin/bash", env["SHELL"])
        assertEquals("/tmp/runtime-user", env["XDG_RUNTIME_DIR"])
        assertEquals("/tmp/user", env["TMPDIR"])
        assertEquals(ContainerPaths.GUEST_PATH, env["PATH"])
        assertFalse(env.containsKey("DISPLAY"))
    }

    @Test fun `a root app gets root's home and its own runtime, never the user's`() {
        val env = guestEnv(app(permissions = Permissions(root = true)), session())
        assertEquals("/root", env["HOME"])
        assertEquals("root", env["USER"])
        assertEquals("root", env["LOGNAME"])
        assertEquals("/tmp/runtime-root", env["XDG_RUNTIME_DIR"])
        assertEquals("/tmp/root", env["TMPDIR"])
        assertEquals("/root/.hermes", env["HERMES_HOME"])
    }

    @Test fun `the start folder is passed as the guest path it is`() {
        assertEquals(
            "/home/user/Phone/projects",
            guestEnv(app(cwd = "/home/user/Phone/projects"), session())["TESSERA_CWD"],
        )
        assertNull(guestEnv(app(), session())["TESSERA_CWD"])
    }

    @Test fun `a GUI session on display 4 has its own display and no remote Firefox`() {
        val env = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 4, androidLinks = true))
        assertEquals(":4", env["DISPLAY"])
        assertEquals("1", env["MOZ_USE_XINPUT2"])
        assertEquals("1", env["MOZ_NO_REMOTE"])
        assertEquals("1", env["MOZ_DISABLE_AUTO_SAFE_MODE"])
        assertEquals("1", env["GNOME_ACCESSIBILITY"])
        assertTrue(env.getValue("XDG_DATA_DIRS").startsWith(AndroidHandoff.SHARE))
        assertEquals(AndroidHandoff.OPENER, env["BROWSER"])
    }

    @Test fun `a session without the display permission gets no display`() {
        val env = guestEnv(app(gui = true), session(display = null))
        assertNull(env["DISPLAY"])
        assertNull(env["MOZ_NO_REMOTE"])
    }

    @Test fun `software rendering is forced when GPU is off, and not when it is on`() {
        val software = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 3))
        assertEquals("1", software["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("cairo", software["GSK_RENDERER"])
        val gpu = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 3, gpu = true))
        assertNull(gpu["LIBGL_ALWAYS_SOFTWARE"])
        assertNull(gpu["GSK_RENDERER"])
    }

    @Test fun `dri3 is disabled for every X session, GPU or not`() {
        val plain = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 3))
        val gpu = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 3, gpu = true))
        assertEquals("1", plain["LIBGL_DRI3_DISABLE"])
        assertEquals("1", gpu["LIBGL_DRI3_DISABLE"])
    }

    @Test fun `sound and microphone each need their own switch`() {
        val sound = Permissions(display = true, audio = true)
        val mic = sound.copy(microphone = true)
        val audio = guestEnv(app(gui = true, permissions = sound), session(display = 2))
        assertEquals("1", audio["LAUNCHER_AUDIO"])
        assertEquals("120", audio["PULSE_LATENCY_MSEC"])
        assertNull(audio["LAUNCHER_MIC"])
        val recorded = guestEnv(app(gui = true, permissions = mic), session(display = 2))
        assertEquals("1", recorded["LAUNCHER_MIC"])
        assertEquals(MIC_SOURCE_NAME, recorded["PULSE_SOURCE"])
    }

    @Test fun `a Flathub app keeps the shared temp and names itself`() {
        val env = guestEnv(app(permissions = Permissions(display = true)), session(display = 5, flatpak = true))
        assertEquals("1", env["TESSERA_FLATPAK"])
        assertEquals("/tmp", env["TMPDIR"])
        assertNull(env["XDG_RUNTIME_DIR"])
    }

    @Test fun `compositing and adb are optional and named`() {
        assertEquals("1", guestEnv(app(), session(composite = true))["TESSERA_COMPOSITE"])
        assertEquals("/run/phone-adb", guestEnv(app(), session(adb = "/run/phone-adb"))[PhoneAdb.ENV])
    }

    @Test fun `a themed session gets the theme's variables and an unthemed one does not`() {
        val themed = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 2, theme = true))
        ThemeFiles.ENV.forEach { (key, value) ->
            // XDG_DATA_DIRS is extended with the Android hand-off share after the theme's own.
            val actual = themed[key]
            if (key == "XDG_DATA_DIRS") assertTrue(actual.orEmpty().contains(value))
            else assertEquals("themed session is missing $key", value, actual)
        }
        val plain = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 2))
        // XDG_DATA_DIRS is there for every GUI session (the Android hand-off); only the
        // theme directory marker must be absent.
        assertNull(plain["TESSERA_THEME"])
        assertFalse(plain.getValue("XDG_DATA_DIRS").contains(ThemeFiles.GUEST_DIR))
    }

    @Test fun `full resolution sessions carry their scale and stretched ones do not`() {
        val scaled = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 2, uiScale = 175))
        assertEquals("1.75", scaled["TESSERA_UI_SCALE"])
        assertEquals("1", scaled["GDK_SCALE"])
        assertEquals("1.75", scaled["QT_SCALE_FACTOR"])
        val stretched = guestEnv(app(gui = true, permissions = Permissions(display = true)), session(display = 2))
        listOf("TESSERA_UI_SCALE", "TESSERA_FIREFOX_SCALE", "GDK_SCALE", "GDK_DPI_SCALE", "QT_SCALE_FACTOR")
            .forEach { key -> assertNull(key, stretched[key]) }
    }

    @Test fun `no value carries a newline or NUL, since it becomes argv`() {
        val env = guestEnv(
            app(gui = true, cwd = "/home/user/a b", permissions = Permissions(display = true, audio = true, microphone = true)),
            session(display = 2, theme = true, uiScale = 150, adb = "/run/phone-adb"),
        )
        env.forEach { (key, value) ->
            assertFalse("$key contains a newline", value.contains('\n'))
            assertFalse("$key contains a NUL", value.contains('\u0000'))
            assertFalse("$key is blank", key.isBlank())
        }
    }
}
