// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

@file:OptIn(ExperimentalMaterial3Api::class)

package com.daryan.tessera.ui.labs

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.ui.LauncherIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---- hiding -------------------------------------------------------------------------

@Composable
fun HidingScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf<Lab.Signal?>(null) }
    var enabled by remember { mutableStateOf(Lab.isHidingEnabled(context)) }
    var paused by remember { mutableStateOf(Lab.isPaused(context)) }
    var nonce by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(nonce) {
        enabled = Lab.isHidingEnabled(context)
        paused = Lab.isPaused(context)
    }

    BackHandler(enabled = open != null) { open = null }

    val signal = open
    if (signal != null) {
        HidingAppsScreen(padding, session, signal, onBack = { open = null; nonce++ })
        return
    }

    LabPage(padding, "Hiding", "Hide a setting while an app that objects is in front", onBack) {
        error?.let { item { LabError(it) } }
        item {
            LabCard {
                LabSwitchRow(
                    title = "Hiding",
                    detail = "The rule runs while Tessera is watching; nothing is hidden when no listed app is open",
                    checked = enabled,
                    onChange = { on ->
                        enabled = on
                        Lab.setHidingEnabled(context, on)
                        if (on) Lab.setPaused(context, false)
                        paused = Lab.isPaused(context)
                        LabWatch.refresh(context)
                        if (on) scope.launch { LabsGrants.ensure(context, session.su) }
                        nonce++
                    },
                )
            }
        }

        if (paused) {
            item {
                LabCard {
                    LabRow(
                        icon = LauncherIcons.Restart,
                        title = "Resume hiding",
                        detail = "Hiding was restored from the notification; the lists are still here",
                        onClick = {
                            Lab.setPaused(context, false)
                            paused = false
                            LabWatch.refresh(context)
                            nonce++
                        },
                    )
                }
            }
        }

        items(Lab.signals, key = { it.id }) { entry ->
            val apps = Lab.appsFor(context, entry)
            LabCard {
                LabRow(
                    icon = LauncherIcons.Dark,
                    title = entry.title,
                    detail = when {
                        apps.isEmpty() -> "No apps yet · ${entry.summary}"
                        apps.size == 1 -> "1 app · ${entry.summary}"
                        else -> "${apps.size} apps · ${entry.summary}"
                    },
                    active = enabled && apps.isNotEmpty() && Lab.isSignalEnabled(context, entry),
                    onClick = {
                        open = entry
                        scope.launch { LabsGrants.ensure(context, session.su) }
                    },
                )
            }
        }

        item {
            Button(
                enabled = Lab.signals.any { Lab.appsFor(context, it).isNotEmpty() },
                onClick = {
                    scope.launch {
                        error = null
                        Lab.restoreAll(context, session.su)
                        Lab.setPaused(context, true)
                        paused = true
                        LabWatch.refresh(context)
                        nonce++
                    }
                },
            ) { Text("Restore everything now") }
        }
        item {
            LabNote("A list is a rule, not a switch: the setting is hidden only while one of its apps is in front. The value each setting had is remembered, and Restore puts that value back rather than guessing one.")
        }
    }
}

// ---- power --------------------------------------------------------------------------

internal data class PowerAction(val title: String, val detail: String, val command: String, val rootOnly: Boolean = false)

internal val powerActions = listOf(
    PowerAction("Reboot", "Restart the phone", "svc power reboot"),
    PowerAction("Recovery", "Reboot into recovery", "svc power reboot recovery"),
    PowerAction("Bootloader", "Reboot into the bootloader", "svc power reboot bootloader"),
    PowerAction("Power off", "Turn the phone off", "svc power shutdown"),
    PowerAction("Soft reboot", "Restart Android without the kernel", "setprop ctl.restart zygote", rootOnly = true),
    PowerAction("Restart System UI", "Bring back a status bar that stopped drawing", "pkill -f com.android.systemui", rootOnly = true),
    PowerAction("Screen off", "Put the display to sleep; the power button wakes it", "input keyevent 223"),
)

