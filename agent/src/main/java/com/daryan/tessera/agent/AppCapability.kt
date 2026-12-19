// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Capability cards: what one installed Android package actually resolves to on this phone.
 * The scanner reads `dumpsys package <pkg>`, `pm list packages -U` and
 * `cmd package resolve-activity`; the resolvers below are pure so the JVM tests pin the
 * dumpsys resolver-table format without a device. Cards live as JSON under the agent directory
 * and are served as `tessera://app/<package>` resources.
 */
internal const val APP_CARD_SCHEMA = 1
internal const val APP_CARD_DIR = "app-cards"
internal const val APP_CARD_MAX_ROUTES = 240
internal const val APP_CARD_MAX_VALUES = 24
internal const val APP_CARD_MAX_VALUE_LENGTH = 256
internal const val APP_CARD_MAX_BYTES = 480_000
internal val APP_ROUTE_KINDS = listOf("activities", "services", "receivers", "providers")

internal data class AppRoute(
    val component: String,
    val actions: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
    val schemes: List<String> = emptyList(),
    val mimeTypes: List<String> = emptyList(),
    val authorities: List<String> = emptyList(),
    val priority: Int? = null,
    val order: Int? = null,
    val isDefault: Boolean? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("component", component).apply {
        if (actions.isNotEmpty()) put("actions", JSONArray(actions))
        if (categories.isNotEmpty()) put("categories", JSONArray(categories))
        if (schemes.isNotEmpty()) put("schemes", JSONArray(schemes))
        if (mimeTypes.isNotEmpty()) put("mimeTypes", JSONArray(mimeTypes))
        if (authorities.isNotEmpty()) put("authorities", JSONArray(authorities))
        priority?.let { put("priority", it) }
        order?.let { put("order", it) }
        isDefault?.let { put("default", it) }
    }
}

internal data class AppPackageMeta(
    val uid: Int? = null,
    val appId: Int? = null,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val codePath: String? = null,
    val resourcePath: String? = null,
    val primaryCpuAbi: String? = null,
    val system: Boolean? = null,
    val installed: Boolean? = null,
    val stopped: Boolean? = null,
    val enabledState: Int? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("uid", uid ?: JSONObject.NULL)
        .put("appId", appId ?: JSONObject.NULL)
        .put("versionName", versionName ?: JSONObject.NULL)
        .put("versionCode", versionCode ?: JSONObject.NULL)
        .put("codePath", codePath ?: JSONObject.NULL)
        .put("resourcePath", resourcePath ?: JSONObject.NULL)
        .put("primaryCpuAbi", primaryCpuAbi ?: JSONObject.NULL)
        .put("system", system ?: JSONObject.NULL)
        .put("installed", installed ?: JSONObject.NULL)
        .put("stopped", stopped ?: JSONObject.NULL)
        .put("enabledState", enabledState ?: JSONObject.NULL)
}

internal data class ParsedAppPackage(
    val packageName: String,
    val meta: AppPackageMeta,
    val activities: List<AppRoute>,
    val services: List<AppRoute>,
    val receivers: List<AppRoute>,
    val providers: List<AppRoute>,
    val totals: Map<String, Int>,
    val truncated: Map<String, Boolean>,
)

private class RouteAccum(val component: String) {
    val actions = LinkedHashSet<String>()
    val categories = LinkedHashSet<String>()
    val schemes = LinkedHashSet<String>()
    val mimeTypes = LinkedHashSet<String>()
    val authorities = LinkedHashSet<String>()
    var priority: Int? = null
    var order: Int? = null
    var isDefault: Boolean? = null
    var valuesTruncated: Boolean = false

    fun toRoute(): AppRoute = AppRoute(
        component = component,
        actions = actions.toList(),
        categories = categories.toList(),
        schemes = schemes.toList(),
        mimeTypes = mimeTypes.toList(),
        authorities = authorities.toList(),
        priority = priority,
        order = order,
        isDefault = isDefault,
    )
}

