package com.yyh.aiphone.ui

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.yyh.aiphone.agent.AgentCandidate
import com.yyh.aiphone.debug.AppLog
import com.yyh.aiphone.service.TriggerAccessibilityService
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Draws one orange numbered badge over every `choose` candidate. Badges are accessibility overlays
 * (no extra permission), clickable, and are the primary manual choice surface on the target screen.
 * The panel buttons in [FloatingCapsuleManager] remain available when a badge is hard to tap.
 */
class CandidateOverlayManager(
    private val service: TriggerAccessibilityService,
    private val onChoose: (Int) -> Unit,
) {

    private val windowManager: WindowManager =
        service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density
    private val badges = ArrayList<Badge>()
    private var shown: List<AgentCandidate> = emptyList()
    private var actionPassthrough = false

    fun show(candidates: List<AgentCandidate>) {
        val limited = candidates.take(MAX_BADGES)
        if (limited == shown && badges.size == limited.size) return
        hide()
        shown = limited
        if (limited.isEmpty()) return
        val size = dp(BADGE_SIZE_DP)
        val maxX = (screenWidth() - size).coerceAtLeast(0)
        val maxY = (screenHeight() - size).coerceAtLeast(0)
        val placedY = ArrayList<Int>(limited.size)
        limited.forEach { candidate ->
            val view = TextView(service).apply {
                text = candidate.number.toString()
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                contentDescription = "选择候选 ${candidate.number}"
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(BADGE_COLOR)
                }
                elevation = dpF(6f)
                isClickable = true
                isFocusable = false
                setOnClickListener {
                    hide()
                    onChoose(candidate.number)
                }
            }
            val y = staggerY(
                desired = clamp(candidate.bounds.top, maxY),
                placed = placedY,
                badgeSize = size,
                maxY = maxY,
            )
            val params = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags(),
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = clamp(candidate.bounds.left, maxX)
                this.y = y
            }
            val added = runCatching { windowManager.addView(view, params) }
                .onFailure { AppLog.w(TAG, "添加候选角标失败: ${it.message}") }
                .isSuccess
            if (added) {
                badges.add(Badge(view, params))
                placedY.add(y)
            }
        }
    }

    fun hide() {
        if (badges.isEmpty()) {
            shown = emptyList()
            return
        }
        badges.forEach { badge ->
            runCatching { windowManager?.removeView(badge.view) }
        }
        badges.clear()
        shown = emptyList()
    }

    fun destroy() {
        hide()
    }

    fun setActionPassthrough(enabled: Boolean) {
        if (actionPassthrough == enabled) return
        actionPassthrough = enabled
        val targetFlags = flags()
        badges.forEach { badge ->
            if (badge.params.flags == targetFlags) return@forEach
            badge.params.flags = targetFlags
            runCatching { windowManager?.updateViewLayout(badge.view, badge.params) }
        }
    }

    private fun flags(): Int =
        BASE_FLAGS or if (actionPassthrough) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            0
        }

    private fun clamp(value: Int, max: Int): Int = value.coerceIn(0, max.coerceAtLeast(0))

    /**
     * Candidate rows can share almost the same top coordinate, which makes their number badges
     * overlap. Keep one full badge height between placed badges; try below first, then above when
     * the bottom edge is reached.
     */
    private fun staggerY(
        desired: Int,
        placed: List<Int>,
        badgeSize: Int,
        maxY: Int,
    ): Int {
        if (placed.none { abs(it - desired) < badgeSize }) return desired
        var offset = badgeSize
        val maxOffset = badgeSize * MAX_BADGES
        while (offset <= maxOffset) {
            val down = (desired + offset).coerceAtMost(maxY)
            if (placed.none { abs(it - down) < badgeSize }) return down
            val up = (desired - offset).coerceAtLeast(0)
            if (placed.none { abs(it - up) < badgeSize }) return up
            offset += badgeSize
        }
        return desired
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dpF(value: Float): Float = value * density

    private fun screenWidth(): Int = service.resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = service.resources.displayMetrics.heightPixels

    private data class Badge(
        val view: View,
        val params: WindowManager.LayoutParams,
    )

    private companion object {
        const val TAG = "CandidateOverlay"
        const val MAX_BADGES = 4
        const val BADGE_SIZE_DP = 34
        const val BADGE_COLOR = 0xFFE65100.toInt()
        const val BASE_FLAGS = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    }
}
