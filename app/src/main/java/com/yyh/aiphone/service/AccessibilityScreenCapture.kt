package com.yyh.aiphone.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.view.Display
import com.yyh.aiphone.debug.AppLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

sealed interface ScreenshotResult {
    data class Success(
        val jpeg: ByteArray,
        val width: Int,
        val height: Int,
        val black: Boolean,
    ) : ScreenshotResult

    data class Failure(
        val message: String,
        val code: Int? = null,
    ) : ScreenshotResult
}

/**
 * Screenshot via AccessibilityService.takeScreenshot (API 31+). No MediaProjection prompt and no
 * Shizuku are required. The frame is processed off the main thread and stored only on demand.
 */
object AccessibilityScreenCapture {

    private const val TAG = "Screenshot"
    private const val TIMEOUT_MS = 5_000L
    private const val RETRY_DELAY_MS = 350L
    private const val BLACK_FRAME_SAMPLE_GRID = 16
    private const val BLACK_FRAME_VARIANCE_THRESHOLD = 4.0
    private const val SCREENS_DIR = "diagnostics/screens"

    suspend fun capture(
        service: AccessibilityService,
        maxWidth: Int = 720,
        quality: Int = 70,
    ): ScreenshotResult {
        val first = captureOnce(service, maxWidth, quality)
        if (first is ScreenshotResult.Failure && first.code ==
            AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
        ) {
            AppLog.d(TAG, "截屏间隔过短，${RETRY_DELAY_MS}ms 后重试一次")
            delay(RETRY_DELAY_MS)
            return captureOnce(service, maxWidth, quality)
        }
        return first
    }

