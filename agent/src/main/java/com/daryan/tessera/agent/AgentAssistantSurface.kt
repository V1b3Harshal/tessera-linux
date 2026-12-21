// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** What an agent is asking the user to do in [AssistantPromptActivity]. */
enum class AssistantPromptKind { ASK, CONFIRM }

/** One answer from the user, from a button or the text field. */
data class AssistantPromptAnswer(
    val choice: String? = null,
    val text: String? = null,
    val dismissed: Boolean = false,
    val timedOut: Boolean = false,
)

/** A question or confirmation waiting for the user, and the coroutine blocked on it. */
class AssistantPromptRequest(
    val id: Long,
    val kind: AssistantPromptKind,
    val title: String,
    val message: String,
    val options: List<String>,
    val allowText: Boolean,
    val timeoutMs: Long,
) {
    internal val answer = CompletableDeferred<AssistantPromptAnswer>()
}

/**
 * The agent's questions and confirmations, queued in the app process so the answer does not
 * depend on which screen is in front. The prompt activity observes [current] and finishes when
 * the queue is empty; a notification carries the same prompt if Android blocks the background
 * start.
 */
class AssistantPrompts internal constructor(private val context: Context) {
    private val lock = Any()
    private val queue = ArrayDeque<AssistantPromptRequest>()
    private val _current = MutableStateFlow<AssistantPromptRequest?>(null)
    private val ids = AtomicLong(5200)

    /** The prompt the user is answering now, or null. */
    val current: StateFlow<AssistantPromptRequest?> = _current

    internal suspend fun ask(
        kind: AssistantPromptKind,
        title: String,
        message: String,
        options: List<String>,
        allowText: Boolean,
        timeoutMs: Long,
    ): AssistantPromptAnswer {
        val request = AssistantPromptRequest(
            id = ids.incrementAndGet(),
            kind = kind,
            title = title,
            message = message,
            options = options,
            allowText = allowText,
            timeoutMs = timeoutMs,
        )
        val show = synchronized(lock) {
            queue.addLast(request)
            if (_current.value == null) {
                _current.value = queue.first()
                true
            } else {
                false
            }
        }
        if (show) announce(request)
        val answered = withTimeoutOrNull(request.timeoutMs) { request.answer.await() }
        if (answered != null) return answered
        val timeout = AssistantPromptAnswer(timedOut = true)
        if (request.answer.complete(timeout)) {
            finish(request)
            return timeout
        }
        return request.answer.await()
    }

    /** Releases the waiting call with the user's answer. */
    fun answer(request: AssistantPromptRequest, answer: AssistantPromptAnswer) {
        if (!request.answer.complete(answer)) return
        finish(request)
    }

    internal fun cancelAll() {
        val pending: List<AssistantPromptRequest>
        synchronized(lock) {
            pending = queue.toList()
            queue.clear()
            _current.value = null
        }
        pending.forEach { it.answer.complete(AssistantPromptAnswer(dismissed = true)) }
        dismissNotification()
    }

    private fun finish(request: AssistantPromptRequest) {
        val next = synchronized(lock) {
            queue.remove(request)
            val first = queue.firstOrNull()
            _current.value = first
            first
        }
        if (next == null) dismissNotification() else announce(next)
    }

    private fun announce(request: AssistantPromptRequest) {
        val intent = Intent()
            .setClassName(context.packageName, "com.daryan.tessera.AssistantPromptActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager != null) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    manager.createNotificationChannel(
                        NotificationChannel(CHANNEL, "Agent questions", NotificationManager.IMPORTANCE_HIGH),
                    )
                }
                val open = PendingIntent.getActivity(
                    context,
                    NOTIFICATION_ID,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                @Suppress("DEPRECATION")
                val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(context, CHANNEL)
                } else {
                    Notification.Builder(context)
                }
                val text = request.message.ifBlank { request.title }
                manager.notify(
                    NOTIFICATION_ID,
                    builder
                        .setSmallIcon(context.applicationInfo.icon)
                        .setContentTitle(request.title.take(80))
                        .setContentText(text.take(140))
                        .setStyle(Notification.BigTextStyle().bigText(text.take(400)))
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .setPriority(Notification.PRIORITY_HIGH)
                        .build(),
                )
            }
        }
        runCatching { context.startActivity(intent) }
    }

    private fun dismissNotification() {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    private companion object {
        const val CHANNEL = "assistant_prompts"
        const val NOTIFICATION_ID = 4301
    }
}

/** A mark resolved to screen pixels, with the node snapshot used to watch for the user's action. */
internal data class ResolvedMark(
    val bounds: UiBounds,
    val label: String,
    val ref: Int?,
    val node: UiNode?,
)

/**
 * Draws point_out marks over the live screen in a non-touchable overlay window. Needs the
 * Display over other apps appop; [show] fails closed when it is missing.
 */
