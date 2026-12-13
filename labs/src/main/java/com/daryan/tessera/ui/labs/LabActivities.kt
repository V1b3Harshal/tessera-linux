// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui.labs

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Every activity an app declares, and how to start the ones it keeps to itself.
 *
 * The manifest is public, so the list needs no privilege. Starting an activity the app marked
 * `exported="false"` does: the system starts it on the app's behalf when the assistant setting
 * points at it and a real `KEYCODE_ASSIST` is pressed. That swap is done through the shell,
 * which is the same identity hiding already writes settings with, and the values found there
 * are written down before the swap and put back after it - including after a crash, from the
 * backup kept in prefs.
 */
object LabActivities {
    private const val ASSIST_KEYCODE = 219
    private const val ASSIST_WINDOW_MS = 2_000L
    private const val KEY_ASSISTANT = "assistant"
    private const val KEY_VOICE = "voice_interaction_service"
    private const val PREF_BACKUP = "activities_assistant_backup"
    private const val PREF_SAVED = "activities_saved"
    private const val FIELD = "\u001f"
    private const val NOTHING = "\u0000"

    data class Activity(
        val packageName: String,
        val name: String,
        val label: String?,
        val exported: Boolean,
        val launcher: Boolean,
    ) {
        val component: ComponentName get() = ComponentName(packageName, name)
        val key: String get() = "$packageName/$name"
        val shortName: String get() = name.substringAfterLast('.')
        val title: String get() = label ?: shortName
    }

    enum class Outcome { STARTED, ELEVATED, NO_SHELL, REFUSED }

    data class AppEntry(val packageName: String, val label: String, val count: Int)

