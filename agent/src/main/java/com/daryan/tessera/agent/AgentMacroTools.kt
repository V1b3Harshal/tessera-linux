// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.core.shellQuote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saved macros: bounded JSON step lists stored under the agent directory, executed through the
 * same fixed verbs as `device.ui`, `device.cmd`, `am start`, delay and assert. Validation is pure
 * and runs on save and again on run, so a hand-edited file cannot smuggle an unvalidated command.
 */
internal const val MACRO_MAX_STEPS = 64
internal const val MACRO_MAX_DELAY_MS = 60_000

internal fun validateMacroName(raw: String): String {
    val name = raw.trim()
    if (name.length > 64 || !Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}").matches(name)) {
        throw IllegalArgumentException("macro name must be 1 to 64 characters of letters, digits, '_' or '-'")
    }
    return name
}

internal fun validateForeground(raw: String): String {
    val clean = raw.trim()
    if (clean.contains('/')) return validateComponent(clean)
    return requirePackageName(clean)
}

/** Validates one `cmd` step's argv, returning the strings in order. */
internal fun parseCmdStepArgs(args: JSONObject): List<String> {
    val raw = args.opt("args") ?: return emptyList()
    if (raw !is JSONArray) throw IllegalArgumentException("cmd step args must be an array of strings")
    if (raw.length() > 48) throw IllegalArgumentException("at most 48 arguments")
    return (0 until raw.length()).map { i ->
        val item = raw.opt(i)
        if (item !is String) throw IllegalArgumentException("argument $i must be a string")
        if (item.length > 512) throw IllegalArgumentException("each argument is limited to 512 characters")
        if (item.contains('\u0000')) throw IllegalArgumentException("arguments cannot contain NUL")
        item
    }
}

internal fun validateCmdServiceName(raw: String): String {
    val service = raw.trim()
    if (service.isEmpty() || service.length > 64 || !Regex("[A-Za-z0-9_.-]{1,64}").matches(service)) {
        throw IllegalArgumentException("service must be a cmd service name, e.g. audio or notification")
    }
    return service
}

/**
 * Validates a macro's steps array and returns fresh JSONObject copies. Every step is checked with
 * the same parser its runtime uses: `ui` through [parseUiRequest], `launch` through [buildAmStart].
 */
internal fun parseMacroSteps(raw: JSONArray, maxSteps: Int = MACRO_MAX_STEPS): List<JSONObject> {
    if (raw.length() > maxSteps) throw IllegalArgumentException("at most $maxSteps steps")
    val steps = ArrayList<JSONObject>(raw.length())
    for (index in 0 until raw.length()) {
        val item = raw.opt(index)
        if (item !is JSONObject) throw IllegalArgumentException("step ${index + 1} must be an object")
        val copy = JSONObject(item.toString())
        if (copy.toString().length > 32_768) throw IllegalArgumentException("step ${index + 1} is too large")
        when (val op = copy.optString("do").trim().lowercase()) {
            "ui" -> {
                if (copy.optString("verb").isBlank()) throw IllegalArgumentException("step ${index + 1}: ui needs verb")
                parseUiRequest(copy)
            }
            "cmd" -> {
                validateCmdServiceName(copy.requireString("service"))
                parseCmdStepArgs(copy)
            }
            "launch" -> {
                val user = validateUser(copy.optInt("user", 0))
                val extrasRaw = copy.opt("extras")
                val extras = when (extrasRaw) {
                    null -> JSONObject()
                    is JSONObject -> extrasRaw
                    else -> throw IllegalArgumentException("step ${index + 1}: extras must be an object")
                }
                buildAmStart(
                    action = copy.optionalString("action"),
                    component = copy.optionalString("component"),
                    data = copy.optionalString("data"),
                    extras = extras,
                    user = user,
                )
            }
            "delay" -> {
                if (!copy.has("ms")) throw IllegalArgumentException("step ${index + 1}: delay needs ms")
                val value = copy.opt("ms")
                if (value !is Number) throw IllegalArgumentException("step ${index + 1}: ms must be a number")
                if (value.toInt() !in 0..MACRO_MAX_DELAY_MS) {
                    throw IllegalArgumentException("step ${index + 1}: ms must be 0 to $MACRO_MAX_DELAY_MS")
                }
            }
            "assert" -> {
                val foreground = copy.optionalString("foreground")?.let(::validateForeground)
                val selector = selectorFrom(copy)
                if (foreground == null && selector.isEmpty) {
                    throw IllegalArgumentException("step ${index + 1}: assert needs foreground or a selector")
                }
                val timeout = copy.optLong("timeoutMs", 0)
                if (timeout !in 0..30_000) throw IllegalArgumentException("step ${index + 1}: timeoutMs must be 0 to 30000")
                val interval = copy.optLong("intervalMs", 300)
                if (interval !in 50..2_000) throw IllegalArgumentException("step ${index + 1}: intervalMs must be 50 to 2000")
            }
            else -> throw IllegalArgumentException(
                "step ${index + 1}: do must be ui, cmd, launch, delay or assert (got '$op')",
            )
        }
        steps += copy
    }
    return steps
}

