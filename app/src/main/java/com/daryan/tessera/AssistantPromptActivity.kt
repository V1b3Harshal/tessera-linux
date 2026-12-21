// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.ui.AssistantPromptDialog
import com.daryan.tessera.ui.theme.LauncherTheme

/**
 * An agent's question or confirmation, over whatever app the user was in. Its own translucent
 * task so answering it returns to that app; the prompt queue lives in the bridge, so the call
 * survives rotation and a second question shows without leaving.
 */
class AssistantPromptActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val prompts = (application as LauncherApplication).container.agent.assistantPrompts
        setContent {
            LauncherTheme(systemBars = true) {
                val request by prompts.current.collectAsStateWithLifecycle()
                LaunchedEffect(request) { if (request == null) finish() }
                request?.let { pending ->
                    AssistantPromptDialog(
                        request = pending,
                        onAnswer = { answer -> prompts.answer(pending, answer) },
                    )
                }
            }
        }
    }
}
