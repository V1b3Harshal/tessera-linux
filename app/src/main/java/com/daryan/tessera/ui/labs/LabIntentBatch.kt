// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Many intents at once, in the shapes an agent already writes: one `#Intent;…;end` URI, one `am`
 * command, or a JSON array, per line or as one document. The point is that a model can emit a
 * batch and have it run without learning this screen: the parser is the contract, and every
 * result carries the exact command and the shell's own answer.
 *
 * The file the batch can be loaded from is `labs/intents.json` in the app's external files
 * directory, which adb and a terminal can write without touching the UI.
 */
object IntentBatch {
    data class Spec(val intent: Intent, val broadcast: Boolean, val source: String)

    data class Outcome(val spec: Spec, val command: String, val code: Int?, val output: String)

    /** The exact `am` line [intent] becomes, quoted the way the shell needs it. */
    fun command(intent: Intent, broadcast: Boolean): String = LabActivities.command(intent, broadcast)

    fun command(spec: Spec): String = command(spec.intent, spec.broadcast)

    /** Where an agent can drop a batch without opening the app. */
    fun file(context: Context): File {
        val dir = context.getExternalFilesDir("labs") ?: File(context.filesDir, "labs")
        return File(dir, "intents.json")
    }

    /** Where [IntentRunner] leaves the last batch's answer, as JSON. */
    fun outputFile(context: Context): File = File(file(context).parentFile, "intents.out")

    fun readFile(context: Context): String? =
        runCatching { file(context).takeIf { it.isFile }?.readText() }.getOrNull()

    fun writeFile(context: Context, text: String): Boolean = runCatching {
        file(context).apply { parentFile?.mkdirs() }.writeText(text)
        true
    }.getOrDefault(false)

