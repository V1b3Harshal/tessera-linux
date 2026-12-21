// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the pure `device.vdisplay` request rules: display-0 refusal, caps and approval routing. */
class AgentVDisplayToolsTest {
    private fun args(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply {
        for ((k, v) in pairs) put(k, v)
    }

    @Test fun `every display-0 form is refused before any binder call`() {
        for (zero in listOf(0, -1, 1.5, "0", true)) {
            val e = assertThrows(IllegalArgumentException::class.java) {
                parseVDisplayRequest(args("verb" to "tree", "display" to zero))
            }
            assertTrue(e.message!!.contains("display") || e.message!!.contains("integer"))
        }
        val missing = assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "tap", "x" to 10, "y" to 20))
        }
        assertTrue(missing.message!!.contains("display"))
    }

    @Test fun `display 0 is refused by every display-taking verb`() {
        val verbs = listOf(
            args("verb" to "launch", "display" to 0, "component" to "com.android.settings"),
            args("verb" to "tap", "display" to 0, "x" to 10, "y" to 20),
            args("verb" to "text", "display" to 0, "value" to "hi"),
            args("verb" to "release", "display" to 0),
            args("verb" to "shot", "display" to 0),
        )
        for (a in verbs) {
            val e = assertThrows(IllegalArgumentException::class.java) { parseVDisplayRequest(a) }
            assertTrue(e.message!!, e.message!!.contains("display 0"))
        }
    }

    @Test fun `create validates dimensions and pixel ceiling`() {
        val defaults = parseVDisplayRequest(args("verb" to "create")) as VDisplayRequest.Create
        assertEquals(1080, defaults.width)
        assertEquals(1920, defaults.height)
        assertEquals(420, defaults.density)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "create", "width" to 100))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "create", "width" to 2400, "height" to 2400))
        }
    }

    @Test fun `launch accepts package and package-activity and rejects shell text`() {
        val pkg = parseVDisplayRequest(args("verb" to "launch", "display" to 4, "component" to "com.android.settings"))
        assertEquals(VDisplayRequest.Launch(4, "com.android.settings"), pkg)
        val full = parseVDisplayRequest(
            args("verb" to "launch", "display" to 4, "component" to "com.android.settings/.Settings"),
        )
        assertEquals("com.android.settings/.Settings", (full as VDisplayRequest.Launch).component)
        for (bad in listOf("com.android.settings; rm -rf /", "a b", "", "nodot")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseVDisplayRequest(args("verb" to "launch", "display" to 4, "component" to bad))
            }
        }
    }

    @Test fun `tap selects by point or selector but not both`() {
        val point = parseVDisplayRequest(args("verb" to "tap", "display" to 4, "x" to 10, "y" to 20)) as VDisplayRequest.Tap
        assertEquals(10, point.x)
        assertEquals(20, point.y)
        val byText = parseVDisplayRequest(args("verb" to "tap", "display" to 4, "text" to "7")) as VDisplayRequest.Tap
        assertEquals("7", byText.selector.text)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "tap", "display" to 4, "x" to 10))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "tap", "display" to 4, "x" to 10, "y" to 20, "text" to "7"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "tap", "display" to 4))
        }
    }

    @Test fun `swipe text key wait and shot validate their caps`() {
        val swipe = parseVDisplayRequest(
            args("verb" to "swipe", "display" to 5, "x1" to 0, "y1" to 0, "x2" to 100, "y2" to 200, "durationMs" to 250),
        ) as VDisplayRequest.Swipe
        assertEquals(250, swipe.durationMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "swipe", "display" to 5, "x1" to 0, "y1" to 0, "x2" to 1, "y2" to 1, "durationMs" to 10))
        }
        val text = parseVDisplayRequest(args("verb" to "text", "display" to 5, "value" to "hello")) as VDisplayRequest.Text
        assertEquals("hello", text.value)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "text", "display" to 5, "value" to "bad\nvalue"))
        }
        val key = parseVDisplayRequest(args("verb" to "key", "display" to 5, "key" to "home")) as VDisplayRequest.Key
        assertEquals("KEYCODE_HOME", key.key)
        val wait = parseVDisplayRequest(args("verb" to "wait", "display" to 5, "text" to "Result", "timeoutMs" to 2000)) as VDisplayRequest.Wait
        assertEquals(2000L, wait.timeoutMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "wait", "display" to 5))
        }
        val shot = parseVDisplayRequest(args("verb" to "shot", "display" to 5, "path" to "/sdcard/Download/x.png")) as VDisplayRequest.Shot
        assertEquals("/sdcard/Download/x.png", shot.path)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "shot", "display" to 5, "path" to "relative.png"))
        }
    }

    @Test fun `tree and list parse cleanly and unknown verb names the full verb set`() {
        val tree = parseVDisplayRequest(
            args("verb" to "tree", "display" to 7, "filter" to "calc", "clickableOnly" to true, "limit" to 20),
        ) as VDisplayRequest.Tree
        assertEquals("calc", tree.filter)
        assertTrue(tree.clickableOnly)
        assertEquals(20, tree.limit)
        assertEquals(VDisplayRequest.ListDisplays, parseVDisplayRequest(args("verb" to "list")))
        val e = assertThrows(IllegalArgumentException::class.java) { parseVDisplayRequest(args("verb" to "explode")) }
        assertTrue(VDISPLAY_VERBS.all { it in e.message!! })
    }

    @Test fun `approval routes to state-changing verbs and not to reads or cleanup`() {
        for (verb in listOf("create", "launch", "tap", "long_press", "swipe", "scroll", "text", "key", "press", "find", "collect")) {
            assertTrue(verb, vdisplayEscalates(args("verb" to verb)))
        }
        for (verb in listOf("tree", "wait", "wait_for", "shot", "release", "list")) {
            assertFalse(verb, vdisplayEscalates(args("verb" to verb)))
        }
    }

    @Test fun `vdisplay new verbs parse selectors refs and bounds`() {
        val longPress = parseVDisplayRequest(
            args("verb" to "long_press", "display" to 4, "ref" to 7, "durationMs" to 800),
        ) as VDisplayRequest.LongPress
        assertEquals(7, longPress.selector.ref)
        assertEquals(800, longPress.durationMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "long_press", "display" to 4))
        }

        val scroll = parseVDisplayRequest(
            args("verb" to "scroll", "display" to 4, "direction" to "up", "id" to "list", "amount" to 0.4),
        ) as VDisplayRequest.Scroll
        assertEquals("up", scroll.direction)
        assertEquals("list", scroll.container.resourceId)
        assertEquals(0.4, scroll.amount, 0.0001)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "scroll", "display" to 4, "amount" to 0.99))
        }

        val press = parseVDisplayRequest(args("verb" to "press", "display" to 4, "press" to "quick_settings")) as VDisplayRequest.Press
        assertEquals("quick_settings", press.name)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "press", "display" to 4, "press" to "volume_up"))
        }

        val waitFor = parseVDisplayRequest(
            args("verb" to "wait_for", "display" to 4, "text" to "Done", "gone" to "Loading", "settled" to true),
        ) as VDisplayRequest.WaitFor
        assertEquals("Done", waitFor.spec.selector.text)
        assertEquals("Loading", waitFor.spec.gone)
        assertTrue(waitFor.spec.settled)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "wait_for", "display" to 4))
        }

        val find = parseVDisplayRequest(
            args("verb" to "find", "display" to 4, "text" to "Privacy", "maxScrolls" to 5),
        ) as VDisplayRequest.Find
        assertEquals(5, find.spec.maxScrolls)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "find", "display" to 4))
        }

        val collect = parseVDisplayRequest(
            args("verb" to "collect", "display" to 4, "direction" to "down", "maxChars" to 2000),
        ) as VDisplayRequest.Collect
        assertEquals(2000, collect.spec.maxChars)
        assertThrows(IllegalArgumentException::class.java) {
            parseVDisplayRequest(args("verb" to "collect", "display" to 4, "maxChars" to 10))
        }

        for (verb in listOf("long_press", "scroll", "press", "wait_for", "find", "collect")) {
            val e = assertThrows(IllegalArgumentException::class.java) {
                parseVDisplayRequest(args("verb" to verb, "display" to 0))
            }
            assertTrue(verb, e.message!!.contains("display 0"))
        }
    }
}
