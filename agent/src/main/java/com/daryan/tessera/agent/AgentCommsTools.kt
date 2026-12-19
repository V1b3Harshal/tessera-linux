// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import com.daryan.tessera.core.shellQuote
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Audio streams `cmd audio` accepts; 3 is music, 0 voice, 2 ring, 5 notification. */
internal val AUDIO_STREAMS = 0..10
internal val RINGER_MODES = listOf("normal", "silent", "vibrate")
internal val DND_MODES = listOf("off", "priority", "none", "alarms")
internal val MEDIA_ACTIONS = listOf(
    "play", "pause", "play-pause", "mute", "stop", "next", "previous",
    "rewind", "record", "fast-forward", "headsethook",
)
internal val SHADE_PANELS = listOf("notifications", "quick_settings", "collapsed")

internal fun ringerSettingFor(mode: String): Int = when (mode.lowercase()) {
    "silent" -> 0
    "vibrate" -> 1
    "normal" -> 2
    else -> throw IllegalArgumentException("mode must be one of $RINGER_MODES")
}

internal fun ringerCommandFor(mode: String): String = when (mode.lowercase()) {
    "silent" -> "SILENT"
    "vibrate" -> "VIBRATE"
    "normal" -> "NORMAL"
    else -> throw IllegalArgumentException("mode must be one of $RINGER_MODES")
}

/** Maps `settings get global mode_ringer` (0 silent, 1 vibrate, 2 normal) to the mode name. */
internal fun parseRingerMode(text: String): String? = when (text.trim().toIntOrNull()) {
    0 -> "silent"
    1 -> "vibrate"
    2 -> "normal"
    else -> null
}

internal fun validateDndMode(raw: String): String {
    val mode = raw.trim().lowercase()
    if (mode !in DND_MODES) throw IllegalArgumentException("mode must be one of $DND_MODES")
    return mode
}

/** Maps `settings get global zen_mode` (0 off, 1 priority, 2 none, 3 alarms) to the mode name. */
internal fun parseZenMode(text: String): String? = when (text.trim().toIntOrNull()) {
    0 -> "off"
    1 -> "priority"
    2 -> "none"
    3 -> "alarms"
    else -> null
}

internal fun validateStream(raw: Int): Int {
    if (raw !in AUDIO_STREAMS) throw IllegalArgumentException("stream must be ${AUDIO_STREAMS.first} to ${AUDIO_STREAMS.last}")
    return raw
}

internal data class VolumeSnapshot(val stream: Int, val level: Int, val min: Int, val max: Int, val muted: Boolean)

internal fun buildVolumeProbeScript(stream: Int): String = listOf(
    "printf 'volume='; cmd audio get-stream-volume $stream",
    "printf 'max='; cmd audio get-max-volume $stream",
    "printf 'min='; cmd audio get-min-volume $stream",
    "printf 'mute='; cmd audio is-stream-mute $stream",
).joinToString("\n")

/**
 * Reads the four `cmd audio` lines (`volume=... -> 7`, `max=... -> 15`, `min=... -> 0`,
 * `mute=false`). Returns null unless all four parse, so a write never verifies against a
 * partially printed probe.
 */
internal fun parseVolumeSnapshot(text: String, stream: Int): VolumeSnapshot? {
    fun value(prefix: String): String? = text.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("$prefix=") }
        ?.substringAfter("=")
        ?.substringAfterLast("->")
        ?.trim()

    val level = value("volume")?.toIntOrNull() ?: return null
    val max = value("max")?.toIntOrNull() ?: return null
    val min = value("min")?.toIntOrNull() ?: return null
    val muted = when (value("mute")?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> return null
    }
    return VolumeSnapshot(stream, level, min, max, muted)
}

private suspend fun readAudioVolume(shell: PrivilegedShell, stream: Int): VolumeSnapshot {
    val text = shell.out(buildVolumeProbeScript(stream))
    return parseVolumeSnapshot(text, stream)
        ?: throw IllegalStateException("cmd audio did not report stream $stream volume: ${text.trim().take(300)}")
}

internal fun parseBluetoothSetting(text: String): Boolean? = when (text.trim()) {
    "1" -> true
    "0" -> false
    else -> null
}

internal fun parseNfcStatus(text: String): Boolean? {
    val match = Regex("""(?i)\bnfc\b[^\n]*\b(enabled|disabled)\b""").find(text) ?: return null
    return match.groupValues[1].equals("enabled", ignoreCase = true)
}

