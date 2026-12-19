// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONObject

internal class ToolRegistrar(private val bridge: AgentBridge) {
    operator fun invoke(
        name: String,
        group: String,
        title: String,
        description: String,
        input: JSONObject,
        readOnly: Boolean = false,
        destructive: Boolean = !readOnly,
        escalates: (JSONObject) -> Boolean = { false },
        capability: String = "",
        sensitive: Boolean = false,
        approval: String? = null,
        requires: ToolRequirement = ToolRequirement.None,
        handler: suspend (JSONObject, AgentCall) -> Any?,
    ) = bridge.registry.register(
        AgentTool(
            name, group, title, description, input,
            readOnly = readOnly, destructive = destructive, escalates = escalates,
            capability = capability, sensitive = sensitive, approval = approval,
            requires = requires, handler = handler,
        ),
    )
}
