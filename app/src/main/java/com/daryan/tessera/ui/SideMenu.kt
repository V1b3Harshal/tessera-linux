// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.daryan.tessera.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.daryan.tessera.BackendMode
import com.daryan.tessera.container.Privilege

/** What the side menu's header and rows show. */
data class MenuStatus(
    val mode: BackendMode,
    /** Why Linux can't run apps yet, or null when it can. */
    val blocker: String?,
    val running: Int,
    /** Whether the active engine's Linux system is installed. */
    val linuxInstalled: Boolean,
    /** Whether MCP is on, so agents can call Tessera's tools. */
    val mcp: Boolean = false,
    /** su and Shizuku. */
    val privilege: Privilege.Status? = null,
    /** A newer Tessera's version, when one is out. */
    val update: String? = null,
)

/** Everything the side menu can do; each closes the menu first. */
class MenuActions(
    val terminal: () -> Unit,
    val rootShell: () -> Unit,
    val browser: () -> Unit,
    /** Turns MCP on or off; turning it on also allows every tool. */
    val mcp: (Boolean) -> Unit,
    /** Installs, starts or allows Shizuku, whichever is next. */
    val shizuku: () -> Unit,
    /** Asks the root manager for su. */
    val requestRoot: () -> Unit,
    /** Opens the updater menu in a terminal; also used to install Linux when it's missing. */
    val updateLinux: () -> Unit,
    val setup: () -> Unit,
    val settings: () -> Unit,
    /** Opens the newer version's page; only shown with [MenuStatus.update]. */
    val update: () -> Unit,
)

/**
 * The hamburger menu: Linux's state, a shell, the browser, and the switches that matter day to
 * day. Everything set once lives in Settings.
 */
@Composable
fun SideMenu(status: MenuStatus, actions: MenuActions) {
    ModalDrawerSheet {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Header(status)

            status.update?.let { version ->
                Item("Tessera $version is out", "See what's new and get it", LauncherIcons.History, onClick = actions.update)
            }
            Item(
                if (status.linuxInstalled) "Update Linux" else "Install Linux",
                if (!status.linuxInstalled) "Set up Debian, then install packages from the terminal"
                else "Check, update, repair and clean, in one terminal menu",
                LauncherIcons.History,
                enabled = status.blocker == null || !status.linuxInstalled,
                onClick = if (status.linuxInstalled) actions.updateLinux else actions.setup,
            )

            Divider()
            Heading("Open")
            Item("Terminal", "A Linux command line", LauncherIcons.Terminal, enabled = status.blocker == null, onClick = actions.terminal)
            Item("Root shell", "For apt and changes to the system", LauncherIcons.Shield, enabled = status.blocker == null, onClick = actions.rootShell)
            Item("Browser", "Web pages, local UIs and screens", LauncherIcons.Globe, onClick = actions.browser)

            Divider()
            Heading("Access")
            SwitchRow(
                "MCP",
                if (status.mcp) "Agents can use every Tessera tool" else "Off: agents can't reach Tessera",
                status.mcp,
                actions.mcp,
            )
            SwitchRow(
                "Shizuku",
                status.privilege?.shizuku?.label ?: "not checked",
                status.privilege?.shizuku == Privilege.ShizukuState.Shell || status.privilege?.shizuku == Privilege.ShizukuState.Root,
                { actions.shizuku() },
            )
            SwitchRow(
                "Root",
                status.privilege?.su ?: "Tap to ask your root manager",
                status.privilege?.su != null,
                { on -> if (on) actions.requestRoot() },
            )
            Item("Settings", "Look, display, terminal and Linux", Icons.Rounded.Settings, onClick = actions.settings)
        }
    }
}

/** The app's name over how Linux is doing right now. */
@Composable
private fun Header(status: MenuStatus) {
    val colors = MaterialTheme.colorScheme
    val ready = status.blocker == null
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = if (ready) colors.primaryContainer else colors.errorContainer,
        contentColor = if (ready) colors.onPrimaryContainer else colors.onErrorContainer,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
    ) {
        Column(Modifier.padding(20.dp)) {
            Text("Tessera", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text(status.blocker ?: "Linux is ready", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(status.mode.label, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.size(16.dp))
                Text(if (status.running == 0) "Nothing running" else "${status.running} running", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(horizontal = 28.dp, vertical = 8.dp))

@Composable
private fun SwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    NavigationDrawerItem(
        label = {
            Column {
                Text(title, color = MaterialTheme.colorScheme.onSurface)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        icon = {
            Switch(checked = checked, onCheckedChange = onChecked, enabled = enabled)
        },
        selected = false,
        onClick = { if (enabled) onChecked(!checked) },
        modifier = Modifier.padding(horizontal = 12.dp),
    )
}

@Composable
private fun Item(
    title: String,
    detail: String,
    icon: ImageVector,
    enabled: Boolean = true,
    badge: Int? = null,
    onClick: () -> Unit,
) {
    NavigationDrawerItem(
        label = {
            Column {
                Text(title, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        icon = { Icon(icon, null, Modifier.size(24.dp)) },
        badge = badge?.let { { androidx.compose.material3.Badge { Text("$it") } } },
        selected = false,
        onClick = { if (enabled) onClick() },
        modifier = Modifier.padding(horizontal = 12.dp),
    )
}
