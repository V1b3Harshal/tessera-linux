// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Android's door for posted notifications. Every notification goes to the live [AgentBridge]'s
 * automation engine, which records it and runs matching rules through the validated macro
 * runner. The service is exported with `BIND_NOTIFICATION_LISTENER_SERVICE`, so only the system
 * can bind it; the user's Notification access grant is the real permission, and nothing happens
 * while the agent bridge is switched off.
 */
class NotificationRulesService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        AgentBridge.installed?.automation?.setListenerConnected(true)
    }

    override fun onListenerDisconnected() {
        connected = false
        AgentBridge.installed?.automation?.setListenerConnected(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val bridge = AgentBridge.installed ?: return
        if (!AgentBridge.enabled(this)) return
        bridge.automation.onPosted(sbn)
    }

    override fun onDestroy() {
        connected = false
        AgentBridge.installed?.automation?.setListenerConnected(false)
        super.onDestroy()
    }

    companion object {
        /** Live connection state, for a bridge that starts after Android bound the service. */
        @Volatile
        internal var connected = false
    }
}
