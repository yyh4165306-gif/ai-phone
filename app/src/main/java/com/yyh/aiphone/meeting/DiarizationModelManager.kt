package com.yyh.aiphone.meeting

import android.content.Context
import com.yyh.aiphone.asr.ArchivePathGuard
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** Lifecycle of the offline speaker-diarization model download/install. */
enum class DiarizationModelPhase {
    NOT_DOWNLOADED,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,
    ERROR,
}

/**
 * Observable state for both diarization model files. While [phase] is
 * [DiarizationModelPhase.DOWNLOADING], [progress] merges the two downloads by total bytes.
 */
data class DiarizationModelStatus(
    val phase: DiarizationModelPhase = DiarizationModelPhase.NOT_DOWNLOADED,
    val progress: Float = 0f,
    val message: String? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = DiarizationModelCatalog.totalBytes,
    val installedBytes: Long = 0L,
) {
    val isReady: Boolean get() = phase == DiarizationModelPhase.READY

    val isBusy: Boolean
        get() = phase == DiarizationModelPhase.DOWNLOADING ||
            phase == DiarizationModelPhase.VERIFYING ||
            phase == DiarizationModelPhase.EXTRACTING
}

/**
 * Downloads, verifies, extracts and atomically installs the two diarization models.
 *
 * Layout under `noBackupFilesDir/diarization`:
 *   - `models/segmentation.onnx`
 *   - `models/embedding.onnx`
 *   - `models.old/`        previous install while a swap is in progress
 *   - `tmp/`               extraction/staging scratch space
 *   - `cacheDir/diarization/<id>.part`  in-flight downloads
 *
 * The primary constructor accepts explicit directories so the structural logic can be tested
 * on the JVM. The Android constructor uses the standard no-backup/cache locations. Nothing is
 * downloaded automatically; callers must invoke [download].
 */