internal data class ClockSnapshot(
    val epochSeconds: Long,
    val iso: String,
    val timeZone: String,
    val autoTime: Boolean?,
    val autoTimeZone: Boolean?,
)

internal fun parseClockStatus(text: String): ClockSnapshot? {
    val fields = LinkedHashMap<String, String>()
    text.lineSequence().forEach { line ->
        val index = line.indexOf('=')
        if (index <= 0) return@forEach
        val key = line.substring(0, index).trim()
        if (Regex("[A-Za-z][A-Za-z0-9]*").matches(key)) {
            fields[key] = line.substring(index + 1).trim()
        }
    }
    val epoch = fields["epoch"]?.toLongOrNull() ?: return null
    fun bool(key: String): Boolean? = when (fields[key]?.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
    return ClockSnapshot(
        epochSeconds = epoch,
        iso = fields["iso"].orEmpty(),
        timeZone = fields["timezone"].orEmpty(),
        autoTime = bool("autoTime"),
        autoTimeZone = bool("autoTimeZone"),
    )
}

internal fun validateTimeZone(raw: String): String {
    val zone = raw.trim()
    if (zone.length > 64 || !Regex("""[A-Za-z][A-Za-z0-9_+-]*(/[A-Za-z0-9_+-]+){0,3}""").matches(zone)) {
        throw IllegalArgumentException("timezone must be an Olson id like Asia/Kolkata or UTC")
    }
    return zone
}

internal fun parseMediaSessions(text: String): List<String> {
    val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val header = lines.indexOfFirst { it.startsWith("Sessions", ignoreCase = true) }
    val body = if (header >= 0) lines.drop(header + 1) else lines
    return body.filterNot { it.equals("Sessions:", ignoreCase = true) }
}

private fun parseEnabledWord(text: String): Boolean? = when (text.trim().lowercase()) {
    "true", "1" -> true
    "false", "0" -> false
    else -> null
}

private fun longProperty(description: String) = JSONObject().put("type", "integer").put("description", description)

/**
 * Comms and clock recipes over the `cmd` services this phone exposes: ringer, DND, volume,
 * airplane, Bluetooth, NFC, media keys, the notification shade and time/timezone controls.
 * Every write reads the state back before reporting success and names the route and identity
 * that ran it.
 */
internal fun registerCommsTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val shell = PrivilegedShell(bridge)
    val priv = ToolRequirement(privilege = true)
    fun cmd(service: String) = ToolRequirement(privilege = true, cmdService = service)
    fun result(route: String) = JSONObject().put("route", route).put("identity", shell.identity)

    // ---- ringer -----------------------------------------------------------------------------

    add(
        "comms.ringer.get",
        "comms",
        "Read the ringer mode",
        "Reads `settings get global mode_ringer` and maps it to normal, silent or vibrate.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ ->
        val raw = shell.out("settings get global mode_ringer").trim()
        val value = raw.toIntOrNull() ?: throw IllegalStateException("mode_ringer is not numeric: ${raw.take(80)}")
        val mode = parseRingerMode(raw) ?: throw IllegalStateException("unknown mode_ringer value $value")
        result("settings get global mode_ringer").put("mode", mode).put("settingValue", value)
    }

    add(
        "comms.ringer.set",
        "comms",
        "Set the ringer mode",
        "Runs `cmd audio set-ringer-mode NORMAL|SILENT|VIBRATE`, then reads `settings get global mode_ringer` until it reports the requested mode.",
        objectSchema(
            JSONObject().put("mode", stringProperty("Ringer mode.", RINGER_MODES)),
            required = listOf("mode"),
        ),
        requires = cmd("audio"),
    ) { args, _ ->
        val mode = args.requireString("mode").trim().lowercase()
        val setting = ringerSettingFor(mode)
        shell.exec("cmd audio set-ringer-mode ${shellQuote(ringerCommandFor(mode))}")
        var raw = ""
        var got: String? = null
        for (attempt in 0 until 20) {
            raw = shell.out("settings get global mode_ringer").trim()
            got = parseRingerMode(raw)
            if (got == mode) break
            delay(150)
        }
        if (got != mode) {
            throw IllegalStateException("ringer mode did not reach $mode (mode_ringer=$raw)")
        }
        result("cmd audio set-ringer-mode").put("mode", mode).put("settingValue", setting)
    }

    // ---- do not disturb ---------------------------------------------------------------------

    add(
        "comms.dnd.get",
        "comms",
        "Read Do Not Disturb",
        "Reads `settings get global zen_mode`: off (0), priority (1), none (2) or alarms (3).",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ ->
        val raw = shell.out("settings get global zen_mode").trim()
        val value = raw.toIntOrNull() ?: throw IllegalStateException("zen_mode is not numeric: ${raw.take(80)}")
        val mode = parseZenMode(raw) ?: throw IllegalStateException("unknown zen_mode value $value")
        result("settings get global zen_mode").put("mode", mode).put("settingValue", value)
    }

    add(
        "comms.dnd.set",
        "comms",
        "Set Do Not Disturb",
        "Runs `cmd notification set_dnd off|priority|none|alarms`, then reads `settings get global zen_mode` until it matches.",
        objectSchema(
            JSONObject().put("mode", stringProperty("DND mode: off, priority, none (total silence) or alarms.", DND_MODES)),
            required = listOf("mode"),
        ),
        requires = cmd("notification"),
    ) { args, _ ->
        val mode = validateDndMode(args.requireString("mode"))
        shell.exec("cmd notification set_dnd ${shellQuote(mode)}")
        var raw = ""
        var got: String? = null
        for (attempt in 0 until 20) {
            raw = shell.out("settings get global zen_mode").trim()
            got = parseZenMode(raw)
            if (got == mode) break
            delay(150)
        }
        if (got != mode) {
            throw IllegalStateException("zen_mode did not reach $mode (zen_mode=$raw)")
        }
        result("cmd notification set_dnd").put("mode", mode).put("settingValue", raw.toIntOrNull())
    }

    // ---- volume -----------------------------------------------------------------------------

    add(
        "comms.volume.get",
        "comms",
        "Read a stream's volume",
        "Reads one audio stream through `cmd audio` (`get-stream-volume`, `get-max-volume`, `get-min-volume`, `is-stream-mute`). Streams follow AudioManager.STREAM_*: 0 voice, 2 ring, 3 music (default), 5 notification.",
        objectSchema(
            JSONObject().put("stream", integerProperty("Audio stream id, 0 to 10 (default 3 music).", 3)),
        ),
        readOnly = true,
        requires = cmd("audio"),
    ) { args, _ ->
        val stream = validateStream(args.optInt("stream", 3))
        val snapshot = readAudioVolume(shell, stream)
        result("cmd audio get-stream-volume").put("stream", stream).put("level", snapshot.level)
            .put("min", snapshot.min).put("max", snapshot.max).put("muted", snapshot.muted)
    }

    add(
        "comms.volume.set",
        "comms",
        "Set a stream's volume",
        "Sets one audio stream with `cmd audio set-volume <stream> <index>` within the stream's min..max, then reads the stream back until it reports the requested level.",
        objectSchema(
            JSONObject()
                .put("stream", integerProperty("Audio stream id, 0 to 10 (default 3 music).", 3))
                .put("level", integerProperty("Target volume index within the stream's min..max.")),
            required = listOf("level"),
        ),
        requires = cmd("audio"),
    ) { args, _ ->
        val stream = validateStream(args.optInt("stream", 3))
        if (!args.has("level")) throw IllegalArgumentException("level is required")
        val rawLevel = args.opt("level")
        if (rawLevel !is Number) throw IllegalArgumentException("level must be a number")
        val level = rawLevel.toInt()
        val before = readAudioVolume(shell, stream)
        if (level !in before.min..before.max) {
            throw IllegalArgumentException("level must be between ${before.min} and ${before.max} for stream $stream")
        }
        shell.exec("cmd audio set-volume $stream $level")
        var after = before
        for (attempt in 0 until 12) {
            after = readAudioVolume(shell, stream)
            if (after.level == level) break
            delay(120)
        }
        if (after.level != level) {
            throw IllegalStateException("stream $stream volume is ${after.level}, wanted $level")
        }
        result("cmd audio set-volume").put("stream", stream).put("level", after.level)
            .put("previousLevel", before.level).put("min", after.min).put("max", after.max)
            .put("muted", after.muted)
    }

    // ---- airplane / radios ------------------------------------------------------------------

    add(
        "comms.airplane.get",
        "comms",
        "Read airplane mode",
        "Reads `cmd connectivity airplane-mode`, which answers enabled or disabled.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("connectivity"),
    ) { _, _ ->
        val raw = shell.out("cmd connectivity airplane-mode")
        val enabled = parseAirplane(raw)
            ?: throw IllegalStateException("cmd connectivity airplane-mode did not answer enabled/disabled: ${raw.trim().take(160)}")
        result("cmd connectivity airplane-mode").put("enabled", enabled)
    }

    add(
        "comms.airplane.set",
        "comms",
        "Set airplane mode",
        "Runs `cmd connectivity airplane-mode enable|disable` and polls the query form until the phone reports the requested state. Turning airplane mode on drops Wi-Fi and cellular until it is turned off.",
        objectSchema(
            JSONObject().put("enabled", booleanProperty("Turn airplane mode on (true) or off (false).")),
            required = listOf("enabled"),
        ),
        requires = cmd("connectivity"),
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        shell.exec("cmd connectivity airplane-mode ${if (enabled) "enable" else "disable"}")
        var raw = ""
        var got: Boolean? = null
        for (attempt in 0 until 15) {
            raw = shell.out("cmd connectivity airplane-mode")
            got = parseAirplane(raw)
            if (got == enabled) break
            delay(150)
        }
        if (got != enabled) {
            throw IllegalStateException("airplane mode did not reach ${if (enabled) "enabled" else "disabled"} (answer: ${raw.trim().take(80)})")
        }
        result("cmd connectivity airplane-mode").put("enabled", got)
    }

    add(
        "comms.bluetooth.get",
        "comms",
        "Read Bluetooth state",
        "Reads `settings get global bluetooth_on` (1 enabled, 0 disabled).",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("bluetooth_manager"),
    ) { _, _ ->
        val raw = shell.out("settings get global bluetooth_on").trim()
        val enabled = parseBluetoothSetting(raw)
            ?: throw IllegalStateException("bluetooth_on did not report 0 or 1: ${raw.take(80)}")
        result("settings get global bluetooth_on").put("enabled", enabled)
    }

    add(
        "comms.bluetooth.set",
        "comms",
        "Turn Bluetooth on or off",
        "Runs `cmd bluetooth_manager enable|disable`, then waits for `settings get global bluetooth_on` to reach the requested state.",
        objectSchema(
            JSONObject().put("enabled", booleanProperty("Turn Bluetooth on (true) or off (false).")),
            required = listOf("enabled"),
        ),
        requires = cmd("bluetooth_manager"),
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        shell.exec("cmd bluetooth_manager ${if (enabled) "enable" else "disable"}")
        var raw = ""
        var got: Boolean? = null
        for (attempt in 0 until 25) {
            raw = shell.out("settings get global bluetooth_on").trim()
            got = parseBluetoothSetting(raw)
            if (got == enabled) break
            delay(300)
        }
        if (got != enabled) {
            throw IllegalStateException("bluetooth_on did not reach ${if (enabled) "1" else "0"} (got ${raw.take(40)})")
        }
        result("cmd bluetooth_manager").put("enabled", got)
    }

    add(
        "comms.nfc.get",
        "comms",
        "Read NFC state",
        "Reads `cmd nfc status`, which answers Nfc is enabled or disabled.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("nfc"),
    ) { _, _ ->
        val raw = shell.out("cmd nfc status")
        val enabled = parseNfcStatus(raw)
            ?: throw IllegalStateException("cmd nfc status did not report enabled/disabled: ${raw.trim().take(160)}")
        result("cmd nfc status").put("enabled", enabled)
    }

    add(
        "comms.nfc.set",
        "comms",
        "Turn NFC on or off",
        "Runs `cmd nfc enable-nfc` or `disable-nfc`, then polls `cmd nfc status` until it reports the requested state.",
        objectSchema(
            JSONObject().put("enabled", booleanProperty("Turn NFC on (true) or off (false).")),
            required = listOf("enabled"),
        ),
        requires = cmd("nfc"),
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        shell.exec("cmd nfc ${if (enabled) "enable-nfc" else "disable-nfc"}")
        var raw = ""
        var got: Boolean? = null
        for (attempt in 0 until 15) {
            raw = shell.out("cmd nfc status")
            got = parseNfcStatus(raw)
            if (got == enabled) break
            delay(200)
        }
        if (got != enabled) {
            throw IllegalStateException("NFC did not reach ${if (enabled) "enabled" else "disabled"} (status: ${raw.trim().take(80)})")
        }
        result("cmd nfc status").put("enabled", got)
    }

    // ---- media and status bar ---------------------------------------------------------------

    add(
        "comms.media.dispatch",
        "comms",
        "Send a media key",
        "Runs `cmd media_session dispatch <action>` for play, pause, play-pause, mute, stop, next, previous, rewind, record, fast-forward or headsethook.",
        objectSchema(
            JSONObject().put("action", stringProperty("Media key to dispatch.", MEDIA_ACTIONS)),
            required = listOf("action"),
        ),
        requires = cmd("media_session"),
    ) { args, _ ->
        val action = args.requireString("action").trim().lowercase()
        if (action !in MEDIA_ACTIONS) throw IllegalArgumentException("action must be one of $MEDIA_ACTIONS")
        shell.exec("cmd media_session dispatch ${shellQuote(action)}")
        result("cmd media_session dispatch").put("action", action).put("dispatched", true)
    }

    add(
        "comms.media.sessions",
        "comms",
        "List media sessions",
        "Runs `cmd media_session list-sessions` and returns the session lines the phone lists.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = cmd("media_session"),
    ) { _, _ ->
        val sessions = parseMediaSessions(shell.out("cmd media_session list-sessions"))
        result("cmd media_session list-sessions").put("count", sessions.size)
            .put("sessions", JSONArray(sessions))
    }

    add(
        "comms.shade",
        "comms",
        "Control the notification shade",
        "Opens or closes the notification shade through `cmd statusbar`: notifications (expand-notifications), quick_settings (expand-settings) or collapsed (collapse).",
        objectSchema(
            JSONObject().put(
                "panel",
                stringProperty("Which shade state to request.", SHADE_PANELS),
            ),
            required = listOf("panel"),
        ),
        requires = cmd("statusbar"),
    ) { args, _ ->
        val panel = args.requireString("panel").trim().lowercase()
        val verb = when (panel) {
            "notifications" -> "expand-notifications"
            "quick_settings" -> "expand-settings"
            "collapsed" -> "collapse"
            else -> throw IllegalArgumentException("panel must be one of $SHADE_PANELS")
        }
        shell.exec("cmd statusbar $verb")
        result("cmd statusbar $verb").put("panel", panel).put("dispatched", true)
    }

    // ---- clock ------------------------------------------------------------------------------

    add(
        "clock.status",
        "clock",
        "Read clock and timezone state",
        "Reports the wall clock (`date +%s` and ISO local time), `persist.sys.timezone`, and whether automatic time and automatic timezone detection are on when the phone exposes time_detector and time_zone_detector.",
        objectSchema(JSONObject()),
        readOnly = true,
        requires = priv,
    ) { _, _ ->
        val services = bridge.profile.ensureFresh().services.toSet()
        val lines = ArrayList<String>()
        lines += "echo epoch=\$(date +%s)"
        lines += "echo iso=\$(date +%Y-%m-%dT%H:%M:%S%z)"
        lines += "echo timezone=\$(getprop persist.sys.timezone)"
        if ("time_detector" in services) {
            lines += "echo autoTime=\$(cmd time_detector is_auto_detection_enabled 2>/dev/null)"
        }
        if ("time_zone_detector" in services) {
            lines += "echo autoTimeZone=\$(cmd time_zone_detector is_auto_detection_enabled 2>/dev/null)"
        }
        val text = shell.out(lines.joinToString("\n"))
        val snapshot = parseClockStatus(text)
            ?: throw IllegalStateException("could not read clock state: ${text.trim().take(200)}")
        result("date + getprop").put("epochSeconds", snapshot.epochSeconds)
            .put("epochMs", snapshot.epochSeconds * 1000)
            .put("iso", snapshot.iso)
            .put("timeZone", snapshot.timeZone)
            .put("autoTime", snapshot.autoTime ?: JSONObject.NULL)
            .put("autoTimeZone", snapshot.autoTimeZone ?: JSONObject.NULL)
            .put("timeDetector", "time_detector" in services)
            .put("timeZoneDetector", "time_zone_detector" in services)
    }

    add(
        "clock.time.set",
        "clock",
        "Set the wall clock",
        "Runs `cmd alarm set-time <epochMs>` and reads `date +%s` back to confirm the clock landed within 5 seconds of the requested millisecond timestamp. Needs SET_TIME via root or the shell identity.",
        objectSchema(
            JSONObject().put("epochMs", longProperty("Target Unix time in milliseconds (2000-01-01 to 2100-01-01).")),
            required = listOf("epochMs"),
        ),
        requires = cmd("alarm"),
    ) { args, _ ->
        if (!args.has("epochMs")) throw IllegalArgumentException("epochMs is required")
        val epochMs = args.optLong("epochMs", -1L)
        if (epochMs !in 946_684_800_000L..4_102_444_800_000L) {
            throw IllegalArgumentException("epochMs must be between 946684800000 (2000) and 4102444800000 (2100)")
        }
        shell.exec("cmd alarm set-time $epochMs")
        var observed = 0L
        var drift = Long.MAX_VALUE
        for (attempt in 0 until 10) {
            observed = shell.out("date +%s").trim().toLongOrNull()
                ?: throw IllegalStateException("date +%s did not print seconds")
            drift = observed * 1000 - epochMs
            if (abs(drift) <= 5_000) break
            delay(150)
        }
        if (abs(drift) > 5_000) {
            throw IllegalStateException("clock read back ${observed}s, ${drift}ms from requested ${epochMs}ms")
        }
        result("cmd alarm set-time").put("epochMs", epochMs)
            .put("observedEpochSeconds", observed).put("driftMs", drift)
    }

    add(
        "clock.time.auto.set",
        "clock",
        "Toggle automatic time",
        "Runs `cmd time_detector set_auto_detection_enabled true|false` and polls `is_auto_detection_enabled` until it matches.",
        objectSchema(
            JSONObject().put("enabled", booleanProperty("Turn network automatic time on (true) or off (false).")),
            required = listOf("enabled"),
        ),
        requires = cmd("time_detector"),
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        val word = if (enabled) "true" else "false"
        shell.exec("cmd time_detector set_auto_detection_enabled $word")
        var raw = ""
        var got: Boolean? = null
        for (attempt in 0 until 12) {
            raw = shell.out("cmd time_detector is_auto_detection_enabled")
            got = parseEnabledWord(raw)
            if (got == enabled) break
            delay(150)
        }
        if (got != enabled) {
            throw IllegalStateException("automatic time did not reach $enabled (answer: ${raw.trim().take(80)})")
        }
        result("cmd time_detector").put("enabled", got)
    }

    add(
        "clock.timezone.set",
        "clock",
        "Set the timezone",
        "Runs `cmd alarm set-timezone <Olson id>` and polls `getprop persist.sys.timezone` until it reports the requested zone. With automatic timezone on, the detector may set it again later.",
        objectSchema(
            JSONObject().put("timezone", stringProperty("Olson timezone id, e.g. Asia/Kolkata or UTC.")),
            required = listOf("timezone"),
        ),
        requires = cmd("alarm"),
    ) { args, _ ->
        val zone = validateTimeZone(args.requireString("timezone"))
        shell.exec("cmd alarm set-timezone ${shellQuote(zone)}")
        var raw = ""
        for (attempt in 0 until 12) {
            raw = shell.out("getprop persist.sys.timezone").trim()
            if (raw == zone) break
            delay(150)
        }
        if (raw != zone) {
            throw IllegalStateException("timezone read back as '${raw.take(80)}', wanted $zone")
        }
        result("cmd alarm set-timezone").put("timezone", zone)
    }

    add(
        "clock.timezone.auto.set",
        "clock",
        "Toggle automatic timezone",
        "Runs `cmd time_zone_detector set_auto_detection_enabled true|false` and polls `is_auto_detection_enabled` until it matches.",
        objectSchema(
            JSONObject().put("enabled", booleanProperty("Turn automatic timezone on (true) or off (false).")),
            required = listOf("enabled"),
        ),
        requires = cmd("time_zone_detector"),
    ) { args, _ ->
        val enabled = args.optBoolean("enabled", false)
        val word = if (enabled) "true" else "false"
        shell.exec("cmd time_zone_detector set_auto_detection_enabled $word")
        var raw = ""
        var got: Boolean? = null
        for (attempt in 0 until 12) {
            raw = shell.out("cmd time_zone_detector is_auto_detection_enabled")
            got = parseEnabledWord(raw)
            if (got == enabled) break
            delay(150)
        }
        if (got != enabled) {
            throw IllegalStateException("automatic timezone did not reach $enabled (answer: ${raw.trim().take(80)})")
        }
        result("cmd time_zone_detector").put("enabled", got)
    }
}
