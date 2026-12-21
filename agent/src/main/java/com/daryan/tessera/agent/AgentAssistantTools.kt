// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.provider.Settings
import com.daryan.tessera.core.shellQuote
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

internal const val ASSISTANT_MAX_MARKS = 6
internal val ASSISTANT_MARK_STYLES = listOf("box", "circle", "arrow")

/** One mark from `assistant.point_out`: a ref from the last dump, a point, or explicit bounds. */
internal data class AssistantMark(
    val ref: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val bounds: UiBounds? = null,
    val label: String = "",
)

internal data class AssistantPointOutRequest(
    val marks: List<AssistantMark>,
    val style: String,
    val seconds: Int,
    val wait: Boolean,
)

internal enum class MarkState { PENDING, DONE, GONE }

internal fun parseAssistantMarks(args: JSONObject): List<AssistantMark> {
    val array = args.optJSONArray("marks") ?: return emptyList()
    if (array.length() > ASSISTANT_MAX_MARKS) {
        throw IllegalArgumentException("marks supports at most $ASSISTANT_MAX_MARKS items")
    }
    val out = ArrayList<AssistantMark>(array.length())
    for (i in 0 until array.length()) {
        val item = array.optJSONObject(i)
            ?: throw IllegalArgumentException("marks[$i] must be an object")
        val hasRef = item.has("ref") && !item.isNull("ref")
        val hasX = item.has("x") && !item.isNull("x")
        val hasY = item.has("y") && !item.isNull("y")
        val hasBounds = item.has("bounds") && !item.isNull("bounds")
        if (hasX != hasY) throw IllegalArgumentException("marks[$i]: x and y go together")
        val sources = listOf(hasRef, hasX, hasBounds).count { it }
        if (sources != 1) {
            throw IllegalArgumentException("marks[$i] needs exactly one of ref, x/y or bounds")
        }
        val label = item.optString("label", "").trim().also {
            if (it.length > 60) throw IllegalArgumentException("marks[$i].label must be at most 60 characters")
        }
        when {
            hasRef -> {
                val ref = (item.opt("ref") as? Number)?.toInt()
                    ?: throw IllegalArgumentException("marks[$i].ref must be a number")
                if (ref !in 1..100_000) throw IllegalArgumentException("marks[$i].ref must be 1 to 100000")
                out += AssistantMark(ref = ref, label = label)
            }
            hasX -> {
                val x = (item.opt("x") as? Number)?.toInt()
                    ?: throw IllegalArgumentException("marks[$i].x must be a number")
                val y = (item.opt("y") as? Number)?.toInt()
                    ?: throw IllegalArgumentException("marks[$i].y must be a number")
                if (x !in 0..10_000 || y !in 0..10_000) {
                    throw IllegalArgumentException("marks[$i]: x and y must be 0 to 10000")
                }
                out += AssistantMark(x = x, y = y, label = label)
            }
            else -> {
                val raw = item.optJSONArray("bounds")
                    ?: throw IllegalArgumentException("marks[$i].bounds must be [left, top, right, bottom]")
                if (raw.length() != 4) {
                    throw IllegalArgumentException("marks[$i].bounds must have 4 numbers")
                }
                val values = IntArray(4) { index ->
                    (raw.opt(index) as? Number)?.toInt()
                        ?: throw IllegalArgumentException("marks[$i].bounds[$index] must be a number")
                }
                if (values.any { it !in 0..10_000 }) {
                    throw IllegalArgumentException("marks[$i].bounds values must be 0 to 10000")
                }
                if (values[0] >= values[2] || values[1] >= values[3]) {
                    throw IllegalArgumentException("marks[$i].bounds needs left < right and top < bottom")
                }
                out += AssistantMark(
                    bounds = UiBounds(values[0], values[1], values[2], values[3]),
                    label = label,
                )
            }
        }
    }
    return out
}

