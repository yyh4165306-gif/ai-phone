package com.yyh.aiphone.agent

/**
 * Safety predicates for interactions based on a vision snapshot.
 *
 * A vision-derived coordinate is only safe when the foreground package was confirmed. Without a
 * package name, a late screen transition could make the same coordinates hit another app.
 */
object VisionGuard {

    fun isUnsafeVisionInteraction(snapshot: ScreenSnapshot, action: AgentAction): Boolean {
        if (snapshot.source != "vision") return false
        if (!snapshot.packageName.isNullOrBlank()) return false
        return action is AgentAction.Tap ||
            action is AgentAction.TapXy ||
            action is AgentAction.Input ||
            action is AgentAction.Swipe
    }
}