private val RESOLVER_ENTRY = Regex(
    """^\s+[0-9a-fA-F]+\s+([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)\s+filter\s+[0-9a-fA-F]+(?:\s+.*)?$""",
)
private val RESOLVER_ATTR = Regex("""^\s+(Action|Category|Scheme|Authority|StaticType|Path):\s*"([^"]*)"""")
private val RESOLVER_PRIORITY = Regex("""^\s*mPriority=(-?\d+),\s*mOrder=(-?\d+)""")
private val RESOLVER_DEFAULT = Regex("""\bisDefault=(true|false)""")
private val AUTHORITY_HEADER = Regex("""^\s+\[([^\]]+)\]:\s*$""")
private val PROVIDER_LINE = Regex("""^\s+Provider\{[0-9a-fA-F]+\s+([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)\}""")
private val PACKAGE_HEADER = Regex("""^\s+Package \[([^\]]+)\]""")
private val META_APP_ID = Regex("""^\s+appId=(\d+)\s*$""")
private val META_CODE_PATH = Regex("""^\s+codePath=(.+)$""")
private val META_RESOURCE_PATH = Regex("""^\s+resourcePath=(.+)$""")
private val META_CPU_ABI = Regex("""^\s+primaryCpuAbi=(.+)$""")
private val META_VERSION_CODE = Regex("""^\s+versionCode=(\d+)""")
private val META_VERSION_NAME = Regex("""^\s+versionName=(.*)$""")
private val META_FLAGS = Regex("""^\s+flags=\[(.*)]\s*$""")
private val META_USER = Regex("""^\s+User (\d+):\s+(.*)$""")
private val USER_FIELD = Regex("""(\w+)=([^\s]+)""")

private fun addAccumValue(acc: RouteAccum, set: LinkedHashSet<String>, raw: String?) {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty() || value.length > APP_CARD_MAX_VALUE_LENGTH) return
    if (value in set) return
    if (set.size >= APP_CARD_MAX_VALUES) {
        acc.valuesTruncated = true
        return
    }
    set.add(value)
}

/** `pkg/.Activity` and `pkg/pkg.Activity` name the same class; compare and merge on this form. */
internal fun expandedComponent(component: String): String {
    val slash = component.indexOf('/')
    if (slash <= 0 || slash == component.lastIndex) return component
    val pkg = component.substring(0, slash)
    val cls = component.substring(slash + 1)
    return if (cls.startsWith(".")) "$pkg/$pkg$cls" else "$pkg/$cls"
}

/**
 * Normalizes an activity or receiver argument to `pkg/.Class` or `pkg/full.Class` and rejects
 * components that belong to another package. Accepts `.Settings`, `Settings`, `pkg/.Settings`,
 * `pkg/full.Class` and `pkg.Class` shorthand.
 */
internal fun normalizeAppComponent(pkg: String, raw: String): String {
    val cleanPkg = requirePackageName(pkg)
    val clean = raw.trim()
    if (clean.isEmpty() || clean.length > 300) throw IllegalArgumentException("component must be 1 to 300 characters")
    val slash = clean.indexOf('/')
    val component = if (slash >= 0) {
        val owner = clean.substring(0, slash)
        val cls = clean.substring(slash + 1)
        if (owner != cleanPkg) throw IllegalArgumentException("component $clean does not belong to $cleanPkg")
        when {
            cls.startsWith(".") -> "$cleanPkg/$cls"
            cls.startsWith("$cleanPkg.") -> "$cleanPkg/.${cls.removePrefix("$cleanPkg.")}"
            else -> "$cleanPkg/$cls"
        }
    } else {
        when {
            clean.startsWith(".") -> "$cleanPkg/$clean"
            clean.startsWith("$cleanPkg.") -> "$cleanPkg/.${clean.removePrefix("$cleanPkg.")}"
            clean.contains('.') -> throw IllegalArgumentException("component $clean does not belong to $cleanPkg")
            else -> "$cleanPkg/.$clean"
        }
    }
    validateComponent(component)
    return component
}

