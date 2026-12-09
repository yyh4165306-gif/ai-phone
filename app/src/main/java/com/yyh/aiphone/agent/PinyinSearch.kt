package com.yyh.aiphone.agent

import android.icu.text.Transliterator
import java.text.Normalizer

/**
 * Converts a Chinese search query to continuous lowercase pinyin with Android's built-in
 * Han-Latin transliterator.
 *
 * Only auto-search boxes in the whitelisted apps are converted; chat/message inputs stay Chinese.
 * Any failure or empty result returns null so the caller writes the original text instead.
 */
object PinyinSearch {

    private const val HAN_LATIN = "Han-Latin"

    private val SEARCH_PACKAGES = setOf(
        "com.tencent.mm",
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
        "com.google.android.apps.maps",
    )
    private val SEARCH_ID = Regex("search|query|keyword", RegexOption.IGNORE_CASE)
    private val SEARCH_WORD = Regex("搜索|搜一搜|查找|查询|search|query", RegexOption.IGNORE_CASE)
    private val CHAT_WORD = Regex(
        "消息|回复|评论|备注|密码|验证码|手机号|邮箱|账号|昵称|签名",
        RegexOption.IGNORE_CASE,
    )

    @Volatile
    private var transliterator: Transliterator? = null

    @Volatile
    private var transliteratorFailed = false

    /**
     * Converts Han characters to continuous pinyin such as `wenshuipingzouzou`.
     * Returns null for blank input, an empty transliteration or a transliterator failure.
     */
    fun toPinyin(raw: String): String? = convert(raw) { text -> icuTransliterate(text) }

    /** Testable conversion core: [transliterate] returns Han-Latin text or null on failure. */
    internal fun convert(raw: String, transliterate: (String) -> String?): String? {
        if (raw.isBlank()) return null
        val latin = runCatching { transliterate(raw) }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return null
        return normalize(latin)
    }

    /**
     * Decides whether an editable target should auto-convert. [viewId] is the strongest signal;
     * chat-like labels suppress conversion unless the resource id explicitly says search.
     */
    fun isSearchInput(
        packageName: String?,
        viewId: String,
        nodeText: String,
        hint: String,
        contentDescription: String,
    ): Boolean {
        if (packageName !in SEARCH_PACKAGES) return false
        val fields = listOf(nodeText, hint, contentDescription)
        val idIsSearch = SEARCH_ID.containsMatchIn(viewId)
        val hasSearchWord = fields.any { SEARCH_WORD.containsMatchIn(it) }
        if (!idIsSearch && !hasSearchWord) return false
        val hasChatWord = fields.any { CHAT_WORD.containsMatchIn(it) }
        return !(hasChatWord && !idIsSearch)
    }

    /**
     * Resolves the text that should be written into a live editable node.
     *
     * [pinyinOverride] true forces conversion, false forbids it, null uses [isSearchInput].
     */
    fun resolveInputText(
        text: String,
        pinyinOverride: Boolean?,
        packageName: String?,
        viewId: String,
        nodeText: String,
        hint: String,
        contentDescription: String,
        convert: (String) -> String? = ::toPinyin,
    ): PinyinResolution {
        val searchInput = isSearchInput(
            packageName = packageName,
            viewId = viewId,
            nodeText = nodeText,
            hint = hint,
            contentDescription = contentDescription,
        )
        val shouldConvert = when (pinyinOverride) {
            true -> true
            false -> false
            null -> searchInput
        }
        if (!shouldConvert || text.isBlank()) {
            return PinyinResolution(text = text, converted = false, searchInput = searchInput)
        }
        val convertedText = runCatching { convert(text) }.getOrNull()
            ?.let { normalize(it) }
            ?.takeIf { it.isNotBlank() }
            ?: return PinyinResolution(text = text, converted = false, searchInput = searchInput)
        return PinyinResolution(
            text = convertedText,
            converted = convertedText != text,
            searchInput = searchInput,
        )
    }

    /**
     * Merges live editable evidence with the snapshot target. Some apps (for example Amap) put
     * their search placeholder on a container/sibling node, while the live editable reports an
     * empty text/hint/viewId. Only blank live fields fall back, so a chat box's own text still wins.
     */
    fun resolveInputText(
        text: String,
        pinyinOverride: Boolean?,
        live: InputEvidence,
        target: InputEvidence? = null,
        convert: (String) -> String? = ::toPinyin,
    ): PinyinResolution {
        val evidence = mergeEvidence(live, target)
        return resolveInputText(
            text = text,
            pinyinOverride = pinyinOverride,
            packageName = evidence.packageName,
            viewId = evidence.viewId,
            nodeText = evidence.text,
            hint = evidence.hint,
            contentDescription = evidence.contentDescription,
            convert = convert,
        )
    }

    /** Per-field fallback to the snapshot target only when the live value is blank. */
    fun mergeEvidence(live: InputEvidence, target: InputEvidence?): InputEvidence {
        if (target == null) return live
        return InputEvidence(
            packageName = live.packageName ?: target.packageName,
            viewId = live.viewId.ifBlank { target.viewId },
            text = live.text.ifBlank { target.text },
            hint = live.hint.ifBlank { target.hint },
            contentDescription = live.contentDescription.ifBlank { target.contentDescription },
        )
    }

    /**
     * Normalizes Han-Latin output: removes tone marks, maps ü to v, lowercases and keeps only
     * `[a-z0-9]`, producing continuous pinyin without spaces or apostrophes.
     */
    internal fun normalize(latin: String): String? {
        val decomposed = Normalizer.normalize(latin, Normalizer.Form.NFD)
        val output = StringBuilder(decomposed.length)
        var index = 0
        while (index < decomposed.length) {
            val char = decomposed[index]
            if (char == 'u' || char == 'U') {
                var next = index + 1
                var hasDiaeresis = false
                while (next < decomposed.length && isCombiningMark(decomposed[next])) {
                    if (decomposed[next] == '\u0308') hasDiaeresis = true
                    next++
                }
                output.append(if (hasDiaeresis) 'v' else 'u')
                index = next
                continue
            }
            if (!isCombiningMark(char)) {
                val lower = char.lowercaseChar()
                if (lower in 'a'..'z' || lower in '0'..'9') output.append(lower)
            }
            index++
        }
        return output.toString().takeIf { it.isNotEmpty() }
    }

    private fun isCombiningMark(char: Char): Boolean {
        val type = Character.getType(char)
        return type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt()
    }

    private fun icuTransliterate(text: String): String? {
        if (transliteratorFailed) return null
        val engine = synchronized(this) {
            if (transliteratorFailed) return null
            transliterator ?: runCatching { Transliterator.getInstance(HAN_LATIN) }
                .onFailure { transliteratorFailed = true }
                .getOrNull()
                ?.also { transliterator = it }
        } ?: return null
        return synchronized(this) {
            runCatching { engine.transliterate(text) }.getOrNull()
        }
    }
}

/** Result of pinyin resolution. [text] is what the executor should write. */
data class PinyinResolution(
    val text: String,
    val converted: Boolean,
    val searchInput: Boolean,
)

/** Search-relevant fields from a live editable node or its snapshot target. */
data class InputEvidence(
    val packageName: String?,
    val viewId: String = "",
    val text: String = "",
    val hint: String = "",
    val contentDescription: String = "",
)
