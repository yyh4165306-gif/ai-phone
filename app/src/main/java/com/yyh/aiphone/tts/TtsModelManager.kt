package com.yyh.aiphone.tts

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

/** Lifecycle of the on-device neural TTS model download/install. */
enum class TtsModelPhase {
    NOT_DOWNLOADED,
    DOWNLOADING,
    VERIFYING,
    EXTRACTING,
    READY,
    ERROR,
}

/**
 * Observable model state. [progress] is 0..1 and combines both downloads by total bytes while
 * [TtsModelPhase.DOWNLOADING]; [installedBytes] is the on-disk size of a ready model directory.
 */
data class TtsModelStatus(
    val phase: TtsModelPhase = TtsModelPhase.NOT_DOWNLOADED,
    val progress: Float = 0f,
    val message: String? = null,
    val modelId: String? = null,
    val installedBytes: Long = 0L,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
) {
    val isReady: Boolean get() = phase == TtsModelPhase.READY

    val isBusy: Boolean
        get() = phase == TtsModelPhase.DOWNLOADING ||
            phase == TtsModelPhase.VERIFYING ||
            phase == TtsModelPhase.EXTRACTING
}

/**
 * Downloads, verifies, extracts and installs the on-device Matcha TTS model plus its vocoder.
 *
 * Files live under `noBackupFilesDir/tts` so they are never backed up:
 *   - `models/<id>/`        installed model root plus `.ready`
 *   - `models/<id>.old/`    previous version while a new one is being swapped in
 *   - `tmp/<id>/`           extraction scratch space
 *   - `cacheDir/tts/<id>-<file>.part`  in-flight downloads
 *
 * Only [download] does network/disk-heavy work. [refresh] is a cheap metadata check used by the
 * Application and settings screen; it never loads native code.
 */
