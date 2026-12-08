package com.yyh.aiphone.shizuku

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Runs inside a short-lived process started by Shizuku (not an Android Service).
 *
 * It is bound only when the user taps a Shizuku-backed action and is destroyed immediately after.
 * There is intentionally no manifest declaration: Shizuku launches it with app_process.
 */
class ShizukuUserService : IShizukuUserService.Stub() {

    override fun destroy() {
        System.exit(0)
    }

    override fun exec(command: String): String {
        if (command.isBlank()) return ""
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = ByteArrayOutputStream()
            val reader = Thread {
                runCatching {
                    process.inputStream.use { input ->
                        val buffer = ByteArray(8 * 1024)
                        var total = 0
                        while (total < MAX_EXEC_OUTPUT_BYTES) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            val take = minOf(read, MAX_EXEC_OUTPUT_BYTES - total)
                            synchronized(output) { output.write(buffer, 0, take) }
                            total += take
                        }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()

            val finished = process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
            }
            reader.join(READER_JOIN_MILLIS)

            val text = synchronized(output) { output.toByteArray().toString(Charsets.UTF_8) }
            when {
                !finished -> (text + "\n命令超时（${COMMAND_TIMEOUT_SECONDS} 秒）").trim()
                text.isBlank() -> ""
                else -> text
            }
        } catch (error: Exception) {
            "执行失败：${error.message ?: error.javaClass.simpleName}"
        }
    }

    override fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray {
        return try {
            val process = ProcessBuilder("sh", "-c", "screencap -p 2>/dev/null").start()
            val output = ByteArrayOutputStream()
            val reader = Thread {
                runCatching {
                    process.inputStream.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0
                        while (total < MAX_SCREENSHOT_BYTES) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            val take = minOf(read, MAX_SCREENSHOT_BYTES - total)
                            synchronized(output) { output.write(buffer, 0, take) }
                            total += take
                        }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()

            val finished = process.waitFor(SCREENSHOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            reader.join(READER_JOIN_MILLIS)
            if (!finished) return ByteArray(0)

            val png = synchronized(output) { output.toByteArray() }
            if (png.isEmpty()) return ByteArray(0)

            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return ByteArray(0)
            val scaled = scaleDown(bitmap, maxWidth)
            return try {
                val jpeg = ByteArrayOutputStream()
                val ok = scaled.compress(
                    Bitmap.CompressFormat.JPEG,
                    quality.coerceIn(1, 100),
                    jpeg,
                )
                if (ok) jpeg.toByteArray() else ByteArray(0)
            } finally {
                if (scaled !== bitmap) runCatching { scaled.recycle() }
                runCatching { bitmap.recycle() }
            }
        } catch (error: Exception) {
            ByteArray(0)
        }
    }

    private fun scaleDown(bitmap: Bitmap, maxWidth: Int): Bitmap {
        val limit = maxWidth.coerceAtLeast(1)
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= limit) return bitmap
        val scale = limit.toFloat() / longest
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private companion object {
        const val COMMAND_TIMEOUT_SECONDS = 10L
        const val SCREENSHOT_TIMEOUT_SECONDS = 10L
        const val READER_JOIN_MILLIS = 500L
        const val MAX_EXEC_OUTPUT_BYTES = 1024 * 1024
        const val MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024
    }
}
