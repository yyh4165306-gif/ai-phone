package com.yyh.aiphone.ui.meeting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownLiteTest {

    @Test
    fun parsesHeadingsAndJoinsParagraphLines() {
        val document = MarkdownLite.parse(
            """
            # 会议纪要

            第一行
            第二行

            ## 核心结论
            """.trimIndent(),
        )

        assertEquals(3, document.blocks.size)
        assertEquals(MarkdownBlock.Heading(1, "会议纪要"), document.blocks[0])
        assertEquals(MarkdownBlock.Paragraph("第一行 第二行"), document.blocks[1])
        assertEquals(MarkdownBlock.Heading(2, "核心结论"), document.blocks[2])
    }

    @Test
    fun parsesUnorderedAndOrderedLists() {
        val document = MarkdownLite.parse(
            """
            - 第一项
            * 第二项

            3. 甲
            4. 乙
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                MarkdownBlock.BulletList(listOf("第一项", "第二项")),
                MarkdownBlock.OrderedList(3, listOf("甲", "乙")),
            ),
            document.blocks,
        )
    }

    @Test
    fun parsesQuoteAndDivider() {
        val document = MarkdownLite.parse(
            """
            > 第一条
            > 第二条

            ---
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                MarkdownBlock.Quote("第一条 第二条"),
                MarkdownBlock.Divider,
            ),
            document.blocks,
        )
    }

    @Test
    fun parsesFencedCodeBlockAndKeepsLanguage() {
        val document = MarkdownLite.parse(
            """
            说明：

            ```kotlin
            val a = 1
            println(a)
            ```
            """.trimIndent(),
        )

        assertEquals(2, document.blocks.size)
        assertEquals(MarkdownBlock.Paragraph("说明："), document.blocks[0])
        assertEquals(
            MarkdownBlock.CodeBlock("kotlin", "val a = 1\nprintln(a)"),
            document.blocks[1],
        )
    }

    @Test
    fun parsesInlineBoldCodeAndSafeLink() {
        val spans = MarkdownLite.parseInline(
            "普通 **加粗** 和 `代码` 以及 [链接](https://example.com/a)",
        )

        assertEquals(
            listOf(
                MarkdownInline.Text("普通 "),
                MarkdownInline.Bold("加粗"),
                MarkdownInline.Text(" 和 "),
                MarkdownInline.Code("代码"),
                MarkdownInline.Text(" 以及 "),
                MarkdownInline.Link("链接", "https://example.com/a"),
            ),
            spans,
        )
    }

    @Test
    fun rejectsNonHttpLinkAndKeepsItLiteral() {
        val spans = MarkdownLite.parseInline("[坏](javascript:alert(1))")

        assertEquals(
            listOf(MarkdownInline.Text("[坏](javascript:alert(1))")),
            spans,
        )
    }

    @Test
    fun leavesUnmatchedMarkersAsText() {
        val spans = MarkdownLite.parseInline("未闭合 **加粗 和 `代码")

        assertEquals(
            listOf(MarkdownInline.Text("未闭合 **加粗 和 `代码")),
            spans,
        )
    }

    @Test
    fun tableBecomesMonospaceLinesWithoutSeparator() {
        val document = MarkdownLite.parse(
            """
            | 姓名 | 金额 |
            | --- | --- |
            | 张三 | 10 |
            """.trimIndent(),
        )

        assertEquals(
            listOf(
                MarkdownBlock.Table(
                    listOf(
                        "| 姓名 | 金额 |",
                        "| 张三 | 10 |",
                    ),
                ),
            ),
            document.blocks,
        )
    }

    @Test
    fun handlesCrLfAndUnclosedCodeFence() {
        val document = MarkdownLite.parse("# 标题\r\n\r\n```\r\n第一行\r\n第二行")

        assertEquals(MarkdownBlock.Heading(1, "标题"), document.blocks[0])
        assertEquals(
            MarkdownBlock.CodeBlock(null, "第一行\n第二行"),
            document.blocks[1],
        )
    }

    @Test
    fun emptySourceProducesEmptyDocument() {
        assertTrue(MarkdownLite.parse("  \n\n").blocks.isEmpty())
    }
}