/** True when [top] matches a foreground spec: a package, `pkg/.Activity`, or an expanded activity. */
internal fun matchesForeground(top: TopActivity, foreground: String): Boolean {
    val clean = foreground.trim()
    return clean == top.packageName ||
        clean == top.component ||
        clean == top.activity ||
        clean == "${top.packageName}/${top.activity}"
}

private fun trimPayload(obj: JSONObject): JSONObject {
    val copy = JSONObject(obj.toString())
    val nodes = copy.optJSONArray("nodes")
    if (nodes != null) {
        val kept = JSONArray()
        for (i in 0 until minOf(nodes.length(), 4)) kept.put(nodes.get(i))
        copy.put("nodes", kept)
        if (nodes.length() > 4) copy.put("nodesOmitted", nodes.length() - 4)
    }
    listOf("stdout" to 4_000, "stderr" to 1_500, "output" to 1_000).forEach { (key, cap) ->
        val text = copy.optString(key, "")
        if (text.length > cap) {
            copy.put(key, text.take(cap))
            copy.put(key + "Truncated", true)
        }
    }
    return copy
}

private fun bounded(obj: JSONObject, cap: Int): Any {
    val text = obj.toString()
    return if (text.length <= cap) obj else JSONObject().put("truncated", true).put("preview", text.take(cap))
}

private fun stepLabel(step: JSONObject): String = when (val op = step.optString("do").lowercase()) {
    "ui" -> "ui:${step.optString("verb").lowercase()}"
    "cmd" -> "cmd:${step.optString("service")}"
    "launch" -> "launch:${step.optString("component").ifBlank { step.optString("action") }}"
    else -> op
}

internal class MacroRunner(private val bridge: AgentBridge) {
    private val shell = PrivilegedShell(bridge)
    private val ui = UiController(shell, bridge.context)

    private suspend fun cmdStep(step: JSONObject): JSONObject {
        val service = validateCmdServiceName(step.requireString("service"))
        val argv = parseCmdStepArgs(step)
        val services = bridge.profile.ensureFresh().services
        if (service !in services) {
            throw IllegalStateException("cmd $service is not on this phone (see device.profile)")
        }
        val script = (listOf("cmd", shellQuote(service)) + argv.map(::shellQuote)).joinToString(" ")
        val exec = shell.exec(script)
        return JSONObject()
            .put("route", "cmd $service")
            .put("identity", shell.identity)
            .put("service", service)
            .put("args", JSONArray(argv))
            .put("code", exec.code)
            .put("stdout", exec.out)
            .put("stderr", exec.err)
    }

    private suspend fun launchStep(step: JSONObject): JSONObject {
        val extrasRaw = step.opt("extras")
        val extras = when (extrasRaw) {
            null -> JSONObject()
            is JSONObject -> extrasRaw
            else -> throw IllegalArgumentException("extras must be an object")
        }
        val command = buildAmStart(
            action = step.optionalString("action"),
            component = step.optionalString("component"),
            data = step.optionalString("data"),
            extras = extras,
            user = validateUser(step.optInt("user", 0)),
        )
        val exec = shell.exec(command)
        checkAmOutput(exec.out)
        checkAmOutput(exec.err)
        return JSONObject()
            .put("route", "am start")
            .put("identity", shell.identity)
            .put("command", command)
            .put("output", exec.out.take(1_000))
    }

