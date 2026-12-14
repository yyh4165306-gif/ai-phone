package com.yyh.aiphone.asr

import android.content.Context
import com.yyh.aiphone.debug.AppLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/**
 * Downloads, verifies, extracts and installs the single on-device ASR model.
 *
 * Files live under `noBackupFilesDir/asr` so they are never backed up:
 *   - `models/<id>/`        installed model root plus `.ready`
 *   - `models/<id>.old/`    previous version while a new one is being swapped in
 *   - `tmp/<id>/`           extraction scratch space
 *   - `cacheDir/asr/<id>.part`  in-flight download
 *
 * Only [download] does network/disk-heavy work. [refresh] is a cheap metadata check used by the
 * Application and capture activity; it never loads native code.
 */
class AsrModelManager(
    context: Context,
    private val model: AsrModelSpec = AsrModelCatalog.default,
    httpClient: OkHttpClient = defaultHttpClient(),
) {

    private val appContext = context.applicationContext
    private val rootDir = File(appContext.noBackupFilesDir, "asr")
    private val modelsDir = File(rootDir, "models")
    private val tmpDir = File(rootDir, "tmp")
    private val downloadCacheDir = File(appContext.cacheDir, "asr")
    private val httpClient = httpClient

    private val lock = Any()
    private val downloadMutex = Mutex()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(
        AsrModelStatus(
            phase = AsrModelPhase.NOT_DOWNLOADED,
            modelId = model.id,
        ),
    )

    val status: StateFlow<AsrModelStatus> = _status.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    /**
     * Cheap disk check: `.ready` plus every required file. Does not hash model bytes. If the
     * manager is currently downloading, the live progress status is left untouched.
     */
    fun refresh() {
        synchronized(lock) {
            val current = _status.value
            if (current.phase == AsrModelPhase.DOWNLOADING ||
                current.phase == AsrModelPhase.VERIFYING ||
                current.phase == AsrModelPhase.EXTRACTING
            ) {
                return
            }
            recoverInterruptedInstallLocked()
            val ready = hasReadyInstallLocked()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            _status.value = when {
                ready -> AsrModelStatus(
                    phase = AsrModelPhase.READY,
                    progress = 1f,
                    message = current.message.takeIf { current.phase == AsrModelPhase.ERROR },
                    modelId = model.id,
                    installedBytes = bytes,
                )

                current.phase == AsrModelPhase.ERROR -> AsrModelStatus(
                    phase = AsrModelPhase.ERROR,
                    progress = 0f,
                    message = current.message,
                    modelId = model.id,
                    installedBytes = bytes,
                )

                else -> AsrModelStatus(
                    phase = AsrModelPhase.NOT_DOWNLOADED,
                    progress = 0f,
                    message = null,
                    modelId = model.id,
                    installedBytes = bytes,
                )
            }
        }
    }

    /** Fast structural check against the installed directory. */
    fun isReady(): Boolean = synchronized(lock) { hasReadyInstallLocked() }

    fun installedDir(): File = File(modelsDir, model.id)

    /**
     * Downloads, verifies and installs the model. Progress is published through [status].
     * Cancellation (including [cancel]) leaves any previously installed model untouched.
     */
    suspend fun download() = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            refresh()
            if (isReady()) {
                return@withLock
            }
            val job = downloadScope.launch { runDownload() }
            downloadJob = job
            try {
                job.join()
            } finally {
                if (downloadJob === job) downloadJob = null
                // Caller cancellation must not leave the worker running.
                if (job.isActive) job.cancel()
            }
        }
    }

    /** Cancels an in-flight [download]; the caller of download() returns normally. */
    fun cancel() {
        downloadJob?.cancel()
    }

    /**
     * Removes the installed model, any backup, scratch directory and partial download.
     * Performs blocking disk work; call from a background dispatcher.
     */
    fun delete() {        synchronized(lock) {
            downloadJob?.cancel()
            installedDir().deleteRecursively()
            backupDir().deleteRecursively()
            File(tmpDir, model.id).deleteRecursively()
            File(downloadCacheDir, "${model.id}.part").delete()
            _status.value = AsrModelStatus(
                phase = AsrModelPhase.NOT_DOWNLOADED,
                progress = 0f,
                message = "语音模型已删除",
                modelId = model.id,
                installedBytes = 0L,
            )
        }
    }

    /**
     * Verifies that the installed model is structurally complete and updates [status].
     * Performs blocking disk work; call from a background dispatcher.
     */
    fun verify(): Boolean {
        synchronized(lock) {
            recoverInterruptedInstallLocked()
            val ready = hasReadyInstallLocked()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            _status.value = if (ready) {
                AsrModelStatus(
                    phase = AsrModelPhase.READY,
                    progress = 1f,
                    message = "语音模型校验通过",
                    modelId = model.id,
                    installedBytes = bytes,
                )
            } else {
                AsrModelStatus(
                    phase = AsrModelPhase.ERROR,
                    progress = 0f,
                    message = "语音模型文件不完整，请重新下载",
                    modelId = model.id,
                    installedBytes = 0L,
                )
            }
            return ready
        }
    }

    private suspend fun runDownload() {
        val spec = model
        if (spec.files.isNotEmpty()) {
            runMultiFileDownload(spec)
            return
        }
        val partFile = File(downloadCacheDir, "${spec.id}.part")
        val extractRoot = File(tmpDir, spec.id)
        try {
            ensureFreeSpace(spec)
            downloadCacheDir.mkdirs()
            partFile.delete()
            AppLog.i(
                TAG,
                "开始下载语音模型 id=${spec.id} size=${spec.sizeBytes}B url=${spec.url.substringBefore('?')}",
            )

            publishStatus(AsrModelPhase.DOWNLOADING, 0f, "正在下载语音模型…")
            downloadTo(partFile, spec)

            publishStatus(AsrModelPhase.VERIFYING, 0f, "正在校验语音模型…")
            val actualSize = partFile.length()
            if (actualSize != spec.sizeBytes) {
                throw IOException("模型大小不符：期望 ${spec.sizeBytes} 字节，实际 $actualSize 字节")
            }
            val actualSha256 = sha256(partFile)
            if (!actualSha256.equals(spec.sha256, ignoreCase = true)) {
                throw IOException("模型 SHA-256 校验失败")
            }
            AppLog.i(TAG, "语音模型 SHA-256 校验通过")

            publishStatus(AsrModelPhase.EXTRACTING, 0f, "正在解压语音模型…")
            extractRoot.deleteRecursively()
            if (!extractRoot.mkdirs()) {
                throw IOException("无法创建解压目录")
            }
            val extractedRoot = extractArchive(partFile, extractRoot, spec)
            AppLog.i(TAG, "语音模型解压完成 root=${extractedRoot.absolutePath}")

            publishStatus(AsrModelPhase.EXTRACTING, 0.5f, "正在安装语音模型…")
            install(extractedRoot, spec)

            partFile.delete()
            extractRoot.deleteRecursively()
            val bytes = directorySize(installedDir())
            publishStatus(AsrModelPhase.READY, 1f, "语音模型已就绪", bytes)
            AppLog.i(TAG, "ASR 模型安装完成: ${installedDir().absolutePath} ($bytes bytes)")
        } catch (cancelled: CancellationException) {
            AppLog.i(TAG, "语音模型下载已取消")
            partFile.delete()
            extractRoot.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            publishStatus(
                phase = if (ready) AsrModelPhase.READY else AsrModelPhase.NOT_DOWNLOADED,
                progress = if (ready) 1f else 0f,
                message = if (ready) "下载已取消，继续使用已安装模型" else "下载已取消",
                installedBytes = bytes,
            )
            throw cancelled
        } catch (error: Exception) {
            partFile.delete()
            extractRoot.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            val suffix = if (ready) "（已保留旧版本）" else ""
            publishStatus(
                phase = AsrModelPhase.ERROR,
                progress = 0f,
                message = "语音模型下载失败：${error.message ?: error.javaClass.simpleName}$suffix",
                installedBytes = bytes,
            )
            AppLog.e(TAG, "ASR 模型下载失败", error)
        }
    }

    private suspend fun runMultiFileDownload(spec: AsrModelSpec) {
        val extractRoot = File(tmpDir, spec.id)
        val partFiles = spec.files.map { fileSpec ->
            fileSpec to File(downloadCacheDir, "${spec.id}.${fileSpec.fileName}.part")
        }
        try {
            ensureFreeSpace(spec)
            downloadCacheDir.mkdirs()
            partFiles.forEach { (_, part) -> part.delete() }
            AppLog.i(
                TAG,
                "开始下载多文件语音模型 id=${spec.id} files=${spec.files.size} total=${spec.sizeBytes}B",
            )

            publishStatus(AsrModelPhase.DOWNLOADING, 0f, "正在下载语音模型…")
            val totalBytes = spec.files.sumOf { it.sizeBytes }.coerceAtLeast(spec.sizeBytes)
            var progressBase = 0L
            for ((fileSpec, part) in partFiles) {
                downloadUrlTo(
                    target = part,
                    url = fileSpec.url,
                    expectedFileBytes = fileSpec.sizeBytes,
                    progressBase = progressBase,
                    totalBytes = totalBytes,
                )
                progressBase += fileSpec.sizeBytes
            }

            publishStatus(AsrModelPhase.VERIFYING, 0f, "正在校验语音模型…")
            for ((fileSpec, part) in partFiles) {
                val actualSize = part.length()
                if (actualSize != fileSpec.sizeBytes) {
                    throw IOException(
                        "${fileSpec.fileName} 大小不符：期望 ${fileSpec.sizeBytes} 字节，实际 $actualSize 字节",
                    )
                }
                val actualSha256 = sha256(part)
                if (!actualSha256.equals(fileSpec.sha256, ignoreCase = true)) {
                    throw IOException("${fileSpec.fileName} SHA-256 校验失败")
                }
            }
            AppLog.i(TAG, "多文件语音模型 SHA-256 校验通过")

            publishStatus(AsrModelPhase.EXTRACTING, 0.5f, "正在安装语音模型…")
            extractRoot.deleteRecursively()
            if (!extractRoot.mkdirs()) {
                throw IOException("无法创建模型安装目录")
            }
            for ((fileSpec, part) in partFiles) {
                val dest = File(extractRoot, fileSpec.fileName)
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                if (!dest.isFile) {
                    throw IOException("无法移动 ${fileSpec.fileName} 到安装目录")
                }
            }
            install(extractRoot, spec)

            extractRoot.deleteRecursively()
            val bytes = directorySize(installedDir())
            publishStatus(AsrModelPhase.READY, 1f, "语音模型已就绪", bytes)
            AppLog.i(TAG, "ASR 模型安装完成: ${installedDir().absolutePath} ($bytes bytes)")
        } catch (cancelled: CancellationException) {
            AppLog.i(TAG, "语音模型下载已取消")
            partFiles.forEach { (_, part) -> part.delete() }
            extractRoot.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            publishStatus(
                phase = if (ready) AsrModelPhase.READY else AsrModelPhase.NOT_DOWNLOADED,
                progress = if (ready) 1f else 0f,
                message = if (ready) "下载已取消，继续使用已安装模型" else "下载已取消",
                installedBytes = bytes,
            )
            throw cancelled
        } catch (error: Exception) {
            partFiles.forEach { (_, part) -> part.delete() }
            extractRoot.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            val suffix = if (ready) "（已保留旧版本）" else ""
            publishStatus(
                phase = AsrModelPhase.ERROR,
                progress = 0f,
                message = "语音模型下载失败：${error.message ?: error.javaClass.simpleName}$suffix",
                installedBytes = bytes,
            )
            AppLog.e(TAG, "ASR 模型下载失败", error)
        }
    }

    private suspend fun downloadTo(target: File, spec: AsrModelSpec) =
        downloadUrlTo(
            target = target,
            url = spec.url,
            expectedFileBytes = spec.sizeBytes,
            progressBase = 0L,
            totalBytes = spec.sizeBytes,
        )

    private suspend fun downloadUrlTo(
        target: File,
        url: String,
        expectedFileBytes: Long,
        progressBase: Long,
        totalBytes: Long,
    ) {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/octet-stream")
            .build()
        val call = httpClient.newCall(request)
        target.parentFile?.mkdirs()

        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(error))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { httpResponse ->
                            if (!httpResponse.isSuccessful) {
                                throw IOException("HTTP ${httpResponse.code}")
                            }
                            val body = httpResponse.body
                                ?: throw IOException("服务器返回空响应")
                            val effectiveTotal = totalBytes.takeIf { it > 0 }
                                ?: body.contentLength().takeIf { it > 0 }
                                ?: expectedFileBytes
                            FileOutputStream(target).use { output ->
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                    var downloaded = 0L
                                    var lastReportAt = 0L
                                    while (true) {
                                        if (!continuation.isActive) {
                                            throw CancellationException("下载已取消")
                                        }
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        output.write(buffer, 0, read)
                                        downloaded += read
                                        val now = System.currentTimeMillis()
                                        if (now - lastReportAt >= PROGRESS_INTERVAL_MS ||
                                            downloaded >= expectedFileBytes
                                        ) {
                                            lastReportAt = now
                                            val aggregate = (progressBase + downloaded)
                                                .coerceAtMost(effectiveTotal)
                                            val progress = if (effectiveTotal > 0) {
                                                (aggregate.toFloat() / effectiveTotal)
                                                    .coerceIn(0f, 0.99f)
                                            } else {
                                                0f
                                            }
                                            publishStatus(
                                                AsrModelPhase.DOWNLOADING,
                                                progress,
                                                "正在下载语音模型 " +
                                                    "${(progress * 100).toInt()}%",
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.success(Unit))
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) {
                            continuation.resumeWith(Result.failure(error))
                        }
                    }
                }
            })
        }
    }

    private fun ensureFreeSpace(spec: AsrModelSpec) {
        val required = spec.sizeBytes * 2 + MIN_EXTRA_SPACE_BYTES
        val available = minOf(
            appContext.cacheDir.usableSpace,
            appContext.noBackupFilesDir.usableSpace,
        )
        if (available in 0L until required) {
            throw IOException(
                "存储空间不足：需要约 ${formatMb(required)}，可用 ${formatMb(available)}",
            )
        }
    }

    private suspend fun extractArchive(
        archive: File,
        destination: File,
        spec: AsrModelSpec,
    ): File {
        BZip2CompressorInputStream(archive.inputStream().buffered()).use { bzip ->
            TarArchiveInputStream(bzip).use { tar ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = tar.nextEntry ?: break
                    val target = ArchivePathGuard.resolve(destination, entry.name)
                        ?: throw IOException("压缩包包含非法路径：${entry.name}")
                    when {
                        entry.isDirectory -> {
                            if (!target.exists() && !target.mkdirs()) {
                                throw IOException("无法创建模型目录：${target.name}")
                            }
                        }

                        entry.isFile -> {
                            val parent = target.parentFile
                            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                                throw IOException("无法创建模型目录：${parent.name}")
                            }
                            FileOutputStream(target).use { output ->
                                tar.copyTo(output)
                            }
                        }

                        else -> throw IOException("压缩包包含不支持的条目：${entry.name}")
                    }
                }
            }
        }
        return findModelRoot(destination, spec)
            ?: throw IOException("压缩包内未找到完整模型（tokens.txt + encoder/decoder/joiner）")
    }

    private fun findModelRoot(root: File, spec: AsrModelSpec): File? {
        return root.walkTopDown()
            .filter { it.isFile && it.name == TOKENS_FILE }
            .mapNotNull { it.parentFile }
            .distinct()
            .sortedBy { it.absolutePath.length }
            .firstOrNull { dir -> spec.hasRequiredFiles(dir) }
    }

    private fun install(extractedRoot: File, spec: AsrModelSpec) {
        modelsDir.mkdirs()
        val target = installedDir()
        val backup = backupDir()

        // Recover a swap that was interrupted before the new model was moved into place.
        if (!target.exists() && backup.exists()) {
            if (!backup.renameTo(target)) {
                throw IOException("无法恢复旧模型目录")
            }
        }
        backup.deleteRecursively()

        if (target.exists() && !target.renameTo(backup)) {
            throw IOException("无法备份旧模型目录")
        }
        try {
            val moved = if (extractedRoot.renameTo(target)) {
                true
            } else {
                extractedRoot.copyRecursively(target, overwrite = true).also { copied ->
                    if (copied) extractedRoot.deleteRecursively()
                }
            }
            if (!moved) {
                throw IOException("无法移动模型文件到安装目录")
            }
            File(target, READY_MARKER).writeText("${spec.id}\n${spec.sha256}\n")
            if (!spec.hasRequiredFiles(target)) {
                throw IOException("安装后模型文件不完整")
            }
        } catch (error: Exception) {
            target.deleteRecursively()
            if (backup.exists()) {
                backup.renameTo(target)
            }
            throw error
        }
        backup.deleteRecursively()
    }

    private fun recoverInterruptedInstallLocked() {
        val target = installedDir()
        val backup = backupDir()
        if (!backup.exists()) return
        if (target.exists()) {
            if (hasReadyInstallLocked(target)) {
                backup.deleteRecursively()
            } else {
                target.deleteRecursively()
                backup.renameTo(target)
            }
        } else {
            backup.renameTo(target)
        }
    }

    private fun hasReadyInstallLocked(dir: File = installedDir()): Boolean {
        return dir.isDirectory &&
            File(dir, READY_MARKER).isFile &&
            model.hasRequiredFiles(dir)
    }

    private fun backupDir(): File = File(modelsDir, "${model.id}.old")

    private fun publishStatus(
        phase: AsrModelPhase,
        progress: Float,
        message: String?,
        installedBytes: Long = _status.value.installedBytes,
    ) {
        synchronized(lock) {
            _status.value = AsrModelStatus(
                phase = phase,
                progress = progress.coerceIn(0f, 1f),
                message = message,
                modelId = model.id,
                installedBytes = installedBytes,
            )
        }
    }

    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun formatMb(bytes: Long): String = "%.0f MB".format(bytes / (1024.0 * 1024.0))

    private companion object {
        const val TAG = "AsrModel"
        const val READY_MARKER = ".ready"
        const val TOKENS_FILE = "tokens.txt"
        const val MIN_EXTRA_SPACE_BYTES = 32L * 1024L * 1024L
        const val PROGRESS_INTERVAL_MS = 250L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * Resolves a tar entry name inside [root] and rejects absolute paths, `..` segments and any
 * canonical path that escapes the destination. Kept as a standalone object so it is testable on
 * the JVM without Android.
 */
internal object ArchivePathGuard {

    fun resolve(root: File, entryName: String): File? {
        if (entryName.isBlank() || entryName.indexOf('\u0000') >= 0) return null
        val normalized = entryName.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.startsWith("~")) return null
        if (Regex("^[A-Za-z]:").containsMatchIn(normalized)) return null
        if (normalized.split('/').any { it == ".." }) return null
        return runCatching {
            val canonicalRoot = root.canonicalFile
            val target = File(canonicalRoot, normalized).canonicalFile
            val rootPrefix = canonicalRoot.path + File.separator
            when {
                target.path == canonicalRoot.path -> target
                target.path.startsWith(rootPrefix) -> target
                else -> null
            }
        }.getOrNull()
    }
}
