// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class)

package com.daryan.tessera.ui.labs

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.ui.LauncherIcons
import kotlinx.coroutines.launch

/**
 * A labs row's icon. Kept in the launcher, next to the list that draws it: the tool list the
 * agent reads ([LabFeature]) only needs the title and the summary.
 */
private val LabFeature.icon: ImageVector
    get() = when (this) {
        LabFeature.APP_OPS -> LauncherIcons.Admin
        LabFeature.AUTOSTART -> LauncherIcons.Restart
        LabFeature.HIDING -> LauncherIcons.Dark
        LabFeature.LOG -> LauncherIcons.Bug
        LabFeature.DEVICE_INFO -> LauncherIcons.Phone
        LabFeature.SHELL -> LauncherIcons.Terminal
        LabFeature.ACCESSIBILITY -> LauncherIcons.Access
        LabFeature.ACTIVITIES -> LauncherIcons.Apps
        LabFeature.POWER -> LauncherIcons.Power
        LabFeature.WIFI_PASSWORDS -> LauncherIcons.Wifi
        LabFeature.INSTALL -> LauncherIcons.Install
        LabFeature.DEBLOAT -> LauncherIcons.Tune
        LabFeature.PERMISSIONS -> LauncherIcons.Shield
    }

/** What the Labs screens can use: su when there is one, and whether either backend works. */
data class LabSession(val su: String?, val available: Boolean, val root: Boolean = false) {
    val shell: String get() = if (su != null) "su" else "Shizuku"
}

/**
 * The Labs tab: the phone's own switches, the ones Android keeps behind the shell.
 *
 * The list is the same idea as Shizuku-Next's Labs, and every row is a working screen. The tab
 * is always in the dock, even before there is a backend: a person who has never heard of Shizuku
 * should find out here why the rows need it, not wonder where the tab went.
 */
@Composable
fun LabsScreen(
    padding: PaddingValues,
    privilege: Privilege.Status?,
    onGrantShizuku: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    val session = LabSession(
        su = privilege?.su,
        available = privilege?.available == true,
        root = privilege?.su != null || privilege?.shizuku == Privilege.ShizukuState.Root,
    )
    val context = LocalContext.current
    // Opening Labs is also a chance to bring back a watch that a reboot or a kill took away.
    LaunchedEffect(session.su) {
        LabWatch.refresh(context)
        AccessibilityKeepAlive.refresh(context)
    }
    var detail by rememberSaveable { mutableStateOf<LabFeature?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    BackHandler(enabled = detail != null) { detail = null }

    val open: LabFeature? = detail
    if (open == null) {
        LabsHome(
            padding = padding,
            session = session,
            privilege = privilege,
            refresh = refresh,
            onOpen = { detail = it },
            onGrantShizuku = onGrantShizuku,
            onOpenSetup = onOpenSetup,
        )
        return
    }

    val back: () -> Unit = { detail = null; refresh++ }
    when (open) {
        LabFeature.APP_OPS -> AppOpsScreen(padding, session, onBack = back)
        LabFeature.AUTOSTART -> AutostartScreen(padding, session, onBack = back)
        LabFeature.HIDING -> HidingScreen(padding, session, onBack = back)
        LabFeature.LOG -> LogScreen(padding, session, onBack = back)
        LabFeature.DEVICE_INFO -> DeviceInfoScreen(padding, session, onBack = back)
        LabFeature.SHELL -> ShellScreen(padding, session, onBack = back)
        LabFeature.ACCESSIBILITY -> AccessibilityScreen(padding, session, onBack = back)
        LabFeature.ACTIVITIES -> ActivitiesScreen(padding, session, onBack = back)
        LabFeature.POWER -> PowerScreen(padding, session, onBack = back)
        LabFeature.WIFI_PASSWORDS -> WifiScreen(padding, session, onBack = back)
        LabFeature.INSTALL -> InstallScreen(padding, session, onBack = back)
        LabFeature.DEBLOAT -> DebloatScreen(padding, session, onBack = back)
        LabFeature.PERMISSIONS -> PermissionsScreen(padding, session, onBack = back)
    }
}

@Composable
private fun LabsHome(
    padding: PaddingValues,
    session: LabSession,
    privilege: Privilege.Status?,
    refresh: Int,
    onOpen: (LabFeature) -> Unit,
    onGrantShizuku: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    val context = LocalContext.current
    val active by produceState(emptySet<LabFeature>(), session, refresh) {
        value = if (session.available) Lab.active(context, session.su) else emptySet()
    }
    // Sorted by name, like the rest of the app's lists: a row is found by looking it up, not by
    // remembering when it was added.
    val rows = remember { LabFeature.entries.sortedBy { it.title.lowercase() } }

    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = padding.calculateTopPadding() + 8.dp,
            bottom = padding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        if (!session.available) {
            item(key = "needs-backend") {
                NeedsBackend(privilege, onGrantShizuku, onOpenSetup)
            }
        }
        items(rows, key = { it.name }) { feature ->
            LabCard {
                LabRow(
                    icon = feature.icon,
                    title = feature.title,
                    detail = feature.summary,
                    onClick = { onOpen(feature) },
                    active = feature in active,
                    enabled = session.available,
                )
            }
        }
        item(key = "note") {
            Text(
                "These are the phone's own switches, run as ${if (session.su != null) "root" else "Shizuku's shell"}. " +
                    "Only change what you understand.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun NeedsBackend(privilege: Privilege.Status?, onGrantShizuku: () -> Unit, onOpenSetup: () -> Unit) {
    val state = privilege?.shizuku ?: Privilege.ShizukuState.Absent
    val body = when (state) {
        Privilege.ShizukuState.NeedsPermission -> "Shizuku is running. Grant Tessera permission and every row here starts working."
        Privilege.ShizukuState.Stopped -> "Shizuku is installed but not running. Start it, or let it start at boot, then come back."
        Privilege.ShizukuState.Absent -> "No root, and Shizuku isn't installed. Install Shizuku and start it over adb (or as root) to use Labs."
        else -> "Grant Shizuku permission to use Labs."
    }
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Shizuku or root needed", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state == Privilege.ShizukuState.NeedsPermission) {
                    Button(onClick = onGrantShizuku) { Text("Grant permission") }
                }
                TextButton(onClick = onOpenSetup) { Text("Open Setup") }
            }
        }
    }
}