    /** The apps that declare at least one activity, which is every app worth listing here. */
    suspend fun apps(context: Context): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val installed = pm.getInstalledPackages(PackageManager.GET_ACTIVITIES)
        installed.filter { !it.activities.isNullOrEmpty() }.mapNotNull { info ->
            val ai = info.applicationInfo ?: return@mapNotNull null
            AppEntry(
                packageName = info.packageName,
                label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(info.packageName),
                count = info.activities?.size ?: 0,
            )
        }.sortedBy { it.label.lowercase() }
    }

    /** The activities of one app, most reachable first. */
    suspend fun list(context: Context, packageName: String): List<Activity> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val info = runCatching { pm.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES) }.getOrNull()
            ?: return@withContext emptyList()
        val launcher = runCatching { pm.getLaunchIntentForPackage(packageName)?.component?.className }.getOrNull()
        val appLabel = info.applicationInfo?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() }
        // A package can list the same component more than once - an app split across APKs does -
        // and two rows with one key crash the list, so the component is the identity here.
        info.activities.orEmpty().map { declared -> activity(pm, declared, launcher, appLabel) }
            .distinctBy { it.key }
            .sortedWith(
                compareByDescending<Activity> { it.launcher }
                    .thenByDescending { it.exported }
                    .thenBy { it.name.lowercase() },
            )
    }

    private fun activity(
        pm: PackageManager,
        declared: ActivityInfo,
        launcher: String?,
        appLabel: String?,
    ): Activity = Activity(
        packageName = declared.packageName ?: "",
        name = declared.name ?: "",
        label = runCatching { declared.loadLabel(pm)?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != declared.name && it != appLabel },
        exported = declared.exported,
        launcher = declared.name == launcher,
    )

    suspend fun one(context: Context, packageName: String, name: String): Activity? =
        list(context, packageName).firstOrNull { it.name == name }

    // ---- starting ----------------------------------------------------------------

    suspend fun launch(context: Context, su: String?, activity: Activity): Outcome =
        if (activity.exported || activity.launcher) {
            val intent = Intent().setComponent(activity.component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(intent) }.isSuccess) Outcome.STARTED
            else elevate(context, su, activity.component)
        } else {
            elevate(context, su, activity.component)
        }

    suspend fun launch(context: Context, su: String?, intent: Intent): Outcome {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(intent) }.isSuccess) return Outcome.STARTED
        val component = intent.component ?: return Outcome.REFUSED
        return elevate(context, su, component)
    }

    /** A broadcast worth sending by hand is usually addressed at a receiver apps cannot reach. */
    suspend fun broadcast(context: Context, su: String?, intent: Intent): Outcome {
        val args = intentArguments(intent).joinToString(" ") { Lab.quote(it) }
        if (Lab.exec(context, su, "am broadcast $args; echo sent") != null) return Outcome.STARTED
        return if (runCatching { context.sendBroadcast(intent) }.isSuccess) Outcome.STARTED else Outcome.REFUSED
    }

    /**
     * Points the assistant at [component], presses the assist key, then puts it back.
     *
     * The restore is in the same shell script, so it runs even if this process dies while the
     * key press is settling; the prefs backup is the second line of defence for the shell
     * dying too, and [restorePending] reads it when Labs opens.
     */
    private suspend fun elevate(context: Context, su: String?, component: ComponentName): Outcome {
        writeBackup(context, readAssistant(context, su), readVoice(context, su))
        val target = component.flattenToString()
        val script = buildString {
            append("A=\$(settings get secure $KEY_ASSISTANT)\n")
            append("V=\$(settings get secure $KEY_VOICE)\n")
            append("settings put secure $KEY_ASSISTANT ${Lab.quote(target)}\n")
            append("settings put secure $KEY_VOICE ''\n")
            append("input keyevent $ASSIST_KEYCODE\n")
            append("sleep ${ASSIST_WINDOW_MS / 1000}\n")
            append("if [ \"\$A\" = null ]; then settings delete secure $KEY_ASSISTANT; ")
            append("else settings put secure $KEY_ASSISTANT \"\$A\"; fi\n")
            append("if [ \"\$V\" = null ]; then settings delete secure $KEY_VOICE; ")
            append("else settings put secure $KEY_VOICE \"\$V\"; fi\n")
            append("echo elevated")
        }
        val ran = Lab.exec(context, su, script)
        clearBackup(context)
        return when {
            ran == null -> Outcome.NO_SHELL
            ran.out.contains("elevated") -> Outcome.ELEVATED
            else -> Outcome.REFUSED
        }
    }

    /** Puts the assistant back after a launch whose process did not finish. */
    suspend fun restorePending(context: Context, su: String?) {
        val backup = readBackup(context) ?: return
        val (assistant, voice) = backup
        val script = buildString {
            append(put(KEY_ASSISTANT, assistant))
            append(put(KEY_VOICE, voice))
        }
        if (Lab.exec(context, su, script) != null) clearBackup(context)
    }

    private fun put(key: String, value: String?): String =
        if (value == null) "settings delete secure $key\n" else "settings put secure $key ${Lab.quote(value)}\n"

    private suspend fun readAssistant(context: Context, su: String?): String? =
        Lab.setting(context, su, "secure", KEY_ASSISTANT)?.takeIf { it != "null" }

    private suspend fun readVoice(context: Context, su: String?): String? =
        Lab.setting(context, su, "secure", KEY_VOICE)?.takeIf { it != "null" }

    private fun writeBackup(context: Context, assistant: String?, voice: String?) {
        Lab.prefs(context).edit()
            .putString(PREF_BACKUP, (assistant ?: NOTHING) + FIELD + (voice ?: NOTHING))
            .commit()
    }

    private fun readBackup(context: Context): Pair<String?, String?>? {
        val raw = Lab.prefs(context).getString(PREF_BACKUP, null) ?: return null
        val parts = raw.split(FIELD)
        if (parts.size != 2) return null
        fun value(part: String) = part.takeIf { it != NOTHING }
        return value(parts[0]) to value(parts[1])
    }

    private fun clearBackup(context: Context) {
        Lab.prefs(context).edit().remove(PREF_BACKUP).apply()
    }

    // ---- the intent builder -------------------------------------------------------

    /** The `am` command line for an intent, every extra carrying its own type. */
    fun intentArguments(intent: Intent): List<String> = buildList {
        fun pair(flag: String, value: String) {
            add(flag)
            add(value)
        }

        fun triple(flag: String, key: String, value: String) {
            add(flag)
            add(key)
            add(value)
        }

        intent.action?.takeIf { it.isNotEmpty() }?.let { pair("-a", it) }
        intent.dataString?.let { pair("-d", it) }
        intent.type?.let { pair("-t", it) }
        intent.component?.let { pair("-n", it.flattenToString()) }
        intent.categories?.forEach { pair("-c", it) }
        if (intent.flags != 0) pair("-f", intent.flags.toString())

        intent.extras?.let { extras ->
            extras.keySet().forEach { key ->
                when (val value = extras.get(key)) {
                    is String -> triple("--es", key, value)
                    is Boolean -> triple("--ez", key, value.toString())
                    is Int -> triple("--ei", key, value.toString())
                    is Long -> triple("--el", key, value.toString())
                    is Float -> triple("--ef", key, value.toString())
                    is Double -> triple("--ed", key, value.toString())
                }
            }
        }
    }

    data class Target(val label: String, val packageName: String)

    /** The exact `am` line an intent becomes, quoted the way the shell needs it. */
    fun command(intent: Intent, broadcast: Boolean): String {
        val args = intentArguments(intent).joinToString(" ") { Lab.quote(it) }
        return "am " + (if (broadcast) "broadcast" else "start") + " " + args
    }

    /** What [intent] reaches, asked of the package manager rather than guessed. */
    fun targets(context: Context, intent: Intent, broadcast: Boolean): List<Target> = runCatching {
        val pm = context.packageManager
        val infos = if (broadcast) {
            pm.queryBroadcastReceivers(intent, 0).mapNotNull { it.activityInfo }
        } else {
            pm.queryIntentActivities(intent, 0).mapNotNull { it.activityInfo }
        }
        infos.map { info ->
            Target(
                label = runCatching { info.loadLabel(pm).toString() }.getOrDefault(info.name),
                packageName = info.packageName,
            )
        }.distinctBy { it.packageName + "/" + it.label }
    }.getOrDefault(emptyList())

    // ---- saved activities ---------------------------------------------------------

    fun savedKeys(context: Context): Set<String> =
        Lab.prefs(context).getStringSet(PREF_SAVED, emptySet()).orEmpty().toSet()

    fun toggleSaved(context: Context, activity: Activity): Set<String> {
        val keys = savedKeys(context).toMutableSet()
        if (!keys.add(activity.key)) keys.remove(activity.key)
        Lab.prefs(context).edit().putStringSet(PREF_SAVED, keys).apply()
        return keys
    }

    fun removeSaved(context: Context, key: String): Set<String> {
        val keys = savedKeys(context).toMutableSet()
        keys.remove(key)
        Lab.prefs(context).edit().putStringSet(PREF_SAVED, keys).apply()
        return keys
    }

    /** The saved keys read back as activities, because the export flag lives in the manifest. */
    suspend fun saved(context: Context): List<Activity> = withContext(Dispatchers.IO) {
        savedKeys(context).mapNotNull { key ->
            one(context, key.substringBefore('/'), key.substringAfter('/'))
        }.sortedBy { it.title.lowercase() }
    }
}
