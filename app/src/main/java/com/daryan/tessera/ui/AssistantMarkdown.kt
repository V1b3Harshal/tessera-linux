// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Renders an assistant reply: the Markdown blocks are laid out as native Compose components
 * (real lists, scrollable code blocks with a Copy button, tables) so replies read cleanly
 * instead of arriving as one wall of plain text.
 */
@Composable
internal fun AssistantMarkdown(
    text: String,
    onCopyCode: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val blocks = remember(text) { MarkdownParser.parse(text) }
    SelectionContainer(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Heading -> MarkdownHeading(block)
                    is MarkdownBlock.Paragraph -> MarkdownParagraph(block.text)
                    is MarkdownBlock.Bullets -> MarkdownBullets(block.items)
                    is MarkdownBlock.Numbered -> MarkdownNumbered(block.items)
                    is MarkdownBlock.Quote -> MarkdownQuote(block.text)
                    is MarkdownBlock.Code -> MarkdownCode(
                        language = block.language,
                        code = block.code,
                        onCopy = { onCopyCode(block.code) },
                    )
                    is MarkdownBlock.Table -> MarkdownTable(block.header, block.rows)
                    MarkdownBlock.Rule -> HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        modifier = Modifier.padding(vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownHeading(block: MarkdownBlock.Heading) {
    val style = when (block.level) {
        1 -> MaterialTheme.typography.titleLarge
        2 -> MaterialTheme.typography.titleMedium
        3 -> MaterialTheme.typography.titleSmall
        else -> MaterialTheme.typography.labelLarge
    }
    Text(
        text = rememberInline(block.text),
        style = style,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun MarkdownParagraph(text: String) {
    Text(
        text = rememberInline(text),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun MarkdownBullets(items: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { item ->
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    "•",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(16.dp),
                )
                Text(
                    text = rememberInline(item),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MarkdownNumbered(items: List<Pair<Int, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items.forEach { (number, item) ->
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    "$number.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.widthIn(min = 24.dp),
                )
                Text(
                    text = rememberInline(item),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun MarkdownQuote(text: String) {
    Row(
        modifier = Modifier.height(IntrinsicSize.Min).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp)),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = rememberInline(text),
            style = MaterialTheme.typography.bodyMedium,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MarkdownCode(language: String, code: String, onCopy: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var copied by remember(code) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1400)
            copied = false
        }
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceContainerHighest,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        onCopy()
                        copied = true
                    },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    modifier = Modifier.height(30.dp),
                ) {
                    Icon(
                        if (copied) Icons.Rounded.Check else LauncherIcons.Copy,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (copied) "Copied" else "Copy", style = MaterialTheme.typography.labelSmall)
                }
            }
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
            ) {
                Text(
                    code.trimEnd(),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = colors.onSurface,
                )
            }
        }
    }
}

@Composable
private fun MarkdownTable(header: List<String>, rows: List<List<String>>) {
    val colors = MaterialTheme.colorScheme
    val widths = remember(header, rows) {
        header.indices.map { column ->
            val longest = (listOf(header[column]) + rows.map { it.getOrNull(column).orEmpty() })
                .maxOfOrNull { it.length } ?: 8
            (longest.coerceIn(6, 30) * 7 + 28).dp
        }
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Column {
                Row(Modifier.background(colors.surfaceContainerHigh)) {
                    header.forEachIndexed { index, cell ->
                        MarkdownTableCell(cell, widths.getOrElse(index) { 120.dp }, header = true)
                    }
                }
                rows.forEach { row ->
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
                    Row {
                        header.indices.forEach { index ->
                            MarkdownTableCell(
                                row.getOrElse(index) { "" },
                                widths.getOrElse(index) { 120.dp },
                                header = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkdownTableCell(text: String, width: Dp, header: Boolean) {
    Box(Modifier.width(width).padding(horizontal = 10.dp, vertical = 8.dp)) {
        Text(
            text = rememberInline(text),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun rememberInline(text: String): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val codeBackground = colors.surfaceContainerHighest
    val codeColor = colors.onSurface
    val linkColor = colors.primary
    return remember(text, codeBackground, codeColor, linkColor) {
        inlineMarkdown(text, codeBackground, codeColor, linkColor)
    }
}

private fun inlineMarkdown(
    text: String,
    codeBackground: Color,
    codeColor: Color,
    linkColor: Color,
): AnnotatedString = buildAnnotatedString {
    appendInlineMarkdown(text, codeBackground, codeColor, linkColor)
}

private fun AnnotatedString.Builder.appendInlineMarkdown(
    text: String,
    codeBackground: Color,
    codeColor: Color,
    linkColor: Color,
) {
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        when {
            ch == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp,
                            background = codeBackground,
                            color = codeColor,
                        ),
                    ) { append(text.substring(i + 1, end)) }
                    i = end + 1
                } else {
                    append(ch)
                    i++
                }
            }

            text.startsWith("**", i) || text.startsWith("__", i) -> {
                val marker = text.substring(i, i + 2)
                val end = text.indexOf(marker, i + 2)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        appendInlineMarkdown(text.substring(i + 2, end), codeBackground, codeColor, linkColor)
                    }
                    i = end + 2
                } else {
                    append(marker)
                    i += 2
                }
            }

            text.startsWith("~~", i) -> {
                val end = text.indexOf("~~", i + 2)
                if (end > i + 1) {
                    withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                        appendInlineMarkdown(text.substring(i + 2, end), codeBackground, codeColor, linkColor)
                    }
                    i = end + 2
                } else {
                    append("~~")
                    i += 2
                }
            }

            ch == '*' || ch == '_' -> {
                val previous = text.getOrNull(i - 1)
                val next = text.getOrNull(i + 1)
                val inWord = ch == '_' && previous?.isLetterOrDigit() == true && next?.isLetterOrDigit() == true
                if (inWord || next == ch) {
                    append(ch)
                    i++
                } else {
                    val end = text.indexOf(ch, i + 1)
                    if (end > i + 1) {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            appendInlineMarkdown(text.substring(i + 1, end), codeBackground, codeColor, linkColor)
                        }
                        i = end + 1
                    } else {
                        append(ch)
                        i++
                    }
                }
            }

            ch == '[' -> {
                val close = text.indexOf(']', i + 1)
                if (close > i && close + 1 < text.length && text[close + 1] == '(') {
                    val urlEnd = text.indexOf(')', close + 2)
                    if (urlEnd > close + 2) {
                        val label = text.substring(i + 1, close)
                        val url = text.substring(close + 2, urlEnd).trim()
                        val styles = TextLinkStyles(
                            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                        )
                        withLink(LinkAnnotation.Url(url, styles)) {
                            appendInlineMarkdown(label, codeBackground, codeColor, linkColor)
                        }
                        i = urlEnd + 1
                    } else {
                        append(ch)
                        i++
                    }
                } else {
                    append(ch)
                    i++
                }
            }

            else -> {
                append(ch)
                i++
            }
        }
    }
}