internal fun validateMimeType(raw: String): String {
    val type = raw.trim()
    if (type.length > 128 || !Regex("""[A-Za-z0-9*._+-]{1,64}/[A-Za-z0-9*._+-]{1,64}""").matches(type)) {
        throw IllegalArgumentException("type must be a MIME type like image/png or */*")
    }
    return type
}

internal fun validateIntentData(raw: String): String {
    if (raw.isEmpty() || raw.length > 2048 || raw.any { it == '\u0000' || it == '\n' || it == '\r' }) {
        throw IllegalArgumentException("data must be 1 to 2048 characters with no control characters")
    }
    return raw
}

internal fun parseIntentCategories(raw: Any?): List<String> {
    if (raw == null) return emptyList()
    if (raw !is JSONArray) throw IllegalArgumentException("categories must be an array of strings")
    if (raw.length() > 8) throw IllegalArgumentException("at most 8 categories")
    return (0 until raw.length()).map { index ->
        val value = raw.opt(index)
        if (value !is String) throw IllegalArgumentException("category $index must be a string")
        validateAction(value.trim())
    }.distinct()
}

/**
 * Parses one package's `dumpsys package <pkg>` output into bounded route entries and metadata:
 * Activity/Receiver/Service/Provider resolver tables (ComponentName, actions, categories,
 * schemes, authorities, MIME types, priority/order/default), registered content providers and
 * their authorities, plus the package block for [user].
 */
