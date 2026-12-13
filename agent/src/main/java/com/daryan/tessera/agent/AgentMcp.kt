// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.container.ContainerPaths

/**
 * The one command a harness is configured to run. Tessera installs and configures no harness:
 * the user installs an agent in a terminal, the normal Linux way, and adds this stdio MCP server
 * in that agent's own settings. Any MCP-capable harness works, including one released after this
 * app, because the tools, instructions and skill all come from the app over the socket.
 */
const val MCP_SERVER = ContainerPaths.AGENT_GUEST + "/tessera-mcp"

/** Cuts output to what a screen can show without holding a whole build log. */
fun trimLog(text: String, limit: Int = 16_000): String =
    if (text.length <= limit) text else "… " + text.takeLast(limit)
