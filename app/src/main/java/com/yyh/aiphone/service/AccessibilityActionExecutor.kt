package com.yyh.aiphone.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.yyh.aiphone.agent.AgentAction
import com.yyh.aiphone.agent.InputEvidence
import com.yyh.aiphone.agent.PinyinSearch
import com.yyh.aiphone.agent.ScreenSnapshot
import com.yyh.aiphone.agent.UiNode
import com.yyh.aiphone.agent.VisionGuard
import com.yyh.aiphone.debug.AppLog
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Result of one [AccessibilityActionExecutor.execute] call. [action] is the action actually
 * executed: for an auto-converted search box it carries the written pinyin text.
 */
data class ActionExecution(
    val success: Boolean,
    val action: AgentAction,
    val pinyinConverted: Boolean = false,
    val originalText: String? = null,
    val searchInput: Boolean = false,
)

/**
 * Executes one parsed [AgentAction] through the accessibility service. Every method is a `suspend`
 * function so the state machine can keep the UI responsive; the service itself never starts a
 * resident thread or keeps nodes after the call returns.
 */
class AccessibilityActionExecutor(private val service: TriggerAccessibilityService) {

    suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot): ActionExecution {
        // A vision snapshot without a confirmed foreground package cannot safely inject taps or
        // text: the user may have switched apps while the screenshot was being recognized.
        if (VisionGuard.isUnsafeVisionInteraction(snapshot, action)) {
            AppLog.w(TAG, "动作取消：视觉快照缺少前台包名")
            return ActionExecution(false, action)
        }
        // A tap/input is only valid while the app that produced the snapshot is still foreground.
        // Otherwise a window transition (or an overlay) could make us interact with a different app,
        // e.g. typing a WeChat message into AI Phone's own Base URL field.
        val needsForeground = action is AgentAction.Tap ||
            action is AgentAction.TapXy ||
            action is AgentAction.Input ||
            action is AgentAction.Swipe
        if (needsForeground && !activePackageMatches(snapshot.packageName)) {
            AppLog.w(TAG, "动作取消：前台已不是 ${snapshot.packageName}")
            return ActionExecution(false, action)
        }
        return when (action) {
            is AgentAction.Tap -> ActionExecution(tapNode(action, snapshot), action)
            is AgentAction.TapXy ->
                ActionExecution(tapNormalized(action.xNorm, action.yNorm, snapshot), action)
            is AgentAction.Input -> {
                val outcome = input(action, snapshot)
                ActionExecution(
                    success = outcome.success,
                    action = outcome.action,
                    pinyinConverted = outcome.pinyinConverted,
                    originalText = outcome.originalText,
                    searchInput = outcome.searchInput,
                )
            }

            is AgentAction.Swipe -> ActionExecution(swipe(action, snapshot), action)
            AgentAction.Back -> ActionExecution(
                globalAction(AccessibilityService.GLOBAL_ACTION_BACK),
                action,
            )

            AgentAction.Home -> ActionExecution(
                globalAction(AccessibilityService.GLOBAL_ACTION_HOME),
                action,
            )

            is AgentAction.OpenApp -> ActionExecution(openApp(action.pkg), action)
            is AgentAction.Wait -> {
                delay(action.ms.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS).toLong())
                ActionExecution(true, action)
            }

            is AgentAction.Choose,
            is AgentAction.AskHuman,
            is AgentAction.Done,
            -> ActionExecution(true, action)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tap / swipe

    private suspend fun tapNode(action: AgentAction.Tap, snapshot: ScreenSnapshot): Boolean {
        val id = action.id ?: return false
        val node = snapshot.nodes.firstOrNull { it.index == id }
        if (node == null) {
            AppLog.w(TAG, "点击失败：界面树里没有 id=$id")
            return false
        }
        AppLog.i(TAG, "点击 id=$id «${node.text.take(24)}» @(${node.centerX},${node.centerY})")
        if (!tapPixels(node.centerX, node.centerY)) return false
        delay(TAP_SETTLE_MS)
        return true
    }

    private suspend fun tapNormalized(x: Int, y: Int, snapshot: ScreenSnapshot): Boolean {
        val px = normToPixel(x, snapshot.width)
        val py = normToPixel(y, snapshot.height)
        AppLog.i(
            TAG,
            "tap_xy norm=($x,$y) -> px=($px,$py) snapshot=" +
                "${snapshot.width}x${snapshot.height} source=${snapshot.source} " +
                "screen=${screenWidth()}x${screenHeight()}",
        )
        if (!tapPixels(px, py)) return false
        delay(TAP_SETTLE_MS)
        return true
    }

    private suspend fun tapPixels(x: Int, y: Int): Boolean {
        val safeX = x.coerceIn(0, (screenWidth() - 1).coerceAtLeast(0)).toFloat()
        val safeY = y.coerceIn(0, (screenHeight() - 1).coerceAtLeast(0)).toFloat()
        val path = Path().apply {
            moveTo(safeX, safeY)
            lineTo(safeX, safeY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS))
            .build()
        return dispatchGesture(gesture)
    }

    private suspend fun swipe(action: AgentAction.Swipe, snapshot: ScreenSnapshot): Boolean {
        val fromX = normToPixel(action.fromX, snapshot.width).toFloat()
        val fromY = normToPixel(action.fromY, snapshot.height).toFloat()
        val toX = normToPixel(action.toX, snapshot.width).toFloat()
        val toY = normToPixel(action.toY, snapshot.height).toFloat()
        val path = Path().apply {
            moveTo(fromX, fromY)
            lineTo(toX, toY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATION_MS))
            .build()
        if (!dispatchGesture(gesture)) return false
        delay(SWIPE_SETTLE_MS)
        return true
    }

    private suspend fun globalAction(action: Int): Boolean {
        val performed = withContext(Dispatchers.Main.immediate) {
            runCatching { service.performGlobalAction(action) }.getOrDefault(false)
        }
        delay(GLOBAL_ACTION_SETTLE_MS)
        return performed
    }

    private suspend fun dispatchGesture(gesture: GestureDescription): Boolean =
        withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val callback = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    }
                    val accepted = runCatching {
                        service.dispatchGesture(gesture, callback, null)
                    }.getOrDefault(false)
                    if (!accepted && continuation.isActive) continuation.resume(false)
                }
            } ?: false
        }

    // ---------------------------------------------------------------------------------------------
    // Text input

    private suspend fun input(action: AgentAction.Input, snapshot: ScreenSnapshot): InputOutcome {
        val target = action.id?.let { id -> snapshot.nodes.firstOrNull { it.index == id } }
        if (action.id != null && target == null) {
            AppLog.w(TAG, "输入失败：界面树里没有 id=${action.id}")
            return InputOutcome.failure(action)
        }
        val preferredPoint = target?.let { it.centerX to it.centerY }
        if (target != null) {
            AppLog.i(
                TAG,
                "输入 id=${action.id} «${target.text.take(24)}» " +
                    "@(${target.centerX},${target.centerY}) len=${action.text.length}",
            )
            if (!tapPixels(target.centerX, target.centerY)) return InputOutcome.failure(action)
            delay(INPUT_FOCUS_DELAY_MS)
        }

        val root = withContext(Dispatchers.Main.immediate) {
            runCatching { service.rootInActiveWindow }.getOrNull()
        }
        if (root == null) {
            AppLog.w(TAG, "输入失败：rootInActiveWindow 为空")
            return InputOutcome.failure(action)
        }
        try {
            val rootPackage = runCatching { root.packageName?.toString() }.getOrNull()
            if (snapshot.packageName != null && rootPackage != snapshot.packageName) {
                AppLog.w(
                    TAG,
                    "输入取消：前台已从 ${snapshot.packageName} 变为 $rootPackage",
                )
                return InputOutcome.failure(action)
            }
            val editable = findEditable(root, preferredPoint)
            if (editable == null) {
                AppLog.w(TAG, "输入失败：找不到可编辑节点")
                return InputOutcome.failure(action)
            }
            try {
                // Pinyin conversion happens only after the live editable target is known. SafetyGate
                // has already checked the original Chinese action before this method runs.
                // Amap and similar apps often leave the live editable's text/hint/viewId empty and
                // expose the search placeholder on a container/sibling node captured in the
                // snapshot. Blank live fields therefore fall back to the snapshot target's fields.
                val liveEvidence = InputEvidence(
                    packageName = rootPackage ?: snapshot.packageName,
                    viewId = runCatching { editable.viewIdResourceName }
                        .getOrNull()
                        .orEmpty(),
                    text = runCatching { editable.text }
                        .getOrNull()
                        ?.toString()
                        .orEmpty(),
                    hint = runCatching { editable.hintText }
                        .getOrNull()
                        ?.toString()
                        .orEmpty(),
                    contentDescription = runCatching { editable.contentDescription }
                        .getOrNull()
                        ?.toString()
                        .orEmpty(),
                )
                val targetEvidence = target?.let { node ->
                    InputEvidence(
                        packageName = snapshot.packageName,
                        viewId = node.viewId,
                        text = node.text,
                        hint = node.hint,
                        contentDescription = node.contentDescription,
                    )
                }
                val resolution = PinyinSearch.resolveInputText(
                    text = action.text,
                    pinyinOverride = action.pinyin,
                    live = liveEvidence,
                    target = targetEvidence,
                )
                val actualAction = if (resolution.converted) {
                    action.copy(text = resolution.text, pinyin = true)
                } else {
                    action
                }
                AppLog.i(
                    TAG,
                    "输入解析 pinyin=${resolution.converted} searchInput=${resolution.searchInput} " +
                        "len=${resolution.text.length}",
                )
                val ok = setText(editable, resolution.text)
                if (ok) delay(INPUT_SETTLE_MS)
                return InputOutcome(
                    success = ok,
                    action = actualAction,
                    pinyinConverted = resolution.converted,
                    originalText = if (resolution.converted) action.text else null,
                    searchInput = resolution.searchInput,
                )
            } finally {
                recycle(editable)
            }
        } finally {
            recycle(root)
        }
    }

    private data class InputOutcome(
        val success: Boolean,
        val action: AgentAction.Input,
        val pinyinConverted: Boolean = false,
        val originalText: String? = null,
        val searchInput: Boolean = false,
    ) {
        companion object {
            fun failure(action: AgentAction.Input): InputOutcome = InputOutcome(false, action)
        }
    }

    /**
     * Prefers the focused input, then an editable node containing the tapped point, then the first
     * editable node in the window. Nodes other than the returned one are recycled in `finally`.
     */
    private fun findEditable(
        root: AccessibilityNodeInfo,
        preferredPoint: Pair<Int, Int>?,
    ): AccessibilityNodeInfo? {
        val focused = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (focused != null) {
            if (isEditableNode(focused)) return focused
            recycle(focused)
        }

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val visited = ArrayList<AccessibilityNodeInfo>()
        var fallback: AccessibilityNodeInfo? = null
        var result: AccessibilityNodeInfo? = null
        queue.addLast(root)
        try {
            while (queue.isNotEmpty() && visited.size < MAX_EDITABLE_VISITED) {
                val node = queue.removeFirst()
                visited.add(node)
                if (node !== root && isEditableNode(node)) {
                    if (preferredPoint != null && containsPoint(node, preferredPoint)) {
                        result = node
                        break
                    }
                    if (fallback == null) fallback = node
                }
                val childCount = runCatching { node.childCount }.getOrDefault(0)
                for (index in 0 until childCount) {
                    runCatching { node.getChild(index) }.getOrNull()?.let(queue::addLast)
                }
            }
            result = result ?: fallback
            return result
        } finally {
            visited.forEach { node ->
                if (node !== root && node !== result) recycle(node)
            }
            while (queue.isNotEmpty()) {
                val queued = queue.removeFirst()
                if (queued !== root && queued !== result) recycle(queued)
            }
        }
    }

    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean =
        runCatching { node.isEditable }.getOrDefault(false) &&
            runCatching { node.isVisibleToUser }.getOrDefault(false) &&
            runCatching { node.isEnabled }.getOrDefault(false)

    private fun containsPoint(node: AccessibilityNodeInfo, point: Pair<Int, Int>): Boolean {
        val bounds = Rect()
        val ok = runCatching { node.getBoundsInScreen(bounds) }.isSuccess
        return ok && bounds.contains(point.first, point.second)
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val arguments = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text,
            )
        }
        val set = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
        }.getOrDefault(false)
        if (set) return true

        AppLog.w(TAG, "ACTION_SET_TEXT 失败，回退剪贴板粘贴")
        val clipboard = service.getSystemService(ClipboardManager::class.java) ?: return false
        val copied = runCatching {
            clipboard.setPrimaryClip(ClipData.newPlainText("AI Phone 输入", text))
        }.isSuccess
        if (!copied) return false
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        return runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }.getOrDefault(false)
    }

    /**
     * Repeats the previous action when the screen did not change. The first retry repeats the
     * gesture (WeChat often swallows the first tap during an animation); later retries use a
     * node-level ACTION_CLICK, which works when coordinate input is delivered to the wrong layer.
     */
    suspend fun retryLastAction(
        action: AgentAction,
        snapshot: ScreenSnapshot,
        useNodeAction: Boolean,
    ): Boolean {
        val needsForeground = action is AgentAction.Tap ||
            action is AgentAction.TapXy ||
            action is AgentAction.Swipe
        if (needsForeground && !activePackageMatches(snapshot.packageName)) {
            AppLog.w(TAG, "重试取消：前台已不是 ${snapshot.packageName}")
            return false
        }
        return when (action) {
            is AgentAction.Tap -> {
                val node = action.id?.let { id -> snapshot.nodes.firstOrNull { it.index == id } }
                if (node == null) {
                    false
                } else if (useNodeAction &&
                    performNodeClick(node, snapshot.packageName)
                ) {
                    delay(TAP_SETTLE_MS)
                    true
                } else {
                    val tapped = tapPixels(node.centerX, node.centerY)
                    if (tapped) delay(TAP_SETTLE_MS)
                    tapped
                }
            }

            is AgentAction.TapXy -> tapNormalized(action.xNorm, action.yNorm, snapshot)
            is AgentAction.Swipe -> swipe(action, snapshot)
            is AgentAction.OpenApp -> openApp(action.pkg)
            AgentAction.Back -> globalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            AgentAction.Home -> globalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            else -> false
        }
    }

    /** Re-reads the live window and invokes ACTION_CLICK on the matching clickable node. */
    private suspend fun performNodeClick(
        target: UiNode,
        expectedPackage: String?,
    ): Boolean {
        val root = withContext(Dispatchers.Main.immediate) {
            runCatching { service.rootInActiveWindow }.getOrNull()
        } ?: return false
        try {
            val rootPackage = runCatching { root.packageName?.toString() }.getOrNull()
            if (expectedPackage != null && rootPackage != expectedPackage) {
                AppLog.w(TAG, "节点点击取消：前台已从 $expectedPackage 变为 $rootPackage")
                return false
            }
            val node = findClickableNode(root, target) ?: return false
            return try {
                withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }.getOrDefault(false)
                }
            } finally {
                recycle(node)
            }
        } finally {
            recycle(root)
        }
    }

    /**
     * Finds the live node matching a pruned snapshot entry. Prefers a clickable node whose bounds
     * contain the snapshot centre, then a clickable node with identical text/description.
     */
    private fun findClickableNode(
        root: AccessibilityNodeInfo,
        target: UiNode,
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        val visited = ArrayList<AccessibilityNodeInfo>()
        var result: AccessibilityNodeInfo? = null
        queue.addLast(root)
        try {
            while (queue.isNotEmpty() && visited.size < MAX_CLICKABLE_VISITED) {
                val node = queue.removeFirst()
                visited.add(node)
                if (node !== root && isClickableNode(node)) {
                    val bounds = Rect()
                    val hasBounds = runCatching { node.getBoundsInScreen(bounds) }.isSuccess
                    val containsCentre = hasBounds && bounds.contains(target.centerX, target.centerY)
                    val sameText = target.text.isNotBlank() && runCatching {
                        node.text?.toString() == target.text ||
                            node.contentDescription?.toString() == target.text
                    }.getOrDefault(false)
                    if (containsCentre || sameText) {
                        result = node
                        break
                    }
                }
                val childCount = runCatching { node.childCount }.getOrDefault(0)
                for (index in 0 until childCount) {
                    runCatching { node.getChild(index) }.getOrNull()?.let(queue::addLast)
                }
            }
            return result
        } finally {
            visited.forEach { node ->
                if (node !== root && node !== result) recycle(node)
            }
            while (queue.isNotEmpty()) {
                val queued = queue.removeFirst()
                if (queued !== root && queued !== result) recycle(queued)
            }
        }
    }

    private fun isClickableNode(node: AccessibilityNodeInfo): Boolean =
        runCatching { node.isClickable }.getOrDefault(false) &&
            runCatching { node.isVisibleToUser }.getOrDefault(false) &&
            runCatching { node.isEnabled }.getOrDefault(false)

    // ---------------------------------------------------------------------------------------------
    // App launch

    /**
     * Tries the launcher intent first. Android can silently reject a background `startActivity`, so
     * after verifying that the foreground package did not change this goes Home and clicks the app
     * label in the launcher, then verifies the target package again. Neither the launcher nor the
     * Recents window is ever treated as the target app.
     */
    private suspend fun openApp(pkg: String): Boolean {
        val labels = appLabels(pkg)
        val launched = withContext(Dispatchers.Main.immediate) {
            runCatching {
                val intent = service.packageManager.getLaunchIntentForPackage(pkg)
                if (intent == null) {
                    AppLog.w(TAG, "open_app：没有 $pkg 的启动入口")
                    false
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    service.startActivity(intent)
                    true
                }
            }.getOrElse { error ->
                AppLog.w(TAG, "open_app startActivity 失败: ${error.message}")
                false
            }
        }

        if (launched) {
            delay(OPEN_APP_WAIT_MS)
            if (currentPackage() == pkg) {
                AppLog.i(TAG, "open_app 成功 pkg=$pkg")
                return true
            }
            repeat(2) {
                delay(OPEN_APP_RETRY_MS)
                if (currentPackage() == pkg) return true
            }
        }

        AppLog.w(TAG, "open_app 未进入 $pkg，尝试回到桌面点击图标")
        withContext(Dispatchers.Main.immediate) {
            runCatching { service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) }
        }
        delay(HOME_SETTLE_MS)

        val home = service.captureAfterAction(80)
        if (home == null || home.nodes.isEmpty()) {
            AppLog.w(TAG, "open_app 桌面兜底失败：桌面树为空")
            return false
        }
        if (home.packageName == pkg) return true

        val candidates = home.nodes.filter { node ->
            node.text.isNotBlank() && labels.any { label ->
                node.text.contains(label, ignoreCase = true)
            }
        }
        val target = candidates.firstOrNull { it.clickable } ?: candidates.firstOrNull()
        if (target == null) {
            AppLog.w(TAG, "open_app 桌面兜底失败：找不到 ${labels.joinToString("/")} 图标")
            return false
        }

        AppLog.i(TAG, "open_app 桌面兜底点击「${target.text}」")
        if (!tapPixels(target.centerX, target.centerY)) return false
        delay(OPEN_APP_WAIT_MS)
        if (currentPackage() == pkg) {
            AppLog.i(TAG, "open_app 桌面兜底成功 pkg=$pkg")
            return true
        }
        delay(OPEN_APP_RETRY_MS)
        val after = service.captureAfterAction(80)
        val success = after?.packageName == pkg
        AppLog.i(TAG, "open_app 桌面兜底结束 pkg=${after?.packageName} success=$success")
        return success
    }

    private suspend fun currentPackage(): String? {
        val root = withContext(Dispatchers.Main.immediate) {
            runCatching { service.rootInActiveWindow }.getOrNull()
        } ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            recycle(root)
        }
    }

    /** True when the live foreground window still belongs to the snapshot's app. */
    private suspend fun activePackageMatches(expected: String?): Boolean {
        if (expected == null) return true
        return currentPackage() == expected
    }

    /**
     * Display label plus a few known package aliases. The alias is essential for WeChat because the
     * system label can be localized differently from the user's goal wording.
     */
    private fun appLabels(pkg: String): List<String> {
        val packageManager = service.packageManager
        val label = runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    pkg,
                    PackageManager.ApplicationInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(pkg, 0)
            }
            packageManager.getApplicationLabel(info).toString()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

        return buildList {
            if (label != null) add(label)
            when (pkg) {
                "com.tencent.mm" -> addAll(listOf("微信", "WeChat"))
                "com.tencent.mobileqq" -> add("QQ")
                "com.eg.android.AlipayGphone" -> add("支付宝")
                "com.taobao.taobao" -> add("淘宝")
                "com.jingdong.app.mall" -> add("京东")
                "com.ss.android.ugc.aweme" -> add("抖音")
            }
        }.distinct()
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers

    private fun normToPixel(value: Int, size: Int): Int {
        if (size <= 1) return 0
        return ((value.coerceIn(0, 999).toLong() * (size - 1)) / 999L).toInt()
    }

    private fun screenWidth(): Int = service.resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = service.resources.displayMetrics.heightPixels

    @Suppress("DEPRECATION")
    private fun recycle(node: AccessibilityNodeInfo?) {
        if (node == null) return
        runCatching { node.recycle() }
    }

    private companion object {
        const val TAG = "ActionExecutor"
        const val TAP_DURATION_MS = 60L
        const val SWIPE_DURATION_MS = 300L
        const val TAP_SETTLE_MS = 600L
        const val SWIPE_SETTLE_MS = 600L
        const val INPUT_FOCUS_DELAY_MS = 250L
        const val INPUT_SETTLE_MS = 500L
        const val GLOBAL_ACTION_SETTLE_MS = 500L
        const val GESTURE_TIMEOUT_MS = 2_000L
        const val MIN_WAIT_MS = 200
        const val MAX_WAIT_MS = 3_000
        const val OPEN_APP_WAIT_MS = 1_200L
        const val OPEN_APP_RETRY_MS = 600L
        const val HOME_SETTLE_MS = 800L
        const val MAX_EDITABLE_VISITED = 600
        const val MAX_CLICKABLE_VISITED = 600
    }
}
