// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import com.daryan.tessera.core.BackendMode
import com.daryan.tessera.LauncherViewModel
import com.daryan.tessera.container.HostStatus
import com.daryan.tessera.container.InstallState
import com.daryan.tessera.container.Privilege
import com.daryan.tessera.container.ReadinessSnapshot

/** Everything Setup shows. */
data class SetupState(
    val status: HostStatus?,
    val mode: BackendMode,
    val install: InstallState,
    val removingLinux: Boolean,
    val linuxTools: LauncherViewModel.LinuxToolState,
    val diagnosticsEnabled: Boolean,
    val readiness: ReadinessSnapshot?,
    val diagnosticsStatus: LauncherViewModel.DiagnosticsStatus,
    val mcp: Boolean,
    val backup: LauncherViewModel.BackupProgress?,
    val privilege: Privilege.Status?,
    val phoneStorageApps: Int,
    val storagePermission: Boolean,
)

/** What Setup can do. Every lambda keeps the exact type it had as a parameter. */
data class SetupActions(
    val onMode: (BackendMode) -> Unit,
    val onRefresh: () -> Unit,
    val onInstall: () -> Unit,
    val onCancelInstall: () -> Unit,
    val onLiftPhantomLimit: () -> Unit,
    val onRemoveLinux: (Boolean) -> Unit,
    val onOpenLinuxUpdater: () -> Unit = {},
    val onRefreshLinuxTools: () -> Unit = {},
    val onInstallLinuxTool: (String, Boolean) -> Unit = { _, _ -> },
    val onDiagnostics: (Boolean) -> Unit,
    val onCopyDiagnostics: () -> Unit,
    val onRefreshDiagnostics: () -> Unit = {},
    val onMcp: (Boolean) -> Unit = {},
    val onShowIntro: () -> Unit,
    val onBackup: () -> Unit = {},
    val onRestore: (android.net.Uri) -> Unit = {},
    val onPickFile: () -> Unit = {},
    val onAllowShizuku: () -> Unit = {},
    val onSharePhoneStorage: () -> Unit = {},
    val onRequestStoragePermission: () -> Unit = {},
)
