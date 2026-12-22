// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

/** One block of the small Markdown subset assistant replies use. */
internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class Bullets(val items: List<String>) : MarkdownBlock
    data class Numbered(val items: List<Pair<Int, String>>) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Code(val language: String, val code: String) : MarkdownBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object Rule : MarkdownBlock
}

/**
 * Line-based parser for the Markdown an LLM emits: headings, paragraphs, bullet and numbered
 * lists, quotes, rules, fenced code blocks and pipe tables. Unclosed fences (a reply cut off
 * while streaming) still produce a code block instead of leaking the rest as prose.
 */
internal object MarkdownParser {
    private val heading = Regex("^(#{1,6})\\s+(.+)$")
    private val bullet = Regex("^\\s*[-*+]\\s+(.+)$")
    private val numbered = Regex("^\\s*(\\d{1,3})[.)]\\s+(.+)$")
    private val rule = Regex("^([-*_])(\\s*\\1){2,}\\s*$")
    private val separatorCell = Regex("^:?-{2,}:?$")
    private val codeFence = Regex("^\\s*```(.*)$")

    fun parse(source: String): List<MarkdownBlock> {
        val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = ArrayList<MarkdownBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> i++

                codeFence.matches(line) -> {
                    val language = codeFence.matchEntire(line)?.groupValues?.get(1)
                        ?.trim()?.substringBefore(' ')?.take(24).orEmpty()
                    val code = ArrayList<String>()
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith("```")) {
                        code += lines[i]
                        i++
                    }
                    if (i < lines.size) i++
                    blocks += MarkdownBlock.Code(language, code.joinToString("\n"))
                }

                heading.matches(trimmed) -> {
                    val match = heading.matchEntire(trimmed)!!
                    blocks += MarkdownBlock.Heading(
                        level = match.groupValues[1].length.coerceIn(1, 4),
                        text = match.groupValues[2].trim(),
                    )
                    i++
                }

                rule.matches(trimmed) && !bullet.matches(trimmed) -> {
                    blocks += MarkdownBlock.Rule
                    i++
                }

                isTableStart(lines, i) -> {
                    val header = splitTableRow(lines[i])
                    val rows = ArrayList<List<String>>()
                    i += 2
                    while (i < lines.size) {
                        val rowLine = lines[i]
                        if (rowLine.isBlank() || !rowLine.contains('|') || codeFence.matches(rowLine)) break
                        val cells = splitTableRow(rowLine).toMutableList()
                        while (cells.size < header.size) cells += ""
                        rows += if (cells.size > header.size) cells.take(header.size) else cells
                        i++
                    }
                    blocks += MarkdownBlock.Table(header, rows)
                }

                trimmed.startsWith(">") -> {
                    val quote = ArrayList<String>()
                    while (i < lines.size && lines[i].trim().startsWith(">")) {
                        quote += lines[i].trim().removePrefix(">").trimStart()
                        i++
                    }
                    blocks += MarkdownBlock.Quote(quote.joinToString(" ").trim())
                }

                bullet.matches(line) -> {
                    val items = ArrayList<String>()
                    while (i < lines.size) {
                        val item = bullet.matchEntire(lines[i])
                        if (item != null) {
                            items += item.groupValues[1].trim()
                            i++
                        } else if (lines[i].isNotBlank() &&
                            lines[i].firstOrNull()?.isWhitespace() == true &&
                            items.isNotEmpty() &&
                            !heading.matches(lines[i].trim()) &&
                            !codeFence.matches(lines[i]) &&
                            !isTableStart(lines, i)
                        ) {
                            // A wrapped line indented under the previous bullet belongs to that item.
                            items[items.lastIndex] = items.last() + " " + lines[i].trim()
                            i++
                        } else {
                            break
                        }
                    }
                    blocks += MarkdownBlock.Bullets(items)
                }

                numbered.matches(line) -> {
                    val items = ArrayList<Pair<Int, String>>()
                    while (i < lines.size) {
                        val item = numbered.matchEntire(lines[i])
                        if (item != null) {
                            items += item.groupValues[1].toInt() to item.groupValues[2].trim()
                            i++
                        } else if (lines[i].isBlank()) {
                            break
                        } else {
                            break
                        }
                    }
                    blocks += MarkdownBlock.Numbered(items)
                }

                else -> {
                    val paragraph = ArrayList<String>()
                    while (i < lines.size) {
                        val current = lines[i]
                        if (current.isBlank()) break
                        if (paragraph.isNotEmpty() && isBlockStart(lines, i)) break
                        paragraph += current.trim()
                        i++
                    }
                    blocks += MarkdownBlock.Paragraph(paragraph.joinToString(" "))
                }
            }
        }
        return blocks
    }

    private fun isBlockStart(lines: List<String>, index: Int): Boolean {
        val line = lines[index]
        val trimmed = line.trim()
        return codeFence.matches(line) ||
            heading.matches(trimmed) ||
            trimmed.startsWith(">") ||
            bullet.matches(line) ||
            numbered.matches(line) ||
            rule.matches(trimmed) ||
            isTableStart(lines, index)
    }

    private fun isTableStart(lines: List<String>, index: Int): Boolean {
        if (index + 1 >= lines.size) return false
        val headerLine = lines[index]
        if (!headerLine.contains('|')) return false
        val separatorLine = lines[index + 1]
        if (!separatorLine.contains('|') || !separatorLine.contains('-')) return false
        val header = splitTableRow(headerLine)
        val separator = splitTableRow(separatorLine)
        if (header.isEmpty() || separator.isEmpty()) return false
        if (header.size != separator.size) return false
        return separator.all { separatorCell.matches(it) }
    }

    /** Splits a pipe table row, tolerating escaped pipes and leading/trailing bars. */
    fun splitTableRow(line: String): List<String> {
        var text = line.trim()
        if (text.startsWith("|")) text = text.drop(1)
        if (text.endsWith("|") && !text.endsWith("\\|")) text = text.dropLast(1)
        val cells = ArrayList<String>()
        val current = StringBuilder()
        var escaped = false
        for (ch in text) {
            when {
                escaped -> {
                    current.append(ch)
                    escaped = false
                }
                ch == '\\' -> escaped = true
                ch == '|' -> {
                    cells += current.toString().trim()
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        if (escaped) current.append('\\')
        cells += current.toString().trim()
        return cells
    }
}