    private suspend fun assertStep(step: JSONObject): JSONObject {
        val foreground = step.optionalString("foreground")?.let(::validateForeground)
        val selector = selectorFrom(step)
        val timeoutMs = step.optLong("timeoutMs", 0)
        val intervalMs = step.optLong("intervalMs", 300)
        val start = System.nanoTime()
        var attempts = 0
        var problem = ""
        while (true) {
            attempts++
            problem = ""
            var top: TopActivity? = null
            var node: UiNode? = null
            if (foreground != null) {
                val got = runCatching { ui.current() }.getOrNull()
                top = got
                if (got == null) {
                    problem = "could not read the top activity"
                } else if (!matchesForeground(got, foreground)) {
                    problem = "foreground is ${got.component}, wanted $foreground"
                }
            }
            if (selector.isEmpty.not()) {
                val hierarchy = runCatching { ui.dumpHierarchy() }.getOrNull()
                val found = hierarchy?.let { findUiNode(it, selector) }
                if (hierarchy == null) {
                    problem = listOf(problem, "uiautomator dump failed").filter { it.isNotEmpty() }.joinToString("; ")
                } else if (found == null) {
                    problem = listOf(problem, "no UI node matches ${selector.describe()}").filter { it.isNotEmpty() }
                        .joinToString("; ")
                } else {
                    node = found
                }
            }
            if (problem.isEmpty()) {
                return JSONObject()
                    .put("route", "assert")
                    .put("identity", shell.identity)
                    .put("asserted", true)
                    .put("attempts", attempts)
                    .put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
                    .apply {
                        top?.let {
                            put("foreground", JSONObject().put("package", it.packageName).put("component", it.component))
                        }
                        node?.let { put("node", it.toJson()) }
                    }
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            if (elapsedMs >= timeoutMs) {
                throw IllegalStateException("assert failed after ${elapsedMs} ms ($attempts attempts): $problem")
            }
            delay(intervalMs)
        }
    }

    private suspend fun executeStep(step: JSONObject): JSONObject {
        return when (step.optString("do").trim().lowercase()) {
            "ui" -> ui.run(parseUiRequest(step))
            "cmd" -> cmdStep(step)
            "launch" -> launchStep(step)
            "delay" -> {
                val ms = step.optInt("ms", 0)
                delay(ms.toLong())
                JSONObject().put("route", "delay").put("delayedMs", ms)
            }
            "assert" -> assertStep(step)
            else -> throw IllegalArgumentException("do must be ui, cmd, launch, delay or assert")
        }
    }

    suspend fun run(definition: MacroDefinition): JSONObject {
        val records = JSONArray()
        var failure: String? = null
        var last: JSONObject? = null
        var completed = 0
        val start = System.nanoTime()
        for ((index, step) in definition.steps.withIndex()) {
            val stepStart = System.nanoTime()
            try {
                val result = executeStep(step)
                completed++
                last = result
                records.put(
                    JSONObject()
                        .put("index", index + 1)
                        .put("step", stepLabel(step))
                        .put("ok", true)
                        .put("ms", (System.nanoTime() - stepStart) / 1_000_000)
                        .put("result", bounded(trimPayload(result), 2_000)),
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                failure = t.message ?: t.javaClass.simpleName
                records.put(
                    JSONObject()
                        .put("index", index + 1)
                        .put("step", stepLabel(step))
                        .put("ok", false)
                        .put("ms", (System.nanoTime() - stepStart) / 1_000_000)
                        .put("error", (t.message ?: t.javaClass.simpleName).take(600)),
                )
                break
            }
        }
        return JSONObject()
            .put("ok", failure == null)
            .put("name", definition.name)
            .put("steps", records)
            .put("completed", completed)
            .put("total", definition.steps.size)
            .apply {
                if (failure != null) put("error", failure)
                last?.let { put("last", bounded(trimPayload(it), 8_000)) }
            }
            .put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
            .put("identity", shell.identity)
    }
}

internal data class MacroDefinition(
    val name: String,
    val description: String,
    val steps: List<JSONObject>,
)

private fun macroDir(bridge: AgentBridge): File = File(bridge.dir, "macros")

internal fun macroFile(bridge: AgentBridge, name: String): File = File(macroDir(bridge), "$name.json")

internal fun readMacro(file: File): MacroDefinition {
    val parsed = runCatching { JSONObject(file.readText()) }.getOrElse { e ->
        throw IllegalStateException("macro ${file.nameWithoutExtension} is unreadable: ${e.message}")
    }
    val name = validateMacroName(file.nameWithoutExtension)
    val steps = runCatching { parseMacroSteps(parsed.optJSONArray("steps") ?: JSONArray()) }.getOrElse { e ->
        throw IllegalStateException("macro $name is invalid: ${e.message}")
    }
    return MacroDefinition(name, parsed.optString("description", ""), steps)
}

private fun definitionJson(definition: MacroDefinition): JSONObject = JSONObject()
    .put("name", definition.name)
    .put("description", definition.description)
    .put("stepCount", definition.steps.size)
    .put("steps", JSONArray(definition.steps))

internal fun registerMacroTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)

