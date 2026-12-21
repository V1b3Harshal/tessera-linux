// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure rules the UI controller, macro loader and comms/clock recipes rely on: the
 * uiautomator XML parser, foreground matching, step validation and every read-back parser.
 */
class AgentUiMacroCommsTest {
    // ---- uiautomator XML and selectors ------------------------------------------------------

    private val hierarchyXml = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="3">
        <node index="0" text="" resource-id="com.android.settings:id/search_action_bar" class="android.widget.LinearLayout" package="com.android.settings" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[45,521][1227,656]" drawing-order="3" hint="">
        <node index="0" text="Search Settings" resource-id="com.android.settings:id/search_bar_title" class="android.widget.TextView" package="com.android.settings" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[208,558][555,618]" drawing-order="1" hint="Search &amp; more" />
        </hierarchy>
    """.trimIndent()

    @Test fun `uiautomator hierarchy parses nodes bounds centers and entities`() {
        val parsed = parseUiHierarchy(hierarchyXml)
        assertEquals(3, parsed.rotation)
        assertEquals(2, parsed.nodes.size)
        assertEquals(2, parsed.totalNodes)
        assertFalse(parsed.truncated)
        assertTrue(parsed.xmlComplete)
        val bar = parsed.nodes[0]
        assertEquals("com.android.settings:id/search_action_bar", bar.resourceId)
        assertTrue(bar.clickable)
        assertNotNull(bar.bounds)
        assertEquals(636, bar.bounds!!.centerX)
        assertEquals(588, bar.bounds!!.centerY)
        val title = parsed.nodes[1]
        assertEquals("Search Settings", title.text)
        assertEquals("Search & more", title.hint)
        assertFalse(title.clickable)
        val json = bar.toJson()
        assertEquals("com.android.settings:id/search_action_bar", json.getString("id"))
        assertEquals(636, json.getJSONArray("center").getInt(0))
        assertEquals(588, json.getJSONArray("center").getInt(1))
        assertFalse(json.has("enabled"))
    }

    @Test fun `a cut hierarchy is marked incomplete and truncated`() {
        val cut = hierarchyXml.substringBefore("</hierarchy>") + "<node index=\"2\" text=\"wi"
        val parsed = parseUiHierarchy(cut)
        assertFalse(parsed.xmlComplete)
        assertEquals(2, parsed.nodes.size)
    }

    @Test fun `node cap marks the hierarchy truncated`() {
        val parsed = parseUiHierarchy(hierarchyXml, maxNodes = 1)
        assertEquals(1, parsed.nodes.size)
        assertEquals(2, parsed.totalNodes)
        assertTrue(parsed.truncated)
    }

    @Test fun `selector prefers a clickable node and matches resource id short form`() {
        val parsed = parseUiHierarchy(hierarchyXml)
        val byText = findUiNode(parsed, UiSelector(text = "search settings"))
        assertNotNull(byText)
        assertFalse(byText!!.clickable)
        assertEquals(381, byText.bounds!!.centerX)
        val byId = findUiNode(parsed, UiSelector(resourceId = "search_bar_title"))
        assertEquals("Search Settings", byId!!.text)
        assertNull(findUiNode(parsed, UiSelector(text = "does-not-exist")))
        assertEquals(
            "Search Settings",
            findUiNode(parsed, UiSelector(text = "Search Settings"), requireBounds = true)!!.text,
        )

        val twins = parseUiHierarchy(
            """<hierarchy rotation="0">""" +
                """<node text="Wi-Fi" class="android.widget.TextView" clickable="false" bounds="[0,0][100,40]" />""" +
                """<node text="Wi-Fi" class="android.widget.Button" clickable="true" bounds="[0,100][100,140]" />""" +
                """</hierarchy>""",
        )
        val clickable = findUiNode(twins, UiSelector(text = "Wi-Fi"))!!
        assertTrue(clickable.clickable)
        assertEquals(120, clickable.bounds!!.centerY)
    }

    @Test fun `parse ui dump request applies defaults and rejects bad fields`() {
        val dump = parseUiRequest(JSONObject().put("verb", "dump")) as UiRequest.Dump
        assertEquals(150, dump.limit)
        assertFalse(dump.clickableOnly)
        assertNull(dump.filter)

        val filtered = parseUiRequest(
            JSONObject().put("verb", "dump").put("filter", "wifi").put("clickableOnly", true).put("limit", 20),
        ) as UiRequest.Dump
        assertEquals("wifi", filtered.filter)
        assertEquals(20, filtered.limit)

        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "dump").put("limit", 5000))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "nope"))
        }
    }

    @Test fun `tap takes either coordinates or a selector never both`() {
        val point = parseUiRequest(JSONObject().put("verb", "tap").put("x", 100).put("y", 200)) as UiRequest.Tap
        assertEquals(100, point.x)
        assertEquals(200, point.y)
        assertTrue(point.selector.isEmpty)

        val selector = parseUiRequest(
            JSONObject().put("verb", "tap").put("text", "Wi-Fi").put("clickable", true),
        ) as UiRequest.Tap
        assertNull(selector.x)
        assertEquals("Wi-Fi", selector.selector.text)
        assertEquals(true, selector.selector.clickable)

        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "tap"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "tap").put("x", 10))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "tap").put("x", 10).put("y", 10).put("text", "x"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "tap").put("x", 10001).put("y", 10))
        }
    }

    @Test fun `swipe text key and wait validate their bounds`() {
        val swipe = parseUiRequest(
            JSONObject().put("verb", "swipe").put("x1", 10).put("y1", 20).put("x2", 30).put("y2", 40),
        ) as UiRequest.Swipe
        assertEquals(300, swipe.durationMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "swipe").put("x1", 1).put("y1", 2).put("x2", 3))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(
                JSONObject().put("verb", "swipe").put("x1", 1).put("y1", 2).put("x2", 3).put("y2", 4).put("durationMs", 10),
            )
        }

        val text = parseUiRequest(JSONObject().put("verb", "text").put("value", "hello world")) as UiRequest.Text
        assertEquals("hello world", text.value)
        assertEquals("hello%sworld", encodeInputText(text.value))
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "text").put("value", "line\nbreak"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "text").put("value", ""))
        }

        assertEquals("KEYCODE_HOME", normalizeKey("home"))
        assertEquals("KEYCODE_HOME", normalizeKey("KEYCODE_HOME"))
        assertEquals("26", normalizeKey("26"))
        assertThrows(IllegalArgumentException::class.java) { normalizeKey("KEY CODE") }
        val key = parseUiRequest(JSONObject().put("verb", "key").put("key", "back")) as UiRequest.Key
        assertEquals("KEYCODE_BACK", key.key)

        val wait = parseUiRequest(JSONObject().put("verb", "wait").put("desc", "Wi-Fi")) as UiRequest.Wait
        assertEquals(5_000, wait.timeoutMs)
        assertEquals(300, wait.intervalMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "wait"))
        }
    }

    @Test fun `only input verbs escalate`() {
        for (verb in listOf("tap", "long_press", "swipe", "scroll", "text", "key", "press", "find", "collect")) {
            assertTrue(verb, uiEscalates(JSONObject().put("verb", verb)))
        }
        for (verb in listOf("dump", "wait", "wait_for", "current", "shot")) {
            assertFalse(verb, uiEscalates(JSONObject().put("verb", verb)))
        }
    }

    @Test fun `new ui verbs parse and enforce their bounds`() {
        val press = parseUiRequest(JSONObject().put("verb", "long_press").put("text", "Row")) as UiRequest.LongPress
        assertEquals("Row", press.selector.text)
        assertEquals(600, press.durationMs)
        val pressPoint = parseUiRequest(
            JSONObject().put("verb", "long_press").put("x", 10).put("y", 20).put("durationMs", 900),
        ) as UiRequest.LongPress
        assertEquals(900, pressPoint.durationMs)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "long_press").put("x", 10).put("y", 20).put("durationMs", 50))
        }

        val scroll = parseUiRequest(JSONObject().put("verb", "scroll")) as UiRequest.Scroll
        assertEquals("down", scroll.direction)
        assertEquals(0.6, scroll.amount, 0.0001)
        val byId = parseUiRequest(
            JSONObject().put("verb", "scroll").put("direction", "up").put("id", "list").put("amount", 0.3),
        ) as UiRequest.Scroll
        assertEquals("list", byId.container.resourceId)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "scroll").put("amount", 0.95))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "scroll").put("direction", "sideways"))
        }

        val pressVerb = parseUiRequest(JSONObject().put("verb", "press").put("press", "home")) as UiRequest.Press
        assertEquals("home", pressVerb.name)
        val alias = parseUiRequest(JSONObject().put("verb", "press").put("name", "back")) as UiRequest.Press
        assertEquals("back", alias.name)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "press").put("press", "power"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "press"))
        }

        val waitFor = parseUiRequest(
            JSONObject().put("verb", "wait_for").put("text", "Done").put("gone", "Loading").put("app", "com.android.settings"),
        ) as UiRequest.WaitFor
        assertEquals("Done", waitFor.selector.text)
        assertEquals("Loading", waitFor.gone)
        assertEquals("com.android.settings", waitFor.app)
        assertEquals(10_000, waitFor.timeoutMs)
        assertFalse(waitFor.settled)
        val settled = parseUiRequest(JSONObject().put("verb", "wait_for").put("settled", true)) as UiRequest.WaitFor
        assertTrue(settled.settled)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "wait_for"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "wait_for").put("settled", true).put("timeoutMs", 99))
        }

        val find = parseUiRequest(
            JSONObject().put("verb", "find").put("text", "Privacy").put("direction", "up").put("maxScrolls", 3),
        ) as UiRequest.Find
        assertEquals(3, find.maxScrolls)
        assertEquals("up", find.direction)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "find").put("text", "x").put("maxScrolls", 21))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "find"))
        }

        val collect = parseUiRequest(JSONObject().put("verb", "collect")) as UiRequest.Collect
        assertEquals(8, collect.maxScrolls)
        assertEquals(4_000, collect.maxChars)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "collect").put("maxChars", 50))
        }

        val shot = parseUiRequest(JSONObject().put("verb", "shot")) as UiRequest.Shot
        assertEquals(1_280, shot.maxDim)
        assertNull(shot.path)
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "shot").put("path", "relative.png"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "shot").put("maxDim", 100))
        }
    }

    @Test fun `refs resolve against the last hierarchy and stale refs are refused`() {
        val parsed = parseUiHierarchy(hierarchyXml)
        val title = parsed.nodes[1]
        assertEquals(2, refOf(parsed, title))
        val byRef = findUiNode(parsed, UiSelector(ref = 2))
        assertEquals("Search Settings", byRef!!.text)
        assertEquals(2, refOf(parsed, byRef))
        assertNull(findUiNode(parsed, UiSelector(ref = 3)))
        assertNull(findUiNode(parsed, UiSelector(ref = 0)))
        assertNull(findUiNode(parsed, UiSelector(ref = 2, text = "something else")))
        assertTrue(UiSelector(ref = 2).describe().contains("ref=2"))
        val withRef = title.toJson(2)
        assertEquals(2, withRef.getInt("ref"))
        assertFalse(title.toJson().has("ref"))
    }

    @Test fun `hierarchy signature changes when text checked or bounds change`() {
        val base = parseUiHierarchy(hierarchyXml)
        assertEquals(hierarchySignature(base), hierarchySignature(parseUiHierarchy(hierarchyXml)))
        val textChanged = parseUiHierarchy(hierarchyXml.replace("Search Settings", "Network"))
        assertTrue(hierarchySignature(base) != hierarchySignature(textChanged))
        val boundsChanged = parseUiHierarchy(hierarchyXml.replace("[208,558][555,618]", "[208,558][555,700]"))
        assertTrue(hierarchySignature(base) != hierarchySignature(boundsChanged))
    }

    @Test fun `occluder skips ancestors and children but flags a later overlay`() {
        fun xml(extra: String) = parseUiHierarchy(
            """<hierarchy rotation="0">""" +
                """<node text="" class="android.widget.FrameLayout" package="com.example.app" clickable="true" bounds="[0,0][1000,1000]" />""" +
                """<node text="Save" class="android.widget.Button" package="com.example.app" clickable="true" bounds="[100,100][300,300]" />""" +
                """<node text="Save" class="android.widget.TextView" package="com.example.app" clickable="false" bounds="[120,120][200,200]" />""" +
                extra +
                """</hierarchy>""",
        )
        val clean = xml("")
        val button = clean.nodes[1]
        assertNull(occluderAt(clean, button))

        val samePackageText = xml(
            """<node text="label" class="android.widget.TextView" package="com.example.app" clickable="false" bounds="[0,0][1000,1000]" />""",
        )
        assertNull(occluderAt(samePackageText, samePackageText.nodes[1]))

        val keyboard = xml(
            """<node text="q" class="android.widget.Button" package="com.google.android.inputmethod.latin" clickable="true" bounds="[0,0][1000,1000]" />""",
        )
        val occluder = occluderAt(keyboard, keyboard.nodes[1])
        assertNotNull(occluder)
        assertEquals("com.google.android.inputmethod.latin", occluder!!.packageName)
    }

    @Test fun `scroll points stay inside the area and follow direction`() {
        val box = UiBounds(0, 0, 1000, 2000)
        val down = scrollPoints(box, "down", 0.5)
        assertEquals(500, down[0])
        assertTrue(down[1] > down[3])
        assertTrue(down[1] in 0..2000 && down[3] in 0..2000)
        val up = scrollPoints(box, "up", 0.5)
        assertTrue(up[1] < up[3])
        val right = scrollPoints(box, "right", 0.5)
        assertEquals(1000, right[1])
        assertTrue(right[0] < right[2])
        val left = scrollPoints(box, "left", 0.5)
        assertTrue(left[0] > left[2])
        val fallback = scrollPoints(null, "down", 0.6)
        assertTrue(fallback.all { it in 0..1920 })
    }

    @Test fun `screen bounds and dominant package read the hierarchy`() {
        val parsed = parseUiHierarchy(hierarchyXml)
        assertEquals(UiBounds(45, 521, 1227, 656), screenBoundsOf(parsed))
        assertEquals("com.android.settings", dominantPackageOf(parsed))
        val mixed = parseUiHierarchy(
            """<hierarchy rotation="0">""" +
                """<node text="a" package="com.android.systemui" bounds="[0,0][10,10]" />""" +
                """<node text="b" package="com.example.app" bounds="[0,0][10,10]" />""" +
                """<node text="c" package="com.example.app" bounds="[0,0][10,10]" />""" +
                """</hierarchy>""",
        )
        assertEquals("com.example.app", dominantPackageOf(mixed))
        assertNull(dominantPackageOf(UiHierarchy(null, emptyList(), 0)))
        assertNull(screenBoundsOf(UiHierarchy(null, emptyList(), 0)))
    }

    @Test fun `top activity parses dumpsys activity and window lines`() {
        val activity = parseTopActivity(
            "  topResumedActivity=ActivityRecord{115065615 u0 org.telegram.messenger/.DefaultIcon t742}",
        )
        assertNotNull(activity)
        assertEquals("org.telegram.messenger", activity!!.packageName)
        assertEquals("org.telegram.messenger.DefaultIcon", activity.activity)
        assertEquals("org.telegram.messenger/.DefaultIcon", activity.component)

        val focus = parseTopActivity(
            "  mCurrentFocus=Window{d46fe73 u0 org.lichess.mobileV2/org.lichess.mobileV2.MainActivity}\n" +
                "  mFocusedApp=ActivityRecord{39250283 u0 org.lichess.mobileV2/.MainActivity t743}",
        )
        assertEquals("org.lichess.mobileV2/org.lichess.mobileV2.MainActivity", focus!!.component)
        assertNull(parseTopActivity("mCurrentFocus=null"))
    }

    // ---- macros -----------------------------------------------------------------------------

    @Test fun `macro steps validate ui cmd launch delay and assert`() {
        val raw = JSONArray()
            .put(JSONObject().put("do", "ui").put("verb", "tap").put("text", "Wi-Fi"))
            .put(JSONObject().put("do", "cmd").put("service", "audio").put("args", JSONArray().put("set-ringer-mode").put("SILENT")))
            .put(JSONObject().put("do", "launch").put("action", "android.settings.SETTINGS"))
            .put(JSONObject().put("do", "delay").put("ms", 500))
            .put(JSONObject().put("do", "assert").put("foreground", "com.android.settings").put("text", "Network"))
        val steps = parseMacroSteps(raw)
        assertEquals(5, steps.size)
        assertEquals("tap", steps[0].getString("verb"))

        val empty = JSONArray().put(JSONObject().put("do", "assert"))
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(empty) }
        val badOp = JSONArray().put(JSONObject().put("do", "shell").put("script", "id"))
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(badOp) }
        val badUi = JSONArray().put(JSONObject().put("do", "ui").put("verb", "tap"))
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(badUi) }
        val badCmd = JSONArray().put(JSONObject().put("do", "cmd").put("service", "audio").put("args", "not-array"))
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(badCmd) }
        val badDelay = JSONArray().put(JSONObject().put("do", "delay").put("ms", 120_000))
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(badDelay) }
        val badLaunch = JSONArray().put(JSONObject().put("do", "launch"))
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(badLaunch) }
        val tooMany = JSONArray()
        repeat(MACRO_MAX_STEPS + 1) { tooMany.put(JSONObject().put("do", "delay").put("ms", 1)) }
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(tooMany) }
    }

    @Test fun `macro names and foreground specs are checked`() {
        assertEquals("morning-mode", validateMacroName(" morning-mode "))
        assertThrows(IllegalArgumentException::class.java) { validateMacroName("") }
        assertThrows(IllegalArgumentException::class.java) { validateMacroName("../escape") }
        assertThrows(IllegalArgumentException::class.java) { validateMacroName("a b") }

        assertEquals("com.android.settings", validateForeground("com.android.settings"))
        assertEquals("com.android.settings/.Settings", validateForeground("com.android.settings/.Settings"))
        assertThrows(IllegalArgumentException::class.java) { validateForeground("not a package") }

        val top = TopActivity("com.android.settings", "com.android.settings.homepage.SettingsHomepageActivity", "com.android.settings/.homepage.SettingsHomepageActivity")
        assertTrue(matchesForeground(top, "com.android.settings"))
        assertTrue(matchesForeground(top, "com.android.settings/.homepage.SettingsHomepageActivity"))
        assertTrue(matchesForeground(top, "com.android.settings/com.android.settings.homepage.SettingsHomepageActivity"))
        assertFalse(matchesForeground(top, "org.telegram.messenger"))
    }

    // ---- comms ------------------------------------------------------------------------------

    @Test fun `ringer and dnd parsers map settings integers`() {
        assertEquals("silent", parseRingerMode("0\n"))
        assertEquals("vibrate", parseRingerMode("1"))
        assertEquals("normal", parseRingerMode("2"))
        assertNull(parseRingerMode("3"))
        assertEquals(1, ringerSettingFor("vibrate"))
        assertEquals("NORMAL", ringerCommandFor("normal"))
        assertThrows(IllegalArgumentException::class.java) { ringerSettingFor("loud") }

        assertEquals("off", parseZenMode("0"))
        assertEquals("priority", parseZenMode("1"))
        assertEquals("none", parseZenMode("2"))
        assertEquals("alarms", parseZenMode("3"))
        assertNull(parseZenMode("4"))
        assertEquals("priority", validateDndMode(" Priority "))
        assertThrows(IllegalArgumentException::class.java) { validateDndMode("all") }
    }

    @Test fun `volume snapshot parser reads the four audio lines`() {
        val sample = """
            volume=AudioManager.getStreamVolume(3) -> 7
            max=AudioManager.getStreamMaxVolume(3) -> 15
            min=AudioManager.getStreamMinVolume(3) -> 0
            mute=false
        """.trimIndent()
        val snapshot = parseVolumeSnapshot(sample, 3)
        assertNotNull(snapshot)
        assertEquals(VolumeSnapshot(3, 7, 0, 15, false), snapshot)
        assertNull(parseVolumeSnapshot(sample.substringBefore("mute="), 3))
        assertNull(parseVolumeSnapshot(sample.replace("-> 7", "-> ?"), 3))
        assertEquals(3, validateStream(3))
        assertThrows(IllegalArgumentException::class.java) { validateStream(11) }
        assertTrue(buildVolumeProbeScript(3).contains("cmd audio get-stream-volume 3"))
    }

    @Test fun `bluetooth nfc and clock parsers read observed formats`() {
        assertEquals(true, parseBluetoothSetting("1\n"))
        assertEquals(false, parseBluetoothSetting("0"))
        assertNull(parseBluetoothSetting("on"))

        assertEquals(true, parseNfcStatus("Nfc is enabled\n"))
        assertEquals(false, parseNfcStatus("Nfc is disabled\n"))
        assertNull(parseNfcStatus("Nfc service unreachable"))

        val clockSample = """
            epoch=1797674463
            iso=2026-12-19T15:31:03+0530
            timezone=Asia/Kolkata
            autoTime=true
            autoTimeZone=true
        """.trimIndent()
        val clock = parseClockStatus(clockSample)
        assertNotNull(clock)
        assertEquals(1797674463L, clock!!.epochSeconds)
        assertEquals("2026-12-19T15:31:03+0530", clock.iso)
        assertEquals("Asia/Kolkata", clock.timeZone)
        assertEquals(true, clock.autoTime)
        assertEquals(true, clock.autoTimeZone)
        val noDetectors = parseClockStatus("epoch=1\niso=x\ntimezone=UTC\n")
        assertNull(noDetectors!!.autoTime)
        assertNull(parseClockStatus("iso=x"))

        assertEquals("Asia/Kolkata", validateTimeZone("Asia/Kolkata"))
        assertEquals("UTC", validateTimeZone("UTC"))
        assertEquals("America/Argentina/Buenos_Aires", validateTimeZone("America/Argentina/Buenos_Aires"))
        assertThrows(IllegalArgumentException::class.java) { validateTimeZone("Asia/ Kolkata") }
        assertThrows(IllegalArgumentException::class.java) { validateTimeZone("") }
        assertThrows(IllegalArgumentException::class.java) { validateTimeZone("../../etc/passwd") }
    }

    @Test fun `media session parser returns session body lines`() {
        assertEquals(emptyList<String>(), parseMediaSessions("Sessions:\n"))
        val sample = "Sessions:\n  tag=MediaSessionRecord{id=1}\n  tag=MediaSessionRecord{id=2}\n"
        assertEquals(listOf("tag=MediaSessionRecord{id=1}", "tag=MediaSessionRecord{id=2}"), parseMediaSessions(sample))
        assertEquals(listOf("tag=x"), parseMediaSessions("tag=x\n"))
    }

    @Test fun `device ui refuses Tessera's own package in selectors and wait_for app`() {
        assertTrue(isSelfUiPackage(SELF_UI_PACKAGE))
        assertFalse(isSelfUiPackage("com.android.settings"))
        val selfSelectorVerbs = listOf("tap", "long_press", "scroll", "wait", "wait_for", "find")
        for (verb in selfSelectorVerbs) {
            assertThrows(verb, IllegalArgumentException::class.java) {
                parseUiRequest(JSONObject().put("verb", verb).put("package", SELF_UI_PACKAGE))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseUiRequest(JSONObject().put("verb", "wait_for").put("app", SELF_UI_PACKAGE))
        }
        val other = parseUiRequest(
            JSONObject().put("verb", "tap").put("package", "com.android.settings").put("text", "Wi-Fi"),
        ) as UiRequest.Tap
        assertEquals("com.android.settings", other.selector.packageName)
    }

    @Test fun `device ui guards Tessera windows in requests and hierarchies`() {
        val selfTap = UiRequest.Tap(UiSelector(packageName = SELF_UI_PACKAGE), null, null)
        assertTrue(uiRequestTargetsSelf(selfTap))
        assertTrue(uiRequestTargetsSelf(UiRequest.WaitFor(UiSelector(text = "x"), null, SELF_UI_PACKAGE, false, 1_000, 300, 500)))
        assertFalse(uiRequestTargetsSelf(UiRequest.Tap(UiSelector(text = "x"), null, null)))
        assertFalse(uiRequestTargetsSelf(UiRequest.Current()))
        val selfHierarchy = parseUiHierarchy(
            """<hierarchy rotation="0"><node text="Hi" package="$SELF_UI_PACKAGE" clickable="true" bounds="[0,0][10,10]" /></hierarchy>""",
        )
        assertTrue(hierarchyTouchesSelf(selfHierarchy))
        val otherHierarchy = parseUiHierarchy(
            """<hierarchy rotation="0"><node text="Hi" package="com.android.settings" clickable="true" bounds="[0,0][10,10]" /></hierarchy>""",
        )
        assertFalse(hierarchyTouchesSelf(otherHierarchy))
    }

    @Test fun `macro ui steps also refuse Tessera's own package at save time`() {
        val raw = JSONArray().put(
            JSONObject().put("do", "ui").put("verb", "tap").put("package", SELF_UI_PACKAGE).put("text", "OK"),
        )
        assertThrows(IllegalArgumentException::class.java) { parseMacroSteps(raw) }
    }
}
