// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.common

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * A settings row that is its own switch: the whole row toggles, and the switch shows the state.
 *
 * Lives in `ui/common` because the side menu and the Labs screens kept their own copies; one
 * copy means the row's touch target and disabled look cannot drift between destinations.
 */
@Composable
fun SwitchRow(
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
        icon = { Switch(checked = checked, onCheckedChange = onChecked, enabled = enabled) },
        selected = false,
        onClick = { if (enabled) onChecked(!checked) },
        modifier = Modifier.padding(horizontal = 12.dp),
    )
}
