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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AssistantStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = tmp.newFile("assistant.json").also { it.delete() }

    private fun agent(
        id: String = "worker",
        name: String = "Worker",
        command: List<String> = listOf("/usr/bin/env", "echo"),
        wakeWords: List<String> = emptyList(),
        enabled: Boolean = true,
    ) = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("command", JSONArray(command))
        .put("wakeWords", JSONArray(wakeWords))
        .put("enabled", enabled)

    @Test fun `saving an agent bumps the revision and writes an audit entry`() {
        val store = AssistantStore(file())
        assertEquals(0L, store.snapshot().revision)
        val saved = store.saveAgent(agent(), "ui")
        assertEquals(1L, store.snapshot().revision)
        assertEquals(saved, store.snapshot().agents.single())
        val audit = store.snapshot().audit.single()
        assertEquals("ui", audit.actor)
        assertEquals("agent.create", audit.action)
        assertEquals("worker", audit.target)
        store.saveAgent(agent(name = "Worker Two"), "harness:s1")
        val second = store.snapshot().audit.last()
        assertEquals(2L, store.snapshot().revision)
        assertEquals("harness:s1", second.actor)
        assertEquals("agent.update", second.action)
        assertEquals("Worker Two", store.snapshot().agents.single().name)
        assertEquals(saved.createdAt, store.snapshot().agents.single().createdAt)
    }

    @Test fun `state persists across a reload`() {
        val file = file()
        val store = AssistantStore(file)
        store.saveAgent(agent(), "ui")
        store.updateSettings(
            JSONObject()
                .put("defaultAgentId", "worker")
                .put("voice", JSONObject().put("language", "hi-IN").put("rate", 1.25))
                .put("live", JSONObject().put("openMode", "voice").put("autoListen", true)),
            "ui",
        )
        store.setTrigger("shortcut", "fixed", "worker", "ui")
        store.markUsed("worker", "ui")
        val reloaded = AssistantStore(file).snapshot()
        assertEquals(4L, reloaded.revision)
        assertEquals("worker", reloaded.settings.defaultAgentId)
        assertEquals("hi-IN", reloaded.settings.voice.language)
        assertEquals(1.25, reloaded.settings.voice.rate, 0.0001)
        assertEquals("voice", reloaded.settings.live.openMode)
        assertTrue(reloaded.settings.live.autoListen)
        assertEquals(AssistantTrigger("fixed", "worker"), reloaded.triggers["shortcut"])
        assertEquals("worker", reloaded.lastUsedAgentId)
        assertTrue(reloaded.audit.size >= 4)
    }

    @Test fun `invalid profiles are refused before anything is written`() {
        val store = AssistantStore(file())
        val bad = listOf(
            agent(id = "Bad Id"),
            agent(name = " "),
            agent(command = emptyList()),
            agent(command = listOf("echo", "line\nbreak")),
            agent(wakeWords = listOf("x")),
            JSONObject(agent().toString()).put("promptVia", "shell"),
            JSONObject(agent().toString()).put("modes", JSONArray(listOf("video"))),
            JSONObject(agent().toString()).put("modes", JSONArray()),
            JSONObject(agent().toString()).put("timeoutSec", 4),
            JSONObject(agent().toString()).put("enabled", "yes"),
            JSONObject(agent().toString()).put("command", "echo hi"),
        )
        bad.forEach { raw ->
            assertThrows(IllegalArgumentException::class.java) { store.saveAgent(raw, "ui") }
        }
        assertEquals(0L, store.snapshot().revision)
        assertTrue(store.snapshot().agents.isEmpty())
        assertFalse(file().exists())
    }

    @Test fun `wake words are normalized and cannot collide across agents`() {
        val store = AssistantStore(file())
        val saved = store.saveAgent(agent(wakeWords = listOf("Hey Tessera")), "ui")
        assertEquals(listOf("hey tessera"), saved.wakeWords)
        val error = assertThrows(IllegalArgumentException::class.java) {
            store.saveAgent(agent(id = "other", name = "Other", wakeWords = listOf("  HEY   tessera ")), "ui")
        }
        assertTrue(error.message!!.contains("worker"))
        assertThrows(IllegalArgumentException::class.java) {
            store.saveAgent(agent(wakeWords = listOf("hey tessera", "Hey Tessera")), "ui")
        }
    }

    @Test fun `editing keeps the original creation time and refuses too many agents`() {
        val store = AssistantStore(file())
        val first = store.saveAgent(agent(), "ui")
        Thread.sleep(2)
        val edited = store.saveAgent(agent(name = "Renamed"), "ui")
        assertEquals(first.createdAt, edited.createdAt)
        assertTrue(edited.updatedAt >= first.createdAt)
        for (i in 1 until ASSISTANT_MAX_AGENTS) {
            store.saveAgent(agent(id = "a$i", name = "Agent $i"), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.saveAgent(agent(id = "overflow", name = "Overflow"), "ui")
        }
    }

    @Test fun `deleting an agent clears references to it`() {
        val store = AssistantStore(file())
        store.saveAgent(agent(), "ui")
        store.saveAgent(agent(id = "other", name = "Other", wakeWords = listOf("other")), "ui")
        store.updateSettings(JSONObject().put("defaultAgentId", "worker"), "ui")
        store.setTrigger("shortcut", "fixed", "worker", "ui")
        store.markUsed("worker", "ui")
        val after = store.deleteAgent("worker", "ui")
        assertTrue(after.agents.none { it.id == "worker" })
        assertNull(after.settings.defaultAgentId)
        assertEquals(AssistantTrigger("default", null), after.triggers["shortcut"])
        assertNull(after.lastUsedAgentId)
        assertEquals("agent.delete", after.audit.last().action)
        assertThrows(IllegalArgumentException::class.java) { store.deleteAgent("worker", "ui") }
    }

    @Test fun `settings patches validate ranges, language and references`() {
        val store = AssistantStore(file())
        store.saveAgent(agent(), "ui")
        store.saveAgent(agent(id = "off", name = "Off", enabled = false), "ui")
        val updated = store.updateSettings(
            JSONObject()
                .put("voice", JSONObject().put("language", "en-us").put("pitch", 0.7).put("autoSpeak", false))
                .put("live", JSONObject().put("enabled", false).put("continuous", true)),
            "harness:s",
        )
        assertEquals("en-US", updated.voice.language)
        assertEquals(0.7, updated.voice.pitch, 0.0001)
        assertFalse(updated.voice.autoSpeak)
        assertFalse(updated.live.enabled)
        assertTrue(updated.live.continuous)
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("voice", JSONObject().put("rate", 3.0)), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("voice", JSONObject().put("language", "not a tag")), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("defaultAgentId", "missing"), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("defaultAgentId", "off"), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("unexpected", true), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("live", JSONObject().put("openMode", "wake")), "ui")
        }
        val cleared = store.updateSettings(
            JSONObject().put("defaultAgentId", "worker").put("voice", JSONObject().put("language", JSONObject.NULL)),
            "ui",
        )
        assertEquals("worker", cleared.defaultAgentId)
        assertNull(cleared.voice.language)
    }

    @Test fun `voice provider settings accept generic slugs and persist`() {
        val f = file()
        val store = AssistantStore(f)
        val updated = store.updateSettings(
            JSONObject().put(
                "voice",
                JSONObject()
                    .put("ttsProvider", "Custom-Voice_1")
                    .put("ttsVoice", "meera")
                    .put("sttProvider", "asia-stt.main")
                    .put("sttLanguage", "hi-in"),
            ),
            "harness:s",
        )
        assertEquals("custom-voice_1", updated.voice.ttsProvider)
        assertEquals("meera", updated.voice.ttsVoice)
        assertEquals("asia-stt.main", updated.voice.sttProvider)
        assertEquals("hi-IN", updated.voice.sttLanguage)
        val reloaded = AssistantStore(f).snapshot().settings.voice
        assertEquals("custom-voice_1", reloaded.ttsProvider)
        assertEquals("meera", reloaded.ttsVoice)
        assertEquals("asia-stt.main", reloaded.sttProvider)
        assertEquals("hi-IN", reloaded.sttLanguage)
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("voice", JSONObject().put("ttsProvider", "bad provider!")), "ui")
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.updateSettings(JSONObject().put("voice", JSONObject().put("sttProvider", 12)), "ui")
        }
        val system = store.updateSettings(
            JSONObject().put("voice", JSONObject().put("ttsProvider", JSONObject.NULL).put("ttsVoice", JSONObject.NULL)),
            "ui",
        )
        assertEquals("system", system.voice.ttsProvider)
        assertNull(system.voice.ttsVoice)
        assertEquals("asia-stt.main", system.voice.sttProvider)
    }

    @Test fun `triggers accept only valid strategies and fixed agents`() {
        val store = AssistantStore(file())
        store.saveAgent(agent(), "ui")
        assertEquals(AssistantTrigger("fixed", "worker"), store.setTrigger("shortcut", "fixed", "worker", "ui"))
        assertEquals(AssistantTrigger("last_used", null), store.setTrigger("widget", "last_used", null, "ui"))
        assertThrows(IllegalArgumentException::class.java) { store.setTrigger("shortcut", "fixed", null, "ui") }
        assertThrows(IllegalArgumentException::class.java) { store.setTrigger("shortcut", "fixed", "missing", "ui") }
        assertThrows(IllegalArgumentException::class.java) { store.setTrigger("shortcut", "weird", null, "ui") }
        assertThrows(IllegalArgumentException::class.java) { store.setTrigger("shortcut", "default", "worker", "ui") }
        assertThrows(IllegalArgumentException::class.java) { store.setTrigger("Bad Trigger", "default", null, "ui") }
        val cleared = store.clearTrigger("shortcut", "ui")
        assertFalse("shortcut" in cleared.triggers)
        assertEquals(cleared.revision, store.clearTrigger("shortcut", "ui").revision)
    }

    @Test fun `audit trail is bounded`() {
        val store = AssistantStore(file())
        store.saveAgent(agent(), "ui")
        repeat(ASSISTANT_MAX_AUDIT + 12) { i ->
            store.setTrigger("shortcut", if (i % 2 == 0) "default" else "last_used", null, "ui")
        }
        assertEquals(ASSISTANT_MAX_AUDIT, store.snapshot().audit.size)
        assertEquals(store.snapshot().revision, store.snapshot().audit.last().revision)
    }

    @Test fun `a corrupt or future state file fails closed to defaults`() {
        val file = file()
        file.writeText("{ not json")
        assertTrue(AssistantStore(file).snapshot().agents.isEmpty())
        file.writeText(JSONObject().put("version", 99).put("agents", JSONArray()).toString())
        assertEquals(0L, AssistantStore(file).snapshot().revision)
        // A damaged agent entry is dropped while the valid sibling survives.
        val raw = JSONObject()
            .put("version", 1)
            .put("revision", 7)
            .put("agents", JSONArray(listOf(JSONObject().put("id", "BAD"), agent())))
        file.writeText(raw.toString())
        val loaded = AssistantStore(file).snapshot()
        assertEquals(7L, loaded.revision)
        assertEquals(listOf("worker"), loaded.agents.map { it.id })
    }

    @Test fun `trigger routes cover fixed, picker, last used, default and fallbacks`() {
        val a = AssistantAgent(id = "a", name = "A", command = listOf("a"))
        val b = AssistantAgent(id = "b", name = "B", command = listOf("b"))
        val off = AssistantAgent(id = "off", name = "Off", command = listOf("off"), enabled = false)
        var state = AssistantState(agents = listOf(a, b, off))
        // No agents at all.
        assertEquals("no_agents", resolveAssistantRoute(AssistantState(), "assist_button").reason)
        // One enabled agent resolves without a picker.
        val single = AssistantState(agents = listOf(a, off))
        assertEquals("a", resolveAssistantRoute(single, "shortcut").agent?.id)
        // Multiple enabled, no default -> picker.
        val multi = state.copy(settings = AssistantSettings(defaultAgentId = null))
        val picker = resolveAssistantRoute(multi, "shortcut")
        assertTrue(picker.needsPicker)
        assertNull(picker.agent)
        assertEquals(setOf("a", "b"), picker.candidates.map { it.id }.toSet())
        // Default and last-used.
        state = multi.copy(
            settings = AssistantSettings(defaultAgentId = "a"),
            lastUsedAgentId = "b",
            triggers = mapOf(
                "shortcut" to AssistantTrigger("fixed", "b"),
                "widget" to AssistantTrigger("last_used", null),
                "headset" to AssistantTrigger("default", null),
                "assist_gesture" to AssistantTrigger("picker", null),
            ),
        )
        assertEquals("b", resolveAssistantRoute(state, "shortcut").agent?.id)
        assertEquals("last_used", resolveAssistantRoute(state, "widget").reason)
        assertEquals("default", resolveAssistantRoute(state, "headset").reason)
        val explicitPicker = resolveAssistantRoute(state, "assist_gesture")
        assertTrue(explicitPicker.needsPicker)
        assertEquals(2, explicitPicker.candidates.size)
        // Missing or disabled references fall back instead of dead-ending.
        val broken = state.copy(
            settings = AssistantSettings(defaultAgentId = "off"),
            lastUsedAgentId = "off",
            triggers = mapOf("shortcut" to AssistantTrigger("fixed", "off"), "widget" to AssistantTrigger("last_used", null)),
        )
        val fixedFallback = resolveAssistantRoute(broken, "shortcut")
        assertEquals("fixed_unavailable->picker", fixedFallback.reason)
        assertTrue(fixedFallback.needsPicker)
        assertEquals("last_used_unavailable->picker", resolveAssistantRoute(broken, "widget").reason)
        // Unknown trigger ids fall back to the default strategy.
        val defaults = state.copy(settings = AssistantSettings(defaultAgentId = "a"), triggers = emptyMap())
        assertEquals("a", resolveAssistantRoute(defaults, "made_up_trigger").agent?.id)
        assertEquals("assist_button", resolveAssistantRoute(defaults, "made_up_trigger").trigger)
    }

    @Test fun `command line splitter handles quotes and refusals`() {
        assertEquals(listOf("tessera", "ask", "hello world", "x'y"), AssistantCommandLine.split("tessera ask \"hello world\" 'x'\\''y'"))
        assertEquals(listOf("echo", "a b", "c"), AssistantCommandLine.split("echo 'a b' c"))
        assertEquals(emptyList<String>(), AssistantCommandLine.split("   "))
        assertThrows(IllegalArgumentException::class.java) { AssistantCommandLine.split("echo \"dangling") }
        assertThrows(IllegalArgumentException::class.java) { AssistantCommandLine.split("echo dangling\\") }
        assertEquals("tessera ask 'hello world'", AssistantCommandLine.quote(listOf("tessera", "ask", "hello world")))
    }

    @Test fun `adapter descriptors are validated for discovery`() {
        val adapter = parseAssistantAdapter(
            JSONObject()
                .put("id", "sample-adapter")
                .put("name", "Sample")
                .put("command", JSONArray(listOf("my-harness", "--oneshot")))
                .put("promptVia", "arg")
                .put("modes", JSONArray(listOf("voice", "text"))),
        )
        assertEquals("sample-adapter", adapter.id)
        assertEquals(listOf("text", "voice"), adapter.modes)
        assertEquals("arg", adapter.promptVia)
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantAdapter(JSONObject().put("id", "Bad Adapter").put("command", JSONArray(listOf("x"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAssistantAdapter(JSONObject().put("id", "ok").put("command", JSONArray()))
        }
    }
}