internal fun parseAssistantOptions(args: JSONObject): List<String> {
    val array = args.optJSONArray("options") ?: return emptyList()
    if (array.length() !in 2..4) {
        throw IllegalArgumentException("options must contain 2 to 4 answers")
    }
    val out = ArrayList<String>(array.length())
    for (i in 0 until array.length()) {
        val text = (array.opt(i) as? String)?.trim()
            ?: throw IllegalArgumentException("options[$i] must be a string")
        if (text.isEmpty() || text.length > 80) {
            throw IllegalArgumentException("options[$i] must be 1 to 80 characters")
        }
        if (text in out) throw IllegalArgumentException("options[$i] duplicates another option")
        out += text
    }
    return out
}

internal fun parseAssistantTimeoutMs(args: JSONObject, defaultSec: Int = 180): Long {
    val seconds = if (args.has("timeoutSec")) {
        (args.opt("timeoutSec") as? Number)?.toInt()
            ?: throw IllegalArgumentException("timeoutSec must be a number")
    } else {
        defaultSec
    }
    if (seconds !in 5..600) throw IllegalArgumentException("timeoutSec must be 5 to 600")
    return seconds * 1000L
}

internal fun parseAssistantPointOut(args: JSONObject): AssistantPointOutRequest {
    val style = args.optString("style", "box").trim().lowercase()
    if (style !in ASSISTANT_MARK_STYLES) {
        throw IllegalArgumentException("style must be one of $ASSISTANT_MARK_STYLES")
    }
    val seconds = if (args.has("seconds")) {
        (args.opt("seconds") as? Number)?.toInt()
            ?: throw IllegalArgumentException("seconds must be a number")
    } else {
        10
    }
    if (seconds !in 1..60) throw IllegalArgumentException("seconds must be 1 to 60")
    return AssistantPointOutRequest(
        marks = parseAssistantMarks(args),
        style = style,
        seconds = seconds,
        wait = args.optBoolean("wait", false),
    )
}

/** Resolves refs against the last `device.ui dump`, keeping the node snapshot for wait detection. */
internal fun resolveAssistantMarks(
    marks: List<AssistantMark>,
    hierarchy: UiHierarchy?,
): List<ResolvedMark> = marks.mapIndexed { index, mark ->
    when {
        mark.ref != null -> {
            val h = hierarchy ?: throw IllegalStateException(
                "marks[$index] uses ref ${mark.ref}, but there is no device.ui dump; call device.ui verb=dump first",
            )
            val node = h.nodes.getOrNull(mark.ref - 1) ?: throw IllegalArgumentException(
                "marks[$index]: ref ${mark.ref} is not in the last dump (${h.nodes.size} nodes); call device.ui dump again",
            )
            val bounds = node.bounds ?: throw IllegalArgumentException(
                "marks[$index]: ref ${mark.ref} has no bounds on screen",
            )
            val label = mark.label.ifEmpty { node.text.ifBlank { node.desc }.take(40) }
            ResolvedMark(bounds, label, mark.ref, node)
        }
        mark.x != null -> {
            val x = mark.x
            val y = mark.y ?: 0
            ResolvedMark(
                bounds = UiBounds((x - 56).coerceAtLeast(0), (y - 56).coerceAtLeast(0), x + 56, y + 56),
                label = mark.label,
                ref = null,
                node = null,
            )
        }
        else -> ResolvedMark(mark.bounds!!, mark.label, null, null)
    }
}

private fun nodeIdentityMatches(original: UiNode, candidate: UiNode): Boolean {
    if (candidate.className != original.className) return false
    return when {
        original.resourceId.isNotEmpty() -> candidate.resourceId == original.resourceId
        original.text.isNotEmpty() -> candidate.text == original.text
        original.desc.isNotEmpty() -> candidate.desc == original.desc
        // A text field with no id or hint is still the same field after it gains text.
        original.className.endsWith("EditText") -> true
        else -> candidate.bounds == original.bounds
    }
}

