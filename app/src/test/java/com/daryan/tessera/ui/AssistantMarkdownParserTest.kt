// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantMarkdownParserTest {
    @Test fun `parses headings paragraphs lists quotes and rules`() {
        val blocks = MarkdownParser.parse(
            """
            # Title

            First line
            continues here.

            - one
            - two

            1. first
            2. second

            > quoted

            ---
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                MarkdownBlock.Heading(1, "Title"),
                MarkdownBlock.Paragraph("First line continues here."),
                MarkdownBlock.Bullets(listOf("one", "two")),
                MarkdownBlock.Numbered(listOf(1 to "first", 2 to "second")),
                MarkdownBlock.Quote("quoted"),
                MarkdownBlock.Rule,
            ),
            blocks,
        )
    }

    @Test fun `parses fenced code and keeps an unclosed fence during streaming`() {
        val blocks = MarkdownParser.parse("Intro\n```kotlin\nval x = 1\nprintln(x)\n```\nafter")
        assertEquals(
            listOf(
                MarkdownBlock.Paragraph("Intro"),
                MarkdownBlock.Code("kotlin", "val x = 1\nprintln(x)"),
                MarkdownBlock.Paragraph("after"),
            ),
            blocks,
        )

        val partial = MarkdownParser.parse("Working:\n```python\nfor i in range(3):\n    print(i)")
        assertEquals(2, partial.size)
        val code = partial[1] as MarkdownBlock.Code
        assertEquals("python", code.language)
        assertTrue(code.code.contains("print(i)"))
    }

    @Test fun `parses pipe tables with alignment separators and escaped pipes`() {
        val blocks = MarkdownParser.parse(
            """
            | Name | Value |
            |:-----|------:|
            | alpha | 1 |
            | beta \| two | 2 |
            """.trimIndent(),
        )
        val table = blocks.single() as MarkdownBlock.Table
        assertEquals(listOf("Name", "Value"), table.header)
        assertEquals(listOf(listOf("alpha", "1"), listOf("beta | two", "2")), table.rows)
    }

    @Test fun `indented continuation lines stay with their list item`() {
        val blocks = MarkdownParser.parse("- first line\n  wrapped\n- second")
        assertEquals(
            listOf(MarkdownBlock.Bullets(listOf("first line wrapped", "second"))),
            blocks,
        )
    }

    @Test fun `table rows pad short rows and truncate extra cells`() {
        val blocks = MarkdownParser.parse("| A | B |\n|---|---|\n| 1 |\n| 2 | 3 | 4 |")
        val table = blocks.single() as MarkdownBlock.Table
        assertEquals(listOf(listOf("1", ""), listOf("2", "3")), table.rows)
    }
}
