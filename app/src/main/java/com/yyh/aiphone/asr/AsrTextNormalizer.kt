package com.yyh.aiphone.asr

/**
 * Cleans raw ASR output before it is handed to the agent.
 *
 * Streaming Chinese models often emit a space between every token ("你 好 世 界"). Those spaces
 * are removed while spaces between Latin words/numbers are preserved ("打开 WeChat 8.0"). The
 * result is capped at [MAX_LENGTH] code points by default; meeting transcription uses the
 * [normalize] overload with a larger limit. Obviously useless utterances (blank, pure punctuation,
 * pure interjections) are rejected by [isUsable].
 */
object AsrTextNormalizer {

    const val MAX_LENGTH = 200

    private const val CJK = "\\u3400-\\u4dbf\\u4e00-\\u9fff"
    private const val CJK_PUNCTUATION = "，。！？、；：（）【】《》“”‘’…—～·"

    private val whitespace = Regex("[\\s\\u3000]+")
    private val spaceBetweenCjk = Regex("(?<=[$CJK])\\s+(?=[$CJK])")
    private val spaceBeforeCjkPunctuation = Regex("(?<=[$CJK])\\s+(?=[$CJK_PUNCTUATION])")
    private val spaceAfterCjkPunctuation = Regex("(?<=[$CJK_PUNCTUATION])\\s+(?=[$CJK])")

    private val interjections = setOf(
        '嗯', '啊', '哦', '呃', '额', '唉', '哎', '呀', '唔', '噢', '喔', '诶', '嘿', '哈', '呵', '哼',
    )

    fun normalize(raw: String): String = normalize(raw, MAX_LENGTH)

    /**
     * Same cleanup as [normalize], but caps the result at [maxLength] code points. Meeting
     * transcription passes a much larger limit so a long utterance is not cut at 200 characters.
     */
    fun normalize(raw: String, maxLength: Int): String {
        require(maxLength > 0) { "maxLength must be positive" }
        var text = raw.trim()
        if (text.isEmpty()) return ""
        text = whitespace.replace(text, " ")
        text = spaceBetweenCjk.replace(text, "")
        text = spaceBeforeCjkPunctuation.replace(text, "")
        text = spaceAfterCjkPunctuation.replace(text, "")
        text = text.trim()

        if (text.codePointCount(0, text.length) <= maxLength) return text
        val end = text.offsetByCodePoints(0, maxLength)
        return text.substring(0, end).trimEnd()
    }

    fun isUsable(raw: String): Boolean {
        val text = normalize(raw)
        if (text.isEmpty()) return false

        var index = 0
        var hasMeaningfulCharacter = false
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (Character.isLetterOrDigit(codePoint)) {
                hasMeaningfulCharacter = true
                break
            }
            index += Character.charCount(codePoint)
        }
        if (!hasMeaningfulCharacter) return false

        return !isOnlyInterjections(text)
    }

    private fun isOnlyInterjections(text: String): Boolean {
        var index = 0
        var sawInterjection = false
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            index += Character.charCount(codePoint)
            if (Character.isWhitespace(codePoint) || isPunctuationOrSymbol(codePoint)) continue
            if (codePoint > 0xFFFF || codePoint.toChar() !in interjections) return false
            sawInterjection = true
        }
        return sawInterjection
    }

    private fun isPunctuationOrSymbol(codePoint: Int): Boolean = when (Character.getType(codePoint)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
        Character.MATH_SYMBOL.toInt(),
        Character.CURRENCY_SYMBOL.toInt(),
        Character.MODIFIER_SYMBOL.toInt(),
        Character.OTHER_SYMBOL.toInt(),
        Character.SPACE_SEPARATOR.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        Character.CONTROL.toInt(),
        Character.FORMAT.toInt(),
        -> true

        else -> false
    }
}