    add(
        "device.macro.list",
        "device",
        "List saved device macros",
        "Lists the JSON macro files stored under the agent directory, with each macro's description, step count and validated steps. Macros are named sequences of the fixed device verbs: `ui` (any device.ui verb), `cmd` (a discovered cmd service), `launch` (am start action/component/extras), `delay` and `assert` (foreground package/component and/or UI selector).",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val dir = macroDir(bridge)
        val macros = JSONArray()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()
        for (file in files.take(200)) {
            runCatching { readMacro(file) }.fold(
                onSuccess = { definition ->
                    macros.put(definitionJson(definition).put("savedAt", file.lastModified()))
                },
                onFailure = { e ->
                    macros.put(
                        JSONObject().put("name", file.nameWithoutExtension)
                            .put("error", (e.message ?: "unreadable").take(300)),
                    )
                },
            )
        }
        JSONObject().put("count", macros.length()).put("macros", macros)
    }

    add(
        "device.macro.save",
        "device",
        "Save a device macro",
        "Validates and saves a named macro as JSON under the agent directory (replacing a macro of the same name). Steps run in order on device.macro.run: `{\"do\":\"ui\",\"verb\":\"tap\",\"text\":\"Wi-Fi\"}`, `{\"do\":\"cmd\",\"service\":\"audio\",\"args\":[\"set-ringer-mode\",\"SILENT\"]}`, `{\"do\":\"launch\",\"action\":\"android.settings.SETTINGS\"}`, `{\"do\":\"delay\",\"ms\":500}`, `{\"do\":\"assert\",\"foreground\":\"com.android.settings\"}` or with selector fields text/desc/id/package/clickable. Up to 64 steps; every argument is validated on save and again on run.",
        objectSchema(
            JSONObject()
                .put("name", stringProperty("Macro name, 1 to 64 letters, digits, '_' or '-'."))
                .put("description", stringProperty("What the macro does; shown by device.macro.list."))
                .put("steps", arrayProperty("Ordered macro steps.", "object")),
            required = listOf("name", "steps"),
        ),
    ) { args, _ ->
        val name = validateMacroName(args.requireString("name"))
        val description = args.optionalString("description").orEmpty().take(400)
        val rawSteps = args.optJSONArray("steps")
            ?: throw IllegalArgumentException("steps must be an array of step objects")
        val steps = parseMacroSteps(rawSteps)
        val dir = macroDir(bridge)
        if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("couldn't create ${dir.path}")
        val savedAt = System.currentTimeMillis()
        val payload = JSONObject()
            .put("name", name)
            .put("description", description)
            .put("savedAt", savedAt)
            .put("steps", JSONArray(steps))
        val target = macroFile(bridge, name)
        val temp = File(dir, ".$name.${System.nanoTime()}.tmp")
        try {
            temp.writeText(payload.toString(2))
            if (!temp.renameTo(target)) throw IllegalStateException("couldn't replace macro $name")
        } finally {
            if (temp.exists()) temp.delete()
        }
        JSONObject()
            .put("ok", true)
            .put("name", name)
            .put("description", description)
            .put("stepCount", steps.size)
            .put("steps", JSONArray(steps))
            .put("savedAt", savedAt)
    }

    add(
        "device.macro.run",
        "device",
        "Run a saved device macro",
        "Runs a saved macro's steps in order, stopping at the first failure and returning each step's status and a bounded result, plus the final step's payload. Pass dryRun=true to validate and list the plan without touching the phone. Each step reports the identity that ran it.",
        objectSchema(
            JSONObject()
                .put("name", stringProperty("Macro name from device.macro.list."))
                .put("dryRun", booleanProperty("Validate the stored macro and return its plan without running it.", false)),
            required = listOf("name"),
        ),
        requires = ToolRequirement(privilege = true),
    ) { args, _ ->
        val name = validateMacroName(args.requireString("name"))
        val file = macroFile(bridge, name)
        if (!file.isFile) throw IllegalArgumentException("No macro '$name'; call device.macro.list")
        val definition = readMacro(file)
        if (args.optBoolean("dryRun", false)) {
            definitionJson(definition).put("ok", true).put("dryRun", true)
        } else {
            MacroRunner(bridge).run(definition)
        }
    }

    add(
        "device.macro.delete",
        "device",
        "Delete a saved device macro",
        "Removes a saved macro JSON file from the agent directory. The phone's settings and apps are untouched.",
        objectSchema(
            JSONObject().put("name", stringProperty("Macro name from device.macro.list.")),
            required = listOf("name"),
        ),
    ) { args, _ ->
        val name = validateMacroName(args.requireString("name"))
        val file = macroFile(bridge, name)
        if (!file.isFile) throw IllegalArgumentException("No macro '$name'; call device.macro.list")
        if (!file.delete()) throw IllegalStateException("couldn't delete macro $name")
        JSONObject().put("deleted", true).put("name", name)
    }
}