// ---- the pieces every Labs screen is built from -----------------------------------

/** A detail page: its own back arrow and title, under the launcher's bar. */
@Composable
fun LabPage(
    padding: PaddingValues,
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 2.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) { content() }
    }
}

@Composable
fun LabCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 2.dp), content = content)
    }
}

/** A row with an icon, a title and a line of explanation; the workhorse of every screen. */
@Composable
fun LabRow(
    icon: ImageVector,
    title: String,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
    active: Boolean = false,
    enabled: Boolean = true,
    action: (@Composable () -> Unit)? = null,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = detail?.let { { Text(it) } },
        leadingContent = {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (active) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF34C759)),
                    )
                }
            }
        },
        trailingContent = action,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .padding(horizontal = 6.dp),
    )
}

/** A label and its value, for the read-only facts a detail page shows. */
@Composable
fun LabFact(title: String, value: String) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = {
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.padding(horizontal = 6.dp),
    )
}

@Composable
fun LabSwitchRow(
    title: String,
    detail: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
fun LabSection(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 2.dp),
    )
}

@Composable
fun LabNote(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
    )
}

/** A monospace block: command output, props, logs. */
@Composable
fun LabOutput(text: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
fun LabLoading(text: String = "Reading the phone…") {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth().padding(16.dp),
    ) {
        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun LabError(text: String) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
    }
}

/** Runs [block] once when the screen opens and remembers what it returned. */
@Composable
fun <T> LabLoaded(key: Any?, block: suspend () -> T): Pair<T?, () -> Unit> {
    var nonce by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val value by produceState<T?>(null, key, nonce) { value = block() }
    return value to { nonce++ }
}

/** A tick for a row that is on, where a switch would be too heavy. */
@Composable
fun LabCheck(on: Boolean) {
    if (on) Icon(Icons.Rounded.Check, contentDescription = "On", tint = MaterialTheme.colorScheme.primary)
}

@Composable
fun LabDivider() = HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
