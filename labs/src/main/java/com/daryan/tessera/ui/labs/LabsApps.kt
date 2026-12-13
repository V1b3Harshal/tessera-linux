// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.daryan.tessera.ui.labs

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.ui.LauncherIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import com.daryan.tessera.core.Permissions

// ---- shared: an app's icon in a list ----------------------------------------------

private val appIcons = object : android.util.LruCache<String, ImageBitmap>(160) {}

@Composable
fun LabAppIcon(packageName: String) {
    val context = LocalContext.current
    var image by remember(packageName) { mutableStateOf(appIcons.get(packageName)) }
    LaunchedEffect(packageName) {
        if (image == null) {
            image = withContext(Dispatchers.IO) {
                runCatching {
                    context.packageManager.getApplicationIcon(packageName)
                        .toBitmap(96, 96)
                        .asImageBitmap()
                }.getOrNull()?.also { appIcons.put(packageName, it) }
            }
        }
    }
    val bitmap = image
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, modifier = Modifier.size(26.dp))
    } else {
        Icon(LauncherIcons.Apps, contentDescription = null, modifier = Modifier.size(26.dp))
    }
}

/** An app row with its icon, a title and a switch. */
@Composable
private fun AppSwitchRow(
    app: LabApp,
    checked: Boolean,
    enabled: Boolean = true,
    busy: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(app.label, maxLines = 1) },
        supportingContent = { Text(app.packageName, style = MaterialTheme.typography.bodySmall, maxLines = 1) },
        leadingContent = { LabAppIcon(app.packageName) },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = onChange, enabled = enabled && !busy)
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = enabled && !busy) { onChange(!checked) },
    )
}

/** The search field every long app list starts with. */
@Composable
fun LabSearch(query: String, onChange: (String) -> Unit, hint: String) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        singleLine = true,
        placeholder = { Text(hint) },
        modifier = Modifier.fillMaxWidth(),
    )
}

// ---- hiding: the apps a signal is hidden for ---------------------------------------

