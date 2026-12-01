// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.daryan.tessera.ApprovalActivity
import com.daryan.tessera.LauncherApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The destructive calls waiting on the user, shared by every screen.
 *
 * Lives with the app rather than an activity: a prompt must show whichever window is in front,
 * and answering it must leave the user where they were. When Tessera itself is in front the
 * prompt is drawn inside that window; when it is not, a full-screen [ApprovalActivity] opens
 * (and a notification is posted in case Android refuses the background start).
 */
class AgentApprovals(
    private val context: Context,
    private val permissions: AgentPermissions,
) {
    private val lock = Any()
    private val queue = mutableListOf<ApprovalRequest>()
    private val _current = MutableStateFlow<ApprovalRequest?>(null)
    /** Whether [ApprovalActivity] is already showing this queue, so it isn't opened twice. */
    private var promptOpen = false

    /** The prompt the user is answering now, or null. */
    val current: StateFlow<ApprovalRequest?> = _current

    /** Queues [request] and shows it, ahead of anything already waiting. */
    fun ask(request: ApprovalRequest) {
        synchronized(lock) { queue += request }
        advance()
    }

    /** The bridge's call is over (answered, denied or timed out): drop it and show the next. */
    fun done(request: ApprovalRequest) {
        synchronized(lock) { queue.remove(request) }
        advance()
    }

    /** The last Tessera screen went away: a prompt still waiting now needs its own window. */
    fun onBackgrounded() {
        if (_current.value != null) advance()
    }

    /** Applies [decision] to the policy and releases the call waiting on it. */
    fun answer(decision: ApprovalDecision) {
        val request = _current.value ?: return
        when (decision) {
            ApprovalDecision.SESSION -> permissions.grantSession(request.tool)
            ApprovalDecision.ALWAYS -> permissions.setAccess(request.tool, ToolAccess.ALLOW)
            ApprovalDecision.ONCE, ApprovalDecision.DENY -> Unit
        }
        request.answer.complete(decision)
    }

    private fun advance() {
        val next = synchronized(lock) { queue.firstOrNull() }
        _current.value = next
        when {
            next == null -> {
                cancelNotification()
                promptOpen = false
            }
            // With a Tessera screen in front, that screen draws the prompt itself; otherwise
            // open the full-screen one (a notification is the fallback if Android blocks it).
            !LauncherApplication.visible && !promptOpen -> {
                promptOpen = true
                notify(next)
                ApprovalActivity.open(context)
            }
        }
    }

    private fun notify(request: ApprovalRequest) {
        val app = context.applicationContext
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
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
            android.app.Notification.Builder(app, CHANNEL)
        } else {
            android.app.Notification.Builder(app)
        }
        manager.notify(
            NOTIFICATION_ID,
            builder
                .setSmallIcon(app.applicationInfo.icon)
                .setContentTitle("Approve ${request.title}?")
                .setContentText("An agent wants to change this phone. Tap to review")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(android.app.Notification.PRIORITY_HIGH)
                .build(),
        )
    }

    private fun cancelNotification() {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private companion object {
        const val CHANNEL = "agent"
        const val NOTIFICATION_ID = 4300
    }
}
