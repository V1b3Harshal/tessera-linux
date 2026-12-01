// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.ui.AgentApprovalDialog
import com.daryan.tessera.ui.theme.LauncherTheme

/**
 * One agent prompt, full screen, over whatever the user was doing.
 *
 * Started only when no Tessera screen is in front (a terminal and a Linux window draw the prompt
 * themselves). Answering it closes this activity, so the user lands back in the app they left
 * instead of in Tessera's launcher.
 */
class ApprovalActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val approvals = (application as LauncherApplication).container.agent.approvals
        setContent {
            LauncherTheme(systemBars = true) {
                val request by approvals.current.collectAsStateWithLifecycle()
                LaunchedEffect(request) { if (request == null) finish() }
                request?.let { pending ->
                    AgentApprovalDialog(pending, onAnswer = approvals::answer)
                }
            }
        }
    }

    companion object {
        fun open(context: Context) {
            runCatching {
                context.startActivity(
                    Intent(context, ApprovalActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
