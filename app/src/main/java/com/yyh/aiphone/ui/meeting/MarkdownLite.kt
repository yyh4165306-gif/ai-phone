package com.yyh.aiphone.ui.meeting

/**
 * Minimal Markdown block model used by the meeting-summary preview.
 *
 * Deliberately small: the summary prompt only asks for headings, paragraphs, lists, quotes,
 * dividers and code fences. Tables are kept as raw monospace lines instead of being parsed into a
 * grid, so malformed tables can never crash the preview.
 */
sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
    data class BulletList(val items: List<String>) : MarkdownBlock
    data class OrderedList(val start: Int, val items: List<String>) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class CodeBlock(val language: String?, val code: String) : MarkdownBlock
    data class Table(val lines: List<String>) : MarkdownBlock
    data object Divider : MarkdownBlock
}

/** Inline spans supported by [MarkdownLite.parseInline]. */
sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline
    data class Bold(val text: String) : MarkdownInline
    data class Code(val text: String) : MarkdownInline

    /** Only http/https URLs are accepted; anything else stays literal text. */
    data class Link(val label: String, val url: String) : MarkdownInline
}

/**
 * Parsed document. [fallback] is true when the parser hit an unexpected failure and returned the
 * original source as one paragraph, so the UI can still show the model output.
 */
data class MarkdownDocument(
    val blocks: List<MarkdownBlock>,
    val fallback: Boolean = false,
)

/**
 * Pure-JVM Markdown parser for meeting minutes. It intentionally supports a subset of Markdown:
 * headings (`#`), paragraphs, unordered/ordered lists, quotes, dividers, fenced code blocks,
 * tables as monospace text, and inline bold/code/links.
 */
object MarkdownLite {

    private val HEADING = Regex("^ {0,3}(#{1,6})\\s+(.*)$")
    private val UNORDERED = Regex("^\\s{0,3}[-*+]\\s+(.*)$")
    private val ORDERED = Regex("^\\s{0,3}(\\d{1,9})[.)]\\s+(.*)$")
    private val DIVIDER = Regex("^ {0,3}(-{3,}|\\*{3,}|_{3,})$")

    fun parse(source: String): MarkdownDocument {
        if (source.isBlank()) return MarkdownDocument(emptyList())
        return try {
            MarkdownDocument(parseBlocks(source))
        } catch (_: Throwable) {
            MarkdownDocument(
                blocks = listOf(MarkdownBlock.Paragraph(source)),
                fallback = true,
            )
        }
    }