@Composable
fun HidingAppsScreen(
    padding: PaddingValues,
    session: LabSession,
    signal: Lab.Signal,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<LabApp>?>(null) }
    var listed by remember { mutableStateOf(Lab.appsFor(context, signal)) }
    var enabled by remember { mutableStateOf(Lab.isSignalEnabled(context, signal)) }
    var query by remember { mutableStateOf("") }
    var chosenVpn by remember { mutableStateOf(Lab.chosenVpnClient(context)) }
    var pickingVpn by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<LabApp>?>(null) }

    LaunchedEffect(session) { apps = Lab.apps(context, session.su) }
    LaunchedEffect(pickingVpn) {
        if (pickingVpn) candidates = Lab.appsOf(context, Lab.vpnCandidates(context))
    }

    val chosenVpnLabel = chosenVpn?.let { name ->
        apps?.firstOrNull { it.packageName == name }?.label
            ?: candidates?.firstOrNull { it.packageName == name }?.label
            ?: name
    }

    val shown = apps?.filter {
        query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true)
    }.orEmpty()

    LabPage(padding, signal.title, signal.summary, onBack) {
        item {
            LabCard {
                LabSwitchRow(
                    title = "Hide for these apps",
                    detail = "Off keeps the list but puts the settings back and leaves them alone",
                    checked = enabled,
                    onChange = { on ->
                        enabled = on
                        Lab.setSignalEnabled(context, signal, on)
                        LabWatch.refresh(context)
                    },
                )
            }
        }
        if (signal.tunnel) {
            item {
                LabCard {
                    LabRow(
                        icon = LauncherIcons.Shield,
                        title = "VPN client",
                        detail = chosenVpnLabel ?: "Not chosen · the only client on the phone is used",
                        onClick = { pickingVpn = true },
                    )
                }
            }
        }
        item {
            LabNote(
                if (signal.tunnel) {
                    "The tunnel is device-wide, so it goes down while one of these apps is in front and is asked back when it leaves. With more than one VPN client installed, choose the one that holds it."
                } else {
                    "The settings are hidden while one of these apps is in front. A change here takes effect on the watch's next pass."
                },
            )
        }
        if (apps == null) {
            item { LabLoading("Reading installed apps…") }
        } else {
            item { LabSearch(query, { query = it }, "Find an app") }
            items(shown, key = { it.packageName }) { app ->
                LabCard {
                    AppSwitchRow(
                        app = app,
                        checked = app.packageName in listed,
                        onChange = { on ->
                            Lab.setOnList(context, signal, app.packageName, on)
                            listed = Lab.appsFor(context, signal)
                            LabWatch.refresh(context)
                        },
                    )
                }
            }
            if (shown.isEmpty()) item { LabNote("No app matches \"$query\".") }
        }
    }

    if (pickingVpn) {
        AlertDialog(
            onDismissRequest = { pickingVpn = false },
            title = { Text("VPN client") },
            text = {
                val list = candidates
                if (list == null) {
                    LabLoading("Reading VPN clients…")
                } else if (list.isEmpty()) {
                    Text("No app on this phone declares a VpnService.")
                } else {
                    Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                        list.forEach { app ->
                            ListItem(
                                headlineContent = { Text(app.label) },
                                supportingContent = { Text(app.packageName, style = MaterialTheme.typography.bodySmall) },
                                leadingContent = { LabAppIcon(app.packageName) },
                                trailingContent = if (app.packageName == chosenVpn) {
                                    { LabCheck(true) }
                                } else {
                                    null
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    Lab.chooseVpnClient(context, app.packageName)
                                    chosenVpn = app.packageName
                                    pickingVpn = false
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickingVpn = false }) { Text("Close") }
            },
        )
    }
}

// ---- autostart ----------------------------------------------------------------------

@Composable
fun AutostartScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var apps by remember { mutableStateOf<List<LabApp>?>(null) }
    var blocked by remember { mutableStateOf<Set<String>>(emptySet()) }
    var gateOn by remember { mutableStateOf(Lab.isAutostartGateOn(context)) }
    var nonce by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun denied(): Set<String> =
        Lab.lines(context, session.su, "cmd appops query-op RUN_ANY_IN_BACKGROUND deny 2>/dev/null")
            .filter { !it.contains(' ') && !it.startsWith("-") }
            .toSet()

    LaunchedEffect(session, nonce) {
        apps = null
        gateOn = Lab.isAutostartGateOn(context)
        blocked = if (gateOn) denied() else Lab.autostartKept(context)
        apps = Lab.apps(context, session.su)
    }

    suspend fun setBlocked(packageName: String, block: Boolean): Boolean {
        val mode = if (block) "deny" else "allow"
        val result = Lab.exec(context, session.su, "cmd appops set ${Lab.quote(packageName)} RUN_ANY_IN_BACKGROUND $mode")
        return result?.code == 0
    }

    val shown = apps?.filter { query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true) }.orEmpty()

    LabPage(
        padding = padding,
        title = "Autostart",
        subtitle = "Deny background execution, boot receivers included",
        onBack = onBack,
    ) {
        if (apps == null) {
            item { LabLoading("Reading installed apps…") }
        } else {
            item {
                LabCard {
                    LabSwitchRow(
                        title = "Autostart list",
                        detail = if (gateOn) {
                            "The apps below are denied background execution; switch off to put them back without emptying the list"
                        } else {
                            "Off · the list is kept, but nothing on it is being denied"
                        },
                        checked = gateOn,
                        onChange = { on ->
                            scope.launch {
                                busy = "gate"
                                error = null
                                if (on) {
                                    val kept = Lab.autostartKept(context)
                                    val failed = kept.filterNot { setBlocked(it, true) }
                                    Lab.setAutostartGate(context, true)
                                    gateOn = true
                                    blocked = kept
                                    if (failed.isNotEmpty()) {
                                        error = "Couldn't put back ${failed.size} app(s)."
                                    }
                                } else {
                                    val deniedNow = denied()
                                    val failed = deniedNow.filterNot { setBlocked(it, false) }
                                    if (failed.isEmpty()) {
                                        Lab.setAutostartKept(context, deniedNow)
                                        Lab.setAutostartGate(context, false)
                                        gateOn = false
                                        blocked = deniedNow
                                    } else {
                                        error = "Couldn't put back ${failed.size} app(s); the list is still on."
                                    }
                                }
                                busy = null
                            }
                        },
                    )
                }
            }
            error?.let { item { LabError(it) } }
            item { LabSearch(query, { query = it }, "Find an app") }
            items(shown, key = { it.packageName }) { app ->
                LabCard {
                    AppSwitchRow(
                        app = app,
                        checked = app.packageName in blocked,
                        busy = busy != null,
                        onChange = { block ->
                            scope.launch {
                                busy = app.packageName
                                error = null
                                if (!gateOn) {
                                    // With the gate off the rows edit what is being kept; nothing
                                    // reaches the platform until the gate is switched back on.
                                    val kept = Lab.autostartKept(context)
                                    Lab.setAutostartKept(
                                        context,
                                        if (block) kept + app.packageName else kept - app.packageName,
                                    )
                                    blocked = if (block) blocked + app.packageName else blocked - app.packageName
                                } else {
                                    val ok = setBlocked(app.packageName, block)
                                    if (ok) {
                                        blocked = if (block) blocked + app.packageName else blocked - app.packageName
                                    } else {
                                        error = "Couldn't change ${app.label}"
                                    }
                                }
                                busy = null
                            }
                        },
                    )
                }
            }
            if (shown.isEmpty()) item { LabNote("No app matches \"$query\".") }
        }
    }
}

