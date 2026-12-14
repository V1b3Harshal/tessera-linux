// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.daryan.tessera.ui.LauncherIcons
import kotlinx.coroutines.launch
import com.daryan.tessera.core.Permissions

/**
 * The permissions screen: what Tessera itself is still missing, and the same view for any app.
 *
 * A manifest permission and its grant are two different things, and the difference is the whole
 * point of this page: a permission the app declares but the platform has not granted shows as a
 * switch that is off. Nothing is remembered; the state comes from PackageManager and from the
 * three special grants after every write.
 */
@Composable
fun PermissionsScreen(padding: PaddingValues, session: LabSession, onBack: () -> Unit) {
    var picked by remember { mutableStateOf<LabApp?>(null) }
    var picking by remember { mutableStateOf(false) }
    when {
        picking -> AppPicker(
            padding = padding,
            session = session,
            title = "Permissions",
            subtitle = "Pick an app to review its permissions",
            onBack = { picking = false },
            onPick = {
                picked = it
                picking = false
            },
        )
        picked != null -> PermissionsDetail(padding, session, picked!!, onBack = { picked = null })
        else -> PermissionsHome(padding, session, onBack) { picking = true }
    }
}

@Composable
private fun PermissionsHome(padding: PaddingValues, session: LabSession, onBack: () -> Unit, onPick: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val own = context.packageName
    var nonce by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<LabManage.Detail?>(null) }

    LaunchedEffect(session, nonce) {
        detail = LabManage.detail(context, session.su, own)
    }

    LabPage(
        padding = padding,
        title = "Permissions",
        subtitle = "What Tessera is allowed to do, and any other app",
        onBack = onBack,
    ) {
        item(key = "grants") {
            LabCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("The three the shell gives", style = MaterialTheme.typography.titleMedium)
                    GrantFact("Usage access", "which app is in front, for hiding", LabsGrants.usageAccess(context))
                    GrantFact("DUMP", "why the system closed an app", LabsGrants.dump(context))
                    GrantFact("WRITE_SECURE_SETTINGS", "the settings hiding writes", LabsGrants.writeSecureSettings(context))
                    Button(
                        enabled = !busy && !LabsGrants.all(context),
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                if (!LabsGrants.ensure(context, session.su)) {
                                    error = "The shell did not grant them. Is Shizuku or root still running?"
                                }
                                busy = false
                                nonce++
                            }
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text(if (busy) "Granting…" else "Grant the missing ones") }
                }
            }
        }

        error?.let { message -> item(key = "error") { LabError(message) } }

        val loaded = detail
        if (loaded == null) {
            item(key = "loading") { LabNote("Reading Tessera's permissions…") }
        } else {
            val runtime = loaded.permissions.filter { it.kind == LabManage.Kind.RUNTIME }
            val privileged = loaded.permissions.filter { it.kind == LabManage.Kind.PRIVILEGED }
            val missing = runtime.count { !it.granted }
            item(key = "own-summary") {
                LabNote(
                    if (missing == 0) {
                        "Tessera has every runtime permission it declares."
                    } else {
                        "$missing runtime permission(s) declared but not granted. A feature that needs one asks when it opens; this page is where you check without opening it."
                    },
                )
            }
            if (runtime.isNotEmpty()) {
                item(key = "own-runtime-title") { LabSection("Tessera · runtime") }
                items(runtime, key = { "own:" + it.name }) { permission ->
                    PermissionSwitch(permission, enabled = !busy, busy = false) { grant ->
                        scope.launch {
                            busy = true
                            error = null
                            if (!LabManage.setPermission(context, session.su, own, permission.name, grant)) {
                                error = "${permission.short}: the platform did not change it."
                            }
                            busy = false
                            nonce++
                        }
                    }
                }
            }
            if (privileged.isNotEmpty()) {
                item(key = "own-privileged-title") { LabSection("Tessera · granted by the shell") }
                items(privileged, key = { "own-priv:" + it.name }) { permission ->
                    LabFact(permission.short, if (permission.granted) "granted" else "not granted")
                }
            }
        }

        item(key = "another-title") { LabSection("Another app") }
        item(key = "another") {
            LabCard {
                LabRow(
                    icon = LauncherIcons.Apps,
                    title = "Pick an app",
                    detail = "Its runtime permissions, and what the shell granted it",
                    onClick = onPick,
                )
            }
        }
        item(key = "note") {
            LabNote(
                "A runtime permission can be granted and revoked here because `pm grant` is the same " +
                    "thing the system dialog does. A signature or privileged permission cannot: the " +
                    "switch stays off, and the command fails honestly instead of pretending.",
            )
        }
    }
}

/** One of the three shell grants, as a fact with a word for its state. */
@Composable
private fun GrantFact(title: String, detail: String, granted: Boolean) {
    LabFact("$title · $detail", if (granted) "granted" else "missing")
}

@Composable
private fun PermissionsDetail(padding: PaddingValues, session: LabSession, app: LabApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var nonce by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<LabManage.Detail?>(null) }

    LaunchedEffect(session, app.packageName, nonce) {
        detail = LabManage.detail(context, session.su, app.packageName)
    }

    LabPage(padding, app.label, app.packageName, onBack) {
        error?.let { message -> item(key = "error") { LabError(message) } }
        val loaded = detail
        if (loaded == null) {
            item(key = "loading") { LabNote("Reading the permissions…") }
            return@LabPage
        }
        val runtime = loaded.permissions.filter { it.kind == LabManage.Kind.RUNTIME }
        val privileged = loaded.permissions.filter { it.kind == LabManage.Kind.PRIVILEGED }
        val missing = runtime.filter { !it.granted && it.changeable }

        item(key = "summary") {
            LabNote(
                "${runtime.count { it.granted }}/${runtime.size} runtime permission(s) granted · " +
                    "${privileged.size} declared but only the shell can grant them.",
            )
        }
        if (missing.isNotEmpty()) {
            item(key = "grant-all") {
                Button(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            error = null
                            missing.forEach { permission ->
                                LabManage.setPermission(context, session.su, loaded.packageName, permission.name, true)
                            }
                            busy = false
                            nonce++
                        }
                    },
                ) { Text("Grant the ${missing.size} missing") }
            }
        }

        if (runtime.isNotEmpty()) {
            item(key = "runtime-title") { LabSection("Runtime permissions") }
            items(runtime, key = { "runtime:" + it.name }) { permission ->
                PermissionSwitch(permission, enabled = !busy, busy = false) { grant ->
                    scope.launch {
                        busy = true
                        error = null
                        if (!LabManage.setPermission(context, session.su, loaded.packageName, permission.name, grant)) {
                            error = "${permission.short}: the platform did not change it."
                        }
                        busy = false
                        nonce++
                    }
                }
            }
        }

        if (privileged.isNotEmpty()) {
            item(key = "priv-title") { LabSection("Granted by the shell") }
            items(privileged, key = { "priv:" + it.name }) { permission ->
                LabFact(permission.short, if (permission.granted) "granted" else "not granted · " + permission.protection)
            }
        }

        if (runtime.isEmpty() && privileged.isEmpty()) {
            item(key = "none") { LabNote("This app declares no runtime or shell-granted permissions.") }
        }
    }
}