    /** Splits one line/paragraph into styled inline spans. Never throws. */
    fun parseInline(text: String): List<MarkdownInline> {
        if (text.isEmpty()) return emptyList()
        val result = mutableListOf<MarkdownInline>()
        val plain = StringBuilder()

        fun flushPlain() {
            if (plain.isNotEmpty()) {
                result += MarkdownInline.Text(plain.toString())
                plain.clear()
            }
        }

        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char == '`') {
                val end = text.indexOf('`', startIndex = index + 1)
                if (end > index + 1) {
                    flushPlain()
                    result += MarkdownInline.Code(text.substring(index + 1, end))
                    index = end + 1
                    continue
                }
            }
            if (char == '*' && index + 1 < text.length && text[index + 1] == '*') {
                val end = text.indexOf("**", startIndex = index + 2)
                if (end > index + 2) {
                    flushPlain()
                    result += MarkdownInline.Bold(text.substring(index + 2, end))
                    index = end + 2
                    continue
                }
            }
            if (char == '[') {
                val labelEnd = text.indexOf("](", startIndex = index + 1)
                if (labelEnd > index) {
                    val urlEnd = text.indexOf(')', startIndex = labelEnd + 2)
                    if (urlEnd > labelEnd + 2) {
                        val label = text.substring(index + 1, labelEnd)
                        val url = text.substring(labelEnd + 2, urlEnd).trim()
                        if (isSafeUrl(url)) {
                            flushPlain()
                            result += MarkdownInline.Link(label, url)
                            index = urlEnd + 1
                            continue
                        }
                    }
                }
            }
            plain.append(char)
            index++
        }
        flushPlain()
        return result
    }

    private fun isSafeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("https://") || lower.startsWith("http://")
    }

    private fun parseBlocks(source: String): List<MarkdownBlock> {
        val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blocks = mutableListOf<MarkdownBlock>()
        var index = 0

        while (index < lines.size) {
            val line = lines[index]
            if (line.isBlank()) {
                index++
                continue
            }
            val trimmed = line.trim()

            if (trimmed.startsWith("```")) {
                val language = trimmed.removePrefix("```").trim().ifBlank { null }
                index++
                val code = mutableListOf<String>()
                while (index < lines.size && !lines[index].trim().startsWith("```")) {
                    code += lines[index]
                    index++
                }
                if (index < lines.size) index++ // consume closing fence
                blocks += MarkdownBlock.CodeBlock(language, code.joinToString("\n"))
                continue
            }

            val heading = HEADING.find(line)
            if (heading != null) {
                blocks += MarkdownBlock.Heading(
                    level = heading.groupValues[1].length,
                    text = heading.groupValues[2].trim(),
                )
                index++
                continue
            }

            if (DIVIDER.matches(line)) {
                blocks += MarkdownBlock.Divider
                index++
                continue
            }

            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (index < lines.size && lines[index].trimStart().startsWith(">")) {
                    quoteLines += lines[index]
                        .trimStart()
                        .removePrefix(">")
                        .removePrefix(" ")
                        .trimEnd()
                    index++
                }
                blocks += MarkdownBlock.Quote(quoteLines.joinToString(" ").trim())
                continue
            }

            if (isTableStart(lines, index)) {
                val tableLines = mutableListOf(lines[index].trim())
                index++ // header row
                index++ // separator row
                while (index < lines.size && lines[index].isNotBlank() && lines[index].contains('|')) {
                    tableLines += lines[index].trim()
                    index++
                }
                blocks += MarkdownBlock.Table(tableLines)
                continue
            }

            val firstUnordered = UNORDERED.find(line)
            if (firstUnordered != null) {
                val items = mutableListOf(firstUnordered.groupValues[1].trim())
                index++
                while (index < lines.size) {
                    val item = UNORDERED.find(lines[index]) ?: break
                    items += item.groupValues[1].trim()
                    index++
                }
                blocks += MarkdownBlock.BulletList(items)
                continue
            }

            val firstOrdered = ORDERED.find(line)
            if (firstOrdered != null) {
                val start = firstOrdered.groupValues[1].toIntOrNull() ?: 1
                val items = mutableListOf(firstOrdered.groupValues[2].trim())
                index++
                while (index < lines.size) {
                    val item = ORDERED.find(lines[index]) ?: break
                    items += item.groupValues[2].trim()
                    index++
                }
                blocks += MarkdownBlock.OrderedList(start, items)
                continue
            }

            val paragraph = mutableListOf<String>()
            while (index < lines.size) {
                val current = lines[index]
                if (current.isBlank()) break
                if (paragraph.isNotEmpty() && startsBlock(lines, index)) break
                paragraph += current.trim()
                index++
            }
            if (paragraph.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(paragraph.joinToString(" "))
            }
        }
        return blocks
    }

    private fun startsBlock(lines: List<String>, index: Int): Boolean {
        val line = lines[index]
        if (line.isBlank()) return true
        if (line.trim().startsWith("```")) return true
        if (HEADING.containsMatchIn(line)) return true
        if (DIVIDER.matches(line)) return true
        if (line.trimStart().startsWith(">")) return true
        if (UNORDERED.containsMatchIn(line)) return true
        if (ORDERED.containsMatchIn(line)) return true
        return isTableStart(lines, index)
    }

    private fun isTableStart(lines: List<String>, index: Int): Boolean {
        if (index + 1 >= lines.size) return false
        val header = lines[index]
        if (header.isBlank() || !header.contains('|')) return false
        return isTableSeparator(lines[index + 1])
    }

    private fun isTableSeparator(line: String): Boolean {
        val trimmed = line.trim()
        if (!trimmed.contains('|') || !trimmed.contains('-')) return false
        val cells = trimmed
            .removePrefix("|")
            .removeSuffix("|")
            .split('|')
        if (cells.isEmpty()) return false
        return cells.all { cell ->
            val normalized = cell.trim().trim(':')
            normalized.length >= 3 && normalized.all { it == '-' }
        }
    }
}
