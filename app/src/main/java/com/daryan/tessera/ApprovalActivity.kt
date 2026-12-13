// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
        /** The channel the fallback notification uses, and its one id. */
        private const val CHANNEL = "agent"
        private const val NOTIFICATION_ID = 4300

        /**
         * A call is waiting on the user: open the prompt, and post a notification too, since
         * Android may refuse the background start.
         */
        fun ask(context: Context, title: String) {
            val app = context.applicationContext
            val manager = app.getSystemService(NotificationManager::class.java)
            if (manager != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    manager.createNotificationChannel(
                        NotificationChannel(CHANNEL, "Agent", NotificationManager.IMPORTANCE_HIGH),
                    )
                }
                val open = PendingIntent.getActivity(
                    app, 0,
                    Intent(app, ApprovalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                @Suppress("DEPRECATION")
                val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(app, CHANNEL)
                } else {
                    Notification.Builder(app)
                }
                manager.notify(
                    NOTIFICATION_ID,
                    builder
                        .setSmallIcon(app.applicationInfo.icon)
                        .setContentTitle("Approve $title?")
                        .setContentText("An agent wants to change this phone. Tap to review")
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .setPriority(Notification.PRIORITY_HIGH)
                        .build(),
                )
            }
            open(context)
        }

        /** The prompt was answered: the notification has nothing left to show. */
        fun dismiss(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }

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
