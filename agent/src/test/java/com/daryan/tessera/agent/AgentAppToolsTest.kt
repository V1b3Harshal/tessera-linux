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

/**
 * Pins the capability-card scanner's pure rules: dumpsys package resolver-table parsing,
 * launcher/receiver resolution output, component normalization, card bounds and route filters.
 */
class AgentAppToolsTest {
    private val sampleDump = """
        Activity Resolver Table:
          Full MIME Types:
              image/*:
                ab12cd3 com.example.app/.ShareActivity filter 11aa22b
                  Action: "android.intent.action.SEND"
                  Category: "android.intent.category.DEFAULT"
                  Scheme: "content"
                  Authority: "com.example.app.files": -1
                  StaticType: "image/*"
                  mPriority=10, mOrder=5, mHasStaticPartialTypes=false, mHasDynamicPartialTypes=false
          Non-Data Actions:
              android.intent.action.MAIN:
                cd34ef5 com.example.app/.Main filter 33cc44d
                  Action: "android.intent.action.MAIN"
                  Category: "android.intent.category.LAUNCHER"
                  mPriority=1, mOrder=0, mHasStaticPartialTypes=false, mHasDynamicPartialTypes=false, isDefault=true
                ef56ab7 com.example.app/.Main filter 55ee66f
                  Action: "android.intent.action.VIEW"
                  Category: "android.intent.category.BROWSABLE"
                  Scheme: "https"
              com.example.other.PLUGIN:
                aa11bb2 com.other.app/.PluginActivity filter 778899a
                  Action: "com.example.other.PLUGIN"

        Receiver Resolver Table:
          Non-Data Actions:
              android.intent.action.BOOT_COMPLETED:
                99aa88b com.example.app/.BootReceiver filter 12ab34c
                  Action: "android.intent.action.BOOT_COMPLETED"
                  Action: "android.intent.action.MY_PACKAGE_REPLACED"

        Service Resolver Table:
          Non-Data Actions:
              com.example.app.SYNC:
                55cc77d com.example.app/.SyncService filter 9a8b7c6 permission com.example.app.BIND_SYNC
                  Action: "com.example.app.SYNC"

        Provider Resolver Table:
          Non-Data Actions:
              com.example.app.action.CARDS:
                44dd22e com.example.app/.CardProvider filter 6c5b4a3
                  Action: "com.example.app.action.CARDS"

        Domain verification status:

        Registered ContentProviders:
          com.example.app/.ExtraProvider:
            Provider{1234567 com.example.app/.ExtraProvider}
          com.example.app/.CardProvider:
            Provider{7654321 com.example.app/.CardProvider}

        ContentProvider Authorities:
          [com.example.app.cards]:
            Provider{44dd22e com.example.app/.CardProvider}
              applicationInfo=ApplicationInfo{abc com.example.app}
          [com.example.app.extra]:
            Provider{1234567 com.example.app/.ExtraProvider}
              applicationInfo=ApplicationInfo{def com.example.app}

        Packages:
          Package [com.example.app] (982a6d4):
            appId=10123
            codePath=/data/app/~~abc/com.example.app-xyz/base.apk
            resourcePath=/data/app/~~abc/com.example.app-xyz/base.apk
            primaryCpuAbi=arm64-v8a
            versionCode=42 minSdk=26 targetSdk=35
            versionName=1.2.3
            flags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]
            User 0: ceDataInode=1 installed=true hidden=false suspended=false stopped=false enabled=0

        Queries:
          com.example.query
    """.trimIndent()

