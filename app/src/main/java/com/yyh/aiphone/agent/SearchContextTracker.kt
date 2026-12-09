package com.yyh.aiphone.agent

/**
 * Keeps the recent search-box input alive for a few subsequent actions, so the common
 * "input → tap search button → tap result" flow can still be promoted to a manual choice.
 *
 * The budget counts actions after the input. [consumeAction] is called for non-terminal actions
 * such as Tap/Wait/Swipe; a failed promotion must not clear the context, while an explicit
 * [clear] is required for leaving the search flow.
 */
class SearchContextTracker(
    private val maxActions: Int = DEFAULT_MAX_ACTIONS,
) {

    private var context: SearchInputContext? = null
    private var remainingActions = 0

    val isActive: Boolean
        get() = context != null && remainingActions > 0

    val actionsRemaining: Int
        get() = remainingActions

    fun start(query: String, packageName: String?) {
        val normalized = query.trim()
        if (normalized.isEmpty()) {
            clear()
            return
        }
        context = SearchInputContext(packageName = packageName, query = normalized)
        remainingActions = maxActions
    }

    /**
     * Returns the context while it is inside its action window and the foreground package still
     * matches. A detected package change clears the context immediately.
     */
    fun active(currentPackage: String?): SearchInputContext? {
        val current = context ?: return null
        if (current.packageName != null &&
            currentPackage != null &&
            current.packageName != currentPackage
        ) {
            clear()
            return null
        }
        if (remainingActions <= 0) {
            clear()
            return null
        }
        return current
    }

    /** Counts one Tap/TapXy/Wait/Swipe after the search input; does not clear on its own. */
    fun consumeAction() {
        if (context == null) return
        remainingActions--
        if (remainingActions <= 0) clear()
    }

    fun clear() {
        context = null
        remainingActions = 0
    }

    companion object {
        const val DEFAULT_MAX_ACTIONS = 3
    }
}
