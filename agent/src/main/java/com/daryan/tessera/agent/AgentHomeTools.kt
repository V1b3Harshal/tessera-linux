// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject

/** The launcher's home: its tabs, what is pinned and what is in Favorites. */
internal fun registerHomeTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val container = bridge.container

    // ---- the launcher's home --------------------------------------------------------------

    add(
        "home.tabs",
        "ui",
        "Read the home layout",
        "The tabs the user made (name and apps in each), plus the apps pinned to every tab and the ones in Favorites. The built-in tabs are not listed; see apps.list for every app id.",
        objectSchema(JSONObject()),
        readOnly = true,
    ) { _, _ ->
        val store = container.tabStore
        JSONObject()
            .put("tabs", JSONArray(store.tabs.value.map { tab ->
                JSONObject().put("name", tab.name).put("apps", JSONArray(tab.appIds))
            }))
            .put("pinned", JSONArray(store.pinned.value))
            .put("favorites", JSONArray(store.favorites.value))
    }

    add(
        "home.tabs.save",
        "ui",
        "Save a home tab",
        "Creates a home tab, or replaces the apps in one with the same name. Names are unique and blank names are ignored. Use apps.list for ids.",
        objectSchema(
            JSONObject()
                .put("name", stringProperty("The tab's name."))
                .put("apps", arrayProperty("App ids in this tab; an empty list leaves it empty.")),
            required = listOf("name", "apps"),
        ),
    ) { args, _ ->
        val name = args.requireString("name").trim()
        if (name.isEmpty()) throw IllegalArgumentException("name is empty")
        val array = args.optJSONArray("apps") ?: throw IllegalArgumentException("apps must be an array")
        val ids = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        container.tabStore.save(name, ids)
        JSONObject().put("ok", true).put("name", name).put("apps", JSONArray(ids))
    }

    add(
        "home.tabs.delete",
        "ui",
        "Delete a home tab",
        "Removes one of the tabs the user made. The apps themselves are untouched.",
        objectSchema(
            JSONObject().put("name", stringProperty("The tab name from home.tabs.")),
            required = listOf("name"),
        ),
        destructive = true,
    ) { args, _ ->
        val name = args.requireString("name")
        container.tabStore.remove(name)
        JSONObject().put("ok", true).put("name", name)
    }

    add(
        "home.pin",
        "ui",
        "Pin apps to every tab",
        "Replaces the pinned app list, so the chosen apps sit at the top of every home tab. An empty list unpins everything.",
        objectSchema(JSONObject().put("apps", arrayProperty("App ids to pin; empty clears the list."))),
    ) { args, _ ->
        val array = args.optJSONArray("apps") ?: throw IllegalArgumentException("apps must be an array")
        val ids = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        container.tabStore.setPinned(ids)
        JSONObject().put("ok", true).put("pinned", JSONArray(ids))
    }

    add(
        "home.favorite",
        "ui",
        "Choose Favorites",
        "Replaces the apps in the Favorites tab. An empty list empties it.",
        objectSchema(JSONObject().put("apps", arrayProperty("App ids to favorite; empty clears the list."))),
    ) { args, _ ->
        val array = args.optJSONArray("apps") ?: throw IllegalArgumentException("apps must be an array")
        val ids = (0 until array.length()).map { array.optString(it) }.filter { it.isNotBlank() }
        container.tabStore.setFavorites(ids)
        JSONObject().put("ok", true).put("favorites", JSONArray(ids))
    }
}