internal fun parseDumpsysPackage(pkg: String, text: String, user: Int = 0): ParsedAppPackage {
    val routes = APP_ROUTE_KINDS.associateWith { LinkedHashMap<String, RouteAccum>() }
    val allKeys = APP_ROUTE_KINDS.associateWith { LinkedHashSet<String>() }
    val providerAuthorities = LinkedHashMap<String, LinkedHashSet<String>>()
    val providerComponents = LinkedHashSet<String>()

    var appId: Int? = null
    var versionName: String? = null
    var versionCode: Long? = null
    var codePath: String? = null
    var resourcePath: String? = null
    var primaryCpuAbi: String? = null
    var system: Boolean? = null
    var installed: Boolean? = null
    var stopped: Boolean? = null
    var enabledState: Int? = null

    var section: String? = null
    var inTargetPackage = false
    var currentEntry: RouteAccum? = null
    var currentAuthority: String? = null

    fun addRoute(kind: String, component: String): RouteAccum? {
        if (component.substringBefore('/') != pkg) return null
        val key = expandedComponent(component)
        allKeys.getValue(kind).add(key)
        val map = routes.getValue(kind)
        map[key]?.let { return it }
        if (map.size >= APP_CARD_MAX_ROUTES) return null
        val created = RouteAccum(component)
        map[key] = created
        return created
    }

    fun recordProvider(component: String, authority: String?) {
        if (component.substringBefore('/') != pkg) return
        providerComponents.add(component)
        val clean = authority?.trim().orEmpty()
        if (clean.isEmpty() || clean.length > APP_CARD_MAX_VALUE_LENGTH) return
        val set = providerAuthorities.getOrPut(expandedComponent(component)) { LinkedHashSet() }
        if (set.size < APP_CARD_MAX_VALUES) set.add(clean)
    }

    text.lineSequence().forEach { rawLine ->
        val line = rawLine.trimEnd('\r')
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return@forEach
        if (line.isNotEmpty() && !line[0].isWhitespace()) {
            currentEntry = null
            currentAuthority = null
            inTargetPackage = false
            section = when (trimmed) {
                "Activity Resolver Table:" -> "activities"
                "Receiver Resolver Table:" -> "receivers"
                "Service Resolver Table:" -> "services"
                "Provider Resolver Table:" -> "providers"
                "Packages:" -> "packages"
                "Registered ContentProviders:" -> "registered"
                "ContentProvider Authorities:" -> "authorities"
                else -> null
            }
            return@forEach
        }
        when (section) {
            "activities", "services", "receivers", "providers" -> {
                val kind = section!!
                val entry = RESOLVER_ENTRY.find(line)
                if (entry != null) {
                    currentEntry = addRoute(kind, entry.groupValues[1])
                    return@forEach
                }
                val acc = currentEntry ?: return@forEach
                val attr = RESOLVER_ATTR.find(line)
                if (attr != null) {
                    val value = attr.groupValues[2]
                    when (attr.groupValues[1]) {
                        "Action" -> addAccumValue(acc, acc.actions, value)
                        "Category" -> addAccumValue(acc, acc.categories, value)
                        "Scheme" -> addAccumValue(acc, acc.schemes, value)
                        "StaticType" -> addAccumValue(acc, acc.mimeTypes, value)
                        "Authority" -> addAccumValue(acc, acc.authorities, value)
                    }
                    return@forEach
                }
                val priority = RESOLVER_PRIORITY.find(line)
                if (priority != null) {
                    acc.priority = acc.priority ?: priority.groupValues[1].toIntOrNull()
                    acc.order = acc.order ?: priority.groupValues[2].toIntOrNull()
                }
                RESOLVER_DEFAULT.find(line)?.let { match ->
                    acc.isDefault = acc.isDefault ?: (match.groupValues[1] == "true")
                }
            }
            "registered", "authorities" -> {
                if (section == "authorities") {
                    val header = AUTHORITY_HEADER.find(line)
                    if (header != null) {
                        currentAuthority = header.groupValues[1].trim()
                        return@forEach
                    }
                }
                val provider = PROVIDER_LINE.find(line)
                if (provider != null) {
                    recordProvider(provider.groupValues[1], if (section == "authorities") currentAuthority else null)
                }
            }
            "packages" -> {
                val header = PACKAGE_HEADER.find(line)
                if (header != null) {
                    inTargetPackage = header.groupValues[1] == pkg
                    return@forEach
                }
                if (!inTargetPackage) return@forEach
                META_APP_ID.find(line)?.let { appId = it.groupValues[1].toIntOrNull() }
                META_CODE_PATH.find(line)?.let { codePath = it.groupValues[1].trim() }
                META_RESOURCE_PATH.find(line)?.let { resourcePath = it.groupValues[1].trim() }
                META_CPU_ABI.find(line)?.let { value ->
                    val abi = value.groupValues[1].trim()
                    if (abi.isNotEmpty() && abi != "null") primaryCpuAbi = abi
                }
                META_VERSION_CODE.find(line)?.let { versionCode = it.groupValues[1].toLongOrNull() }
                META_VERSION_NAME.find(line)?.let { value ->
                    val name = value.groupValues[1].trim()
                    if (name.isNotEmpty() && name != "null") versionName = name
                }
                META_FLAGS.find(line)?.let { value ->
                    val tokens = value.groupValues[1].split(Regex("\\s+")).filter { it.isNotEmpty() }
                    system = "SYSTEM" in tokens || "UPDATED_SYSTEM_APP" in tokens
                }
                META_USER.find(line)?.let { value ->
                    if (value.groupValues[1].toIntOrNull() != user) return@let
                    val fields = USER_FIELD.findAll(value.groupValues[2]).associate { it.groupValues[1] to it.groupValues[2] }
                    fields["installed"]?.let { installed = it == "true" }
                    fields["stopped"]?.let { stopped = it == "true" }
                    fields["enabled"]?.let { enabledState = it.toIntOrNull() }
                }
            }
        }
    }

    // Providers appear in the resolver table or only in the registered/authorities sections.
    for (component in providerComponents) {
        addRoute("providers", component)
    }
    for ((key, authorities) in providerAuthorities) {
        val acc = routes.getValue("providers")[key] ?: continue
        for (authority in authorities) addAccumValue(acc, acc.authorities, authority)
    }

    fun routesOf(kind: String): List<AppRoute> = routes.getValue(kind).values
        .map { it.toRoute() }
        .sortedWith(compareBy<AppRoute> { it.component.lowercase() }.thenBy { it.component })

    val truncated = APP_ROUTE_KINDS.associateWith { kind ->
        allKeys.getValue(kind).size > routes.getValue(kind).size ||
            routes.getValue(kind).values.any { it.valuesTruncated }
    }
    return ParsedAppPackage(
        packageName = pkg,
        meta = AppPackageMeta(
            appId = appId,
            versionName = versionName,
            versionCode = versionCode,
            codePath = codePath,
            resourcePath = resourcePath,
            primaryCpuAbi = primaryCpuAbi,
            system = system,
            installed = installed,
            stopped = stopped,
            enabledState = enabledState,
        ),
        activities = routesOf("activities"),
        services = routesOf("services"),
        receivers = routesOf("receivers"),
        providers = routesOf("providers"),
        totals = APP_ROUTE_KINDS.associateWith { allKeys.getValue(it).size },
        truncated = truncated,
    )
}

