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
 * re-captured. Relocation never guesses: if neither the node id/text nor a contained text can be
 * found, the caller asks the human to tap manually instead of tapping blindly.
 */
object CandidateResolver {

    const val MAX_CANDIDATES = 4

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
     * Resolution order: same id and same text, then exact text closest to the old centre, then a
     * node whose text contains the old text closest to the old centre.
     */
    fun relocate(candidate: AgentCandidate, snapshot: ScreenSnapshot): UiNode? {
        snapshot.nodes.firstOrNull { node ->
            node.enabled && node.index == candidate.nodeId && node.text == candidate.text
        }?.let { return it }
        if (candidate.text.isBlank()) return null

        closest(
            snapshot.nodes.filter { node ->
                node.enabled && node.text == candidate.text
            },
            candidate,
        )?.let { return it }
        return closest(
            snapshot.nodes.filter { node ->
                node.enabled && node.text.contains(candidate.text)
            },
            candidate,
        )
    }

    private fun closest(nodes: List<UiNode>, candidate: AgentCandidate): UiNode? {
        if (nodes.isEmpty()) return null
        return nodes.minByOrNull { node ->
            val dx = (node.centerX - candidate.centerX).toLong()
            val dy = (node.centerY - candidate.centerY).toLong()
            dx * dx + dy * dy
        }
    }

    private fun candidateLabel(node: UiNode): String {
        val label = node.text.ifBlank { node.contentDescription }
            .ifBlank { node.hint }
            .trim()
        return label.ifBlank { "节点 ${node.index}" }
    }
}
