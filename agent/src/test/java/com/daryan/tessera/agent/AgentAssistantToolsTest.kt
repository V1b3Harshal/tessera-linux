// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the pure `assistant.*` argument rules, mark resolution and wait-state detection. */
class AgentAssistantToolsTest {
    private fun node(
        text: String = "",
        desc: String = "",
        id: String = "",
        cls: String = "android.widget.Button",
        pkg: String = "com.example.app",
        bounds: UiBounds? = UiBounds(100, 200, 500, 300),
        checked: Boolean = false,
        enabled: Boolean = true,
    ) = UiNode(
        text = text,
        desc = desc,
        resourceId = id,
        className = cls,
        packageName = pkg,
        hint = "",
        bounds = bounds,
        clickable = true,
        longClickable = false,
        scrollable = false,
        checkable = false,
        checked = checked,
        enabled = enabled,
        focused = false,
        selected = false,
        password = false,
    )

    private fun marks(vararg items: JSONObject): JSONObject =
        JSONObject().put("marks", JSONArray().also { array -> items.forEach { array.put(it) } })

    @Test fun `marks accept a ref, a point or explicit bounds`() {
        val parsed = parseAssistantMarks(
            marks(
                JSONObject().put("ref", 3).put("label", "Continue"),
                JSONObject().put("x", 500).put("y", 900),
                JSONObject().put("bounds", JSONArray().put(10).put(20).put(300).put(400)),
            ),
        )
        assertEquals(3, parsed.size)
        assertEquals(3, parsed[0].ref)
        assertEquals("Continue", parsed[0].label)
        assertEquals(500, parsed[1].x)
        assertEquals(900, parsed[1].y)
        assertEquals(UiBounds(10, 20, 300, 400), parsed[2].bounds)
        assertTrue(parseAssistantMarks(JSONObject()).isEmpty())
        assertTrue(parseAssistantMarks(JSONObject().put("marks", JSONArray())).isEmpty())
    }