class DiarizationModelManager(
    private val rootDir: File,
    private val downloadCacheDir: File,
    httpClient: OkHttpClient = defaultHttpClient(),
) {

    constructor(
        context: Context,
        httpClient: OkHttpClient = defaultHttpClient(),
    ) : this(
        rootDir = File(context.applicationContext.noBackupFilesDir, "diarization"),
        downloadCacheDir = File(context.applicationContext.cacheDir, "diarization"),
        httpClient = httpClient,
    )

    private val modelsDir = File(rootDir, "models")
    private val backupDir = File(rootDir, "models.old")
    private val tmpDir = File(rootDir, "tmp")
    private val httpClient = httpClient

    private val lock = Any()
    private val downloadMutex = Mutex()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(
        DiarizationModelStatus(
            phase = DiarizationModelPhase.NOT_DOWNLOADED,
            totalBytes = DiarizationModelCatalog.totalBytes,
        ),
    )

    val status: StateFlow<DiarizationModelStatus> = _status.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    /** Cheap structural disk check; live progress is preserved while a download is active. */
    fun refresh() {
        synchronized(lock) {
            val current = _status.value
            if (current.isBusy) return
            recoverInterruptedInstallLocked()
            val ready = hasReadyInstallLocked()
            val bytes = if (ready) directorySize(modelsDir) else 0L
            _status.value = when {
                ready -> DiarizationModelStatus(
                    phase = DiarizationModelPhase.READY,
                    progress = 1f,
                    message = current.message.takeIf { current.phase == DiarizationModelPhase.ERROR },
                    downloadedBytes = DiarizationModelCatalog.totalBytes,
                    totalBytes = DiarizationModelCatalog.totalBytes,
                    installedBytes = bytes,
                )

                current.phase == DiarizationModelPhase.ERROR -> DiarizationModelStatus(
                    phase = DiarizationModelPhase.ERROR,
                    progress = 0f,
                    message = current.message,
                    downloadedBytes = 0L,
                    totalBytes = DiarizationModelCatalog.totalBytes,
                    installedBytes = bytes,
                )

                else -> DiarizationModelStatus(
                    phase = DiarizationModelPhase.NOT_DOWNLOADED,
                    progress = 0f,
                    message = null,
                    downloadedBytes = 0L,
                    totalBytes = DiarizationModelCatalog.totalBytes,
                    installedBytes = bytes,
                )
            }
        }
    }

    fun isReady(): Boolean = synchronized(lock) { hasReadyInstallLocked() }

    fun installedDir(): File = modelsDir

    fun segmentationFile(): File = File(modelsDir, DiarizationModelCatalog.SEGMENTATION_FILE)

    fun embeddingFile(): File = File(modelsDir, DiarizationModelCatalog.EMBEDDING_FILE)

    /** Downloads both files and atomically swaps them into [installedDir]. */
    suspend fun download() = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            refresh()
            if (isReady()) return@withLock
            val job = downloadScope.launch { runDownload() }
            downloadJob = job
            try {
                job.join()
            } finally {
                if (downloadJob === job) downloadJob = null
                if (job.isActive) job.cancel()
            }
        }
    }

    /** Cancels an in-flight [download]; the caller of download() returns normally. */
    fun cancel() {
        downloadJob?.cancel()
    }

    /**
     * Removes both installed files, backups, scratch space and partial downloads.
     * Performs blocking disk I/O; call from a background dispatcher.
     */
    fun delete() {
        synchronized(lock) {
            downloadJob?.cancel()
            modelsDir.deleteRecursively()
            backupDir.deleteRecursively()
            tmpDir.deleteRecursively()
            DiarizationModelCatalog.all.forEach { spec -> partFile(spec).delete() }
            _status.value = DiarizationModelStatus(
                phase = DiarizationModelPhase.NOT_DOWNLOADED,
                progress = 0f,
                message = "说话人分离模型已删除",
                downloadedBytes = 0L,
                totalBytes = DiarizationModelCatalog.totalBytes,
                installedBytes = 0L,
            )
        }
    }

    /** Verifies the installed structure and updates [status]. Blocking disk I/O. */
    fun verify(): Boolean {
        synchronized(lock) {
            recoverInterruptedInstallLocked()
            val ready = hasReadyInstallLocked()
            val bytes = if (ready) directorySize(modelsDir) else 0L
            _status.value = if (ready) {
                DiarizationModelStatus(
                    phase = DiarizationModelPhase.READY,
                    progress = 1f,
                    message = "说话人分离模型校验通过",
                    downloadedBytes = DiarizationModelCatalog.totalBytes,
                    totalBytes = DiarizationModelCatalog.totalBytes,
                    installedBytes = bytes,
                )
            } else {
                DiarizationModelStatus(
                    phase = DiarizationModelPhase.ERROR,
                    progress = 0f,
                    message = "说话人分离模型文件不完整，请重新下载",
                    downloadedBytes = 0L,
                    totalBytes = DiarizationModelCatalog.totalBytes,
                    installedBytes = 0L,
                )
            }
            return ready
        }
    }

    private suspend fun runDownload() {
        val segmentationPart = partFile(DiarizationModelCatalog.segmentation)
        val embeddingPart = partFile(DiarizationModelCatalog.embedding)
        val extractRoot = File(tmpDir, "extract")
        val staging = File(tmpDir, "install")
        val totalBytes = DiarizationModelCatalog.totalBytes
        try {
            ensureFreeSpace()
            downloadCacheDir.mkdirs()
            tmpDir.mkdirs()
            segmentationPart.delete()
            embeddingPart.delete()
            extractRoot.deleteRecursively()
            staging.deleteRecursively()
            AppLog.i(
                TAG,
                "开始下载说话人分离模型 total=${totalBytes}B " +
                    "segmentation=${DiarizationModelCatalog.segmentation.url.substringBefore('?')} " +
                    "embedding=${DiarizationModelCatalog.embedding.url.substringBefore('?')}",
            )

            publishStatus(
                phase = DiarizationModelPhase.DOWNLOADING,
                progress = 0f,
                message = "正在下载说话人分离模型…",
                downloadedBytes = 0L,
            )
            downloadTo(
                target = segmentationPart,
                spec = DiarizationModelCatalog.segmentation,
                progressBase = 0L,
                totalBytes = totalBytes,
                label = "说话人分割模型",
            )
            downloadTo(
                target = embeddingPart,
                spec = DiarizationModelCatalog.embedding,
                progressBase = DiarizationModelCatalog.segmentation.sizeBytes,
                totalBytes = totalBytes,
                label = "说话人声纹模型",
            )

            publishStatus(
                phase = DiarizationModelPhase.VERIFYING,
                progress = 1f,
                message = "正在校验说话人分离模型…",
                downloadedBytes = totalBytes,
            )
            verifyFile(
                segmentationPart,
                DiarizationModelCatalog.segmentation,
                "说话人分割模型",
            )
            verifyFile(
                embeddingPart,
                DiarizationModelCatalog.embedding,
                "说话人声纹模型",
            )
            AppLog.i(TAG, "说话人分离模型 SHA-256 校验通过")

            publishStatus(
                phase = DiarizationModelPhase.EXTRACTING,
                progress = 0.85f,
                message = "正在安装说话人分割模型…",
                downloadedBytes = totalBytes,
            )
            if (!extractRoot.mkdirs() && !extractRoot.isDirectory) {
                throw IOException("无法创建说话人分离模型解压目录")
            }
            if (!staging.mkdirs() && !staging.isDirectory) {
                throw IOException("无法创建说话人分离模型安装目录")
            }
            if (DiarizationModelCatalog.segmentation.archive) {
                extractSegmentation(segmentationPart, extractRoot, staging)
            } else {
                copySegmentation(segmentationPart, staging)
            }
            copyEmbedding(embeddingPart, staging)
            if (!DiarizationModelCatalog.hasRequiredFiles(staging)) {
                throw IOException(
                    "解压后模型文件不完整：需要 " +
                        DiarizationModelCatalog.requiredFiles.joinToString(", "),
                )
            }
            currentCoroutineContext().ensureActive()

            publishStatus(
                phase = DiarizationModelPhase.EXTRACTING,
                progress = 0.95f,
                message = "正在安装说话人分离模型…",
                downloadedBytes = totalBytes,
            )
            install(staging)

            segmentationPart.delete()
            embeddingPart.delete()
            extractRoot.deleteRecursively()
            staging.deleteRecursively()
            val bytes = directorySize(modelsDir)
            publishStatus(
                phase = DiarizationModelPhase.READY,
                progress = 1f,
                message = "说话人分离模型已就绪",
                downloadedBytes = totalBytes,
                installedBytes = bytes,
            )
            AppLog.i(TAG, "说话人分离模型安装完成: ${modelsDir.absolutePath} ($bytes bytes)")
        } catch (cancelled: CancellationException) {
            AppLog.i(TAG, "说话人分离模型下载已取消")
            segmentationPart.delete()
            embeddingPart.delete()
            extractRoot.deleteRecursively()
            staging.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(modelsDir) else 0L
            publishStatus(
                phase = if (ready) {
                    DiarizationModelPhase.READY
                } else {
                    DiarizationModelPhase.NOT_DOWNLOADED
                },
                progress = if (ready) 1f else 0f,
                message = if (ready) "下载已取消，继续使用已安装模型" else "下载已取消",
                downloadedBytes = if (ready) totalBytes else 0L,
                installedBytes = bytes,
            )
            throw cancelled
        } catch (error: Exception) {
            segmentationPart.delete()
            embeddingPart.delete()
            extractRoot.deleteRecursively()
            staging.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(modelsDir) else 0L
            val suffix = if (ready) "（已保留旧版本）" else ""
            publishStatus(
                phase = DiarizationModelPhase.ERROR,
                progress = 0f,
                message = "说话人分离模型下载失败：" +
                    "${error.message ?: error.javaClass.simpleName}$suffix",
                downloadedBytes = 0L,
                installedBytes = bytes,
            )
            AppLog.e(TAG, "说话人分离模型下载失败", error)
        }
    }

    private suspend fun downloadTo(
        target: File,
        spec: DiarizationModelSpec,
        progressBase: Long,
        totalBytes: Long,
        label: String,
    ) {
        val request = Request.Builder()
            .url(spec.url)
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
                                            downloaded >= spec.sizeBytes
                                        ) {
                                            lastReportAt = now
                                            val aggregate = (progressBase + downloaded)
                                                .coerceAtMost(totalBytes)
                                            val progress = if (totalBytes > 0) {
                                                (aggregate.toFloat() / totalBytes)
                                                    .coerceIn(0f, 0.99f)
                                            } else {
                                                0f
                                            }
                                            publishStatus(
                                                phase = DiarizationModelPhase.DOWNLOADING,
                                                progress = progress,
                                                message = "正在下载$label " +
                                                    "${(progress * 100).toInt()}%",
                                                downloadedBytes = aggregate,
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

    private fun ensureFreeSpace() {
        // Both downloads plus one extracted segmentation copy coexist until install completes.
        val required = DiarizationModelCatalog.totalBytes +
            DiarizationModelCatalog.segmentation.sizeBytes +
            MIN_EXTRA_SPACE_BYTES
        val available = minOf(usableSpace(downloadCacheDir), usableSpace(rootDir))
        if (available in 0L until required) {
            throw IOException(
                "存储空间不足：需要约 ${formatMb(required)}，可用 ${formatMb(available)}",
            )
        }
    }

    private suspend fun extractSegmentation(
        archive: File,
        extractRoot: File,
        staging: File,
    ) {
        val expectedName = DiarizationModelCatalog.SEGMENTATION_ARCHIVE_ENTRY
        val outputFile = File(staging, DiarizationModelCatalog.SEGMENTATION_FILE)
        var found = false
        BZip2CompressorInputStream(archive.inputStream().buffered()).use { bzip ->
            TarArchiveInputStream(bzip).use { tar ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = tar.nextEntry ?: break
                    // Validate every entry before deciding whether to keep it.
                    ArchivePathGuard.resolve(extractRoot, entry.name)
                        ?: throw IOException("压缩包包含非法路径：${entry.name}")
                    when {
                        entry.isDirectory -> Unit
                        entry.isFile -> {
                            val normalized = entry.name.replace('\\', '/')
                            if (!found && normalized.substringAfterLast('/') == expectedName) {
                                FileOutputStream(outputFile).use { output ->
                                    tar.copyTo(output)
                                }
                                found = true
                            } else {
                                discardEntry(tar, entry.size)
                            }
                        }

                        else -> throw IOException("压缩包包含不支持的条目：${entry.name}")
                    }
                }
            }
        }
        if (!found || !outputFile.isFile) {
            throw IOException("压缩包内未找到 $expectedName")
        }
    }

    private fun discardEntry(tar: TarArchiveInputStream, size: Long) {
        var remaining = size.coerceAtLeast(0L)
        val buffer = ByteArray(8 * 1024)
        while (remaining > 0) {
            val read = tar.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) break
            remaining -= read
        }
    }

    private fun copySegmentation(source: File, staging: File) {
        copyDownloadedFile(
            source = source,
            target = File(staging, DiarizationModelCatalog.SEGMENTATION_FILE),
            label = "说话人分割模型",
        )
    }

    private fun copyEmbedding(source: File, staging: File) {
        copyDownloadedFile(
            source = source,
            target = File(staging, DiarizationModelCatalog.EMBEDDING_FILE),
            label = "说话人声纹模型",
        )
    }

    private fun copyDownloadedFile(source: File, target: File, label: String) {
        if (target.exists()) target.delete()
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
        }
        if (!target.isFile) {
            throw IOException("无法把${label}移动到安装目录")
        }
    }

    private fun install(staging: File) {
        rootDir.mkdirs()
        backupDir.deleteRecursively()
        if (modelsDir.exists() && !modelsDir.renameTo(backupDir)) {
            throw IOException("无法备份旧说话人分离模型目录")
        }
        try {
            val moved = if (staging.renameTo(modelsDir)) {
                true
            } else {
                staging.copyRecursively(modelsDir, overwrite = true).also { copied ->
                    if (copied) staging.deleteRecursively()
                }
            }
            if (!moved || !DiarizationModelCatalog.hasRequiredFiles(modelsDir)) {
                throw IOException("无法安装说话人分离模型文件")
            }
        } catch (error: Exception) {
            modelsDir.deleteRecursively()
            if (backupDir.exists()) {
                backupDir.renameTo(modelsDir)
            }
            throw error
        }
        backupDir.deleteRecursively()
    }

    private fun recoverInterruptedInstallLocked() {
        if (!backupDir.exists()) return
        if (!modelsDir.exists()) {
            backupDir.renameTo(modelsDir)
            return
        }
        if (hasReadyInstallLocked()) {
            backupDir.deleteRecursively()
        } else {
            modelsDir.deleteRecursively()
            backupDir.renameTo(modelsDir)
        }
    }

    private fun hasReadyInstallLocked(): Boolean =
        DiarizationModelCatalog.hasRequiredFiles(modelsDir)

    private fun partFile(spec: DiarizationModelSpec): File =
        File(downloadCacheDir, "${spec.id}.part")

    private fun publishStatus(
        phase: DiarizationModelPhase,
        progress: Float,
        message: String?,
        downloadedBytes: Long = _status.value.downloadedBytes,
        installedBytes: Long = _status.value.installedBytes,
    ) {
        synchronized(lock) {
            _status.value = DiarizationModelStatus(
                phase = phase,
                progress = progress.coerceIn(0f, 1f),
                message = message,
                downloadedBytes = downloadedBytes,
                totalBytes = DiarizationModelCatalog.totalBytes,
                installedBytes = installedBytes,
            )
        }
    }

    private suspend fun verifyFile(
        file: File,
        spec: DiarizationModelSpec,
        label: String,
    ) {
        if (!file.isFile) throw IOException("$label 文件不存在")
        val actualSize = file.length()
        if (actualSize != spec.sizeBytes) {
            throw IOException(
                "$label 大小不符：期望 ${spec.sizeBytes} 字节，实际 $actualSize 字节",
            )
        }
        val actualSha256 = sha256(file)
        if (!actualSha256.equals(spec.sha256, ignoreCase = true)) {
            AppLog.e(
                TAG,
                "$label SHA-256 mismatch: actual=$actualSha256 (len=${actualSha256.length}) " +
                    "expected=${spec.sha256} (len=${spec.sha256.length})",
            )
            throw IOException(
                "$label SHA-256 校验失败（期望 ${spec.sha256.take(12)}…，实际 ${actualSha256.take(12)}…）",
            )
        }
        AppLog.i(TAG, "$label 校验通过 size=$actualSize sha=${spec.sha256.take(12)}…")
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

    private fun usableSpace(dir: File): Long {
        return generateSequence(dir) { it.parentFile }
            .firstOrNull { it.exists() }
            ?.usableSpace
            ?: 0L
    }

    private fun formatMb(bytes: Long): String = "%.0f MB".format(bytes / (1024.0 * 1024.0))

    private companion object {
        const val TAG = "DiarizationModel"
        const val MIN_EXTRA_SPACE_BYTES = 32L * 1024L * 1024L
        const val PROGRESS_INTERVAL_MS = 250L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
