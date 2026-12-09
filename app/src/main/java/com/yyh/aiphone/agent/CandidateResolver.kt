package com.yyh.aiphone.agent

/** Screen bounds captured from the original candidate node. */
data class CandidateBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/** One manual-choice candidate shown in the overlay and spoken by TTS. */
data class AgentCandidate(
    val number: Int,
    val nodeId: Int,
    val label: String,
    val text: String,
    val centerX: Int,
    val centerY: Int,
    val normX: Int,
    val normY: Int,
    val bounds: CandidateBounds,
)

/**
 * Builds candidates from a model `choose` action and relocates the user's choice after the page is
 * re-captured. Relocation never guesses: only an exact text match is accepted, the nearest old
 * centre wins, and a reused node index is only a tie-breaker. Missing or ambiguous targets return
 * null so the caller asks the human to tap manually.
 */
object CandidateResolver {

    const val MAX_CANDIDATES = 4
    internal const val MAX_RELOCATE_DISTANCE_PX = 480

    fun build(ids: List<Int>, snapshot: ScreenSnapshot): List<AgentCandidate> {
        val seen = HashSet<Int>()
        val candidates = ArrayList<AgentCandidate>(MAX_CANDIDATES)
        for (id in ids) {
            if (candidates.size >= MAX_CANDIDATES) break
            if (!seen.add(id)) continue
            val node = snapshot.nodes.firstOrNull { it.index == id } ?: continue
            if (!node.enabled) continue
            val label = candidateLabel(node)
            candidates.add(
                AgentCandidate(
                    number = candidates.size + 1,
                    nodeId = node.index,
                    label = label,
                    text = node.text,
                    centerX = node.centerX,
                    centerY = node.centerY,
                    normX = node.normX,
                    normY = node.normY,
                    bounds = CandidateBounds(
                        left = node.left,
                        top = node.top,
                        right = node.right,
                        bottom = node.bottom,
                    ),
                ),
            )
        }
        return candidates
    }

    /**
     * Exact text only. Among same-text nodes the one closest to the old centre wins; a matching
     * node index is only a tie-breaker. A large displacement or a blank text is rejected instead of
     * guessing, because a rebuilt tree can reuse an index for a different person.
     */
    fun relocate(candidate: AgentCandidate, snapshot: ScreenSnapshot): UiNode? {
        val targetText = candidate.text.trim()
        if (targetText.isEmpty()) return null

        val closest = snapshot.nodes
            .asSequence()
            .filter { node -> node.enabled && node.text.trim() == targetText }
            .minWithOrNull(
                compareBy<UiNode> { node -> distanceSq(node, candidate) }
                    .thenBy { node -> if (node.index == candidate.nodeId) 0 else 1 },
            )
            ?: return null

        if (distanceSq(closest, candidate) >
            MAX_RELOCATE_DISTANCE_PX.toLong() * MAX_RELOCATE_DISTANCE_PX
        ) {
            return null
        }
        return closest
    }

    private fun distanceSq(node: UiNode, candidate: AgentCandidate): Long {
        val dx = (node.centerX - candidate.centerX).toLong()
        val dy = (node.centerY - candidate.centerY).toLong()
        return dx * dx + dy * dy
    }

    private fun candidateLabel(node: UiNode): String {
        val label = node.text.ifBlank { node.contentDescription }
            .ifBlank { node.hint }
            .trim()
        return label.ifBlank { "节点 ${node.index}" }
    }
}
