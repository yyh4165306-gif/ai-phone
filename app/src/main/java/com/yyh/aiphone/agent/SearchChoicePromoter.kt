package com.yyh.aiphone.agent

/** Original search-box input kept for one turn so a direct Tap can be turned into a choice. */
data class SearchInputContext(
    val packageName: String?,
    val query: String,
)

/**
 * Converts a model's direct Tap after a search-box input into [AgentAction.Choose] when the page
 * has multiple plausible targets.
 *
 * Map apps start from the original query, reject HTML/markup clutter and addresses that do not
 * start with the query, and prefer parenthesized branch names such as
 * "万达广场(绵阳涪城店)". WeChat and other apps keep the stricter exact-label rule so a contact and
 * a similarly named group chat are never mixed by a substring match.
 */
object SearchChoicePromoter {

    const val MAX_CHOICES = 4

    private val MAP_PACKAGES = setOf(
        "com.autonavi.minimap",
        "com.baidu.BaiduMap",
        "com.google.android.apps.maps",
    )
    private val HTML_TAG = Regex("<[^>]*>")
    private val GARBAGE_WORDS = listOf("font", "html", "href")
    private val ADDRESS_OR_BODY = Regex(
        "路|街|巷|弄|号|楼|层|室|栋|座|负一|地下|停车场|公交|地铁|入口|出口",
    )

    fun promote(
        action: AgentAction,
        snapshot: ScreenSnapshot,
        afterSearchInput: Boolean,
        context: SearchInputContext?,
    ): AgentAction {
        if (!afterSearchInput || action !is AgentAction.Tap) return action

        if (context != null && isMapSearch(context, snapshot)) {
            val query = context.query.trim()
            if (query.isNotEmpty()) {
                val matches = mapCandidates(query, snapshot)
                if (matches.size >= 2) {
                    return AgentAction.Choose(
                        ids = matches.take(MAX_CHOICES).map { it.index },
                        reason = "搜索「${query.take(20)}」出现多个结果，请选择",
                    )
                }
            }
            // A map search with no multi-result match must not fall back to exact-label choices.
            return action
        }

        val label = action.id
            ?.let { id -> snapshot.nodes.firstOrNull { it.index == id }?.text }
            .orEmpty()
        if (label.isBlank()) return action
        val exactMatches = snapshot.nodes.filter { node ->
            node.enabled &&
                node.clickable &&
                !node.editable &&
                !node.password &&
                node.text == label
        }
        if (exactMatches.size < 2) return action
        return AgentAction.Choose(
            ids = exactMatches.take(MAX_CHOICES).map { it.index },
            reason = "搜索「${label.take(20)}」出现多个同名结果，请选择",
        )
    }

    /**
     * Selection order:
     * 1. Usable, non-editable clickable labels only (HTML/QML clutter is rejected).
     * 2. Parenthesized branch names starting with the query, if at least two remain.
     * 3. Any label starting with the query (excluding the query chip itself).
     * 4. Only then, other labels containing the query as a last resort, while still rejecting
     *    address/body-like text that does not start with the query.
     * Results are de-duplicated by normalized text and capped at [MAX_CHOICES].
     */
    private fun mapCandidates(query: String, snapshot: ScreenSnapshot): List<UiNode> {
        val eligible = snapshot.nodes.filter { node ->
            node.enabled &&
                node.clickable &&
                !node.editable &&
                !node.password &&
                isUsableMapLabel(node.text, query)
        }
        val startsWithMatches = eligible.filter { node ->
            val text = node.text.trim()
            text.startsWith(query, ignoreCase = true) &&
                !text.equals(query, ignoreCase = true)
        }
        val bracketMatches = distinctByNormalizedText(
            startsWithMatches.filter { node -> hasBranchParenthesis(node.text) },
        )
        if (bracketMatches.size >= 2) return bracketMatches

        val broadStartsWith = distinctByNormalizedText(startsWithMatches)
        if (broadStartsWith.size >= 2) return broadStartsWith

        return distinctByNormalizedText(
            eligible.filter { node ->
                val text = node.text.trim()
                text.contains(query, ignoreCase = true) &&
                    !text.equals(query, ignoreCase = true) &&
                    !ADDRESS_OR_BODY.containsMatchIn(text)
            },
        )
    }

    private fun isUsableMapLabel(raw: String, query: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        if (text.startsWith("<")) return false
        if (text.contains('<') || text.contains('>') || text.contains('&')) return false
        val lower = text.lowercase()
        if (GARBAGE_WORDS.any { lower.contains(it) }) return false
        // The query chip itself is not a result branch.
        if (text.equals(query, ignoreCase = true)) return false
        return true
    }

    private fun hasBranchParenthesis(text: String): Boolean =
        text.contains('(') || text.contains('（')

    private fun distinctByNormalizedText(nodes: List<UiNode>): List<UiNode> {
        val seen = HashSet<String>()
        return nodes.filter { node ->
            val key = normalizeText(node.text)
            key.isNotEmpty() && seen.add(key)
        }
    }

    /** Removes markup, all whitespace and case differences for duplicate detection only. */
    private fun normalizeText(text: String): String =
        text.replace(HTML_TAG, "")
            .replace(Regex("\\s+"), "")
            .lowercase()

    private fun isMapSearch(context: SearchInputContext, snapshot: ScreenSnapshot): Boolean {
        if (context.packageName !in MAP_PACKAGES) return false
        return snapshot.packageName == null || snapshot.packageName == context.packageName
    }
}