private fun boundsDistance(a: UiBounds?, b: UiBounds?): Long {
    if (a == null || b == null) return Long.MAX_VALUE
    val dx = (a.centerX - b.centerX).toLong()
    val dy = (a.centerY - b.centerY).toLong()
    return dx * dx + dy * dy
}

/** Whether a marked node is untouched, acted on (state/text changed), or gone from the screen. */
internal fun markState(original: UiNode, hierarchy: UiHierarchy): MarkState {
    val candidates = hierarchy.nodes.filter { nodeIdentityMatches(original, it) }
    if (candidates.isEmpty()) return MarkState.GONE
    val closest = candidates.minByOrNull { boundsDistance(it.bounds, original.bounds) } ?: return MarkState.GONE
    val changed = closest.checked != original.checked ||
        closest.selected != original.selected ||
        closest.text != original.text ||
        closest.desc != original.desc ||
        closest.enabled != original.enabled
    return if (changed) MarkState.DONE else MarkState.PENDING
}

internal fun foregroundPackage(hierarchy: UiHierarchy): String? =
    hierarchy.nodes.firstOrNull { it.packageName.isNotBlank() }?.packageName

/**
 * Assistant handoff tools: ask the user a question or confirmation, post a notification, and
 * point at things on the live screen without stealing touches.
 */