    @Test fun `dumpsys package parses routes providers and metadata`() {
        val parsed = parseDumpsysPackage("com.example.app", sampleDump, 0)
        assertEquals("com.example.app", parsed.packageName)
        assertEquals(10123, parsed.meta.appId)
        assertEquals("1.2.3", parsed.meta.versionName)
        assertEquals(42L, parsed.meta.versionCode)
        assertEquals("/data/app/~~abc/com.example.app-xyz/base.apk", parsed.meta.codePath)
        assertEquals("arm64-v8a", parsed.meta.primaryCpuAbi)
        assertTrue(parsed.meta.system == false)
        assertTrue(parsed.meta.installed == true)
        assertTrue(parsed.meta.stopped == false)
        assertEquals(0, parsed.meta.enabledState)

        val main = parsed.activities.first { it.component == "com.example.app/.Main" }
        assertEquals(
            listOf("android.intent.action.MAIN", "android.intent.action.VIEW"),
            main.actions,
        )
        assertEquals(
            listOf("android.intent.category.LAUNCHER", "android.intent.category.BROWSABLE"),
            main.categories,
        )
        assertEquals(listOf("https"), main.schemes)
        assertEquals(1, main.priority)
        assertEquals(0, main.order)
        assertEquals(true, main.isDefault)

        val share = parsed.activities.first { it.component == "com.example.app/.ShareActivity" }
        assertEquals(listOf("android.intent.action.SEND"), share.actions)
        assertEquals(listOf("content"), share.schemes)
        assertEquals(listOf("image/*"), share.mimeTypes)
        assertEquals(listOf("com.example.app.files"), share.authorities)
        assertEquals(10, share.priority)
        assertEquals(5, share.order)

        // Components from other packages in the dump are not stored on this package's card.
        assertTrue(parsed.activities.none { it.component.startsWith("com.other.app/") })

        val boot = parsed.receivers.single()
        assertEquals("com.example.app/.BootReceiver", boot.component)
        assertEquals(
            listOf("android.intent.action.BOOT_COMPLETED", "android.intent.action.MY_PACKAGE_REPLACED"),
            boot.actions,
        )

        val sync = parsed.services.single()
        assertEquals("com.example.app/.SyncService", sync.component)
        assertEquals(listOf("com.example.app.SYNC"), sync.actions)

        val providers = parsed.providers.associateBy { it.component }
        assertEquals(
            listOf("com.example.app.cards"),
            providers.getValue("com.example.app/.CardProvider").authorities,
        )
        assertEquals(
            listOf("com.example.app.extra"),
            providers.getValue("com.example.app/.ExtraProvider").authorities,
        )
        assertEquals(
            mapOf("activities" to 2, "services" to 1, "receivers" to 1, "providers" to 2),
            parsed.totals,
        )
        assertTrue(parsed.truncated.values.none { it })
    }

    @Test fun `dumpsys package excludes package whose block does not match`() {
        val text = """
            Packages:
              Package [com.other.pkg] (abc):
                appId=10500
                versionName=9.9
                versionCode=99
        """.trimIndent()
        val parsed = parseDumpsysPackage("com.example.app", text, 0)
        assertNull(parsed.meta.appId)
        assertNull(parsed.meta.versionName)
        assertTrue(parsed.activities.isEmpty())
    }

    @Test fun `dumpsys package caps routes and values and reports truncation`() {
        val text = StringBuilder("Activity Resolver Table:\n  Non-Data Actions:\n")
        for (i in 0 until 260) {
            text.append("      android.intent.action.T$i:\n")
            text.append("        a1b2c3 com.example.app/.Act$i filter abc12$i\n")
            text.append("          Action: \"android.intent.action.T$i\"\n")
        }
        text.append("      android.intent.action.MANY:\n")
        text.append("        d4e5f6 com.example.app/.ManyActions filter abc999\n")
        for (i in 0 until 30) {
            text.append("          Action: \"android.intent.action.MANY_$i\"\n")
        }
        val parsed = parseDumpsysPackage("com.example.app", text.toString(), 0)
        assertEquals(APP_CARD_MAX_ROUTES, parsed.activities.size)
        assertEquals(261, parsed.totals.getValue("activities"))
        assertTrue(parsed.truncated.getValue("activities"))
    }

    @Test fun `dumpsys package caps values on one route`() {
        val text = StringBuilder("Activity Resolver Table:\n  Non-Data Actions:\n")
        text.append("      android.intent.action.MANY:\n")
        text.append("        d4e5f6 com.example.app/.ManyActions filter abc999\n")
        for (i in 0 until 30) {
            text.append("          Action: \"android.intent.action.MANY_$i\"\n")
        }
        val parsed = parseDumpsysPackage("com.example.app", text.toString(), 0)
        val route = parsed.activities.single()
        assertEquals(APP_CARD_MAX_VALUES, route.actions.size)
        assertTrue(parsed.truncated.getValue("activities"))
    }

    @Test fun `resolve and query outputs parse component lines`() {
        val resolved = """
            priority=1 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true
            com.android.settings/.homepage.SettingsHomepageActivity
        """.trimIndent()
        assertEquals(
            "com.android.settings/.homepage.SettingsHomepageActivity",
            parseResolvedComponent(resolved, "com.android.settings"),
        )
        assertNull(parseResolvedComponent(resolved, "com.example.app"))
        assertNull(parseResolvedComponent("No activity found"))

        val queried = """
            1 receivers found:
              Receiver #0:
                priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=false
                com.android.settings/.TestingSettingsBroadcastReceiver
        """.trimIndent()
        assertEquals(
            listOf("com.android.settings/.TestingSettingsBroadcastReceiver"),
            parseQueryComponents(queried),
        )
        assertTrue(parseQueryComponents("No receivers found").isEmpty())
    }

