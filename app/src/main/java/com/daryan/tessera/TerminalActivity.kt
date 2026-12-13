// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.daryan.tessera.container.AppIcons
import com.daryan.tessera.container.RunningSession
import com.daryan.tessera.ui.TerminalScreen
import com.daryan.tessera.ui.theme.LauncherTheme
import com.daryan.tessera.core.BackendMode

/**
 * One terminal session, on top of Tessera's own task: Back closes it and lands on the launcher,
 * while the session keeps running in Sessions. Opening another session reuses this screen
 * instead of adding another card to Recents.
 */
class TerminalActivity : ComponentActivity() {
    /** The session this screen shows; [onNewIntent] switches it without recreating the activity. */
    private var sessionId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        sessionId = intent.data?.host
        val container = (application as LauncherApplication).container

        setContent {
            LauncherTheme {
                val id = sessionId
                val sessions by container.sessions.sessions.collectAsStateWithLifecycle()
                val session = sessions.firstOrNull { it.session.id == id && it.terminal != null }
                if (session == null) {
                    // Dismissed, or the process restarted and the session is gone.
                    LaunchedEffect(Unit) {
                        if (isTaskRoot) finishAndRemoveTask() else finish()
                    }
                } else {
                    androidx.compose.foundation.layout.Box {
                        TerminalScreen(
                            session = session,
                            onBack = { goHome() },
                            onStop = {
                                container.sessions.stop(session.session.id)
                                goHome()
                            },
                            setScreenListener = container.sessions::setScreenListener,
                        )
                        // A destructive agent call waits here rather than in the launcher, so
                        // answering it leaves the user in this terminal.
                        com.daryan.tessera.ui.AgentApprovalHost(container.agent.approvals)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        sessionId = intent.data?.host
    }

    /** Leaves the terminal without stopping it. Tessera's home is the task below, when there is one. */
    private fun goHome() {
        if (isTaskRoot) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            finishAndRemoveTask()
        } else {
            finish()
        }
    }

    companion object {
        /**
         * Shows [sessionId] in the one terminal screen. Called from Tessera's activity, so the
         * terminal joins the launcher's task: Back returns to the app, not to Android's home.
         */
        fun open(context: Context, sessionId: String) {
            val intent = Intent(context, TerminalActivity::class.java)
                .setData(Uri.parse("linux-session://$sessionId"))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}

/** Names a session's window "<App> (Linux)" in Recents, with the app's own icon. */
fun brandForRecents(activity: Activity, session: RunningSession, container: LauncherContainer, title: String? = null) {
    // Only PRoot rootfs is readable by the app; chroot sessions get a generated tile.
    val rootfs = if (session.backend == BackendMode.PROOT.label) container.paths.prootRootfs else null
    @Suppress("DEPRECATION")
    activity.setTaskDescription(
        ActivityManager.TaskDescription("${title ?: session.app.name} (Linux)", AppIcons.forApp(session.app, rootfs)),
    )
}