internal class AssistantOverlay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var view: View? = null
    private var clearRunnable: Runnable? = null

    fun canDraw(): Boolean = Settings.canDrawOverlays(context)

    fun show(marks: List<ResolvedMark>, style: String, durationMs: Long): Boolean {
        if (!canDraw()) return false
        val done = CountDownLatch(1)
        var shown = false
        main.post {
            try {
                clearOnMain()
                val wm = context.getSystemService(WindowManager::class.java)
                val markView = MarkOverlayView(context, marks, style)
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    }
                }
                wm.addView(markView, params)
                synchronized(lock) { view = markView }
                val remove = Runnable { clearOnMain() }
                synchronized(lock) { clearRunnable = remove }
                main.postDelayed(remove, durationMs)
                shown = true
            } catch (t: Throwable) {
                shown = false
            } finally {
                done.countDown()
            }
        }
        done.await(3, TimeUnit.SECONDS)
        return shown
    }

    fun clear() {
        main.post { clearOnMain() }
    }

    fun clearBlocking() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearOnMain()
            return
        }
        val done = CountDownLatch(1)
        main.post {
            clearOnMain()
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
    }

    private fun clearOnMain() {
        synchronized(lock) {
            clearRunnable?.let { main.removeCallbacks(it) }
            clearRunnable = null
            view?.let { v ->
                runCatching {
                    context.getSystemService(WindowManager::class.java)?.removeView(v)
                }
            }
            view = null
        }
    }
}

private class MarkOverlayView(
    context: Context,
    private val marks: List<ResolvedMark>,
    private val style: String,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val accent = Color.parseColor("#FF35E0FF")
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = 4f * density
        color = accent
        setShadowLayer(6f * density, 0f, 0f, Color.BLACK)
    }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        strokeWidth = 9f * density
        color = Color.parseColor("#99000000")
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = accent
    }
    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.FILL
        color = Color.parseColor("#E6101418")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * density
        typeface = Typeface.DEFAULT_BOLD
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val width = resources.displayMetrics.widthPixels.toFloat()
        for (mark in marks) {
            val b = mark.bounds
            val rect = RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            when (style) {
                "circle" -> {
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    val r = maxOf(rect.width(), rect.height()) / 2f + 10f * density
                    val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                    canvas.drawOval(oval, halo)
                    canvas.drawOval(oval, stroke)
                }
                "arrow" -> {
                    val cx = rect.centerX()
                    val cy = rect.centerY()
                    val startX = (rect.left - 24f * density).coerceAtLeast(12f * density)
                    val startY = (rect.top - 36f * density).coerceAtLeast(12f * density)
                    canvas.drawLine(startX, startY, cx, cy, halo)
                    canvas.drawLine(startX, startY, cx, cy, stroke)
                    drawArrowHead(canvas, startX, startY, cx, cy)
                    canvas.drawCircle(cx, cy, 5f * density, fill)
                }
                else -> {
                    val padded = RectF(
                        rect.left - 6f * density,
                        rect.top - 6f * density,
                        rect.right + 6f * density,
                        rect.bottom + 6f * density,
                    )
                    val radius = 12f * density
                    canvas.drawRoundRect(padded, radius, radius, halo)
                    canvas.drawRoundRect(padded, radius, radius, stroke)
                }
            }
            if (mark.label.isNotEmpty()) drawLabel(canvas, mark.label, rect, width)
        }
    }

    private fun drawArrowHead(canvas: Canvas, sx: Float, sy: Float, ex: Float, ey: Float) {
        val angle = kotlin.math.atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val length = 16f * density
        val spread = Math.toRadians(26.0)
        val leftX = ex - (length * kotlin.math.cos(angle - spread)).toFloat()
        val leftY = ey - (length * kotlin.math.sin(angle - spread)).toFloat()
        val rightX = ex - (length * kotlin.math.cos(angle + spread)).toFloat()
        val rightY = ey - (length * kotlin.math.sin(angle + spread)).toFloat()
        val path = Path().apply {
            moveTo(ex, ey)
            lineTo(leftX, leftY)
            lineTo(rightX, rightY)
            close()
        }
        canvas.drawPath(path, fill)
    }

    private fun drawLabel(canvas: Canvas, label: String, rect: RectF, screenWidth: Float) {
        val padX = 8f * density
        val padY = 5f * density
        val textWidth = textPaint.measureText(label)
        val metrics = textPaint.fontMetrics
        val textHeight = metrics.descent - metrics.ascent
        val boxWidth = textWidth + padX * 2
        val boxHeight = textHeight + padY * 2
        var left = rect.left
        var top = rect.top - boxHeight - 8f * density
        if (top < 24f * density) top = rect.bottom + 8f * density
        left = left.coerceIn(8f * density, (screenWidth - boxWidth - 8f * density).coerceAtLeast(8f * density))
        val bg = RectF(left, top, left + boxWidth, top + boxHeight)
        canvas.drawRoundRect(bg, 8f * density, 8f * density, labelBg)
        canvas.drawText(label, left + padX, top + padY - metrics.ascent, textPaint)
    }
}
