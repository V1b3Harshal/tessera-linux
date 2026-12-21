// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.daryan.tessera.files.SharedIn
import com.daryan.tessera.ui.LauncherApp
import com.daryan.tessera.ui.theme.LauncherTheme

class MainActivity : ComponentActivity() {
    /** Storage access the agent-facing `files.*` tools need; asked on first run, never assumed. */
    private val storageAccess = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Not again when the activity is recreated with the intent that already started the app.
        if (savedInstanceState == null) {
            if (openAssistant(intent)) {
                finish()
                return
            }
            handleLaunch(intent)
            requestStorageAccess()
        }
        setContent {
            LauncherTheme(systemBars = true) {
                LauncherApp()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // A terminal used to rename the task for Recents; the launcher is Tessera's card now.
        @Suppress("DEPRECATION")
        setTaskDescription(android.app.ActivityManager.TaskDescription(getString(R.string.app_name)))
        resumed = true
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (openAssistant(intent)) {
            finish()
            return
        }
        handleLaunch(intent)
    }

    /**
     * Android's assistant button or gesture arrives here because MainActivity holds the
     * ACTION_ASSIST filter. Hand it to [AssistantActivity] in its own task and step out of the
     * way, so closing the assistant returns to whatever app was underneath.
     */
    private fun openAssistant(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_ASSIST) return false
        startActivity(AssistantActivity.intent(this, AssistantActivity.TRIGGER_ASSIST_BUTTON))
        return true
    }

    /**
     * Asks for shared-storage access the first time the launcher opens. Tessera targets SDK 28,
     * so READ_EXTERNAL_STORAGE alone covers /sdcard; without it the agent `files.*` tools can
     * only fail, and `tessera.state` now says so instead of reporting everything healthy.
     */
    private fun requestStorageAccess() {
        val permissions = com.daryan.tessera.files.StorageAccess.writePermissions()
        if (permissions.any { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            runCatching { storageAccess.launch(permissions) }
        }
    }

    private fun handleLaunch(intent: Intent?) {
        val container = (application as LauncherApplication).container
        // Widgets and home-screen shortcuts are our own PendingIntents. Another app's plain
        // intent must not start (possibly saved-root) apps or bring session windows forward.
        // getLaunchedFromPackage/Uid are API 34; below that the fields are missing, so the action
        // is trusted only from Tessera's own PendingIntents, which is how it is started anyway.
        val fromUs = android.os.Build.VERSION.SDK_INT >= 34 &&
            (launchedFromPackage == packageName || launchedFromUid == android.os.Process.myUid())
        val internal = intent != null && fromUs
        if (intent?.action == ACTION_LAUNCH_APP) {
            if (!internal) return
            container.launchRequests.value = intent.getStringExtra(EXTRA_APP_ID) ?: return
            return
        }
        if (intent?.action == ACTION_SHOW_SESSION) {
            if (!internal) return
            // Tapped on a widget; one that has since closed just leaves Tessera open.
            val session = intent.getStringExtra(EXTRA_SESSION_ID)?.let(container.sessions::byId)?.takeIf { it.running } ?: return
            if (session.terminal != null) TerminalActivity.open(this, session.session.id) else container.sessions.showWindow(session.session.id)
            return
        }
        // Only through "Open in Linux": a plain start of Tessera is never about a file.
        if (intent?.component?.className != OPEN_IN_LINUX) return
        container.sharedRequests.value = SharedIn.of(intent.action, intent.dataString, streams(intent), intent.getStringExtra(Intent.EXTRA_TEXT), packageName)
    }

    @Suppress("DEPRECATION")
    private fun streams(intent: Intent): List<String> = runCatching {
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.map { it.toString() }
    }.getOrNull() ?: runCatching {
        listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.toString())
    }.getOrDefault(emptyList())

    companion object {
        /** Whether the launcher is on screen, so an agent approval knows whether to notify. */
        @Volatile
        var resumed: Boolean = false

        /** The manifest's alias that puts Tessera in Android's "Open with" and "Share" menus. */
        const val OPEN_IN_LINUX = "com.daryan.tessera.OpenInLinux"

        /** Starts the app named by [EXTRA_APP_ID]; what home screen icons ([HomeShortcuts]) send. */
        const val ACTION_LAUNCH_APP = "com.daryan.tessera.LAUNCH_APP"
        const val EXTRA_APP_ID = "app_id"

        /** Brings the running session named by [EXTRA_SESSION_ID] to the front. */
        const val ACTION_SHOW_SESSION = "com.daryan.tessera.SHOW_SESSION"
        const val EXTRA_SESSION_ID = "session_id"
    }
}