    @Test fun `component normalization keeps components inside the package`() {
        assertEquals("com.example.app/.Main", normalizeAppComponent("com.example.app", ".Main"))
        assertEquals("com.example.app/.Main", normalizeAppComponent("com.example.app", "Main"))
        assertEquals("com.example.app/.Main", normalizeAppComponent("com.example.app", "com.example.app/.Main"))
        assertEquals("com.example.app/.ui.Main", normalizeAppComponent("com.example.app", "com.example.app.ui.Main"))
        assertEquals(
            "com.example.app/com.other.Class",
            normalizeAppComponent("com.example.app", "com.example.app/com.other.Class"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            normalizeAppComponent("com.example.app", "com.other.app/.Main")
        }
        assertThrows(IllegalArgumentException::class.java) {
            normalizeAppComponent("com.example.app", "bad component")
        }
    }

    @Test fun `mime type data and categories validate before a command is built`() {
        assertEquals("image/png", validateMimeType(" image/png "))
        assertThrows(IllegalArgumentException::class.java) { validateMimeType("not a mime") }
        assertEquals("content://com.example.app/item 1", validateIntentData("content://com.example.app/item 1"))
        assertThrows(IllegalArgumentException::class.java) { validateIntentData("line\nbreak") }
        assertEquals(
            listOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
            parseIntentCategories(
                JSONArray(listOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE")),
            ),
        )
        assertTrue(parseIntentCategories(null).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            parseIntentCategories(JSONArray(listOf("not a category")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseIntentCategories(JSONArray((0..8).map { "android.intent.category.C$it" }))
        }
    }

    @Test fun `buildAmStart adds type and categories without changing the default shape`() {
        assertEquals(
            "am start --user 0 -n com.example.app/.Main",
            buildAmStart(null, "com.example.app/.Main", null, JSONObject(), 0),
        )
        val command = buildAmStart(
            action = "android.intent.action.VIEW",
            component = "com.example.app/.Main",
            data = "content://com.example.app/item",
            extras = JSONObject(),
            user = 0,
            type = "image/png",
            categories = listOf("android.intent.category.BROWSABLE"),
        )
        assertTrue(command.contains("-a android.intent.action.VIEW"))
        assertTrue(command.contains("-t image/png"))
        assertTrue(command.contains("-c android.intent.category.BROWSABLE"))
    }

    @Test fun `capability card stores counts routes and launcher`() {
        val parsed = parseDumpsysPackage("com.example.app", sampleDump, 0)
        val card = buildAppCard(
            pkg = "com.example.app",
            user = 0,
            identity = "su:uid0",
            meta = parsed.meta.copy(uid = 10123),
            launcher = "com.example.app/.Main",
            parsed = parsed,
            scannedAt = 1234L,
        )
        assertEquals(APP_CARD_SCHEMA, card.getInt("schema"))
        assertEquals("com.example.app", card.getString("package"))
        assertEquals(10123, card.getJSONObject("meta").getInt("uid"))
        assertEquals("su:uid0", card.getString("identity"))
        assertEquals(1234L, card.getLong("scannedAt"))
        assertEquals("com.example.app/.Main", card.getString("launcher"))
        assertEquals(2, card.getJSONObject("counts").getInt("activities"))
        assertEquals(2, card.getJSONObject("returned").getInt("activities"))
        assertEquals(2, card.getJSONArray("activities").length())
        val main = (0 until card.getJSONArray("activities").length())
            .map { card.getJSONArray("activities").getJSONObject(it) }
            .first { it.getString("component") == "com.example.app/.Main" }
        assertTrue(jsonArrayContains(main.getJSONArray("actions"), "android.intent.action.MAIN"))
        assertTrue(routeMatchesText(main, "launcher"))
        assertFalse(routeMatchesText(main, "camera"))
    }

    @Test fun `card trimming reduces arrays and marks truncation`() {
        val card = JSONObject()
            .put("schema", APP_CARD_SCHEMA)
            .put("package", "com.example.app")
            .put("counts", JSONObject().put("activities", 30))
            .put("returned", JSONObject().put("activities", 30).put("services", 0).put("receivers", 0).put("providers", 0))
            .put("truncated", JSONObject().put("activities", false).put("services", false).put("receivers", false).put("providers", false))
        val activities = JSONArray()
        for (i in 0 until 30) {
            activities.put(
                JSONObject()
                    .put("component", "com.example.app/.VeryLongActivityNameNumber$i")
                    .put("actions", JSONArray(listOf("android.intent.action.SOME_LONG_ACTION_NAME_$i"))),
            )
        }
        card.put("activities", activities)
        card.put("services", JSONArray())
        card.put("receivers", JSONArray())
        card.put("providers", JSONArray())
        val before = card.toString(2).toByteArray().size
        assertTrue(before > 1200)
        val trimmed = trimAppCardToLimit(card, 1200)
        val after = trimmed.toString(2).toByteArray().size
        assertTrue(after <= 1200)
        assertTrue(trimmed.getJSONObject("truncated").getBoolean("activities"))
        assertTrue(trimmed.getJSONObject("returned").getInt("activities") < 30)
        assertEquals(30, trimmed.getJSONObject("counts").getInt("activities"))
        assertEquals(trimmed.getJSONArray("activities").length(), trimmed.getJSONObject("returned").getInt("activities"))
    }
}