@Composable
fun PowerScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<PowerAction?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LabPage(padding, "Power", "The shell's own power menu", onBack) {
        error?.let { item { LabError(it) } }
        items(powerActions.filter { !it.rootOnly || session.root }, key = { it.title }) { action ->
            LabCard {
                LabRow(
                    icon = LauncherIcons.Power,
                    title = action.title,
                    detail = action.detail,
                    onClick = { pending = action },
                )
            }
        }
        item { LabNote("These run at once and the phone may not come back before you read anything else. Recovery and bootloader are the phone's, not Tessera's.") }
    }

    pending?.let { action ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(action.title) },
            text = { Text("${action.detail}. Are you sure?") },
            confirmButton = {
                TextButton(onClick = {
                    pending = null
                    scope.launch {
                        val result = Lab.exec(context, session.su, action.command)
                        if (result != null && result.code != 0) {
                            error = result.err.trim().ifEmpty { "${action.title} was refused" }
                        }
                    }
                }) { Text("Do it") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Cancel") } },
        )
    }
}

// ---- wifi ---------------------------------------------------------------------------

@Composable
fun WifiScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<Pair<List<Lab.SavedNetwork>, String?>?>(null) }
    var entries by remember { mutableStateOf<List<LabWifi.Entry>>(emptyList()) }
    var radio by remember { mutableStateOf<LabWifi.State?>(null) }
    var copied by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var revealed by remember { mutableStateOf<Set<String>>(emptySet()) }
    var menu by remember { mutableStateOf(false) }
    var rowMenu by remember { mutableStateOf<String?>(null) }
    var forgetting by remember { mutableStateOf<Lab.SavedNetwork?>(null) }
    var forgettingAll by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var nonce by remember { mutableIntStateOf(0) }

    // Export: the bytes are built before the file picker opens, so answering it is a write only.
    var exportOpen by remember { mutableStateOf(false) }
    var exportFormat by remember { mutableStateOf(LabWifiBackup.Format.PLAIN) }
    var exportPassword by remember { mutableStateOf("") }
    var exportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var exportName by remember { mutableStateOf("") }
    var importPasswordFor by remember { mutableStateOf<ByteArray?>(null) }
    var importPassword by remember { mutableStateOf("") }

    fun importNetworks(networks: List<LabWifiBackup.Network>) {
        scope.launch {
            busy = true
            error = null
            val added = LabWifi.importAll(context, session.su, networks)
            busy = false
            note = "Imported $added of ${networks.size} network(s)."
            nonce++
        }
    }

    val createFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val bytes = exportBytes
        exportBytes = null
        if (uri == null || bytes == null) return@rememberLauncherForActivityResult
        scope.launch {
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } != null
                }.getOrDefault(false)
            }
            note = if (written) "Exported." else "Couldn't write the file."
        }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null) {
                error = "Couldn't read the file."
                return@launch
            }
            when (val decoded = withContext(Dispatchers.IO) { LabWifiBackup.decode(bytes, null) }) {
                is LabWifiBackup.Decoded.Networks -> importNetworks(decoded.networks)
                LabWifiBackup.Decoded.NeedsPassword -> importPasswordFor = bytes
                LabWifiBackup.Decoded.Failed -> error = "That isn't a network file."
            }
        }
    }

    LaunchedEffect(session, nonce) {
        result = null
        val read = Lab.wifi(context, session.su)
        val listed = LabWifi.entries(context, session.su)
        result = read
        entries = listed
        radio = LabWifi.state(context, session.su)
    }

    LabPage(
        padding = padding,
        title = "WiFi passwords",
        subtitle = "The saved networks, the keys behind the dots, and what can be done to them",
        onBack = onBack,
        actions = {
            androidx.compose.material3.IconButton(onClick = { menu = true }) {
                androidx.compose.material3.Icon(
                    androidx.compose.material.icons.Icons.Rounded.MoreVert,
                    contentDescription = "More",
                )
            }
            androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Refresh") },
                    onClick = { menu = false; nonce++ },
                )
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Export") },
                    onClick = {
                        menu = false
                        exportPassword = ""
                        exportFormat = LabWifiBackup.Format.PLAIN
                        exportOpen = true
                    },
                )
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Import") },
                    onClick = { menu = false; openFile.launch(arrayOf("application/json", "application/gzip", "application/octet-stream")) },
                )
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text("Forget every network") },
                    enabled = entries.isNotEmpty(),
                    onClick = { menu = false; forgettingAll = true },
                )
            }
        },
    ) {
        val pair = result
        if (pair == null) {
            item { LabLoading("Reading the saved networks…") }
        } else {
            val (networks, readNote) = pair
            readNote?.let { item { LabNote(it) } }
            error?.let { item { LabError(it) } }
            note?.let { item { LabNote(it) } }
            radio?.let { state ->
                if (!state.enabled) item { LabNote("WiFi is off. Turn it on to join a network.") }
                state.connected?.let { item { LabNote("Connected to $it.") } }
            }
            if (networks.isEmpty() && readNote == null) item { LabNote("No saved networks.") }
            if (networks.isNotEmpty()) item { LabSearch(query, { query = it }, "Find a network") }
            val ids = entries.associate { it.ssid.lowercase() to it }
            val connected = radio?.connected
            val shown = networks
                .filter { query.isBlank() || it.ssid.contains(query, true) }
                .sortedWith(compareBy({ !it.ssid.equals(connected, true) }, { it.ssid.lowercase() }))
            items(shown, key = { it.ssid }) { network ->
                val shownKey = network.ssid in revealed
                val entry = ids[network.ssid.lowercase()]
                val security = entry?.security ?: network.security
                val joined = network.ssid.equals(connected, true)
                LabCard {
                    LabRow(
                        icon = LauncherIcons.Wifi,
                        title = network.ssid,
                        active = joined,
                        detail = buildString {
                            if (network.password.isEmpty()) {
                                append("Open network, no key")
                            } else if (shownKey) {
                                append(network.password)
                            } else {
                                append("••••••••")
                            }
                            if (security.isNotEmpty()) append(" · ").append(security)
                            if (joined) append(" · connected")
                        },
                        action = {
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                if (network.password.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            revealed = if (shownKey) revealed - network.ssid else revealed + network.ssid
                                        },
                                    ) { Text(if (shownKey) "Hide" else "Show") }
                                }
                                androidx.compose.foundation.layout.Box {
                                    androidx.compose.material3.IconButton(onClick = { rowMenu = network.ssid }) {
                                        androidx.compose.material3.Icon(
                                            androidx.compose.material.icons.Icons.Rounded.MoreVert,
                                            contentDescription = "Actions",
                                        )
                                    }
                                    androidx.compose.material3.DropdownMenu(
                                        expanded = rowMenu == network.ssid,
                                        onDismissRequest = { rowMenu = null },
                                    ) {
                                        if (network.password.isNotEmpty()) {
                                            androidx.compose.material3.DropdownMenuItem(
                                                text = { Text("Copy the password") },
                                                onClick = {
                                                    rowMenu = null
                                                    copySensitive(context, network.ssid, network.password)
                                                    copied = network.ssid
                                                },
                                            )
                                        }
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text("Connect") },
                                            enabled = !busy && !joined,
                                            onClick = {
                                                rowMenu = null
                                                scope.launch {
                                                    busy = true
                                                    error = null
                                                    val joinedNow = LabWifi.connect(
                                                        context,
                                                        session.su,
                                                        network.ssid,
                                                        security,
                                                        network.password,
                                                    )
                                                    busy = false
                                                    when (joinedNow) {
                                                        LabWifi.Join.CONNECTED -> note = "Joined ${network.ssid}."
                                                        LabWifi.Join.RADIO_OFF -> error = "WiFi is off."
                                                        LabWifi.Join.FAILED -> error = "Couldn't join ${network.ssid}."
                                                    }
                                                    nonce++
                                                }
                                            },
                                        )
                                        androidx.compose.material3.DropdownMenuItem(
                                            text = { Text("Forget") },
                                            enabled = entry != null && !busy,
                                            onClick = { rowMenu = null; forgetting = network },
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }
            if (shown.isEmpty()) item { LabNote("No network matches \"$query\".") }
            copied?.let { item { LabNote("$it's password copied.") } }
            item { LabNote("Read from the phone's own WiFi store: root opens the file, and an adb-shell Shizuku asks the privileged wifi service for the same list. Joining and forgetting are the platform's own `cmd wifi`, which needs the key only this read can produce.") }
        }
    }

    forgetting?.let { network ->
        AlertDialog(
            onDismissRequest = { forgetting = null },
            title = { Text("Forget ${network.ssid}?") },
            text = { Text("The phone will no longer join it by itself.") },
            confirmButton = {
                TextButton(onClick = {
                    forgetting = null
                    val id = entries.firstOrNull { it.ssid.equals(network.ssid, true) }?.id
                    if (id == null) {
                        error = "The platform doesn't list that network."
                        return@TextButton
                    }
                    scope.launch {
                        busy = true
                        val gone = LabWifi.forget(context, session.su, id)
                        busy = false
                        if (gone) note = "${network.ssid} forgotten." else error = "Couldn't forget ${network.ssid}."
                        nonce++
                    }
                }) { Text("Forget") }
            },
            dismissButton = { TextButton(onClick = { forgetting = null }) { Text("Cancel") } },
        )
    }

    if (forgettingAll) {
        AlertDialog(
            onDismissRequest = { forgettingAll = false },
            title = { Text("Forget every saved network?") },
            text = { Text("${entries.size} network(s) will be removed. Their keys are in the export, if you made one.") },
            confirmButton = {
                TextButton(onClick = {
                    forgettingAll = false
                    scope.launch {
                        busy = true
                        val gone = LabWifi.forgetAll(context, session.su)
                        busy = false
                        note = "Forgot $gone network(s)."
                        nonce++
                    }
                }) { Text("Forget all") }
            },
            dismissButton = { TextButton(onClick = { forgettingAll = false }) { Text("Cancel") } },
        )
    }

    if (exportOpen) {
        AlertDialog(
            onDismissRequest = { exportOpen = false },
            title = { Text("Export the saved networks") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = exportFormat == LabWifiBackup.Format.PLAIN,
                            onClick = { exportFormat = LabWifiBackup.Format.PLAIN },
                            label = { Text("JSON") },
                        )
                        FilterChip(
                            selected = exportFormat == LabWifiBackup.Format.COMPRESSED,
                            onClick = { exportFormat = LabWifiBackup.Format.COMPRESSED },
                            label = { Text("Compressed") },
                        )
                    }
                    OutlinedTextField(
                        value = exportPassword,
                        onValueChange = { exportPassword = it },
                        label = { Text("Password (optional)") },
                        enabled = LabWifiBackup.canEncrypt(),
                        singleLine = true,
                    )
                    if (!LabWifiBackup.canEncrypt()) {
                        Text(
                            "A password needs Android 8.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val networks = result?.first.orEmpty().map {
                        LabWifiBackup.Network(it.ssid, it.password, entries.firstOrNull { e -> e.ssid.equals(it.ssid, true) }?.security ?: it.security)
                    }
                    val bytes = LabWifiBackup.encode(networks, exportFormat, exportPassword)
                    if (bytes == null) {
                        error = "Couldn't build the file."
                        return@TextButton
                    }
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                    exportBytes = bytes
                    exportName = LabWifiBackup.fileName(exportFormat, exportPassword.isNotEmpty(), stamp)
                    exportOpen = false
                    createFile.launch(exportName)
                }) { Text("Export") }
            },
            dismissButton = { TextButton(onClick = { exportOpen = false }) { Text("Cancel") } },
        )
    }

    importPasswordFor?.let { bytes ->
        AlertDialog(
            onDismissRequest = { importPasswordFor = null; importPassword = "" },
            title = { Text("This file is locked") },
            text = {
                OutlinedTextField(
                    value = importPassword,
                    onValueChange = { importPassword = it },
                    label = { Text("Password") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val password = importPassword
                    importPasswordFor = null
                    importPassword = ""
                    scope.launch {
                        when (val decoded = withContext(Dispatchers.IO) { LabWifiBackup.decode(bytes, password) }) {
                            is LabWifiBackup.Decoded.Networks -> importNetworks(decoded.networks)
                            LabWifiBackup.Decoded.NeedsPassword -> importPasswordFor = bytes
                            LabWifiBackup.Decoded.Failed -> error = "That password doesn't open the file."
                        }
                    }
                }) { Text("Open") }
            },
            dismissButton = { TextButton(onClick = { importPasswordFor = null; importPassword = "" }) { Text("Cancel") } },
        )
    }
}

