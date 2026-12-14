// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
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
import kotlinx.coroutines.launch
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
