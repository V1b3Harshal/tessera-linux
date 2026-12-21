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
import java.io.File

/** Pins the pure `automation.*` rule matching, cooldown, event-log and argument rules. */
class AgentAutomationToolsTest {
    @Test fun `rule defaults are enabled with a minute cooldown and no macro`() {
        val rule = parseNotificationRule(JSONObject().put("name", "  ping-me ").put("package", "com.example.app"))
        assertEquals("ping-me", rule.name)
        assertTrue(rule.enabled)
        assertEquals(AUTOMATION_DEFAULT_COOLDOWN_SEC, rule.cooldownSec)
        assertNull(rule.macro)
        assertNull(rule.titleContains)
        assertNull(rule.textContains)
        assertEquals("", rule.description)
    }

    @Test fun `rule accepts all matchers and a saved macro name`() {
        val rule = parseNotificationRule(
            JSONObject()
                .put("name", "order_1-arrived")
                .put("description", "  run when the order lands  ")
                .put("enabled", false)
                .put("package", "com.example.app")
                .put("titleContains", "Order")
                .put("textContains", "delivered")
                .put("macro", "open-order")
                .put("cooldownSec", 0),
        )
        assertEquals("order_1-arrived", rule.name)
        assertEquals("run when the order lands", rule.description)
        assertFalse(rule.enabled)
        assertEquals("com.example.app", rule.packageName)
        assertEquals("Order", rule.titleContains)
        assertEquals("delivered", rule.textContains)
        assertEquals("open-order", rule.macro)
        assertEquals(0, rule.cooldownSec)
    }