    /** Everything in [text] that parses; a line that does not is left out rather than guessed. */
    fun parse(text: String): List<Spec> {
        val trimmed = text.trim()
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) return parseJson(trimmed)
        return trimmed.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.startsWith("//") || (it.startsWith("#") && !it.startsWith("#Intent;")) }
            .mapNotNull { line ->
                // `#Intent;…;end` carries no operation, so a word in front of it says which one:
                // "broadcast #Intent;…;end" is the form an agent writes for a receiver.
                val forced = when {
                    line.startsWith("broadcast ", ignoreCase = true) -> true
                    line.startsWith("activity ", ignoreCase = true) -> false
                    else -> null
                }
                val body = if (forced != null) line.substringAfter(' ').trim() else line
                val spec = when {
                    body.startsWith("am ") -> fromAm(body)
                    body.startsWith("#Intent;") || body.startsWith("intent:") -> fromUri(body, body)
                    body.startsWith("{") -> runCatching { JSONObject(body) }.getOrNull()?.let(::fromJson)
                    else -> fromBare(body)
                }
                if (spec != null && forced != null) spec.copy(broadcast = forced) else spec
            }
            .toList()
    }

    private fun parseJson(text: String): List<Spec> = runCatching {
        if (text.startsWith("[")) {
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let(::fromJson)
            }
        } else {
            listOfNotNull(fromJson(JSONObject(text)))
        }
    }.getOrDefault(emptyList())

    private fun fromBare(line: String): Spec? {
        if (line.contains(' ') || !line.contains('/')) return null
        val component = ComponentName.unflattenFromString(line) ?: return null
        val intent = Intent().setComponent(component)
        return Spec(intent, broadcast = false, source = line)
    }

    private fun fromUri(line: String, source: String): Spec? {
        val normalized = if (line.startsWith("#Intent;")) "intent:$line" else line
        val intent = runCatching { Intent.parseUri(normalized, Intent.URI_INTENT_SCHEME) }.getOrNull()
            ?: return null
        return Spec(intent, broadcast = false, source = source)
    }

    private fun fromAm(line: String): Spec? {
        val tokens = words(line)
        if (tokens.size < 2 || tokens[0] != "am") return null
        val verb = tokens[1]
        val broadcast = verb.startsWith("broadcast")
        if (!broadcast && verb != "start" && verb != "start-activity") return null
        val intent = Intent()
        var index = 2
        while (index < tokens.size) {
            val flag = tokens[index]
            fun value(): String? = tokens.getOrNull(index + 1)?.also { index++ }
            when (flag) {
                "-a" -> value()?.let { intent.action = it }
                "-d" -> value()?.let { intent.data = Uri.parse(it) }
                "-t" -> value()?.let { intent.type = it }
                "-n" -> value()?.let { ComponentName.unflattenFromString(it)?.let { c -> intent.component = c } }
                "-p" -> value()?.let { intent.setPackage(it) }
                "-c" -> value()?.let { intent.addCategory(it) }
                "-f" -> value()?.toIntOrNull()?.let { intent.addFlags(it) }
                "--es" -> typed(intent, value(), value()) { i, k, v -> i.putExtra(k, v) }
                "--ez" -> typed(intent, value(), value()) { i, k, v -> v.toBooleanStrictOrNull()?.let { i.putExtra(k, it) } }
                "--ei" -> typed(intent, value(), value()) { i, k, v -> v.toIntOrNull()?.let { i.putExtra(k, it) } }
                "--el" -> typed(intent, value(), value()) { i, k, v -> v.toLongOrNull()?.let { i.putExtra(k, it) } }
                "--ef" -> typed(intent, value(), value()) { i, k, v -> v.toFloatOrNull()?.let { i.putExtra(k, it) } }
                "--ed" -> typed(intent, value(), value()) { i, k, v -> v.toDoubleOrNull()?.let { i.putExtra(k, it) } }
            }
            index++
        }
        return Spec(intent, broadcast, line)
    }

    private inline fun typed(
        intent: Intent,
        key: String?,
        value: String?,
        put: (Intent, String, String) -> Unit,
    ) {
        if (key != null && value != null) put(intent, key, value)
    }

    private fun fromJson(json: JSONObject): Spec? {
        val uri = json.optString("uri")
        val intent = if (uri.isNotBlank()) {
            fromUri(uri.trim(), uri)?.intent ?: return null
        } else {
            Intent()
        }
        json.optString("action").takeIf { it.isNotBlank() }?.let { intent.action = it }
        json.optString("data").takeIf { it.isNotBlank() }?.let { intent.data = Uri.parse(it) }
        json.optString("type").takeIf { it.isNotBlank() }?.let { intent.type = it }
        json.optString("package").takeIf { it.isNotBlank() }?.let { intent.setPackage(it) }
        json.optString("component").takeIf { it.isNotBlank() }?.let { name ->
            ComponentName.unflattenFromString(name)?.let { intent.component = it }
        }
        when (val categories = json.opt("categories")) {
            is JSONArray -> (0 until categories.length())
                .mapNotNull { categories.optString(it).takeIf { value -> value.isNotBlank() } }
                .forEach { intent.addCategory(it) }
            is String -> categories.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { intent.addCategory(it) }
        }
        json.optJSONObject("extras")?.let { extras ->
            extras.keys().forEach { key ->
                when (val value = extras.get(key)) {
                    is Boolean -> intent.putExtra(key, value)
                    is Int -> intent.putExtra(key, value)
                    is Long -> intent.putExtra(key, value)
                    is Double -> intent.putExtra(key, value)
                    is Float -> intent.putExtra(key, value)
                    else -> intent.putExtra(key, value.toString())
                }
            }
        }
        when (val flags = json.opt("flags")) {
            is JSONArray -> (0 until flags.length()).forEach { index ->
                when (val flag = flags.opt(index)) {
                    is Number -> intent.addFlags(flag.toInt())
                    is String -> flagValue(flag)?.let { intent.addFlags(it) }
                }
            }
            is Number -> intent.addFlags(flags.toInt())
            is String -> flagValue(flags)?.let { intent.addFlags(it) }
        }
        val broadcast = json.optString("op", json.optString("operation", "activity"))
            .lowercase() in setOf("broadcast", "receiver")
        return Spec(intent, broadcast, json.optString("note", "JSON"))
    }

    /** Names an agent is likely to write, plus the labels the form shows. */
    private fun flagValue(name: String): Int? {
        name.trim().toIntOrNull()?.let { return it }
        val key = name.trim().lowercase().replace('-', '_').replace(' ', '_')
        return IntentFlags.firstOrNull { it.label.lowercase().replace(' ', '_') == key }?.value
            ?: when (key) {
                "new_task" -> Intent.FLAG_ACTIVITY_NEW_TASK
                "multiple_task" -> Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                "clear_top" -> Intent.FLAG_ACTIVITY_CLEAR_TOP
                "single_top" -> Intent.FLAG_ACTIVITY_SINGLE_TOP
                "clear_task" -> Intent.FLAG_ACTIVITY_CLEAR_TASK
                "grant_read_uri_permission" -> Intent.FLAG_GRANT_READ_URI_PERMISSION
                "grant_write_uri_permission" -> Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                else -> null
            }
    }

    /** Shell words, with single or double quotes kept together. */
    private fun words(line: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        line.forEach { c ->
            when {
                quote != null -> if (c == quote) quote = null else current.append(c)
                c == '\'' || c == '"' -> quote = c
                c.isWhitespace() -> if (current.isNotEmpty()) {
                    out.add(current.toString())
                    current.clear()
                }
                else -> current.append(c)
            }
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out
    }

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
}