    private suspend fun captureOnce(
        service: AccessibilityService,
        maxWidth: Int,
        quality: Int,
    ): ScreenshotResult {
        val outcome = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                withContext(Dispatchers.Main.immediate) {
                    suspendCancellableCoroutine<FrameOutcome> { continuation ->
                        service.takeScreenshot(
                            Display.DEFAULT_DISPLAY,
                            service.mainExecutor,
                            object : AccessibilityService.TakeScreenshotCallback {
                                override fun onSuccess(
                                    screenshot: AccessibilityService.ScreenshotResult,
                                ) {
                                    if (continuation.isActive) {
                                        continuation.resume(FrameOutcome.Frame(screenshot))
                                    } else {
                                        runCatching { screenshot.hardwareBuffer.close() }
                                    }
                                }

                                override fun onFailure(errorCode: Int) {
                                    if (continuation.isActive) {
                                        continuation.resume(
                                            FrameOutcome.Error(
                                                code = errorCode,
                                                message = mapError(errorCode),
                                            ),
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "调用截屏接口失败: ${error.message}")
            return ScreenshotResult.Failure("截屏失败：${error.message ?: error.javaClass.simpleName}")
        } ?: return ScreenshotResult.Failure("截屏超时（${TIMEOUT_MS / 1000} 秒），请稍后重试")

        return when (outcome) {
            is FrameOutcome.Error -> ScreenshotResult.Failure(outcome.message, outcome.code)
            is FrameOutcome.Frame -> {
                val frame = outcome.frame
                try {
                    withContext(Dispatchers.Default) { render(frame, maxWidth, quality) }
                } finally {
                    runCatching { frame.hardwareBuffer.close() }
                }
            }
        }
    }

    private fun render(
        frame: AccessibilityService.ScreenshotResult,
        maxWidth: Int,
        quality: Int,
    ): ScreenshotResult {
        val hardware = runCatching {
            Bitmap.wrapHardwareBuffer(frame.hardwareBuffer, frame.colorSpace)
        }.getOrNull() ?: return ScreenshotResult.Failure("截屏失败：无法读取硬件帧")

        val software = try {
            hardware.copy(Bitmap.Config.ARGB_8888, false)
        } catch (error: RuntimeException) {
            AppLog.w(TAG, "复制硬件帧失败: ${error.message}")
            null
        } finally {
            runCatching { hardware.recycle() }
        } ?: return ScreenshotResult.Failure("截屏失败：无法复制画面")

        var scaled: Bitmap? = null
        return try {
            val scaledBitmap = scaleDown(software, maxWidth)
            scaled = scaledBitmap
            val black = isBlackFrame(scaledBitmap)
            val output = ByteArrayOutputStream()
            val ok = scaledBitmap.compress(
                Bitmap.CompressFormat.JPEG,
                quality.coerceIn(1, 100),
                output,
            )
            if (!ok) {
                ScreenshotResult.Failure("截屏失败：JPEG 压缩失败")
            } else {
                ScreenshotResult.Success(
                    jpeg = output.toByteArray(),
                    width = scaledBitmap.width,
                    height = scaledBitmap.height,
                    black = black,
                )
            }
        } catch (error: Exception) {
            AppLog.w(TAG, "处理截屏画面失败: ${error.message}")
            ScreenshotResult.Failure("截屏失败：${error.message ?: error.javaClass.simpleName}")
        } finally {
            if (scaled != null && scaled !== software) runCatching { scaled.recycle() }
            runCatching { software.recycle() }
        }
    }

    private fun scaleDown(bitmap: Bitmap, maxWidth: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        val limit = maxWidth.coerceAtLeast(1)
        if (longest <= limit) return bitmap
        val scale = limit.toFloat() / longest
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    /**
     * FLAG_SECURE windows usually render as a uniform frame. A very low luminance variance is
     * treated as "black" so the future safety gate can stop and ask the human.
     */
    fun isBlackFrame(bitmap: Bitmap): Boolean {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return true

        var count = 0
        var sum = 0.0
        var sumOfSquares = 0.0
        for (gridY in 0 until BLACK_FRAME_SAMPLE_GRID) {
            val y = if (BLACK_FRAME_SAMPLE_GRID == 1) {
                0
            } else {
                gridY * (height - 1) / (BLACK_FRAME_SAMPLE_GRID - 1)
            }
            for (gridX in 0 until BLACK_FRAME_SAMPLE_GRID) {
                val x = if (BLACK_FRAME_SAMPLE_GRID == 1) {
                    0
                } else {
                    gridX * (width - 1) / (BLACK_FRAME_SAMPLE_GRID - 1)
                }
                val color = runCatching { bitmap.getPixel(x, y) }.getOrDefault(0)
                val red = (color shr 16) and 0xFF
                val green = (color shr 8) and 0xFF
                val blue = color and 0xFF
                val luminance = 0.299 * red + 0.587 * green + 0.114 * blue
                sum += luminance
                sumOfSquares += luminance * luminance
                count++
            }
        }
        if (count == 0) return true
        val mean = sum / count
        val variance = (sumOfSquares / count) - (mean * mean)
        return variance < BLACK_FRAME_VARIANCE_THRESHOLD
    }

    /** Saves a successful capture under cacheDir/diagnostics/screens (covered by file_paths.xml). */
    fun saveToCache(
        context: Context,
        result: ScreenshotResult.Success,
        prefix: String = "screen",
    ): File? = runCatching {
        val dir = File(context.applicationContext.cacheDir, SCREENS_DIR)
        if (!dir.exists() && !dir.mkdirs()) error("无法创建截屏目录")
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        File(dir, "$prefix-$timestamp.jpg").apply { writeBytes(result.jpeg) }
    }.onFailure { error ->
        AppLog.w(TAG, "保存截屏失败: ${error.message}")
    }.getOrNull()

    private fun mapError(code: Int): String = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT ->
            "截屏间隔过短，请稍后重试。"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS ->
            "没有无障碍截屏权限：请确认无障碍服务已开启，且系统版本支持截屏。"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY ->
            "无效的显示 ID，无法截屏。"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW ->
            "无效的窗口，无法截屏。"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW ->
            "当前窗口禁止截屏（可能受 FLAG_SECURE 保护）。"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR ->
            "系统截屏内部错误。"
        else -> "截屏失败（错误码 $code）。"
    }

    private sealed interface FrameOutcome {
        data class Frame(val frame: AccessibilityService.ScreenshotResult) : FrameOutcome
        data class Error(val code: Int, val message: String) : FrameOutcome
    }
}