/** Reads the component line from `cmd package resolve-activity --brief` output. */
internal fun parseResolvedComponent(text: String, expectedPackage: String? = null): String? {
    val pattern = Regex("""^([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)$""")
    val component = text.lineSequence().map { it.trim() }.firstOrNull { pattern.matches(it) } ?: return null
    if (expectedPackage != null && component.substringBefore('/') != expectedPackage) return null
    return component
}

/** Reads component lines from `cmd package query-activities|services|receivers --brief` output. */
internal fun parseQueryComponents(text: String): List<String> {
    val pattern = Regex("""^([A-Za-z0-9_.]+/[A-Za-z0-9_.$]+)$""")
    return text.lineSequence().map { it.trim() }.filter { pattern.matches(it) }.distinct().toList()
}

internal fun buildAppCard(
    pkg: String,
    user: Int,
    identity: String,
    meta: AppPackageMeta,
    launcher: String?,
    parsed: ParsedAppPackage,
    scannedAt: Long = System.currentTimeMillis(),
): JSONObject {
    val card = JSONObject()
        .put("schema", APP_CARD_SCHEMA)
        .put("package", pkg)
        .put("user", user)
        .put("scannedAt", scannedAt)
        .put("identity", identity)
        .put("route", "dumpsys package + cmd package resolve-activity")
        .put("launcher", launcher ?: JSONObject.NULL)
        .put("meta", meta.toJson())
        .put("counts", JSONObject().also { out -> parsed.totals.forEach { (k, v) -> out.put(k, v) } })
        .put("returned", JSONObject().also { out ->
            APP_ROUTE_KINDS.forEach { kind ->
                out.put(kind, cardRoutes(parsed, kind).size)
            }
        })
        .put("truncated", JSONObject().also { out -> parsed.truncated.forEach { (k, v) -> out.put(k, v) } })
    APP_ROUTE_KINDS.forEach { kind ->
        card.put(kind, JSONArray(cardRoutes(parsed, kind).map { it.toJson() }))
    }
    return trimAppCardToLimit(card)
}

private fun cardRoutes(parsed: ParsedAppPackage, kind: String): List<AppRoute> = when (kind) {
    "activities" -> parsed.activities
    "services" -> parsed.services
    "receivers" -> parsed.receivers
    else -> parsed.providers
}

