// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The Universal Android Debloater database, applied with the platform's own `pm`.
 *
 * The list (uad_lists.json, from 0x192/universal-android-debloater, GPL-3.0) says how safe each
 * package is to remove and what needs it. The actions are the three the shell has always had:
 *
 *     pm uninstall -k --user current <pkg>   gone for this user, data kept, restorable
 *     pm disable-user --user current <pkg>   still installed, frozen
 *     pm install-existing --user current <pkg>; pm enable --user current <pkg>
 *
 * Nothing is remembered here: the state comes from `pm list packages` every time, so a package
 * removed by another tool shows as removed too.
 *
 * For an agent, the same batch exists as a file: `labs/debloat.txt`, one `action package` per
 * line (or JSON), run by [DebloatRunner] without opening the app. The database is copied to
 * `labs/uad.json` so it can be grepped instead of guessed.
 */
object Debloat {
    enum class Risk(val label: String, val note: String) {
        RECOMMENDED("Recommended", "Safe to remove; nothing on the phone needs it"),
        ADVANCED("Advanced", "Safe if you do not use that feature"),
        EXPERT("Expert", "OEM or carrier feature; may break what depends on it"),
        UNSAFE("Unsafe", "System-critical; removing it can bootloop the phone"),
        SYSTEM("System", "A system app with no entry in the list"),
        USER("User", "Installed by you, not by the vendor"),
    }

    enum class State(val label: String) {
        ACTIVE("installed"),
        DISABLED("disabled"),
        REMOVED("removed for this user"),
    }

    enum class Action(val word: String, val label: String) {
        UNINSTALL("uninstall", "Uninstall"),
        DISABLE("disable", "Disable"),
        ENABLE("enable", "Enable"),
        RESTORE("restore", "Restore"),
    }

    data class Entry(
        val risk: Risk,
        val list: String,
        val description: String,
        val dependencies: List<String>,
        val neededBy: List<String>,
    )

    data class App(val packageName: String, val label: String, val entry: Entry?, val state: State) {
        val risk: Risk get() = entry?.risk ?: Risk.SYSTEM
    }

    data class Spec(val packageName: String, val action: Action)

    data class Outcome(val spec: Spec, val command: String, val code: Int?, val output: String)

    @Volatile
    private var database: Map<String, Entry>? = null

    // ---- the database ----------------------------------------------------------------

    suspend fun database(context: Context): Map<String, Entry> = withContext(Dispatchers.IO) {
        database ?: load(context).also { database = it }
    }

    private fun load(context: Context): Map<String, Entry> = runCatching {
        val text = context.assets.open("uad_lists.json").bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        val out = HashMap<String, Entry>(root.length())
        root.keys().forEach { packageName ->
            val o = root.optJSONObject(packageName) ?: return@forEach
            out[packageName] = Entry(
                risk = riskOf(o.optString("removal")),
                list = o.optString("list"),
                description = o.optString("description"),
                dependencies = strings(o, "dependencies"),
                neededBy = strings(o, "neededBy"),
            )
        }
        out
    }.onFailure { Log.w("TesseraLabs", "couldn't read the debloat list", it) }.getOrDefault(emptyMap())

    private fun riskOf(value: String): Risk = when (value.lowercase()) {
        "recommended" -> Risk.RECOMMENDED
        "advanced" -> Risk.ADVANCED
        "expert" -> Risk.EXPERT
        "unsafe" -> Risk.UNSAFE
        else -> Risk.SYSTEM
    }

    private fun strings(o: JSONObject, key: String): List<String> {
        val array = o.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
    }

    /** The list as a file an agent can grep, refreshed when the bundled one changes. */
    fun exportDatabase(context: Context): File? = runCatching {
        val target = File(dir(context), "uad.json")
        val asset = context.assets.open("uad_lists.json")
        val size = asset.available().toLong()
        if (target.isFile && target.length() == size) return@runCatching target
        target.parentFile?.mkdirs()
        asset.use { input -> target.outputStream().use { input.copyTo(it) } }
        target
    }.getOrNull()

    // ---- the phone -------------------------------------------------------------------

    suspend fun apps(context: Context, su: String?): List<App> = withContext(Dispatchers.IO) {
        exportDatabase(context)
        val db = database(context)
        val sections = sections(context, su)
        val active = sections["active"].orEmpty()
        val disabled = sections["disabled"].orEmpty()
        val all = sections["all"].orEmpty().ifEmpty { active }
        val system = sections["system"].orEmpty()

        Lab.appsOf(context, all).map { app ->
            val state = when {
                app.packageName in disabled -> State.DISABLED
                app.packageName in active -> State.ACTIVE
                else -> State.REMOVED
            }
            val entry = db[app.packageName]
                ?: if (app.packageName in system) Entry(Risk.SYSTEM, "System", "", emptyList(), emptyList()) else null
            App(app.packageName, app.label, entry, state)
        }
    }