internal fun registerAssistantTools(bridge: AgentBridge) {
    val add = ToolRegistrar(bridge)
    val context = bridge.context
    val prompts = bridge.assistantPrompts
    val overlay = bridge.assistantOverlay
    val shell = PrivilegedShell(bridge)

    add(
        "assistant.ask",
        "assistant",
        "Ask the user a question",
        "Shows a question to the user over whatever app is open and waits for the answer. Give 2 to 4 short `options` for buttons, set `allowText=true` for a free-text field, or omit options for a text answer alone. Returns the chosen option or typed text, or that the user dismissed it or it timed out. Use for information only the user has (a password, a code, their details) and for choices the agent should not make alone. It is not an approval for destructive tools; those use Tessera's own prompt.",
        objectSchema(
            JSONObject()
                .put("question", stringProperty("Short question shown as the prompt title (1 to 500 characters)."))
                .put("message", stringProperty("Optional supporting text under the question."))
                .put("options", JSONObject()
                    .put("type", "array")
                    .put("description", "Optional 2 to 4 short button answers.")
                    .put("items", JSONObject().put("type", "string")))
                .put("allowText", booleanProperty("Also accept a typed answer (default true when options are omitted)."))
                .put("timeoutSec", integerProperty("Seconds to wait for the user, 5 to 600 (default 180).", 180)),
            required = listOf("question"),
        ),
        destructive = false,
    ) { args, _ ->
        val question = args.requireString("question").trim()
        if (question.length > 500) throw IllegalArgumentException("question must be at most 500 characters")
        val message = args.optionalString("message")?.trim().orEmpty()
        if (message.length > 2000) throw IllegalArgumentException("message must be at most 2000 characters")
        val options = parseAssistantOptions(args)
        val allowText = if (args.has("allowText")) args.optBoolean("allowText") else options.isEmpty()
        if (options.isEmpty() && !allowText) {
            throw IllegalArgumentException("allowText must be true when options are omitted")
        }
        val timeoutMs = parseAssistantTimeoutMs(args)
        val answer = prompts.ask(
            kind = AssistantPromptKind.ASK,
            title = question,
            message = message,
            options = options,
            allowText = allowText,
            timeoutMs = timeoutMs,
        )
        when {
            answer.timedOut -> JSONObject().put("answered", false).put("timedOut", true)
            answer.dismissed -> JSONObject().put("answered", false).put("dismissed", true)
            answer.choice != null -> JSONObject()
                .put("answered", true)
                .put("kind", "option")
                .put("answer", answer.choice)
            else -> JSONObject()
                .put("answered", true)
                .put("kind", "text")
                .put("answer", answer.text.orEmpty())
        }
    }

    add(
        "assistant.confirm",
        "assistant",
        "Ask the user to confirm an action",
        "Shows the exact action to the user with Approve and Deny buttons and waits for the answer. Use before an outward-facing or hard-to-undo step the agent is about to take on the user's behalf (sending a message, posting, buying, deleting). Returns approved, denied, dismissed or timeout. This is a conversation-level confirmation; Tessera's destructive-tool approval prompt still applies on its own.",
        objectSchema(
            JSONObject()
                .put("summary", stringProperty("Exactly what the agent is about to do, including any text to send (1 to 1000 characters)."))
                .put("details", stringProperty("Optional extra context shown under the summary."))
                .put("timeoutSec", integerProperty("Seconds to wait for the user, 5 to 600 (default 180).", 180)),
            required = listOf("summary"),
        ),
        destructive = false,
    ) { args, _ ->
        val summary = args.requireString("summary").trim()
        if (summary.length > 1000) throw IllegalArgumentException("summary must be at most 1000 characters")
        val details = args.optionalString("details")?.trim().orEmpty()
        if (details.length > 4000) throw IllegalArgumentException("details must be at most 4000 characters")
        val timeoutMs = parseAssistantTimeoutMs(args)
        val answer = prompts.ask(
            kind = AssistantPromptKind.CONFIRM,
            title = summary,
            message = details,
            options = emptyList(),
            allowText = false,
            timeoutMs = timeoutMs,
        )
        val decision = when {
            answer.timedOut -> "timeout"
            answer.dismissed -> "dismissed"
            answer.choice == "approved" -> "approved"
            else -> "denied"
        }
        JSONObject()
            .put("decision", decision)
            .put("approved", decision == "approved")
    }

    add(
        "assistant.notify",
        "assistant",
        "Notify the user",
        "Posts a notification from the agent with a title and message, for a result the user should see without switching back to the harness. Auto-cancels when tapped.",
        objectSchema(
            JSONObject()
                .put("title", stringProperty("Notification title (1 to 120 characters)."))
                .put("message", stringProperty("Body text (1 to 2000 characters).")),
            required = listOf("title", "message"),
        ),
        destructive = false,
    ) { args, _ ->
        val title = args.requireString("title").trim()
        if (title.length > 120) throw IllegalArgumentException("title must be at most 120 characters")
        val message = args.requireString("message").trim()
        if (message.length > 2000) throw IllegalArgumentException("message must be at most 2000 characters")
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: throw IllegalStateException("NotificationManager is unavailable")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(NOTIFY_CHANNEL, "Agent notifications", NotificationManager.IMPORTANCE_DEFAULT),
            )
            Notification.Builder(context, NOTIFY_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val id = NOTIFY_IDS.incrementAndGet()
        val notification = builder
            .setSmallIcon(context.applicationInfo.icon)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
        manager.notify(id, notification)
        JSONObject().put("shown", true).put("id", id)
    }

    add(
        "assistant.point_out",
        "assistant",
        "Point things out on the screen",
        "Draws a box, circle or arrow with a short label around up to 6 things on the live screen, over the app without blocking the user's touches. Mark elements by `ref` from the last device.ui dump, by `x`/`y`, or by `bounds`. With `wait=true`, blocks until the user acts on the marked elements (state or text changes, or the screen moves on), leaves the app, or `seconds` runs out: returns DONE, GONE, LEFT or NOT_DONE. Call with an empty marks array to remove the marks. Use it to guide the user step by step through something they want to do themselves instead of doing it for them.",
        objectSchema(
            JSONObject()
                .put("marks", JSONObject()
                    .put("type", "array")
                    .put("description", "Up to 6 marks. Each needs one of ref, x/y or bounds, plus an optional label.")
                    .put("items", JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject()
                            .put("ref", integerProperty("Node ref from the last device.ui dump."))
                            .put("x", integerProperty("Point x in screen pixels."))
                            .put("y", integerProperty("Point y in screen pixels."))
                            .put("bounds", JSONObject()
                                .put("type", "array")
                                .put("description", "[left, top, right, bottom] in screen pixels.")
                                .put("items", JSONObject().put("type", "integer")))
                            .put("label", stringProperty("Short label shown with the mark (at most 60 characters).")))))
                .put("style", stringProperty("Mark shape.", ASSISTANT_MARK_STYLES, "box"))
                .put("seconds", integerProperty("How long the marks stay up, 1 to 60 (default 10).", 10))
                .put("wait", booleanProperty("Wait until the user acts on the marks, leaves the app, or seconds runs out.", false)),
        ),
        destructive = false,
    ) { args, _ ->
        val request = parseAssistantPointOut(args)
        if (request.marks.isEmpty()) {
            overlay.clearBlocking()
            return@add JSONObject().put("cleared", true)
        }
        val hierarchy = UiSnapshots.get("live")
        val resolved = resolveAssistantMarks(request.marks, hierarchy)
        if (request.wait && resolved.none { it.node != null }) {
            throw IllegalArgumentException(
                "wait=true needs marks with ref from device.ui dump; bare points and bounds cannot be observed",
            )
        }
        if (!Settings.canDrawOverlays(context) && shell.identity != "none") {
            runCatching {
                shell.out("appops set --uid ${shellQuote(context.packageName)} SYSTEM_ALERT_WINDOW allow")
            }
        }
        if (!overlay.canDraw()) {
            throw IllegalStateException(
                "Tessera needs the Display over other apps permission to draw marks; " +
                    "grant it in Android Settings > Apps > Tessera > Display over other apps",
            )
        }
        val durationMs = request.seconds * 1000L
        if (!overlay.show(resolved, request.style, durationMs)) {
            throw IllegalStateException("could not add the mark overlay window")
        }
        val marksJson = JSONArray().also { array ->
            resolved.forEach { mark ->
                array.put(JSONObject().apply {
                    put("bounds", mark.bounds.toJson())
                    put("center", JSONArray().put(mark.bounds.centerX).put(mark.bounds.centerY))
                    if (mark.label.isNotEmpty()) put("label", mark.label)
                    mark.ref?.let { put("ref", it) }
                })
            }
        }
        val result = JSONObject()
            .put("shown", true)
            .put("style", request.style)
            .put("seconds", request.seconds)
            .put("marks", marksJson)
        if (!request.wait) return@add result

        val originalPkg = hierarchy?.let(::foregroundPackage)
        val watched = resolved.filter { it.node != null }
        val start = System.nanoTime()
        var polls = 0
        var outcome: String? = null
        var lastError: String? = null
        val controller = UiController(shell, context)
        try {
            while (true) {
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (elapsed >= durationMs) break
                delay(400)
                polls++
                val now = try {
                    controller.dumpHierarchy(timeoutMs = 5_000)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                    continue
                }
                val pkg = foregroundPackage(now)
                if (originalPkg != null && pkg != null && pkg != originalPkg) {
                    outcome = "LEFT"
                    break
                }
                val states = watched.map { markState(it.node!!, now) }
                if (states.all { it == MarkState.DONE } ||
                    (states.any { it == MarkState.DONE } && states.none { it == MarkState.PENDING })
                ) {
                    outcome = "DONE"
                    break
                }
                if (states.all { it == MarkState.GONE }) {
                    outcome = "GONE"
                    break
                }
            }
        } finally {
            overlay.clearBlocking()
        }
        result.put("wait", true)
            .put("outcome", outcome ?: "NOT_DONE")
            .put("polls", polls)
            .put("elapsedMs", (System.nanoTime() - start) / 1_000_000)
        lastError?.let { result.put("lastError", it) }
        result
    }
}

private const val NOTIFY_CHANNEL = "assistant_notes"
private val NOTIFY_IDS = AtomicInteger(4400)
