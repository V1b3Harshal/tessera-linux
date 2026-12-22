// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.sin

internal enum class LivePhase { Idle, Listening, Thinking, Speaking }

/**
 * Full-screen live voice session: a reactive orb shows listening, thinking and speaking
 * without any text input required, while the latest exchange stays readable above it.
 * Typing leaves live mode without dropping the conversation; End closes the voice session.
 */
@Composable
internal fun AssistantLiveScreen(
    agentName: String,
    phase: LivePhase,
    partialText: String,
    micLevel: Float,
    lastUserText: String,
    lastAssistantText: String,
    assistantStreaming: Boolean,
    errorBanner: String?,
    onDismissError: () -> Unit,
    onPrimaryAction: () -> Unit,
    onExitToText: () -> Unit,
    onEnd: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val name = agentName.ifBlank { "Assistant" }
    Box(
        Modifier
            .fillMaxSize()
            .background(colors.surface),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(
                        colors.surface,
                        colors.surfaceContainerLow,
                        colors.surface,
                    ),
                ),
            )
            val center = Offset(size.width * 0.5f, size.height * 0.46f)
            val radius = maxOf(size.width, size.height) * 0.72f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        colors.primary.copy(alpha = 0.20f),
                        colors.tertiary.copy(alpha = 0.08f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = radius,
                ),
                radius = radius,
                center = center,
            )
        }
        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onExitToText) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "Back to chat")
                }
                AssistantAvatar(name, 36.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Voice live",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                LiveBadge()
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (lastUserText.isNotBlank() || lastAssistantText.isNotBlank() ||
                    assistantStreaming || partialText.isNotBlank()
                ) {
                    LiveTranscriptCard(
                        agentName = name,
                        lastUserText = lastUserText,
                        lastAssistantText = lastAssistantText,
                        assistantStreaming = assistantStreaming,
                        partialText = partialText,
                    )
                    Spacer(Modifier.size(18.dp))
                }
                LiveOrb(
                    phase = phase,
                    micLevel = micLevel,
                    onClick = onPrimaryAction,
                    modifier = Modifier.size(236.dp),
                )
                Spacer(Modifier.size(20.dp))
                Text(
                    when (phase) {
                        LivePhase.Listening -> "Listening…"
                        LivePhase.Thinking -> "Thinking…"
                        LivePhase.Speaking -> "Speaking…"
                        LivePhase.Idle -> "Tap to talk"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Spacer(Modifier.size(4.dp))
                Text(
                    when (phase) {
                        LivePhase.Listening -> if (partialText.isBlank()) "Speak now" else "Tap the orb when you're done"
                        LivePhase.Thinking -> "Running $name"
                        LivePhase.Speaking -> "Tap the orb to interrupt and speak"
                        LivePhase.Idle -> "Ask anything. Replies are spoken back."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            errorBanner?.let { banner ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.errorContainer,
                    contentColor = colors.onErrorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    ) {
                        Text(
                            banner,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismissError) {
                            Icon(Icons.Rounded.Close, "Dismiss", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    TextButton(onClick = onExitToText) {
                        Icon(LauncherIcons.Keyboard, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Type")
                    }
                }
                FilledIconButton(
                    onClick = onPrimaryAction,
                    modifier = Modifier.size(72.dp),
                ) {
                    Icon(
                        when (phase) {
                            LivePhase.Idle -> LauncherIcons.Mic
                            LivePhase.Listening, LivePhase.Thinking -> LauncherIcons.Stop
                            LivePhase.Speaking -> LauncherIcons.Mic
                        },
                        contentDescription = when (phase) {
                            LivePhase.Idle -> "Start listening"
                            LivePhase.Listening, LivePhase.Thinking -> "Stop"
                            LivePhase.Speaking -> "Interrupt and speak"
                        },
                        modifier = Modifier.size(32.dp),
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    TextButton(onClick = onEnd) {
                        Icon(Icons.Rounded.Close, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("End")
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveBadge() {
    val colors = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "live-badge")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(850, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "dot",
    )
    Surface(
        shape = CircleShape,
        color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(colors.primary.copy(alpha = alpha)),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "LIVE",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
            )
        }
    }
}

@Composable
private fun LiveTranscriptCard(
    agentName: String,
    lastUserText: String,
    lastAssistantText: String,
    assistantStreaming: Boolean,
    partialText: String,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 240.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            if (lastUserText.isNotBlank()) {
                Text("You", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                Spacer(Modifier.size(2.dp))
                Text(
                    lastUserText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (lastAssistantText.isNotBlank() || assistantStreaming) {
                if (lastUserText.isNotBlank()) Spacer(Modifier.size(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(agentName, style = MaterialTheme.typography.labelSmall, color = colors.primary)
                    if (assistantStreaming) {
                        Spacer(Modifier.width(6.dp))
                        CircularProgressIndicator(Modifier.size(11.dp), strokeWidth = 1.5.dp)
                    }
                }
                Spacer(Modifier.size(2.dp))
                Text(
                    speechText(lastAssistantText).ifBlank { "Working…" },
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (partialText.isNotBlank()) {
                if (lastUserText.isNotBlank() || lastAssistantText.isNotBlank()) Spacer(Modifier.size(8.dp))
                Text("You · speaking", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                Spacer(Modifier.size(2.dp))
                Text(
                    partialText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun LiveOrb(
    phase: LivePhase,
    micLevel: Float,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val transition = rememberInfiniteTransition(label = "live-orb")
    val time by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "time",
    )
    val level by animateFloatAsState(
        targetValue = micLevel.coerceIn(0f, 1f),
        animationSpec = tween(110),
        label = "level",
    )
    Box(
        modifier = modifier
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val base = size.minDimension / 2f
            val pulse = (sin((time * 2.0 * PI).toFloat()) + 1f) / 2f
            val amplitude = when (phase) {
                LivePhase.Listening -> 0.15f + 0.85f * level
                LivePhase.Speaking -> 0.55f + 0.25f * pulse
                LivePhase.Thinking -> 0.35f + 0.15f * pulse
                LivePhase.Idle -> 0.12f + 0.08f * pulse
            }
            val radius = base * (0.72f + 0.04f * amplitude + 0.015f * pulse)

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        colors.primary.copy(alpha = 0.38f),
                        colors.secondary.copy(alpha = 0.14f),
                        Color.Transparent,
                    ),
                    center = center,
                    radius = base,
                ),
                radius = base,
                center = center,
            )

            for (ring in 0..2) {
                val ringRadius = base * (0.62f + ring * 0.115f + 0.055f * amplitude + 0.02f * pulse * (ring + 1))
                val alpha = (0.34f - ring * 0.085f) * (0.65f + 0.35f * amplitude)
                drawCircle(
                    color = colors.primary.copy(alpha = alpha.coerceIn(0f, 1f)),
                    radius = ringRadius,
                    center = center,
                    style = Stroke(width = 2.dp.toPx() * (1f + ring * 0.25f)),
                )
            }

            drawCircle(
                brush = Brush.linearGradient(
                    colors = listOf(colors.primary, colors.tertiary),
                    start = Offset(center.x - radius * 0.7f, center.y - radius * 0.7f),
                    end = Offset(center.x + radius * 0.7f, center.y + radius * 0.7f),
                ),
                radius = radius,
                center = center,
            )

            when (phase) {
                LivePhase.Thinking -> {
                    val arcRadius = base * 0.26f
                    drawArc(
                        color = colors.onPrimary,
                        startAngle = time * 360f - 90f,
                        sweepAngle = 110f,
                        useCenter = false,
                        topLeft = Offset(center.x - arcRadius, center.y - arcRadius),
                        size = Size(arcRadius * 2f, arcRadius * 2f),
                        style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                LivePhase.Listening, LivePhase.Speaking -> {
                    val barCount = 5
                    val barWidth = 6.dp.toPx()
                    val gap = 5.dp.toPx()
                    val totalWidth = barCount * barWidth + (barCount - 1) * gap
                    val startX = center.x - totalWidth / 2f
                    val maxHeight = base * 0.62f
                    for (i in 0 until barCount) {
                        val wavePhase = (time * 2.0 * PI + i * 0.9).toFloat()
                        val wave = (sin(wavePhase) + 1f) / 2f
                        val shape = when (phase) {
                            LivePhase.Listening -> 0.16f + 0.84f * level * (0.45f + 0.55f * wave)
                            else -> 0.22f + 0.70f * (0.35f + 0.65f * wave)
                        }
                        val height = (maxHeight * shape).coerceIn(maxHeight * 0.14f, maxHeight)
                        val x = startX + i * (barWidth + gap)
                        drawRoundRect(
                            color = colors.onPrimary.copy(alpha = 0.95f),
                            topLeft = Offset(x, center.y - height / 2f),
                            size = Size(barWidth, height),
                            cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                        )
                    }
                }

                LivePhase.Idle -> Unit
            }
        }
        if (phase == LivePhase.Idle) {
            Icon(
                LauncherIcons.Mic,
                contentDescription = null,
                modifier = Modifier.size(56.dp),
                tint = colors.onPrimary,
            )
        }
    }
}
