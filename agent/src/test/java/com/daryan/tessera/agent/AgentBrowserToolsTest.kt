// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Pins the pure `browser.*` argument, URL, ref and output-path rules. */
class AgentBrowserToolsTest {
    @Test fun `goto accepts web, file, about and data urls and defaults its timeout`() {
        val web = parseBrowserGoto(JSONObject().put("url", "https://example.com/page?q=1"))
        assertEquals("https://example.com/page?q=1", web.url)
        assertEquals(BROWSER_GOTO_TIMEOUT_DEFAULT, web.timeoutMs)
        assertEquals("file:///tmp/a.html", parseBrowserGoto(JSONObject().put("url", "file:///tmp/a.html")).url)
        assertEquals("about:blank", parseBrowserGoto(JSONObject().put("url", "about:blank")).url)
        assertEquals(
            "data:text/html,<h1>hi</h1>",
            parseBrowserGoto(JSONObject().put("url", "data:text/html,<h1>hi</h1>")).url,
        )
        assertEquals(1500, parseBrowserGoto(JSONObject().put("url", "http://a.test").put("timeoutMs", 1500)).timeoutMs)
    }

    @Test fun `goto rejects missing urls, other schemes, control characters and bad timeouts`() {
        assertThrows(IllegalArgumentException::class.java) { parseBrowserGoto(JSONObject()) }
        for (bad in listOf(
            "javascript:alert(1)",
            "chrome://version",
            "ftp://example.com",
            "file:///x\u0000y",
            "https://example.com/" + "a".repeat(BROWSER_URL_MAX),
            "https://example.com/\nnext",
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                parseBrowserGoto(JSONObject().put("url", bad))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserGoto(JSONObject().put("url", "https://a.test").put("timeoutMs", 999))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserGoto(JSONObject().put("url", "https://a.test").put("timeoutMs", 60001))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserGoto(JSONObject().put("url", "https://a.test").put("timeoutMs", "slow"))
        }
    }

    @Test fun `url validation requires a host for http and https and lowercases scheme checks`() {
        assertEquals("HTTP://Example.com", validateBrowserUrl("HTTP://Example.com"))
        assertThrows(IllegalArgumentException::class.java) { validateBrowserUrl("https://") }
        assertThrows(IllegalArgumentException::class.java) { validateBrowserUrl("   ") }
        assertThrows(IllegalArgumentException::class.java) { validateBrowserUrl("no-scheme/page") }
    }

    @Test fun `snapshot defaults and bounds text and element caps`() {
        val defaults = parseBrowserSnapshot(JSONObject())
        assertEquals(BROWSER_SNAPSHOT_TEXT_DEFAULT, defaults.maxText)
        assertEquals(BROWSER_ELEMENTS_DEFAULT, defaults.maxElements)
        assertEquals(500, parseBrowserSnapshot(JSONObject().put("maxText", 500)).maxText)
        assertEquals(50000, parseBrowserSnapshot(JSONObject().put("maxText", 50000)).maxText)
        assertEquals(1, parseBrowserSnapshot(JSONObject().put("maxElements", 1)).maxElements)
        assertEquals(300, parseBrowserSnapshot(JSONObject().put("maxElements", 300)).maxElements)
        assertThrows(IllegalArgumentException::class.java) { parseBrowserSnapshot(JSONObject().put("maxText", 499)) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserSnapshot(JSONObject().put("maxText", 50001)) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserSnapshot(JSONObject().put("maxElements", 0)) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserSnapshot(JSONObject().put("maxElements", 301)) }
    }

    @Test fun `click and type take exactly one of ref or selector and reject malformed refs`() {
        val byRef = parseBrowserClick(JSONObject().put("ref", " e1 "))
        assertEquals("e1", byRef.ref)
        assertNull(byRef.selector)
        val bySelector = parseBrowserClick(JSONObject().put("selector", " button.submit "))
        assertNull(bySelector.ref)
        assertEquals("button.submit", bySelector.selector)
        assertEquals("e300", parseBrowserClick(JSONObject().put("ref", "e300")).ref)

        assertThrows(IllegalArgumentException::class.java) { parseBrowserClick(JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserClick(JSONObject().put("ref", "e1").put("selector", "a"))
        }
        for (bad in listOf("e0", "e301", "e", "x1", "e01", "e-1")) {
            assertThrows(IllegalArgumentException::class.java) {
                parseBrowserClick(JSONObject().put("ref", bad))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserClick(JSONObject().put("selector", "a".repeat(BROWSER_SELECTOR_MAX + 1)))
        }
    }

    @Test fun `type needs bounded non-empty text and optional single target`() {
        val plain = parseBrowserType(JSONObject().put("text", "hello"))
        assertEquals("hello", plain.text)
        assertNull(plain.ref)
        assertNull(plain.selector)
        val targeted = parseBrowserType(JSONObject().put("text", "hi").put("selector", "#q"))
        assertEquals("#q", targeted.selector)
        assertEquals("e2", parseBrowserType(JSONObject().put("text", "x").put("ref", "e2")).ref)

        assertThrows(IllegalArgumentException::class.java) { parseBrowserType(JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserType(JSONObject().put("text", "")) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserType(JSONObject().put("text", 5)) }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserType(JSONObject().put("text", "x".repeat(BROWSER_TYPE_MAX + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserType(JSONObject().put("text", "a\u0000b"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserType(JSONObject().put("text", "x").put("ref", "e1").put("selector", "a"))
        }
    }

    @Test fun `press accepts named keys with flexible casing and rejects others`() {
        assertEquals("enter", parseBrowserPress(JSONObject().put("key", " Enter ")).key)
        assertEquals("arrowdown", parseBrowserPress(JSONObject().put("key", "Arrow Down")).key)
        assertEquals("pageup", parseBrowserPress(JSONObject().put("key", "page_up")).key)
        assertEquals("space", parseBrowserPress(JSONObject().put("key", "SPACE")).key)
        assertThrows(IllegalArgumentException::class.java) { parseBrowserPress(JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserPress(JSONObject().put("key", "f5")) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserPress(JSONObject().put("key", "a")) }
    }

    @Test fun `wait_for takes exactly one condition with bounded timeout and flags`() {
        val text = parseBrowserWaitFor(JSONObject().put("text", "  Done "))
        assertEquals("text", text.condition)
        assertEquals("Done", text.value)
        assertFalse(text.gone)
        assertFalse(text.caseSensitive)
        assertEquals(BROWSER_WAIT_TIMEOUT_DEFAULT, text.timeoutMs)
        val gone = parseBrowserWaitFor(
            JSONObject().put("selector", "#spinner").put("gone", true).put("timeoutMs", 250),
        )
        assertEquals("selector", gone.condition)
        assertTrue(gone.gone)
        assertEquals(250, gone.timeoutMs)
        val ref = parseBrowserWaitFor(JSONObject().put("ref", "e9").put("caseSensitive", true))
        assertEquals("e9", ref.value)

        assertThrows(IllegalArgumentException::class.java) { parseBrowserWaitFor(JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserWaitFor(JSONObject().put("text", "a").put("selector", "a"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserWaitFor(JSONObject().put("text", " "))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserWaitFor(JSONObject().put("text", "x".repeat(BROWSER_TEXT_MAX + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserWaitFor(JSONObject().put("ref", "e0"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserWaitFor(JSONObject().put("text", "ok").put("timeoutMs", 99))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserWaitFor(JSONObject().put("text", "ok").put("timeoutMs", 60001))
        }
    }

    @Test fun `eval requires a bounded expression and timeout`() {
        val parsed = parseBrowserEval(JSONObject().put("expression", " document.title "))
        assertEquals(" document.title ", parsed.expression)
        assertEquals(BROWSER_EVAL_TIMEOUT_DEFAULT, parsed.timeoutMs)
        assertEquals(500, parseBrowserEval(JSONObject().put("expression", "1").put("timeoutMs", 500)).timeoutMs)
        assertThrows(IllegalArgumentException::class.java) { parseBrowserEval(JSONObject()) }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserEval(JSONObject().put("expression", "x".repeat(BROWSER_EVAL_MAX + 1)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserEval(JSONObject().put("expression", "1").put("timeoutMs", 499))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseBrowserEval(JSONObject().put("expression", "1").put("timeoutMs", 60001))
        }
    }

    @Test fun `screenshot bounds maxDim and defaults blank path`() {
        val defaults = parseBrowserScreenshot(JSONObject())
        assertEquals(BROWSER_SCREENSHOT_DIM_DEFAULT, defaults.maxDim)
        assertNull(defaults.path)
        assertEquals(240, parseBrowserScreenshot(JSONObject().put("maxDim", 240)).maxDim)
        assertEquals(2400, parseBrowserScreenshot(JSONObject().put("maxDim", 2400)).maxDim)
        assertEquals("/sdcard/Pictures/a.png", parseBrowserScreenshot(JSONObject().put("path", " /sdcard/Pictures/a.png ")).path)
        assertThrows(IllegalArgumentException::class.java) { parseBrowserScreenshot(JSONObject().put("maxDim", 239)) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserScreenshot(JSONObject().put("maxDim", 2401)) }
        assertThrows(IllegalArgumentException::class.java) { parseBrowserScreenshot(JSONObject().put("maxDim", "big")) }
    }

    @Test fun `screenshot paths stay under shared storage or the diagnostics folder`() {
        val diag = "/data/user/0/com.daryan.tessera/files/agent"
        assertEquals(
            File("/sdcard/Download/tessera-browser-1.png"),
            browserShotFile("/sdcard/Download/tessera-browser-1.png", diag),
        )
        assertEquals(
            File("/storage/emulated/0/Pictures/shot.png"),
            browserShotFile("/storage/emulated/0/Pictures/shot.png", diag),
        )
        assertEquals(File(diag, "shot.png"), browserShotFile("$diag/shot.png", diag))
        val fallback = browserShotFile(null, diag)
        assertTrue(fallback.path.startsWith("/sdcard/Download/tessera-browser-"))
        assertTrue(fallback.name.endsWith(".png"))
        val fallbackInDiag = browserShotFile(null, diag, now = 1234L)
        assertEquals(File("/sdcard/Download", "tessera-browser-1234.png"), fallbackInDiag)

        assertThrows(IllegalArgumentException::class.java) { browserShotFile("relative.png", diag) }
        assertThrows(IllegalArgumentException::class.java) { browserShotFile("/data/data/com.daryan.tessera/a.png", diag) }
        assertThrows(IllegalArgumentException::class.java) { browserShotFile("/sdcard/../data/x.png", diag) }
        assertThrows(IllegalArgumentException::class.java) { browserShotFile("/system/bin/x.png", diag) }
        assertThrows(IllegalArgumentException::class.java) {
            browserShotFile("$diag/../other/x.png", diag)
        }
    }

    @Test fun `registry parser accepts a helper registration and rejects malformed ones`() {
        val token = "a".repeat(48)
        val ok = BrowserServer.parseRegistry(
            JSONObject()
                .put("version", 1)
                .put("pid", 4242)
                .put("port", 46369)
                .put("token", token)
                .put("startedAt", "2026-12-21T13:43:05.714Z")
                .put("chromePid", 4300)
                .toString(),
        )
        assertEquals(46369, ok?.port)
        assertEquals(token, ok?.token)
        assertEquals(4242, ok?.pid)
        assertEquals(4300, ok?.chromePid)

        val noChrome = BrowserServer.parseRegistry(
            JSONObject().put("pid", 4242).put("port", 1).put("token", token).put("chromePid", 0).toString(),
        )
        assertNull(noChrome?.chromePid)

        for (bad in listOf(
            "",
            "not json",
            "[]",
            JSONObject().put("pid", 4242).put("port", 0).put("token", token).toString(),
            JSONObject().put("pid", 1).put("port", 8080).put("token", token).toString(),
            JSONObject().put("pid", 4242).put("port", 70000).put("token", token).toString(),
            JSONObject().put("pid", 4242).put("port", 8080).put("token", "short").toString(),
            JSONObject().put("pid", 4242).put("port", 8080).put("token", "Z".repeat(48)).toString(),
            "{\"pid\":4242,\"port\":8080,\"token\":\"$token\"}" + " ".repeat(8200),
        )) {
            assertNull(BrowserServer.parseRegistry(bad))
        }
    }
}
