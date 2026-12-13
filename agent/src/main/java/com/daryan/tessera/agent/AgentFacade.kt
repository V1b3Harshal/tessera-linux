// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The agent side of the launcher: the pending approval, the tool policy and the revision the
 * settings screen watches.
 *
 * These lived as nine members of [com.daryan.tessera.LauncherViewModel], which meant every
 * policy change also had to know how the view model counts revisions. The facade owns that
 * counter, so the view model only says what happened and the UI reads one number.
 */
class AgentFacade(private val bridge: AgentBridge) {
    /** A destructive call waiting for the user's answer, or null. */
    val approval: StateFlow<ApprovalRequest?> get() = bridge.approvals.current

    private val _revision = MutableStateFlow(0)

    /** Bumped whenever the policy changes, so anything showing it re-reads. */
    val revision: StateFlow<Int> = _revision

    val permissions get() = bridge.permissions

    /** Every tool the bridge exposes. */
    fun tools(): List<AgentTool> = bridge.registry.all()

    fun answer(decision: ApprovalDecision) {
        bridge.approvals.answer(decision)
        _revision.value++
    }

    fun setToolAccess(tool: String, access: ToolAccess) {
        permissions.setAccess(tool, access)
        // An explicit choice replaces the session grant it would otherwise hide behind.
        permissions.clearSessionGrant(tool)
        bump()
    }

    /** One answer for every destructive tool. */
    fun setAllAccess(access: ToolAccess) {
        permissions.setAll(tools().map { it.name }, access)
        permissions.clearSession()
        bump()
    }

    /** Settings' switch: on means every destructive tool runs without asking. */
    fun setAllowAll(on: Boolean) = setAllAccess(if (on) ToolAccess.ALLOW else ToolAccess.ASK)

    fun allAllowed(): Boolean {
        val all = tools()
        return all.isNotEmpty() && all.all { permissions.access(it.name) == ToolAccess.ALLOW }
    }

    fun clearSessionGrants() {
        permissions.clearSession()
        bump()
    }

    fun reset() {
        permissions.reset()
        bump()
    }

    private fun bump() {
        _revision.value++
    }
}