    /** `pm list packages` four times in one shell, with markers: one round-trip, not four. */
    private suspend fun sections(context: Context, su: String?): Map<String, Set<String>> {
        val script = listOf("active", "disabled", "all", "system").joinToString("; ") {
            "echo '##$it'; pm list packages" + when (it) {
                "disabled" -> " -d"
                "all" -> " -u"
                "system" -> " -s"
                else -> ""
            }
        }
        val output = Lab.out(context, su, script).orEmpty()
        val result = HashMap<String, Set<String>>()
        var current: String? = null
        val names = HashSet<String>()
        output.lineSequence().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("##") -> {
                    current?.let { result[it] = HashSet(names) }
                    names.clear()
                    current = trimmed.removePrefix("##")
                }
                trimmed.startsWith("package:") && current != null ->
                    names.add(trimmed.removePrefix("package:").trim())
            }
        }
        current?.let { result[it] = HashSet(names) }
        return result
    }

    // ---- writing ---------------------------------------------------------------------

    fun command(packageName: String, action: Action): String = when (action) {
        Action.UNINSTALL -> "pm uninstall -k --user current ${Lab.quote(packageName)}"
        Action.DISABLE -> "pm disable-user --user current ${Lab.quote(packageName)}"
        Action.ENABLE -> "pm enable --user current ${Lab.quote(packageName)}"
        // Both, because a disabled package is not "missing" and install-existing alone would
        // fail on it, while a removed one is not disabled.
        Action.RESTORE -> "pm install-existing --user current ${Lab.quote(packageName)}; " +
            "pm enable --user current ${Lab.quote(packageName)}"
    }

    fun command(spec: Spec): String = command(spec.packageName, spec.action)

    suspend fun run(context: Context, su: String?, spec: Spec): Outcome = withContext(Dispatchers.IO) {
        val line = command(spec)
        val result = Lab.exec(context, su, line)
        Outcome(
            spec = spec,
            command = line,
            code = result?.code,
            output = result?.let {
                listOf(it.out, it.err).map { part -> part.trim() }.filter { part -> part.isNotEmpty() }
                    .joinToString("\n")
            }.orEmpty(),
        )
    }

    // ---- the batch file --------------------------------------------------------------

    fun file(context: Context): File = File(dir(context), "debloat.txt")

    fun outputFile(context: Context): File = File(dir(context), "debloat.out")

    private fun dir(context: Context): File =
        context.getExternalFilesDir("labs") ?: File(context.filesDir, "labs")

    fun readFile(context: Context): String? =
        runCatching { file(context).takeIf { it.isFile }?.readText() }.getOrNull()

    fun writeFile(context: Context, text: String): Boolean = runCatching {
        file(context).apply { parentFile?.mkdirs() }.writeText(text)
        true
    }.getOrDefault(false)

    /** Everything in [text] that parses: `action package` lines, bare packages, or JSON. */
    fun parse(text: String): List<Spec> {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return parseJson(trimmed)
        if (trimmed.startsWith("{")) {
            runCatching { JSONObject(trimmed) }.getOrNull()?.let { return listOfNotNull(specOf(it)) }
        }
        return trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .mapNotNull { line ->
                val words = line.split(Regex("\\s+"), limit = 2)
                val action = Action.entries.firstOrNull { it.word.equals(words[0], true) }
                when {
                    action != null && words.size > 1 -> Spec(words[1].trim(), action)
                    action != null -> null
                    // A bare package is the common case: remove it for this user.
                    else -> Spec(words[0].trim(), Action.UNINSTALL)
                }
            }
            .toList()
    }

    private fun parseJson(text: String): List<Spec> = runCatching {
        val array = JSONArray(text)
        (0 until array.length()).mapNotNull { index ->
            when (val item = array.opt(index)) {
                is JSONObject -> specOf(item)
                is String -> Spec(item.trim(), Action.UNINSTALL).takeIf { item.isNotBlank() }
                else -> null
            }
        }
    }.getOrDefault(emptyList())

    private fun specOf(o: JSONObject): Spec? {
        val name = o.optString("package").ifBlank { o.optString("pkg") }.trim()
        if (name.isEmpty()) return null
        val action = Action.entries.firstOrNull { it.word.equals(o.optString("action", "uninstall"), true) }
            ?: Action.UNINSTALL
        return Spec(name, action)
    }
}