/** The box, the buttons, and one row per intent with its command and the shell's answer. */
@Composable
fun IntentBatchScreen(session: LabSession, bottomInset: Dp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<IntentBatch.Outcome>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (text.isBlank()) IntentBatch.readFile(context)?.let { text = it }
    }

    val parsed = remember(text) { IntentBatch.parse(text) }

    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 8.dp,
            bottom = bottomInset + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "box") {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 280.dp),
                        label = { Text("Intents to run") },
                        placeholder = {
                            Text(
                                "One per line:\n" +
                                    "broadcast #Intent;action=com.example.PING;S.note=hi;end\n" +
                                    "am start -a android.intent.action.VIEW -d https://example.com\n" +
                                    "com.example/.MainActivity\n" +
                                    "or a JSON array: [{\"action\":\"…\",\"op\":\"broadcast\",\"extras\":{\"note\":\"hi\"}}]",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy && parsed.isNotEmpty(),
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    results = parsed.map { spec ->
                                        IntentBatch.run(context, session.su, spec)
                                    }
                                    busy = false
                                }
                            },
                        ) { Text(if (busy) "Running…" else "Run all (${parsed.size})") }
                        OutlinedButton(
                            onClick = {
                                val file = IntentBatch.readFile(context)
                                if (file == null) {
                                    error = "No ${IntentBatch.file(context).absolutePath} yet."
                                } else {
                                    text = file
                                    results = emptyList()
                                    error = null
                                }
                            },
                        ) { Text("Load file") }
                        OutlinedButton(
                            onClick = {
                                if (IntentBatch.writeFile(context, text)) {
                                    Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
                                } else {
                                    error = "Couldn't write ${IntentBatch.file(context).absolutePath}"
                                }
                            },
                        ) { Text("Save file") }
                    }
                }
            }
        }

        error?.let { message -> item(key = "error") { LabError(message) } }

        item(key = "hint") {
            LabNote(
                "${parsed.size} intent(s) read · file ${IntentBatch.file(context).absolutePath}\n" +
                    "An agent can write that file and run it without this screen:\n" +
                    "content call --uri content://com.daryan.tessera.labs --method intents\n" +
                    "The answer lands in ${IntentBatch.outputFile(context).absolutePath}.",
            )
        }

        itemsIndexed(results, key = { index, _ -> "result:$index" }) { _, outcome ->
            LabCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (outcome.spec.broadcast) "broadcast" else "activity",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("am", outcome.command))
                                Toast.makeText(context, "Command copied", Toast.LENGTH_SHORT).show()
                            },
                        ) { Text("Copy") }
                    }
                    LabOutput(outcome.command)
                    if (outcome.output.isNotBlank()) LabOutput(outcome.output.take(1600))
                    Text(
                        when (outcome.code) {
                            null -> "No shell: grant Shizuku or root."
                            0 -> "Exit 0"
                            else -> "Exit ${outcome.code}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (outcome.code == 0) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
            }
        }
    }
}