// ---- app ops ------------------------------------------------------------------------

@Composable
fun AppOpsScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    var picked by remember { mutableStateOf<LabApp?>(null) }
    val app = picked
    if (app == null) {
        AppPicker(padding, session, "App ops", "Pick an app to see its permissions, ops and actions", onBack) { picked = it }
        return
    }
    AppOpsDetail(padding, session, app, onBack = { picked = null })
}

/** One switch that reads its state from the platform rather than from a remembered copy. */
@Composable
fun PermissionSwitch(
    permission: LabManage.Permission,
    enabled: Boolean,
    busy: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(permission.short, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            Text(
                permission.protection + if (permission.changeable) "" else " · fixed by the platform",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = permission.granted,
            onCheckedChange = onChange,
            enabled = enabled && permission.changeable && !busy,
        )
    }
}

@Composable
private fun AppOpsDetail(padding: PaddingValues, session: LabSession, app: LabApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<LabManage.Detail?>(null) }
    var nonce by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(session, app.packageName, nonce) {
        // The old detail stays on screen while the new one is read: emptying it here would put
        // the list back at the top on every successful write.
        detail = LabManage.detail(context, session.su, app.packageName)
    }

    fun run(key: String, failure: String, block: suspend () -> Boolean) {
        scope.launch {
            busy = key
            error = null
            val ok = block()
            busy = null
            // The screen reloads either way: after a write the platform's answer is the useful
            // part, and after a failure the row should show what actually happened.
            nonce++
            if (!ok) error = failure
        }
    }

    LabPage(
        padding = padding,
        title = app.label,
        subtitle = app.packageName,
        onBack = onBack,
        actions = {
            IconButton(
                onClick = {
                    val intent = Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:${app.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                },
            ) { Icon(Icons.Filled.Info, contentDescription = "App info") }
        },
    ) {
        val loaded = detail
        if (loaded == null) {
            item { LabLoading("Reading the app…") }
            return@LabPage
        }

        error?.let { item { LabError(it) } }

        item {
            LabCard {
                ListItem(
                    headlineContent = { Text(loaded.label) },
                    supportingContent = { Text(loaded.packageName, style = MaterialTheme.typography.bodySmall) },
                    leadingContent = { LabAppIcon(loaded.packageName) },
                    trailingContent = {
                        val status = when {
                            loaded.uninstalled -> "Removed"
                            loaded.suspended -> "Suspended"
                            !loaded.enabled -> "Disabled"
                            loaded.systemApp -> "System"
                            else -> null
                        }
                        if (status != null) Text(status, style = MaterialTheme.typography.labelMedium)
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
        }

        // ---- info ----------------------------------------------------------------
        item { LabSection("Info") }
        item {
            LabCard {
                LabFact("Version", loaded.versionName?.let { "$it (${loaded.versionCode})" } ?: loaded.versionCode.toString())
                LabFact("UID", loaded.uid.toString())
                LabFact("SDK", "${loaded.minSdk} → ${loaded.targetSdk}")
                loaded.abi?.let { LabFact("ABI", it) }
                loaded.dataDir?.let { LabFact("Data directory", it) }
                loaded.installer?.let { LabFact("Installed by", it) }
                loaded.signature?.let { LabFact("Signature", it) }
                if (loaded.debuggable) LabFact("Build", "Debuggable")
            }
        }

        // ---- permissions ---------------------------------------------------------
        item { LabSection("Permissions") }
        item {
            LabNote("A switch is here only when adb can change it: a dangerous permission, or one the platform marks for development.")
        }
        val privileged = loaded.permissions.filter { it.kind == LabManage.Kind.PRIVILEGED }
        val runtime = loaded.permissions.filter { it.kind == LabManage.Kind.RUNTIME }
        if (loaded.permissions.isEmpty()) {
            item { LabNote("This app declares no permissions worth showing.") }
        }
        if (privileged.isNotEmpty()) {
            item { LabCard { Column { privileged.forEach { permission ->
                PermissionSwitch(permission, busy == null, busy == "p:" + permission.name) { grant ->
                    run("p:" + permission.name, "Couldn't change ${permission.short}") {
                        LabManage.setPermission(context, session.su, loaded.packageName, permission.name, grant)
                    }
                }
            } } } }
        }
        if (runtime.isNotEmpty()) {
            item { LabSection("Runtime permissions") }
            item { LabCard { Column { runtime.forEach { permission ->
                PermissionSwitch(permission, busy == null, busy == "p:" + permission.name) { grant ->
                    run("p:" + permission.name, "Couldn't change ${permission.short}") {
                        LabManage.setPermission(context, session.su, loaded.packageName, permission.name, grant)
                    }
                }
            } } } }
        }

        // ---- app ops -------------------------------------------------------------
        item { LabSection("App ops") }
        item {
            LabNote("Denying an op is not the same as revoking the permission: the app still thinks it has it, and the data comes back empty.")
        }
        if (loaded.ops.isEmpty()) {
            item { LabNote("The shell didn't answer, so the ops can't be read. Everything above still works.") }
        } else {
            items(loaded.ops, key = { "op:" + it.name }) { op ->
                var menu by remember { mutableStateOf(false) }
                LabCard {
                    Box {
                        ListItem(
                            headlineContent = { Text(op.label) },
                            supportingContent = op.note?.let { note -> { Text(note, maxLines = 2) } },
                            trailingContent = { Text(op.mode.id, style = MaterialTheme.typography.labelLarge) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable(enabled = busy == null) { menu = true },
                        )
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            LabManage.OpMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(mode.id) },
                                    onClick = {
                                        menu = false
                                        run("op:" + op.name, "Couldn't change ${op.label}") {
                                            LabManage.setOp(context, session.su, loaded.packageName, op.name, mode)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---- standby and battery -------------------------------------------------
        item { LabSection("Standby and battery") }
        val bucket = loaded.bucket
        if (bucket == null) {
            item { LabNote("The shell didn't answer, so the standby bucket can't be read.") }
        } else {
            item {
                var menu by remember { mutableStateOf(false) }
                LabCard {
                    Box {
                        ListItem(
                            headlineContent = { Text("Standby bucket") },
                            supportingContent = { Text(bucket.note) },
                            trailingContent = { Text(bucket.label, style = MaterialTheme.typography.labelLarge) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable(enabled = busy == null && bucket.settable) { menu = true },
                        )
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            LabManage.Bucket.entries.filter { it.settable }.forEach { choice ->
                                DropdownMenuItem(
                                    text = { Text(choice.label) },
                                    onClick = {
                                        menu = false
                                        run("bucket", "Couldn't set ${choice.label}") {
                                            LabManage.setBucket(context, session.su, loaded.packageName, choice)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        item {
            LabCard {
                LabSwitchRow(
                    title = "Battery unrestricted",
                    detail = "Keep it out of Doze's app standby whitelist changes",
                    checked = loaded.batteryUnrestricted,
                    enabled = busy == null,
                    onChange = { on ->
                        run("battery", "Couldn't change the battery policy") {
                            LabManage.setBatteryUnrestricted(context, session.su, loaded.packageName, on)
                        }
                    },
                )
            }
        }

        // ---- actions -------------------------------------------------------------
        item { LabSection("Actions") }
        item {
            LabCard {
                LabRow(
                    icon = LauncherIcons.Restart,
                    title = "Force stop",
                    detail = "Kill every process the app has, now",
                    enabled = busy == null,
                    onClick = { run("stop", "Couldn't force stop it") { LabManage.forceStop(context, session.su, loaded.packageName) } },
                )
                LabRow(
                    icon = LauncherIcons.Dark,
                    title = if (loaded.suspended) "Unsuspend" else "Suspend",
                    detail = if (loaded.suspended) "Let it run again" else "Freeze it without uninstalling",
                    enabled = busy == null,
                    onClick = {
                        run("suspend", "Couldn't change the suspended state") {
                            LabManage.setSuspended(context, session.su, loaded.packageName, !loaded.suspended)
                        }
                    },
                )
                LabRow(
                    icon = LauncherIcons.Admin,
                    title = if (loaded.enabled) "Disable" else "Enable",
                    detail = if (loaded.enabled) "Hide it from the launcher and stop it running" else "Bring it back",
                    enabled = busy == null,
                    onClick = {
                        run("enabled", "Couldn't change the enabled state") {
                            LabManage.setDisabled(context, session.su, loaded.packageName, loaded.enabled)
                        }
                    },
                )
                LabRow(
                    icon = LauncherIcons.Install,
                    title = if (loaded.uninstalled) "Restore for this user" else "Uninstall for this user",
                    detail = if (loaded.uninstalled) {
                        "Put back a package that is still installed for the others"
                    } else {
                        "Remove it here; another user keeps their copy"
                    },
                    enabled = busy == null,
                    onClick = {
                        run("uninstall", "The package manager refused") {
                            if (loaded.uninstalled) {
                                LabManage.restoreSystemApp(context, session.su, loaded.packageName)
                            } else {
                                LabManage.uninstallForUser(context, session.su, loaded.packageName)
                            }
                        }
                    },
                )
                LabRow(
                    icon = LauncherIcons.File,
                    title = "Clear data",
                    detail = "Delete everything it stored; this cannot be undone",
                    enabled = busy == null,
                    onClick = { run("clear", "Couldn't clear its data") { LabManage.clearData(context, session.su, loaded.packageName) } },
                )
            }
        }
        item {
            LabNote("Every write is read back: `cmd appops set` exits zero for an op it refuses to change, so a switch that moved here actually moved on the platform.")
        }
    }
}

// ---- accessibility ------------------------------------------------------------------

private data class A11yService(val component: ComponentName, val label: String, val on: Boolean)

/** Which services the list is showing, the same two-chip filter the other lists use. */
private enum class A11yFilter { ALL, ON, OFF }

@Composable
fun AccessibilityScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var services by remember { mutableStateOf<List<A11yService>?>(null) }
    var keepAlive by remember { mutableStateOf(AccessibilityKeepAlive.isEnabled(context)) }
    var autoBoot by remember { mutableStateOf(AccessibilityKeepAlive.isAutoBoot(context)) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(A11yFilter.ALL) }
    var nonce by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(session, nonce) {
        services = null
        autoBoot = AccessibilityKeepAlive.isAutoBoot(context)
        val enabled = Lab.setting(context, session.su, "secure", "enabled_accessibility_services")
            ?.split(':')?.filter { it.isNotBlank() }?.toSet().orEmpty()
        val found = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            pm.queryIntentServices(Intent("android.accessibilityservice.AccessibilityService"), PackageManager.MATCH_DISABLED_COMPONENTS)
                .mapNotNull { it.serviceInfo }
                .filter { it.permission == "android.permission.BIND_ACCESSIBILITY_SERVICE" }
                .map { info ->
                    A11yService(
                        component = ComponentName(info.packageName, info.name),
                        label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(info.name),
                        on = "${info.packageName}/${info.name}" in enabled,
                    )
                }
                .sortedBy { it.label.lowercase() }
        }
        services = found
    }

    LabPage(
        padding = padding,
        title = "Accessibility",
        subtitle = "The services the system is allowed to run",
        onBack = onBack,
    ) {
        val list = services
        item {
            LabCard {
                LabSwitchRow(
                    title = "Keep services on",
                    detail = "Android and battery savers can drop a service from the list; one that is on is put back",
                    checked = keepAlive,
                    onChange = { on ->
                        keepAlive = on
                        AccessibilityKeepAlive.setEnabled(context, on)
                        if (on) {
                            AccessibilityKeepAlive.pinAll(
                                context,
                                list.orEmpty().filter { it.on }.map { it.component.flattenToString() }.toSet(),
                            )
                        } else {
                            AccessibilityKeepAlive.clearPinned(context)
                        }
                        AccessibilityKeepAlive.refresh(context)
                        nonce++
                    },
                )
                LabSwitchRow(
                    title = "Start at boot",
                    detail = "Bring the keep-alive back after a reboot",
                    checked = autoBoot,
                    enabled = keepAlive,
                    onChange = { on ->
                        autoBoot = on
                        AccessibilityKeepAlive.setAutoBoot(context, on)
                    },
                )
            }
        }
        if (list == null) {
            item { LabLoading("Reading the services…") }
        } else {
            error?.let { item { LabError(it) } }
            if (list.isEmpty()) {
                item { LabNote("No app on this phone declares an accessibility service.") }
            } else {
                val onCount = list.count { it.on }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = filter == A11yFilter.OFF,
                            onClick = { filter = if (filter == A11yFilter.OFF) A11yFilter.ALL else A11yFilter.OFF },
                            label = { Text("Off ${list.size - onCount}") },
                        )
                        FilterChip(
                            selected = filter == A11yFilter.ON,
                            onClick = { filter = if (filter == A11yFilter.ON) A11yFilter.ALL else A11yFilter.ON },
                            label = { Text("On $onCount") },
                        )
                    }
                }
                item { LabSearch(query, { query = it }, "Find a service") }
                val shown = list.filter { service ->
                    when (filter) {
                        A11yFilter.ALL -> true
                        A11yFilter.ON -> service.on
                        A11yFilter.OFF -> !service.on
                    }
                }.filter {
                    query.isBlank() ||
                        it.label.contains(query, true) ||
                        it.component.packageName.contains(query, true)
                }.sortedWith(compareBy({ !it.on }, { it.label.lowercase() }))
                items(shown, key = { it.component.flattenToString() }) { service ->
                    val id = service.component.flattenToString()
                    LabCard {
                        ListItem(
                            headlineContent = { Text(service.label) },
                            supportingContent = { Text(service.component.packageName, style = MaterialTheme.typography.bodySmall) },
                            leadingContent = { LabAppIcon(service.component.packageName) },
                            trailingContent = {
                                Switch(
                                    checked = service.on,
                                    enabled = busy != id,
                                    onCheckedChange = { on ->
                                        scope.launch {
                                            busy = id
                                            error = null
                                            val next = (services ?: emptyList())
                                                .filter { if (it.component == service.component) on else it.on }
                                                .map { it.component.flattenToString() }
                                            val script = buildString {
                                                append("settings put secure enabled_accessibility_services ")
                                                append(Lab.quote(next.joinToString(":")))
                                                append("; settings put secure accessibility_enabled ")
                                                append(if (next.isEmpty()) "0" else "1")
                                            }
                                            val result = Lab.exec(context, session.su, script)
                                            busy = null
                                            if (result?.code == 0) {
                                                // With the keep-alive on, a service switched on here is
                                                // one of the services it keeps; one switched off must stay
                                                // off, so it is unlocked first.
                                                if (on && keepAlive) AccessibilityKeepAlive.pin(context, id)
                                                if (!on) AccessibilityKeepAlive.unpin(context, id)
                                                AccessibilityKeepAlive.refresh(context)
                                                nonce++
                                            } else {
                                                error = result?.err?.trim()?.ifEmpty { "Couldn't change ${service.label}" }
                                            }
                                        }
                                    },
                                )
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
                if (shown.isEmpty()) item { LabNote("No service matches \"$query\".") }
            }
            item {
                LabNote("Switching one here writes the same list the Accessibility settings page does. With the keep-alive on, a service that is on is put back when Android or a battery saver drops it.")
            }
        }
    }
}

// ---- activities ---------------------------------------------------------------------

/**
 * What an app can open, and what to open.
 *
 * The two halves are one screen because they answer one question: the list says which components
 * exist, the builder says what to send one. A tap starts an exported activity directly and a
 * non-exported one through the assistant swap; a long press shows the whole class name, copies it,
 * or hands it to the builder.
 */
@Composable
fun ActivitiesScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var apps by remember { mutableStateOf<List<LabActivities.AppEntry>?>(null) }
    var chosen by remember { mutableStateOf<String?>(null) }
    var activities by remember { mutableStateOf<List<LabActivities.Activity>>(emptyList()) }
    var activitiesLoading by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<List<LabActivities.Activity>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var details by remember { mutableStateOf<LabActivities.Activity?>(null) }
    var version by remember { mutableIntStateOf(0) }
    val draft = remember { IntentDraft() }

    LaunchedEffect(version) {
        apps = withContext(Dispatchers.IO) { LabActivities.apps(context) }
    }

    LaunchedEffect(chosen) {
        val packageName = chosen ?: return@LaunchedEffect
        activitiesLoading = true
        message = null
        activities = withContext(Dispatchers.IO) { LabActivities.list(context, packageName) }
        activitiesLoading = false
    }

    // Read again whenever the first list is what is on screen: a star toggled inside one app is
    // only visible there once somebody comes back to it.
    LaunchedEffect(chosen == null, version) {
        if (chosen == null) saved = withContext(Dispatchers.IO) { LabActivities.saved(context) }
    }

    BackHandler(enabled = tab == 0 && (chosen != null || picking)) {
        if (picking) {
            picking = false
            tab = 1
        } else {
            chosen = null
            query = ""
            message = null
        }
    }

    BackHandler(enabled = tab != 0) { tab = 0 }

    fun prefill(activity: LabActivities.Activity) {
        draft.prefill(activity.packageName, activity.name)
        picking = false
        tab = 1
    }

    fun start(activity: LabActivities.Activity) {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) { LabActivities.launch(context, session.su, activity) }
            message = when (outcome) {
                LabActivities.Outcome.STARTED, LabActivities.Outcome.ELEVATED -> null
                LabActivities.Outcome.NO_SHELL -> "This needs a shell: grant Shizuku or root."
                LabActivities.Outcome.REFUSED -> "The platform refused to start it."
            }
        }
    }

    fun send() {
        if (!draft.sendable()) {
            draft.message = "Nothing to send yet: fill in an action, data, a component or a package."
            return
        }
        val intent = draft.build()
        val broadcast = draft.operation == IntentOperation.BROADCAST
        draft.message = null
        draft.warning = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                if (broadcast) LabActivities.broadcast(context, session.su, intent)
                else LabActivities.launch(context, session.su, intent)
            }
            when (outcome) {
                LabActivities.Outcome.STARTED -> Unit
                LabActivities.Outcome.ELEVATED ->
                    if (!broadcast) {
                        draft.warning = "Started through the assistant swap. If nothing appeared, the app " +
                            "finished it at once: a screen that is not exported may refuse to stay open."
                    }
                LabActivities.Outcome.NO_SHELL ->
                    draft.message = "This needs a shell: grant Shizuku or root."
                LabActivities.Outcome.REFUSED ->
                    draft.message = if (broadcast) {
                        "Nothing accepted the broadcast."
                    } else {
                        "The activity refused to start."
                    }
            }
        }
    }

    val draftKey = listOf(
        draft.operation,
        draft.action,
        draft.data,
        draft.type,
        draft.component,
        draft.packageName,
        draft.categories,
        draft.flags.sorted().toString(),
        draft.extras.joinToString { extra -> extra.key + "=" + extra.type + ":" + extra.value },
    ).joinToString("|")

    LaunchedEffect(draftKey) {
        val intent = if (draft.sendable()) draft.build() else null
        val broadcast = draft.operation == IntentOperation.BROADCAST
        draft.targets = if (intent == null) {
            emptyList()
        } else {
            withContext(Dispatchers.IO) { LabActivities.targets(context, intent, broadcast) }
        }
    }

    val shownApps = remember(apps, query) {
        val trimmed = query.trim()
        apps.orEmpty().filter {
            trimmed.isBlank() ||
                it.label.contains(trimmed, true) ||
                it.packageName.contains(trimmed, true)
        }
    }
    val shownActivities = remember(activities, query) {
        val trimmed = query.trim()
        activities.filter { trimmed.isBlank() || it.title.contains(trimmed, true) || it.name.contains(trimmed, true) }
    }
    val shownSaved = remember(saved, query) {
        val trimmed = query.trim()
        saved.filter {
            trimmed.isBlank() ||
                it.title.contains(trimmed, true) ||
                it.name.contains(trimmed, true) ||
                it.packageName.contains(trimmed, true)
        }
    }
    val savedKeys = remember(saved) { saved.mapTo(HashSet()) { it.key } }
    val packageName = chosen

    Column(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 2.dp),
        ) {
            IconButton(
                onClick = {
                    when {
                        picking -> {
                            picking = false
                            tab = 1
                        }
                        tab != 0 -> tab = 0
                        packageName == null -> onBack()
                        else -> {
                            chosen = null
                            query = ""
                            message = null
                        }
                    }
                },
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        tab == 1 -> "Intent builder"
                        tab == 2 -> "Batch"
                        picking -> "Choose an activity"
                        packageName == null -> "Activities"
                        else -> apps?.firstOrNull { it.packageName == packageName }?.label ?: packageName
                    },
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                )
                if (tab == 0) {
                    Text(
                        if (packageName == null) "${apps?.size ?: 0} apps" else "${activities.size} activities",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (tab == 1) {
                IconButton(onClick = { send() }) {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = if (draft.operation == IntentOperation.BROADCAST) "Send the broadcast" else "Start the activity",
                    )
                }
            }
        }

        PrimaryTabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Activities") })
            Tab(
                selected = tab == 1,
                onClick = {
                    picking = false
                    tab = 1
                },
                text = { Text("Intent builder") },
            )
            Tab(selected = tab == 2, onClick = { tab = 2 }, text = { Text("Batch") })
        }

        if (tab == 1) {
            IntentForm(draft, bottomInset = padding.calculateBottomPadding(), onPick = {
                picking = true
                tab = 0
            })
            return@Column
        }
        if (tab == 2) {
            IntentBatchScreen(session, padding.calculateBottomPadding())
            return@Column
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            LabSearch(query, { query = it }, "Find an app or a screen")
        }

        LazyColumn(
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 4.dp,
                bottom = padding.calculateBottomPadding() + 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            message?.let { text -> item { LabError(text) } }

            if (packageName == null) {
                if (shownSaved.isNotEmpty()) {
                    item { LabSection("Saved") }
                    items(shownSaved, key = { "saved:" + it.key }) { activity ->
                        LabCard {
                            ListItem(
                                headlineContent = { Text(activity.title) },
                                supportingContent = { Text(activity.name, style = MaterialTheme.typography.bodySmall, maxLines = 1) },
                                leadingContent = { LabAppIcon(activity.packageName) },
                                trailingContent = {
                                    IconButton(
                                        onClick = {
                                            scope.launch {
                                                LabActivities.removeSaved(context, activity.key)
                                                saved = withContext(Dispatchers.IO) { LabActivities.saved(context) }
                                            }
                                        },
                                    ) {
                                        Icon(Icons.Filled.Star, contentDescription = "Unsave", tint = MaterialTheme.colorScheme.primary)
                                    }
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.combinedClickable(
                                    onClick = {
                                        scope.launch {
                                            val full = withContext(Dispatchers.IO) {
                                                LabActivities.one(context, activity.packageName, activity.name)
                                            }
                                            if (full != null && picking) prefill(full) else if (full != null) start(full)
                                        }
                                    },
                                    onLongClick = { details = activity },
                                ),
                            )
                        }
                    }
                    item { LabSection("Apps") }
                }

                if (apps == null) {
                    item { LabLoading("Asking the package manager…") }
                } else {
                    items(shownApps, key = { it.packageName }) { entry ->
                        LabCard {
                            ListItem(
                                headlineContent = { Text(entry.label) },
                                supportingContent = { Text(entry.packageName, style = MaterialTheme.typography.bodySmall, maxLines = 1) },
                                leadingContent = { LabAppIcon(entry.packageName) },
                                trailingContent = {
                                    Text(entry.count.toString(), style = MaterialTheme.typography.labelLarge)
                                },
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                modifier = Modifier.clickable {
                                    query = ""
                                    message = null
                                    chosen = entry.packageName
                                },
                            )
                        }
                    }
                    if (shownApps.isEmpty() && shownSaved.isEmpty()) {
                        item { LabNote(if (query.isBlank()) "No app declares an activity." else "No app matches \"$query\".") }
                    }
                }
            } else {
                item {
                    LabNote(
                        if (picking) "Tap an activity to fill the builder's component."
                        else "Tap to open it. A non-exported activity is started through the assistant swap; long press for its full name.",
                    )
                }
                if (activitiesLoading) item { LabLoading("Reading ${packageName}…") }
                items(shownActivities, key = { it.key }) { activity ->
                    val isSaved = activity.key in savedKeys
                    LabCard {
                        ListItem(
                            headlineContent = { Text(activity.title) },
                            supportingContent = { Text(activity.name, style = MaterialTheme.typography.bodySmall, maxLines = 1) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        when {
                                            activity.launcher -> "Launcher"
                                            activity.exported -> "Exported"
                                            else -> "Hidden"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    IconButton(
                                        onClick = {
                                            scope.launch {
                                                LabActivities.toggleSaved(context, activity)
                                                saved = withContext(Dispatchers.IO) { LabActivities.saved(context) }
                                            }
                                        },
                                    ) {
                                        Icon(
                                            Icons.Filled.Star,
                                            contentDescription = if (isSaved) "Unsave" else "Save",
                                            tint = if (isSaved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.combinedClickable(
                                onClick = { if (picking) prefill(activity) else start(activity) },
                                onLongClick = { details = activity },
                            ),
                        )
                    }
                }
                if (!activitiesLoading && shownActivities.isEmpty()) {
                    item { LabNote(if (query.isBlank()) "This app declares no activities." else "No screen matches \"$query\".") }
                }
            }
        }
    }

    details?.let { activity ->
        AlertDialog(
            onDismissRequest = { details = null },
            title = { Text(activity.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(activity.packageName, style = MaterialTheme.typography.bodyMedium)
                    Text(activity.name, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                    Text(
                        when {
                            activity.launcher -> "The launcher's own entry"
                            activity.exported -> "Exported: any app may start it"
                            else -> "Not exported: only the assistant swap can reach it"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { details = null; start(activity) }) { Text("Open") } },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            details = null
                            val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("activity", activity.name))
                        },
                    ) { Text("Copy") }
                    TextButton(onClick = { details = null; prefill(activity) }) { Text("Use in builder") }
                }
            },
        )
    }
}

// ---- a plain app picker, shared by App ops and Install ------------------------------

@Composable
fun AppPicker(
    padding: PaddingValues,
    session: LabSession,
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    onPick: (LabApp) -> Unit,
) {
    val context = LocalContext.current
    var apps by remember { mutableStateOf<List<LabApp>?>(null) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(session) { apps = Lab.apps(context, session.su) }
    val shown = apps?.filter { query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true) }.orEmpty()

    LabPage(padding, title, subtitle, onBack) {
        if (apps == null) {
            item { LabLoading("Reading installed apps…") }
        } else {
            item { LabSearch(query, { query = it }, "Find an app") }
            items(shown, key = { it.packageName }) { app ->
                LabCard {
                    ListItem(
                        headlineContent = { Text(app.label) },
                        supportingContent = { Text(app.packageName, style = MaterialTheme.typography.bodySmall) },
                        leadingContent = { LabAppIcon(app.packageName) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.clickable { onPick(app) },
                    )
                }
            }
            if (shown.isEmpty()) item { LabNote("No app matches \"$query\".") }
        }
    }
}

private fun String.localeLower() = lowercase(Locale.ROOT)