/** Puts a password on the clipboard without the system's own preview showing it. */
private fun copySensitive(context: Context, label: String, value: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, value)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    clipboard.setPrimaryClip(clip)
}

// ---- install ------------------------------------------------------------------------

@Composable
fun InstallScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var uri by remember { mutableStateOf<Uri?>(null) }
    var busy by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<String?>(null) }
    var options by remember { mutableStateOf(LabInstall.Options()) }
    var details by remember { mutableStateOf<LabInstall.Details?>(null) }
    var installed by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }

    LaunchedEffect(uri) {
        val chosen = uri ?: return@LaunchedEffect
        reading = true
        details = LabInstall.inspect(context, chosen)
        installed = details?.packageName?.let { LabInstall.installed(context, session.su, it) }
        reading = false
    }

    fun edit(change: (LabInstall.Options) -> LabInstall.Options) {
        options = change(options)
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked == null) return@rememberLauncherForActivityResult
        uri = picked
        output = null
    }

    fun install() {
        val chosen = uri ?: return
        scope.launch {
            busy = true
            output = null
            val descriptor = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openFileDescriptor(chosen, "r") }.getOrNull()
            }
            if (descriptor == null) {
                busy = false
                output = "Couldn't open that file."
                return@launch
            }
            val size = runCatching { descriptor.statSize }.getOrDefault(-1L)
            if (size <= 0) {
                runCatching { descriptor.close() }
                busy = false
                output = "Couldn't read the APK's size, so it can't be piped to pm."
                return@launch
            }
            val result = LabInstall.install(context, session.su, descriptor, size, options)
            runCatching { descriptor.close() }
            busy = false
            output = when {
                result == null -> "No backend answered."
                else -> buildString {
                    if (result.out.isNotBlank()) append(result.out.trimEnd())
                    if (result.err.isNotBlank()) {
                        if (isNotEmpty()) append('\n')
                        append(result.err.trimEnd())
                    }
                    if (isEmpty()) append("pm said nothing. exit ${result.code}")
                }
            }
        }
    }

    LabPage(padding, "Install", "Install an APK through ${session.shell}", onBack) {
        item {
            LabCard {
                LabRow(
                    icon = LauncherIcons.Install,
                    title = uri?.lastPathSegment?.substringAfterLast('/') ?: "Pick an APK",
                    detail = uri?.toString() ?: "The file is read over a pipe, so the shell never needs to see it",
                    enabled = !busy,
                    onClick = { picker.launch(arrayOf("*/*")) },
                )
            }
        }

        if (reading) {
            item { LabLoading("Reading the APK…") }
        } else details?.let { apk ->
            item {
                LabCard {
                    LabFact("Package", apk.packageName)
                    LabFact("Version", apk.versionName?.let { "$it (${apk.versionCode})" } ?: apk.versionCode.toString())
                    LabFact("SDK", "${apk.minSdk} → ${apk.targetSdk}")
                    apk.label?.let { LabFact("Label", it) }
                    installed?.let { LabFact("Installed", it) }
                    if (apk.permissions.isNotEmpty()) {
                        LabFact(
                            "Permissions",
                            apk.permissions.take(3).joinToString(", ") { it.substringAfterLast('.') } +
                                if (apk.permissions.size > 3) " +${apk.permissions.size - 3}" else "",
                        )
                    }
                }
            }
        }

        item { LabSection("Options") }
        item {
            LabCard {
                LabSwitchRow("Replace an existing app", "Keep its data", options.replace, !busy) { on -> edit { it.copy(replace = on) } }
                LabSwitchRow("Allow a downgrade", "Install an older version over a newer one", options.downgrade, !busy) { on -> edit { it.copy(downgrade = on) } }
                LabSwitchRow("Grant every permission", "Hand the app all its runtime permissions on the way in", options.grantAll, !busy) { on -> edit { it.copy(grantAll = on) } }
                LabSwitchRow("Allow test packages", "Install an APK built as test-only", options.allowTest, !busy) { on -> edit { it.copy(allowTest = on) } }
                LabSwitchRow("Keep it running", "Do not kill the app being replaced", options.keepRunning, !busy) { on -> edit { it.copy(keepRunning = on) } }
                LabSwitchRow("Skip verification", "Do not let the platform scan the APK first", options.skipVerification, !busy) { on -> edit { it.copy(skipVerification = on) } }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    LabSwitchRow("Bypass the low target SDK block", "Install an APK Android would otherwise refuse", options.bypassLowTargetSdk, !busy) { on -> edit { it.copy(bypassLowTargetSdk = on) } }
                }
                LabSwitchRow("Install as an instant app", "No install; it runs from the store's copy", options.instant, !busy) { on -> edit { it.copy(instant = on) } }
                LabSwitchRow("Enable rollback", "Let the platform undo this install later", options.rollback, !busy) { on -> edit { it.copy(rollback = on) } }
                LabSwitchRow("Ignore the dexopt profile", "Skip the profile-guided compile", options.ignoreDexoptProfile, !busy) { on -> edit { it.copy(ignoreDexoptProfile = on) } }
            }
        }

        item { LabSection("Details") }
        item {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = options.user,
                        onValueChange = { value -> edit { it.copy(user = value) } },
                        label = { Text("User") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = options.installerPackage,
                        onValueChange = { value -> edit { it.copy(installerPackage = value) } },
                        label = { Text("Installer package (source)") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = options.referrer,
                        onValueChange = { value -> edit { it.copy(referrer = value) } },
                        label = { Text("Referrer") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = options.dexoptFilter,
                        onValueChange = { value -> edit { it.copy(dexoptFilter = value) } },
                        label = { Text("Dexopt compiler filter") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to "Auto", 1 to "Internal", 2 to "Shared").forEach { (value, label) ->
                            FilterChip(
                                selected = options.location == value,
                                onClick = { edit { it.copy(location = value) } },
                                label = { Text(label) },
                                enabled = !busy,
                            )
                        }
                    }
                }
            }
        }

        item {
            Button(onClick = { install() }, enabled = uri != null && !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "Installing…" else "Install")
            }
        }

        item {
            LabNote(
                "The whole feature is `pm` and its flags: no session to babysit and no installer intent. " +
                    "The APK's bytes go to pm's stdin, so the file never has to be readable by the shell.",
            )
        }

        if (busy) item { LabLoading("Installing…") }
        output?.let { text -> item { LabOutput(text) } }
    }
}
