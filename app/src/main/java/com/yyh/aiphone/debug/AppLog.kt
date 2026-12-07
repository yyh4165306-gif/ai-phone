package com.yyh.aiphone.debug

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight in-app logger: a bounded in-memory ring buffer for the UI plus a rotating file in
 * app-private storage. Also mirrors entries to android.util.Log. Secrets are redacted on write.
 */
object AppLog {

    enum class Level { DEBUG, INFO, WARN, ERROR }

    data class Entry(
        val timestamp: Long,
        val level: Level,
        val tag: String,
        val message: String,
        val throwable: String? = null,
    )

    const val MAX_ENTRIES = 1500
    const val MAX_FILE_BYTES = 512L * 1024L

    private const val LOG_DIR_NAME = "logs"
    private const val LOG_FILE_NAME = "app.log"
    private const val ROTATED_FILE_NAME = "app.log.1"
    private const val DEFAULT_TIME_PATTERN = "yyyy-MM-dd HH:mm:ss.SSS"

    private val lock = Any()
    private val buffer = ArrayDeque<Entry>()
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())

    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    @Volatile
    private var logFileRef: File? = null

    val logFile: File?
        get() = logFileRef

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val logsDir = File(context.applicationContext.filesDir, LOG_DIR_NAME)
            logsDir.mkdirs()
            logFileRef = File(logsDir, LOG_FILE_NAME)
            initialized = true
        }
    }

    fun d(tag: String, message: String, throwable: Throwable? = null) {
        log(Level.DEBUG, tag, message, throwable)
    }

    fun i(tag: String, message: String, throwable: Throwable? = null) {
        log(Level.INFO, tag, message, throwable)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        log(Level.WARN, tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        log(Level.ERROR, tag, message, throwable)
    }

    fun log(level: Level, tag: String, message: String, throwable: Throwable? = null) {
        val entry = Entry(
            timestamp = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = sanitize(message),
            throwable = throwable?.stackTraceToString()?.let(::sanitize),
        )

        synchronized(lock) {
            while (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _entries.value = buffer.toList()
            persistLocked(entry)
        }
        mirror(entry)
    }

    fun exportText(): String = synchronized(lock) {
        buffer.joinToString(separator = "\n") { formatEntry(it) }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
            logFileRef?.let { file ->
                runCatching { file.delete() }
                runCatching { File(file.parentFile, ROTATED_FILE_NAME).delete() }
            }
        }
    }

    /** Masks a secret as first4****last4, or `****` when too short to expose safely. */
    fun redactSecret(secret: String): String {
        if (secret.length <= 8) return "****"
        return secret.take(4) + "****" + secret.takeLast(4)
    }

    fun formatTime(timestamp: Long, pattern: String = DEFAULT_TIME_PATTERN): String =
        SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))

    fun formatEntry(entry: Entry): String {
        val head = "${formatTime(entry.timestamp)} ${entry.level.name}/${entry.tag}: ${entry.message}"
        return if (entry.throwable.isNullOrBlank()) head else "$head\n${entry.throwable}"
    }

    private fun persistLocked(entry: Entry) {
        val file = logFileRef ?: return
        runCatching {
            rotateIfNeeded(file)
            file.appendText(formatEntry(entry) + "\n")
        }.onFailure {
            Log.w("AppLog", "写入日志文件失败: ${it.message}")
        }
    }

    private fun rotateIfNeeded(file: File) {
        if (file.length() < MAX_FILE_BYTES) return
        val rotated = File(file.parentFile, ROTATED_FILE_NAME)
        runCatching { rotated.delete() }
        if (!file.renameTo(rotated)) {
            // Extremely unlikely; keep the file bounded even if rename fails.
            runCatching { file.writeText("") }
        }
    }

    private fun mirror(entry: Entry) {
        val text = if (entry.throwable.isNullOrBlank()) {
            entry.message
        } else {
            entry.message + "\n" + entry.throwable
        }
        when (entry.level) {
            Level.DEBUG -> Log.d(entry.tag, text)
            Level.INFO -> Log.i(entry.tag, text)
            Level.WARN -> Log.w(entry.tag, text)
            Level.ERROR -> Log.e(entry.tag, text)
        }
    }

    private fun sanitize(text: String): String {
        var result = SECRET_KEY_PATTERN.replace(text) { redactSecret(it.value) }
        result = BEARER_PATTERN.replace(result) { match ->
            match.groupValues[1] + redactSecret(match.groupValues[2])
        }
        return result
    }

    private val SECRET_KEY_PATTERN = Regex("""sk-[A-Za-z0-9_\-]{6,}""")
    private val BEARER_PATTERN = Regex("""(?i)(bearer\s+)([A-Za-z0-9._\-]{8,})""")
}
