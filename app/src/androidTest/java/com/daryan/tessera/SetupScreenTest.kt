// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.InstallState
import com.daryan.tessera.ui.SetupActions
import com.daryan.tessera.ui.SetupScreen
import com.daryan.tessera.ui.SetupState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.daryan.tessera.core.BackendMode

/**
 * Setup is the screen a stuck user lands on, so it is rendered here with a real state instead of
 * being trusted to compile. Runs on a device (nightly CI); the JVM suite cannot lay out Compose.
 */
@RunWith(AndroidJUnit4::class)
class SetupScreenTest {
    @get:Rule val compose = createComposeRule()

    private val actions = object {
        var mcp: Boolean? = null
        var refreshes = 0
        fun toActions() = SetupActions(
            onMode = {},
            onRefresh = { refreshes++ },
            onInstall = {},
            onCancelInstall = {},
            onLiftPhantomLimit = {},
            onRemoveLinux = {},
            onDiagnostics = {},
            onCopyDiagnostics = {},
            onShowIntro = {},
            onMcp = { mcp = it },
        )
    }

    private fun state(mcp: Boolean) = SetupState(
        status = HostStatus(
            prootBinary = true,
            prootRootfs = false,
            chrootRootfs = null,
            su = null,
            phantomProcessLimit = true,
        ),
        mode = BackendMode.PROOT,
        install = InstallState.Idle,
        removingLinux = false,
        linuxTools = LauncherViewModel.LinuxToolState(),
        diagnosticsEnabled = true,
        readiness = null,
        diagnosticsStatus = LauncherViewModel.DiagnosticsStatus(),
        mcp = mcp,
        backup = null,
        privilege = null,
        phoneStorageApps = 0,
        storagePermission = false,
    )

    // Instrumentation can't use backticked names: DEX forbids spaces before version 040.
    @Test fun setupShowsItsSectionsWithARealState() {
        compose.setContent {
            SetupScreen(state = state(mcp = false), actions = actions.toActions(), padding = PaddingValues())
        }
        compose.onNodeWithText("Android permissions").assertIsDisplayed()
        compose.onNodeWithText("MCP").assertIsDisplayed()
    }

    @Test fun theMcpSwitchReportsTheNewValue() {
        compose.setContent {
            SetupScreen(state = state(mcp = true), actions = actions.toActions(), padding = PaddingValues())
        }
        // The switch is the only toggle before the permission rows are expanded.
        compose.onAllNodes(isToggleable())[0].performClick()
        assertEquals(false, actions.mcp)
    }
}