    @Test fun `marks reject ambiguous, missing or out of range sources`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantMarks(marks(JSONObject().put("ref", 1).put("x", 10).put("y", 20)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantMarks(marks(JSONObject().put("x", 10)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantMarks(marks(JSONObject().put("ref", 0)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantMarks(marks(JSONObject().put("x", -1).put("y", 10)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantMarks(marks(JSONObject().put("bounds", JSONArray().put(100).put(20).put(100).put(400))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantMarks(marks(JSONObject().put("ref", 1).put("label", "x".repeat(61))))
        }
        val tooMany = JSONObject().put(
            "marks",
            JSONArray().also { array -> repeat(ASSISTANT_MAX_MARKS + 1) { array.put(JSONObject().put("ref", it + 1)) } },
        )
        assertThrows(IllegalArgumentException::class.java) { parseAssistantMarks(tooMany) }
    }

    @Test fun `options require two to four unique nonempty strings`() {
        val args = JSONObject().put("options", JSONArray().put("Yes").put("No"))
        assertEquals(listOf("Yes", "No"), parseAssistantOptions(args))
        assertTrue(parseAssistantOptions(JSONObject()).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantOptions(JSONObject().put("options", JSONArray().put("Only")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantOptions(JSONObject().put("options", JSONArray().put("Yes").put("yes").put("Yes")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantOptions(JSONObject().put("options", JSONArray().put("Yes").put(" ")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantOptions(JSONObject().put("options", JSONArray().put("1").put("2").put("3").put("4").put("5")))
        }
    }

    @Test fun `point_out validates style, seconds and wait`() {
        val defaults = parseAssistantPointOut(JSONObject())
        assertEquals("box", defaults.style)
        assertEquals(10, defaults.seconds)
        assertFalse(defaults.wait)
        val circle = parseAssistantPointOut(
            JSONObject().put("style", "circle").put("seconds", 30).put("wait", true)
                .put("marks", JSONArray().put(JSONObject().put("ref", 1))),
        )
        assertEquals("circle", circle.style)
        assertEquals(30, circle.seconds)
        assertTrue(circle.wait)
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantPointOut(JSONObject().put("style", "star"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantPointOut(JSONObject().put("seconds", 0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantPointOut(JSONObject().put("seconds", 61))
        }
    }

    @Test fun `timeout accepts 5 to 600 seconds`() {
        assertEquals(180_000L, parseAssistantTimeoutMs(JSONObject()))
        assertEquals(5_000L, parseAssistantTimeoutMs(JSONObject().put("timeoutSec", 5)))
        assertEquals(600_000L, parseAssistantTimeoutMs(JSONObject().put("timeoutSec", 600)))
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantTimeoutMs(JSONObject().put("timeoutSec", 4))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantTimeoutMs(JSONObject().put("timeoutSec", "soon"))
        }
    }

    @Test fun `marks resolve refs against the last dump and points to a square`() {
        val hierarchy = UiHierarchy(
            rotation = 0,
            nodes = listOf(
                node(text = "Search", id = "com.example.app:id/search", bounds = UiBounds(40, 100, 700, 180)),
                node(text = "", desc = "Send message", cls = "android.widget.ImageButton"),
            ),
            totalNodes = 2,
        )
        val resolved = resolveAssistantMarks(
            listOf(
                AssistantMark(ref = 1),
                AssistantMark(ref = 2, label = "Tap to send"),
                AssistantMark(x = 30, y = 40, label = "Here"),
            ),
            hierarchy,
        )
        assertEquals(3, resolved.size)
        assertEquals(UiBounds(40, 100, 700, 180), resolved[0].bounds)
        assertEquals("Search", resolved[0].label)
        assertEquals(1, resolved[0].ref)
        assertEquals("Tap to send", resolved[1].label)
        assertEquals("Send message", resolved[1].node!!.desc)
        assertEquals(UiBounds(0, 0, 86, 96), resolved[2].bounds)
        assertNull(resolved[2].node)
        assertNull(resolved[2].ref)
    }

    @Test fun `marks fail closed without a dump or with a stale ref`() {
        val error = assertThrows(IllegalStateException::class.java) {
            resolveAssistantMarks(listOf(AssistantMark(ref = 1)), null)
        }
        assertTrue(error.message!!, error.message!!.contains("device.ui"))
        val hierarchy = UiHierarchy(0, listOf(node(text = "Only one")), 1)
        assertThrows(IllegalArgumentException::class.java) {
            resolveAssistantMarks(listOf(AssistantMark(ref = 2)), hierarchy)
        }
    }

    @Test fun `mark state reports pending, changed and gone`() {
        val toggle = node(text = "Wi-Fi", id = "com.example.app:id/wifi", cls = "android.widget.Switch")
        val same = UiHierarchy(0, listOf(toggle), 1)
        assertEquals(MarkState.PENDING, markState(toggle, same))
        val flipped = UiHierarchy(0, listOf(toggle.copy(checked = true)), 1)
        assertEquals(MarkState.DONE, markState(toggle, flipped))
        val gone = UiHierarchy(0, listOf(node(text = "Other", id = "com.example.app:id/other")), 1)
        assertEquals(MarkState.GONE, markState(toggle, gone))
        assertEquals("com.example.app", foregroundPackage(same))
    }

    @Test fun `text field change counts as the user acting`() {
        val field = node(
            text = "",
            id = "com.example.app:id/name",
            cls = "android.widget.EditText",
            bounds = UiBounds(40, 300, 900, 380),
        )
        val typed = field.copy(text = "Ada Lovelace")
        val hierarchy = UiHierarchy(0, listOf(typed), 1)
        assertEquals(MarkState.DONE, markState(field, hierarchy))
    }

    @Test fun `an unlabelled text field stays the same field after it gains text`() {
        val field = node(
            text = "",
            id = "",
            desc = "",
            cls = "android.widget.EditText",
            bounds = UiBounds(40, 300, 900, 380),
        )
        val typed = field.copy(text = "term", bounds = UiBounds(30, 280, 950, 400))
        val hierarchy = UiHierarchy(0, listOf(typed), 1)
        assertEquals(MarkState.DONE, markState(field, hierarchy))
        assertEquals(MarkState.PENDING, markState(field, UiHierarchy(0, listOf(field), 1)))
    }
}