class TtsModelManager(
    context: Context,
    private val model: TtsModelSpec = TtsModelCatalog.default,
    httpClient: OkHttpClient = defaultHttpClient(),
) {

    private val appContext = context.applicationContext
    private val rootDir = File(appContext.noBackupFilesDir, "tts")
    private val modelsDir = File(rootDir, "models")
    private val tmpDir = File(rootDir, "tmp")
    private val downloadCacheDir = File(appContext.cacheDir, "tts")
    private val httpClient = httpClient

    private val lock = Any()
    private val downloadMutex = Mutex()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(
        TtsModelStatus(
            phase = TtsModelPhase.NOT_DOWNLOADED,
            modelId = model.id,
            totalBytes = model.totalBytes,
        ),
    )

    val status: StateFlow<TtsModelStatus> = _status.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    /**
     * Cheap disk check: `.ready` plus every required file/directory. Does not hash model bytes.
     * If the manager is currently downloading, the live progress status is left untouched.
     */
    fun refresh() {
        synchronized(lock) {
            val current = _status.value
            if (current.isBusy) return
            recoverInterruptedInstallLocked()
            val ready = hasReadyInstallLocked()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            _status.value = when {
                ready -> TtsModelStatus(
                    phase = TtsModelPhase.READY,
                    progress = 1f,
                    message = current.message.takeIf { current.phase == TtsModelPhase.ERROR },
                    modelId = model.id,
                    installedBytes = bytes,
                    downloadedBytes = model.totalBytes,
                    totalBytes = model.totalBytes,
                )

                current.phase == TtsModelPhase.ERROR -> TtsModelStatus(
                    phase = TtsModelPhase.ERROR,
                    progress = 0f,
                    message = current.message,
                    modelId = model.id,
                    installedBytes = bytes,
                    downloadedBytes = 0L,
                    totalBytes = model.totalBytes,
                )

                else -> TtsModelStatus(
                    phase = TtsModelPhase.NOT_DOWNLOADED,
                    progress = 0f,
                    message = null,
                    modelId = model.id,
                    installedBytes = bytes,
                    downloadedBytes = 0L,
                    totalBytes = model.totalBytes,
                )
            }
        }
    }

    /** Fast structural check against the installed directory. */
    fun isReady(): Boolean = synchronized(lock) { hasReadyInstallLocked() }

    fun installedDir(): File = File(modelsDir, model.id)

    /**
     * Downloads, verifies and installs both model files. Progress is published through [status]
     * and is merged across the acoustic package and vocoder by total bytes. Cancellation
     * (including [cancel]) leaves any previously installed model untouched.
     */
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
     * Removes the installed model, any backup, scratch directory and partial downloads.
     * Performs blocking disk work; call from a background dispatcher.
     */
    fun delete() {
        synchronized(lock) {
            downloadJob?.cancel()
            installedDir().deleteRecursively()
            backupDir().deleteRecursively()
            File(tmpDir, model.id).deleteRecursively()
            partFile(model.acoustic).delete()
            partFile(model.vocoder).delete()
            _status.value = TtsModelStatus(
                phase = TtsModelPhase.NOT_DOWNLOADED,
                progress = 0f,
                message = "语音模型已删除",
                modelId = model.id,
                installedBytes = 0L,
                downloadedBytes = 0L,
                totalBytes = model.totalBytes,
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
                TtsModelStatus(
                    phase = TtsModelPhase.READY,
                    progress = 1f,
                    message = "语音模型校验通过",
                    modelId = model.id,
                    installedBytes = bytes,
                    downloadedBytes = model.totalBytes,
                    totalBytes = model.totalBytes,
                )
            } else {
                TtsModelStatus(
                    phase = TtsModelPhase.ERROR,
                    progress = 0f,
                    message = "语音模型文件不完整，请重新下载",
                    modelId = model.id,
                    installedBytes = 0L,
                    downloadedBytes = 0L,
                    totalBytes = model.totalBytes,
                )
            }
            return ready
        }
    }

    private suspend fun runDownload() {
        val spec = model
        val acousticPart = partFile(spec.acoustic)
        val vocoderPart = partFile(spec.vocoder)
        val extractRoot = File(tmpDir, spec.id)
        try {
            ensureFreeSpace(spec)
            downloadCacheDir.mkdirs()
            acousticPart.delete()
            vocoderPart.delete()
            extractRoot.deleteRecursively()
            AppLog.i(
                TAG,
                "开始下载 TTS 模型 id=${spec.id} total=${spec.totalBytes}B " +
                    "acoustic=${spec.acoustic.url.substringBefore('?')} " +
                    "vocoder=${spec.vocoder.url.substringBefore('?')}",
            )

            publishStatus(
                phase = TtsModelPhase.DOWNLOADING,
                progress = 0f,
                message = "正在下载语音模型…",
                downloadedBytes = 0L,
            )
            downloadTo(
                target = acousticPart,
                spec = spec.acoustic,
                progressBase = 0L,
                totalBytes = spec.totalBytes,
                label = "声学模型",
            )
            downloadTo(
                target = vocoderPart,
                spec = spec.vocoder,
                progressBase = spec.acoustic.sizeBytes,
                totalBytes = spec.totalBytes,
                label = "声码器",
            )
            AppLog.i(TAG, "TTS 模型下载完成，开始校验")

            publishStatus(
                phase = TtsModelPhase.VERIFYING,
                progress = 0f,
                message = "正在校验语音模型…",
                downloadedBytes = spec.totalBytes,
            )
            verifyFile(acousticPart, spec.acoustic, "声学模型")
            verifyFile(vocoderPart, spec.vocoder, "声码器")
            AppLog.i(TAG, "TTS 模型文件 SHA-256 校验通过")

            publishStatus(
                phase = TtsModelPhase.EXTRACTING,
                progress = 0.1f,
                message = "正在解压声学模型…",
                downloadedBytes = spec.totalBytes,
            )
            extractRoot.deleteRecursively()
            if (!extractRoot.mkdirs()) {
                throw IOException("无法创建解压目录")
            }
            val extractedRoot = extractArchive(acousticPart, extractRoot)
            AppLog.i(TAG, "TTS 声学模型解压完成 root=${extractedRoot.absolutePath}")
            currentCoroutineContext().ensureActive()

            publishStatus(
                phase = TtsModelPhase.EXTRACTING,
                progress = 0.6f,
                message = "正在安装声码器…",
                downloadedBytes = spec.totalBytes,
            )
            moveVocoder(vocoderPart, extractedRoot)
            if (!spec.hasRequiredFiles(extractedRoot)) {
                throw IOException(
                    "解压后模型文件不完整：需要 ${spec.requiredFileDescription} " +
                        "和 ${spec.requiredDirectories.joinToString()}",
                )
            }
            currentCoroutineContext().ensureActive()

            publishStatus(
                phase = TtsModelPhase.EXTRACTING,
                progress = 0.8f,
                message = "正在安装语音模型…",
                downloadedBytes = spec.totalBytes,
            )
            install(extractedRoot, spec)

            acousticPart.delete()
            vocoderPart.delete()
            extractRoot.deleteRecursively()
            val bytes = directorySize(installedDir())
            publishStatus(
                phase = TtsModelPhase.READY,
                progress = 1f,
                message = "语音模型已就绪",
                installedBytes = bytes,
                downloadedBytes = spec.totalBytes,
            )
            AppLog.i(TAG, "TTS 模型安装完成: ${installedDir().absolutePath} ($bytes bytes)")
        } catch (cancelled: CancellationException) {
            AppLog.i(TAG, "TTS 模型下载已取消")
            acousticPart.delete()
            vocoderPart.delete()
            extractRoot.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            publishStatus(
                phase = if (ready) TtsModelPhase.READY else TtsModelPhase.NOT_DOWNLOADED,
                progress = if (ready) 1f else 0f,
                message = if (ready) "下载已取消，继续使用已安装模型" else "下载已取消",
                installedBytes = bytes,
                downloadedBytes = if (ready) spec.totalBytes else 0L,
            )
            throw cancelled
        } catch (error: Exception) {
            acousticPart.delete()
            vocoderPart.delete()
            extractRoot.deleteRecursively()
            val ready = isReady()
            val bytes = if (ready) directorySize(installedDir()) else 0L
            val suffix = if (ready) "（已保留旧版本）" else ""
            publishStatus(
                phase = TtsModelPhase.ERROR,
                progress = 0f,
                message = "语音模型下载失败：${error.message ?: error.javaClass.simpleName}$suffix",
                installedBytes = bytes,
                downloadedBytes = 0L,
            )
            AppLog.e(TAG, "TTS 模型下载失败", error)
        }
    }

    private suspend fun downloadTo(
        target: File,
        spec: TtsDownloadSpec,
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
                                            val aggregate =
                                                (progressBase + downloaded).coerceAtMost(totalBytes)
                                            val progress = if (totalBytes > 0) {
                                                (aggregate.toFloat() / totalBytes)
                                                    .coerceIn(0f, 0.99f)
                                            } else {
                                                0f
                                            }
                                            publishStatus(
                                                phase = TtsModelPhase.DOWNLOADING,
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

    private fun ensureFreeSpace(spec: TtsModelSpec) {
        // Downloads plus one extracted acoustic copy coexist until install completes.
        val required = spec.totalBytes + spec.acoustic.sizeBytes + MIN_EXTRA_SPACE_BYTES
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

    private suspend fun extractArchive(archive: File, destination: File): File {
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
        return findModelRoot(destination)
            ?: throw IOException(
                "压缩包内未找到完整模型（${TtsModelCatalog.ACOUSTIC_MODEL_FILE} + " +
                    "${TtsModelCatalog.TOKENS_FILE}）",
            )
    }

    private fun findModelRoot(root: File): File? {
        return root.walkTopDown()
            .filter { it.isFile && it.name == TtsModelCatalog.ACOUSTIC_MODEL_FILE }
            .mapNotNull { it.parentFile }
            .distinct()
            .sortedBy { it.absolutePath.length }
            .firstOrNull { dir ->
                File(dir, TtsModelCatalog.TOKENS_FILE).isFile &&
                    File(dir, TtsModelCatalog.DICT_DIR).isDirectory
            }
    }

    private fun moveVocoder(vocoder: File, modelRoot: File) {
        val target = File(modelRoot, TtsModelCatalog.VOCODER_FILE)
        if (target.exists()) target.delete()
        val moved = vocoder.renameTo(target)
        if (!moved) {
            vocoder.copyTo(target, overwrite = true)
            if (!vocoder.delete()) {
                AppLog.w(TAG, "无法删除已复制的声码器缓存: ${vocoder.absolutePath}")
            }
        }
        if (!target.isFile) {
            throw IOException("无法把声码器移动到模型目录")
        }
    }

    private fun install(extractedRoot: File, spec: TtsModelSpec) {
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
            File(target, READY_MARKER).writeText(
                "${spec.id}\n${spec.acoustic.sha256}\n${spec.vocoder.sha256}\n",
            )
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

    private fun partFile(spec: TtsDownloadSpec): File =
        File(downloadCacheDir, "${model.id}-${spec.fileName}.part")

    private fun backupDir(): File = File(modelsDir, "${model.id}.old")

    private fun publishStatus(
        phase: TtsModelPhase,
        progress: Float,
        message: String?,
        installedBytes: Long = _status.value.installedBytes,
        downloadedBytes: Long = _status.value.downloadedBytes,
    ) {
        synchronized(lock) {
            _status.value = TtsModelStatus(
                phase = phase,
                progress = progress.coerceIn(0f, 1f),
                message = message,
                modelId = model.id,
                installedBytes = installedBytes,
                downloadedBytes = downloadedBytes,
                totalBytes = model.totalBytes,
            )
        }
    }

    private suspend fun verifyFile(file: File, spec: TtsDownloadSpec, label: String) {
        if (!file.isFile) throw IOException("$label 文件不存在")
        val actualSize = file.length()
        if (actualSize != spec.sizeBytes) {
            throw IOException("$label 大小不符：期望 ${spec.sizeBytes} 字节，实际 $actualSize 字节")
        }
        val actualSha256 = sha256(file)
        if (!actualSha256.equals(spec.sha256, ignoreCase = true)) {
            throw IOException("$label SHA-256 校验失败")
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

    private fun formatMb(bytes: Long): String = "%.0f MB".format(bytes / (1024.0 * 1024.0))

    private companion object {
        const val TAG = "TtsModel"
        const val READY_MARKER = ".ready"
        const val MIN_EXTRA_SPACE_BYTES = 32L * 1024L * 1024L
        const val PROGRESS_INTERVAL_MS = 250L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}