/** Trims route arrays until the pretty-printed card fits in [maxBytes], marking what was cut. */
internal fun trimAppCardToLimit(card: JSONObject, maxBytes: Int = APP_CARD_MAX_BYTES): JSONObject {
    var guard = 0
    while (card.toString(2).toByteArray(Charsets.UTF_8).size > maxBytes && guard < 64) {
        guard++
        val kind = APP_ROUTE_KINDS.maxByOrNull { card.optJSONArray(it)?.toString()?.length ?: 0 } ?: break
        val arr = card.optJSONArray(kind) ?: break
        if (arr.length() == 0) break
        val keep = if (arr.length() == 1) 0 else (arr.length() * 4) / 5
        val smaller = JSONArray()
        for (i in 0 until keep) smaller.put(arr.get(i))
        card.put(kind, smaller)
        card.optJSONObject("returned")?.put(kind, keep)
        card.optJSONObject("truncated")?.put(kind, true)
    }
    if (card.toString(2).toByteArray(Charsets.UTF_8).size > maxBytes) {
        throw IllegalStateException("capability card exceeds $maxBytes bytes even after trimming")
    }
    return card
}

internal fun jsonArrayContains(array: JSONArray?, value: String): Boolean {
    if (array == null) return false
    for (i in 0 until array.length()) {
        if (array.optString(i) == value) return true
    }
    return false
}

internal fun routeMatchesText(entry: JSONObject, needle: String): Boolean {
    if (entry.optString("component").contains(needle, ignoreCase = true)) return true
    for (key in listOf("actions", "categories", "schemes", "mimeTypes", "authorities")) {
        val array = entry.optJSONArray(key) ?: continue
        for (i in 0 until array.length()) {
            if (array.optString(i).contains(needle, ignoreCase = true)) return true
        }
    }
    return false
}

internal fun appCardDir(bridge: AgentBridge): File = File(bridge.dir, APP_CARD_DIR)

internal fun appCardFile(bridge: AgentBridge, pkg: String): File =
    File(appCardDir(bridge), "${requirePackageName(pkg)}.json")

internal fun writeAppCard(bridge: AgentBridge, card: JSONObject) {
    val pkg = requirePackageName(card.requireString("package"))
    val dir = appCardDir(bridge)
    if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("couldn't create ${dir.path}")
    val text = card.toString(2)
    if (text.toByteArray(Charsets.UTF_8).size > APP_CARD_MAX_BYTES) {
        throw IllegalStateException("capability card for $pkg exceeds $APP_CARD_MAX_BYTES bytes")
    }
    val target = appCardFile(bridge, pkg)
    val temp = File(dir, ".$pkg.${System.nanoTime()}.tmp")
    try {
        temp.writeText(text)
        if (!temp.renameTo(target)) throw IllegalStateException("couldn't save capability card for $pkg")
    } finally {
        if (temp.exists()) temp.delete()
    }
}

internal fun readAppCard(bridge: AgentBridge, pkg: String): JSONObject {
    val clean = requirePackageName(pkg)
    val file = appCardFile(bridge, clean)
    if (!file.isFile) throw IllegalArgumentException("No capability card for $clean; call apps.mcpfy first")
    val card = runCatching { JSONObject(file.readText()) }.getOrElse { error ->
        throw IllegalStateException("capability card for $clean is unreadable: ${error.message}")
    }
    if (card.optInt("schema", 0) != APP_CARD_SCHEMA) {
        throw IllegalStateException("capability card for $clean has an unsupported schema; re-run apps.mcpfy")
    }
    if (card.optString("package") != clean) {
        throw IllegalStateException("capability card for $clean names ${card.optString("package")}")
    }
    return card
}

internal fun listAppCards(bridge: AgentBridge, limit: Int = 100): List<String> {
    val files = appCardDir(bridge).listFiles { file -> file.isFile && file.name.endsWith(".json") }
        ?.sortedBy { it.name }
        .orEmpty()
    return files.asSequence()
        .map { it.nameWithoutExtension }
        .filter { name -> runCatching { requirePackageName(name) }.isSuccess }
        .take(limit)
        .toList()
}
