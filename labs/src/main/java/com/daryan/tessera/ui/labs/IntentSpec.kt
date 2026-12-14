// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.ComponentName
import android.content.Intent
import android.net.Uri

enum class IntentOperation(val label: String) { ACTIVITY("Activity"), BROADCAST("Broadcast") }

data class Extra(val key: String, val type: ExtraType, val value: String, val id: Int)

enum class ExtraType { STRING, INT, LONG, FLOAT, DOUBLE, BOOLEAN }

data class IntentFlag(val label: String, val value: Int)

/** The flags worth reaching for; an unnamed bit is a bit the form cannot show. */
val IntentFlags = listOf(
    IntentFlag("Clear top", Intent.FLAG_ACTIVITY_CLEAR_TOP),
    IntentFlag("Single top", Intent.FLAG_ACTIVITY_SINGLE_TOP),
    IntentFlag("Clear task", Intent.FLAG_ACTIVITY_CLEAR_TASK),
    IntentFlag("New document", Intent.FLAG_ACTIVITY_NEW_DOCUMENT),
    IntentFlag("No animation", Intent.FLAG_ACTIVITY_NO_ANIMATION),
    IntentFlag("Exclude from recents", Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
    IntentFlag("Grant read", Intent.FLAG_GRANT_READ_URI_PERMISSION),
    IntentFlag("Grant write", Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
)

/**
 * An intent as fields, with no form around it.
 *
 * The Intent editor's draft ([com.daryan.tessera.ui.labs.IntentDraft], in the launcher) and the
 * agent's `labs.intents` tool both build through this, so a hand-written intent and a
 * tool-written one resolve components, extras and flags the same way.
 */
data class IntentSpec(
    val operation: IntentOperation = IntentOperation.ACTIVITY,
    val action: String = "",
    val data: String = "",
    val type: String = "",
    val component: String = "",
    val packageName: String = "",
    val categories: String = "",
    val extras: List<Extra> = emptyList(),
    val flags: Set<Int> = emptySet(),
) {
    val broadcast: Boolean get() = operation == IntentOperation.BROADCAST

    fun sendable(): Boolean =
        action.isNotBlank() || data.isNotBlank() || component.isNotBlank() || packageName.isNotBlank()

    fun build(): Intent {
        val intent = Intent()
        if (action.isNotBlank()) intent.action = action.trim()
        if (data.isNotBlank()) intent.data = Uri.parse(data.trim())
        if (type.isNotBlank()) intent.type = type.trim()

        val namedPackage = packageName.trim()
        if (namedPackage.isNotEmpty()) intent.setPackage(namedPackage)

        val namedComponent = component.trim()
        if (namedComponent.isNotEmpty()) {
            // A bare class is paired with the package above rather than refused, and a leading
            // dot is expanded the way a manifest writes a class in its own package.
            val name = ComponentName.unflattenFromString(namedComponent)
                ?: namedPackage.takeIf { it.isNotEmpty() }?.let { pkg ->
                    val cls = if (namedComponent.startsWith(".")) pkg + namedComponent else namedComponent
                    ComponentName(pkg, cls)
                }
            name?.let { intent.component = it }
        }

        categories.split(',', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { intent.addCategory(it) }

        extras.forEach { extra ->
            if (extra.key.isBlank()) return@forEach
            // An extra that will not parse is left out rather than sent as the string that would
            // not parse: the app on the other side will not say it received the wrong type.
            when (extra.type) {
                ExtraType.STRING -> intent.putExtra(extra.key, extra.value)
                ExtraType.INT -> extra.value.trim().toIntOrNull()?.let { intent.putExtra(extra.key, it) }
                ExtraType.LONG -> extra.value.trim().toLongOrNull()?.let { intent.putExtra(extra.key, it) }
                ExtraType.FLOAT -> extra.value.trim().toFloatOrNull()?.let { intent.putExtra(extra.key, it) }
                ExtraType.DOUBLE -> extra.value.trim().toDoubleOrNull()?.let { intent.putExtra(extra.key, it) }
                ExtraType.BOOLEAN -> extra.value.trim().toBooleanStrictOrNull()?.let { intent.putExtra(extra.key, it) }
            }
        }

        flags.forEach { intent.addFlags(it) }
        return intent
    }

    companion object {
        /**
         * An intent URI as a spec, or null when it does not parse.
         *
         * `Intent.parseUri` only reads the intent scheme behind an `intent:` prefix; the bare
         * `#Intent;…;end` form that automation tools emit would otherwise load as a VIEW of the
         * whole string.
         */
        fun parse(uri: String): IntentSpec? {
            val text = uri.trim()
            val normalized = if (text.startsWith("#Intent;")) "intent:$text" else text
            val parsed = runCatching { Intent.parseUri(normalized, Intent.URI_INTENT_SCHEME) }.getOrNull()
                ?: return null
            val extras = mutableListOf<Extra>()
            parsed.extras?.keySet()?.forEach { key ->
                when (val value = parsed.extras?.get(key)) {
                    is String -> extras += Extra(key, ExtraType.STRING, value, extras.size + 1)
                    is Int -> extras += Extra(key, ExtraType.INT, value.toString(), extras.size + 1)
                    is Long -> extras += Extra(key, ExtraType.LONG, value.toString(), extras.size + 1)
                    is Float -> extras += Extra(key, ExtraType.FLOAT, value.toString(), extras.size + 1)
                    is Double -> extras += Extra(key, ExtraType.DOUBLE, value.toString(), extras.size + 1)
                    is Boolean -> extras += Extra(key, ExtraType.BOOLEAN, value.toString(), extras.size + 1)
                }
            }
            return IntentSpec(
                action = parsed.action.orEmpty(),
                data = parsed.dataString.orEmpty(),
                type = parsed.type.orEmpty(),
                packageName = parsed.`package`.orEmpty(),
                component = parsed.component?.flattenToString().orEmpty(),
                categories = parsed.categories?.joinToString(", ").orEmpty(),
                extras = extras,
                flags = IntentFlags.filter { parsed.flags and it.value != 0 }.map { it.value }.toSet(),
            )
        }
    }
}
