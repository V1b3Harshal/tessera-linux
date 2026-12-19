// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * What Tessera knows about the companion apps it hands work to. The data comes from
 * `scripts/companions/sync.py`, which reads the upstream manifests, Labs switches, screens and
 * deeplink constants; the resource is parsed once, and a stale app version is reported rather
 * than guessed at.
 */
data class CompanionUpstream(
    val repo: String,
    val commit: String? = null,
    val date: String? = null,
    val version: String? = null,
    val versionCode: Int? = null,
)

data class CompanionScreen(
    val id: String,
    val label: String,
    val kind: String = "",
    val action: String? = null,
    val feature: String? = null,
    val backTo: String? = null,
    val extra: String? = null,
    val uri: String? = null,
)

data class CompanionSwitch(
    val id: String,
    val label: String,
    val settingKey: String? = null,
    val settingNamespace: String? = null,
    val control: String = "ui",
    val how: String = "",
)

data class CompanionApp(
    val id: String,
    val name: String,
    val packageName: String,
    val namespace: String? = null,
    val activity: String? = null,
    val store: String = "",
    val upstream: CompanionUpstream,
    val tabs: List<CompanionScreen> = emptyList(),
    val screens: List<CompanionScreen> = emptyList(),
    val switches: List<CompanionSwitch> = emptyList(),
    val launchScreens: List<CompanionScreen> = emptyList(),
    val actions: Map<String, String> = emptyMap(),
    val extras: Map<String, String> = emptyMap(),
    val links: List<String> = emptyList(),
    val shortcuts: List<String> = emptyList(),
    val providers: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val share: Map<String, String> = emptyMap(),
    val raw: String = "",
)

object CompanionCatalog {
    private const val RESOURCE = "/companions.json"

    private val json: Json by lazy {
        Json { ignoreUnknownKeys = true }
    }

    private val root: JsonObject by lazy {
        val stream = CompanionCatalog::class.java.getResourceAsStream(RESOURCE)
            ?: error("companions.json is missing from the classpath; run scripts/companions/sync.py")
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        runCatching { json.parseToJsonElement(text) as JsonObject }
            .getOrElse { error("companions.json is not valid JSON: ${it.message}") }
    }

    /** The generated JSON, for tools that want to expose the full catalogue unchanged. */
    val raw: String by lazy { root.toString() }

    val apps: List<CompanionApp> by lazy {
        (root.array("apps")).mapNotNull { element ->
            (element as? JsonObject)?.let { app(it) }
        }
    }

    fun app(id: String): CompanionApp? = apps.firstOrNull { it.id == id }

    val shizukuNext: CompanionApp? get() = app("shizuku-next")
    val shellApp: CompanionApp? get() = app("ashell")
    val avnc: CompanionApp? get() = app("avnc")

    /** True when the installed version's major/minor prefix matches the upstream catalogue version. */
    fun sameVersion(installed: String?, expected: String?): Boolean {
        if (installed.isNullOrBlank() || expected.isNullOrBlank()) return false
        val installedPrefix = installed.trim().trimStart('v').substringBefore('-')
        val expectedPrefix = expected.trim().trimStart('v').substringBefore('-')
        return installedPrefix == expectedPrefix
    }

    private fun app(o: JsonObject): CompanionApp? {
        val id = o.str("id") ?: return null
        val packageName = o.str("package") ?: return null
        val upstream = o.obj("upstream")?.let {
            CompanionUpstream(
                repo = it.str("repo").orEmpty(),
                commit = it.str("commit"),
                date = it.str("date"),
                version = it.str("version"),
                versionCode = it.int("versionCode"),
            )
        } ?: CompanionUpstream(repo = "")
        return CompanionApp(
            id = id,
            name = o.str("name") ?: id,
            packageName = packageName,
            namespace = o.str("namespace"),
            activity = o.str("activity"),
            store = o.str("store").orEmpty(),
            upstream = upstream,
            tabs = o.array("tabs").mapNotNull { (it as? JsonObject)?.screen() },
            screens = o.array("screens").mapNotNull { (it as? JsonObject)?.screen() },
            switches = o.array("switches").mapNotNull { (it as? JsonObject)?.switch() },
            launchScreens = o.array("launchScreens").mapNotNull { (it as? JsonObject)?.screen() },
            actions = o.stringMap("actions"),
            extras = o.stringMap("extras"),
            links = o.stringList("links"),
            shortcuts = o.stringList("shortcuts"),
            providers = o.array("providers").mapNotNull { entry ->
                val provider = entry as? JsonObject ?: return@mapNotNull null
                provider.str("authorities") ?: provider.str("component")
            },
            permissions = o.stringList("permissions"),
            share = o.stringMap("share"),
            raw = o.toString(),
        )
    }

    private fun JsonObject.screen(): CompanionScreen? {
        val id = str("id") ?: return null
        return CompanionScreen(
            id = id,
            label = str("label") ?: id,
            kind = str("kind").orEmpty(),
            action = str("action"),
            feature = str("feature"),
            backTo = str("backTo"),
            extra = str("extra"),
            uri = str("uri"),
        )
    }

    private fun JsonObject.switch(): CompanionSwitch? {
        val id = str("id") ?: return null
        return CompanionSwitch(
            id = id,
            label = str("label") ?: id,
            settingKey = str("settingKey"),
            settingNamespace = str("settingNamespace"),
            control = str("control") ?: "ui",
            how = str("how").orEmpty(),
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.array(key: String): JsonArray =
        this[key] as? JsonArray ?: JsonArray(emptyList())

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.stringMap(key: String): Map<String, String> {
        val source = obj(key) ?: return emptyMap()
        return source.mapNotNull { (k, v) ->
            val value = v as? JsonPrimitive ?: return@mapNotNull null
            if (!value.isString) return@mapNotNull null
            k to value.content
        }.toMap()
    }

    private fun JsonObject.stringList(key: String): List<String> =
        array(key).mapNotNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        }

    @Suppress("unused")
    private fun JsonElement.asBooleanOrNull(): Boolean? =
        (this as? JsonPrimitive)?.booleanOrNull
}