    @Test fun `a rule needs a matcher and rejects bad names, packages, matchers and cooldown`() {
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", "empty"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", "bad name").put("package", "com.example.app"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", "x".repeat(65)).put("package", "com.example.app"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", ".dash").put("package", "com.example.app"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", "ok").put("package", "not a package"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(
                JSONObject().put("name", "ok").put("titleContains", "x".repeat(AUTOMATION_MAX_MATCHER + 1)),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", "ok").put("package", "com.example.app").put("cooldownSec", -1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(
                JSONObject().put("name", "ok").put("package", "com.example.app").put("cooldownSec", 3601),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseNotificationRule(JSONObject().put("name", "ok").put("package", "com.example.app").put("macro", "bad name"))
        }
    }

    @Test fun `rule JSON round-trips through the parser`() {
        val original = NotificationRule(
            name = "order-1",
            description = "notify",
            enabled = true,
            packageName = "com.example.app",
            titleContains = "Order",
            textContains = null,
            macro = "open-order",
            cooldownSec = 15,
        )
        val round = parseNotificationRule(ruleToJson(original))
        assertEquals(original, round)
        val json = ruleToJson(original)
        assertFalse(json.has("textContains"))
        assertEquals("com.example.app", json.getString("package"))
        assertEquals("open-order", json.getString("macro"))
    }

    @Test fun `matchers require every given field, package exact and substrings case-insensitive`() {
        val rule = parseNotificationRule(
            JSONObject()
                .put("name", "order")
                .put("package", "com.example.app")
                .put("titleContains", "order")
                .put("textContains", "DELIVERED"),
        )
        assertTrue(notificationMatches(rule, "com.example.app", "New Order", "was delivered at 4"))
        assertFalse("other package", notificationMatches(rule, "com.example.other", "New Order", "delivered"))
        assertFalse("title miss", notificationMatches(rule, "com.example.app", "New Message", "delivered"))
        assertFalse("text miss", notificationMatches(rule, "com.example.app", "New Order", "shipped"))

        val textOnly = parseNotificationRule(JSONObject().put("name", "text").put("textContains", "code"))
        assertTrue(notificationMatches(textOnly, "any.pkg", "", "Your code is 1234"))
        assertFalse(notificationMatches(textOnly, "any.pkg", "Code", ""))
    }

    @Test fun `cooldown returns remaining time and zero once elapsed`() {
        val now = 1_000_000L
        assertEquals(0L, cooldownRemainingMs(0L, 60, now))
        assertEquals(0L, cooldownRemainingMs(now, 0, now))
        assertEquals(60_000L, cooldownRemainingMs(now, 60, now))
        assertEquals(25_000L, cooldownRemainingMs(now - 35_000L, 60, now))
        assertEquals(0L, cooldownRemainingMs(now - 60_000L, 60, now))
        assertEquals(60_000L, cooldownRemainingMs(now + 5_000L, 60, now))
    }

    @Test fun `event log keeps the newest events, assigns seq and counts drops`() {
        val log = NotificationEventLog(capacity = 3)
        for (i in 1..5) {
            assertEquals(i.toLong(), log.add(JSONObject().put("package", "p$i").put("title", "t$i").put("text", "x$i")))
        }
        assertEquals(3, log.size())
        assertEquals(5L, log.latestSeq())
        assertEquals(2L, log.dropped())
        val all = log.query(0L, null, null, 10)
        assertEquals(listOf(3L, 4L, 5L), all.map { it.getLong("seq") })
        assertEquals(listOf(4L, 5L), log.query(3L, null, null, 10).map { it.getLong("seq") })
        assertEquals(listOf(5L), log.query(0L, null, null, 1).map { it.getLong("seq") })
        assertEquals(listOf(5L), log.query(0L, "p5", null, 10).map { it.getLong("seq") })
        assertEquals(
            listOf(4L, 5L),
            log.query(0L, null, "t4", 10).map { it.getLong("seq") } +
                log.query(0L, null, "T5", 10).map { it.getLong("seq") },
        )
        assertTrue(log.query(0L, null, "missing", 10).isEmpty())
        val returned = all.first()
        returned.put("title", "mutated")
        assertEquals("t3", log.query(0L, null, null, 10).first().getString("title"))
        log.clear()
        assertEquals(0, log.size())
        assertEquals(5L, log.latestSeq())
    }

    @Test fun `event query parses since, filters and limit`() {
        val query = parseAutomationEventQuery(JSONObject())
        assertEquals(0L, query.sinceSeq)
        assertNull(query.packageName)
        assertNull(query.query)
        assertEquals(30, query.limit)

        val full = parseAutomationEventQuery(
            JSONObject().put("since", 12).put("package", "com.example.app").put("query", "  code  ").put("limit", 100),
        )
        assertEquals(12L, full.sinceSeq)
        assertEquals("com.example.app", full.packageName)
        assertEquals("code", full.query)
        assertEquals(100, full.limit)

        assertEquals(0L, parseAutomationEventQuery(JSONObject().put("since", JSONObject.NULL)).sinceSeq)
        val blankQuery = parseAutomationEventQuery(JSONObject().put("query", "   "))
        assertNull(blankQuery.query)
        assertThrows(IllegalArgumentException::class.java) { parseAutomationEventQuery(JSONObject().put("since", -1)) }
        assertThrows(IllegalArgumentException::class.java) { parseAutomationEventQuery(JSONObject().put("since", "soon")) }
        assertThrows(IllegalArgumentException::class.java) { parseAutomationEventQuery(JSONObject().put("limit", 0)) }
        assertThrows(IllegalArgumentException::class.java) { parseAutomationEventQuery(JSONObject().put("limit", 101)) }
        assertThrows(IllegalArgumentException::class.java) {
            parseAutomationEventQuery(JSONObject().put("package", "not a package"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseAutomationEventQuery(JSONObject().put("query", "x".repeat(201)))
        }
    }

    @Test fun `rule file name supplies the rule name and bad files are rejected`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "tessera-automation-${System.nanoTime()}").apply { mkdirs() }
        try {
            val good = File(dir, "from-file.json")
            good.writeText(JSONObject().put("package", "com.example.app").put("cooldownSec", 5).toString())
            val rule = readRuleFile(good)
            assertEquals("from-file", rule.name)
            assertEquals("com.example.app", rule.packageName)
            assertEquals(5, rule.cooldownSec)

            val invalid = File(dir, "broken.json")
            invalid.writeText("{not json")
            assertThrows(IllegalStateException::class.java) { readRuleFile(invalid) }

            val empty = File(dir, "no-matcher.json")
            empty.writeText(JSONObject().put("enabled", true).toString())
            assertThrows(IllegalArgumentException::class.java) { readRuleFile(empty) }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `automation tool names and group follow the naming rule`() {
        val names = listOf(
            "automation.status",
            "automation.rules.list",
            "automation.rules.save",
            "automation.rules.delete",
            "automation.events",
        )
        for (name in names) {
            assertTrue(name, Regex("^[a-z]+(\\.[a-z]+)+$").matches(name))
        }
    }

    @Test fun `captured event shape carries matched rules and actions`() {
        val event = JSONObject()
            .put("seq", 1)
            .put("package", "com.example.app")
            .put("title", "New Order")
            .put("text", "delivered")
            .put("matched", JSONArray(listOf("order")))
            .put("rules", JSONArray(listOf(JSONObject().put("name", "order").put("action", "queued"))))
        assertEquals("order", event.getJSONArray("matched").getString(0))
        assertEquals("queued", event.getJSONArray("rules").getJSONObject(0).getString("action"))
    }
}
