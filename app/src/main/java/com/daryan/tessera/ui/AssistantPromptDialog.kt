// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.daryan.tessera.agent.AssistantPromptAnswer
import com.daryan.tessera.agent.AssistantPromptKind
import com.daryan.tessera.agent.AssistantPromptRequest
import kotlinx.coroutines.delay

/**
 * One agent question or confirmation: a card over a dimmed screen, with option buttons, a text
 * field when allowed, or Approve/Deny for confirmations. Back and Cancel dismiss it without
 * answering so the waiting tool can move on.
 */
@Composable
fun AssistantPromptDialog(request: AssistantPromptRequest, onAnswer: (AssistantPromptAnswer) -> Unit) {
    var typed by remember(request.id) { mutableStateOf("") }
    val focus = remember(request.id) { FocusRequester() }
    BackHandler { onAnswer(AssistantPromptAnswer(dismissed = true)) }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).safeDrawingPadding(),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth(0.92f),
        ) {
            Column(
                Modifier.padding(24.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    if (request.kind == AssistantPromptKind.CONFIRM) {
                        "An agent wants you to confirm"
                    } else {
                        "An agent asks"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(request.title, style = MaterialTheme.typography.headlineSmall)
                if (request.message.isNotBlank()) {
                    Text(request.message, style = MaterialTheme.typography.bodyMedium)
                }
                if (request.kind == AssistantPromptKind.CONFIRM) {
                    Button(
                        onClick = { onAnswer(AssistantPromptAnswer(choice = "approved")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Approve") }
                    OutlinedButton(
                        onClick = { onAnswer(AssistantPromptAnswer(choice = "denied")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Deny") }
                } else {
                    request.options.forEach { option ->
                        Button(
                            onClick = { onAnswer(AssistantPromptAnswer(choice = option)) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(option) }
                    }
                    if (request.allowText) {
                        OutlinedTextField(
                            value = typed,
                            onValueChange = { if (it.length <= 1000) typed = it },
                            label = {
                                Text(if (request.options.isEmpty()) "Your answer" else "Or type an answer")
                            },
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                            maxLines = 4,
                        )
                        Button(
                            onClick = { onAnswer(AssistantPromptAnswer(text = typed.trim())) },
                            enabled = typed.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Send answer") }
                    }
                    TextButton(
                        onClick = { onAnswer(AssistantPromptAnswer(dismissed = true)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Cancel") }
                }
            }
        }
    }
    LaunchedEffect(request.id) {
        if (request.kind == AssistantPromptKind.ASK && request.allowText && request.options.isEmpty()) {
            delay(150)
            runCatching { focus.requestFocus() }
        }
    }
}
