// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.content.Context
import com.daryan.tessera.container.ContainerHost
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
    private val host: ContainerHost,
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
                host.closeApprovals(context)
                promptOpen = false
            }
            // With a Tessera screen in front, that screen draws the prompt itself; otherwise
            // open the full-screen one (a notification is the fallback if Android blocks it).
            !host.visible && !promptOpen -> {
                promptOpen = true
                host.openApprovals(context, next.title)
            }
        }
    }

}
