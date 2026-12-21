// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.ui.AssistantScreen
import com.daryan.tessera.ui.AssistantSettingsScreen
import com.daryan.tessera.ui.theme.LauncherTheme
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The human side of the assistant: a conversation with whichever agent the shared store routes
 * the trigger to, plus the same agents/settings/trigger/audit screen the harness edits through
 * MCP. Opened from Android's assistant button/gesture (ACTION_ASSIST), the launcher menu, or the
 * Settings row; one task of its own so closing it returns to whatever was underneath.
 */
class AssistantActivity : ComponentActivity() {
    private val trigger = MutableStateFlow(TRIGGER_ASSIST_BUTTON)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        trigger.value = intent?.getStringExtra(EXTRA_TRIGGER) ?: TRIGGER_ASSIST_BUTTON
        val runtime = (application as LauncherApplication).container.agent.assistant
        setContent {
            LauncherTheme(systemBars = true) {
                var showSettings by rememberSaveable { mutableStateOf(false) }
                val chosenTrigger by trigger.collectAsStateWithLifecycle()
                BackHandler(enabled = showSettings) { showSettings = false }
                if (showSettings) {
                    AssistantSettingsScreen(
                        runtime = runtime,
                        onClose = { showSettings = false },
                    )
                } else {
                    AssistantScreen(
                        runtime = runtime,
                        trigger = chosenTrigger,
                        onClose = { finish() },
                        onOpenSettings = { showSettings = true },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        trigger.value = intent.getStringExtra(EXTRA_TRIGGER) ?: TRIGGER_ASSIST_BUTTON
    }

    companion object {
        const val EXTRA_TRIGGER = "com.daryan.tessera.assistant.TRIGGER"
        const val TRIGGER_ASSIST_BUTTON = "assist_button"
        const val TRIGGER_ASSIST_GESTURE = "assist_gesture"
        const val TRIGGER_SHORTCUT = "shortcut"
        const val TRIGGER_WIDGET = "widget"
        const val TRIGGER_HEADSET = "headset"

        /** Starts the assistant in its own task, so back returns to the app underneath. */
        fun intent(context: Context, trigger: String = TRIGGER_SHORTCUT): Intent =
            Intent(context, AssistantActivity::class.java)
                .putExtra(EXTRA_TRIGGER, trigger)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
