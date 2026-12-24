package com.yyh.aiphone.meeting

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

/** Aggregate storage information for the meeting feature. */
data class MeetingStorageStats(
    val meetingCount: Int,
    val totalBytes: Long,
    val availableBytes: Long,
)

/**
 * File-backed meeting storage. Every meeting lives in its own directory:
 *
 * ```
 * <rootDir>/<id>/meta.json
 * <rootDir>/<id>/audio.wav
 * <rootDir>/<id>/transcript.json
 * <rootDir>/<id>/summary.md
 * ```
 *
 * Writes use a temporary sibling plus rename so a crash cannot leave a half-written JSON file.
 * IDs are restricted to `[A-Za-z0-9_-]` and canonical paths are checked again before any
 * delete/read, which rejects path traversal.
 *
 * Methods other than [refresh] perform blocking disk I/O; call them from a background
 * dispatcher in production code.
 */
class MeetingRepository(
    private val rootDir: File,
) {

    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, MEETINGS_DIR),
    )

    private val _meetings = MutableStateFlow<List<MeetingListEntry>>(emptyList())

    /** Snapshot of the meeting list; collection triggers a refresh first. */
    fun listMeetings(): Flow<List<MeetingListEntry>> =
        _meetings.asStateFlow().onStart { refresh() }

    /** Re-scans all meeting directories and publishes the list. */
    suspend fun refresh() = withContext(Dispatchers.IO) {
        _meetings.value = scanMeetings()
    }

    fun createMeeting(dialect: MeetingDialect, title: String): MeetingMeta {
        val id = UUID.randomUUID().toString().replace("-", "")
        val meta = MeetingMeta(
            id = id,
            title = title.trim().take(MAX_TITLE_LENGTH).ifBlank { DEFAULT_TITLE },
            createdAt = System.currentTimeMillis(),
            dialect = dialect,
            phase = MeetingPhase.IDLE,
            summaryStatus = SummaryStatus.NOT_STARTED,
            diarizationStatus = DiarizationStatus.DISABLED,
        )
        if (!saveMeta(meta)) {
            throw IOException("无法创建会议目录")
        }
        refreshBlocking()
        return meta
    }

    fun loadMeta(meetingId: String): MeetingMeta? {
        val dir = meetingDir(meetingId) ?: return null
        return readMeta(dir)
    }

    /** Canonical `audio.wav` location for a meeting, or null for an invalid id. */
    fun audioFile(meetingId: String): File? = meetingDir(meetingId)?.let { File(it, AUDIO_FILE) }

    /**
     * Meetings left in an active phase after the app process died (for example a long
     * diarization pass killed in the background). Only entries with a non-empty WAV are returned.
     */
    fun recoverableMeetings(): List<MeetingMeta> = meetingDirs()
        .mapNotNull { dir ->
            val meta = readMeta(dir) ?: return@mapNotNull null
            if (meta.phase != MeetingPhase.PREPARING &&
                meta.phase != MeetingPhase.RECORDING &&
                meta.phase != MeetingPhase.PAUSED &&
                meta.phase != MeetingPhase.FINALIZING
            ) {
                return@mapNotNull null
            }
            val audio = File(dir, AUDIO_FILE)
            if (!audio.isFile || audio.length() <= WavFileWriter.HEADER_BYTES) {
                return@mapNotNull null
            }
            meta
        }
        .sortedByDescending { it.createdAt }

    /** Canonical meeting directory, or null for an invalid id. */
    fun meetingDirectory(meetingId: String): File? = meetingDir(meetingId)

    /** Persists [meta] atomically. Returns false for invalid IDs or I/O failures. */
    fun saveMeta(meta: MeetingMeta): Boolean {
        val dir = meetingDir(meta.id) ?: return false
        return writeTextAtomic(File(dir, META_FILE), MeetingJson.instance.encodeToString(meta))
            .also { saved -> if (saved) refreshBlocking() }
    }

    fun saveTranscript(meetingId: String, transcript: MeetingTranscript): Boolean {
        val dir = meetingDir(meetingId) ?: return false
        if (transcript.meetingId != meetingId) return false
        val saved = writeTextAtomic(
            File(dir, TRANSCRIPT_FILE),
            MeetingJson.instance.encodeToString(transcript),
        )
        if (!saved) return false
        loadMeta(meetingId)?.let { meta ->
            writeTextAtomic(
                File(dir, META_FILE),
                MeetingJson.instance.encodeToString(
                    meta.copy(
                        segmentCount = transcript.segments.size,
                        speakers = transcript.speakers,
                    ),
                ),
            )
        }
        refreshBlocking()
        return true
    }

    fun loadTranscript(meetingId: String): MeetingTranscript? {
        val dir = meetingDir(meetingId) ?: return null
        val file = File(dir, TRANSCRIPT_FILE)
        if (!file.isFile) return null
        return runCatching {
            MeetingJson.instance.decodeFromString<MeetingTranscript>(file.readText())
        }.getOrNull()?.takeIf { it.meetingId == meetingId }
    }

    fun saveSummary(meetingId: String, summary: String): Boolean {
        val dir = meetingDir(meetingId) ?: return false
        if (!writeTextAtomic(File(dir, SUMMARY_FILE), summary)) return false
        loadMeta(meetingId)?.let { meta ->
            writeTextAtomic(
                File(dir, META_FILE),
                MeetingJson.instance.encodeToString(
                    meta.copy(
                        summaryFile = SUMMARY_FILE,
                        summaryStatus = SummaryStatus.READY,
                    ),
                ),
            )
        }
        refreshBlocking()
        return true
    }

    fun loadSummary(meetingId: String): String? {
        val dir = meetingDir(meetingId) ?: return null
        val file = File(dir, SUMMARY_FILE)
        if (!file.isFile) return null
        return runCatching { file.readText() }.getOrNull()
    }

    /** Deletes `audio.wav` and clears the audio fields in meta when present. */
    fun deleteAudio(meetingId: String): Boolean {
        val dir = meetingDir(meetingId) ?: return false
        val audio = File(dir, AUDIO_FILE)
        val deleted = !audio.exists() || audio.delete()
        if (deleted) {
            loadMeta(meetingId)?.let { meta ->
                writeTextAtomic(
                    File(dir, META_FILE),
                    MeetingJson.instance.encodeToString(
                        meta.copy(audioFile = null, audioBytes = 0L),
                    ),
                )
            }
            refreshBlocking()
        }
        return deleted
    }

    /** Removes the entire meeting directory. */
    fun deleteMeeting(meetingId: String): Boolean {
        val dir = meetingDir(meetingId) ?: return false
        if (!dir.exists()) return false
        val deleted = dir.deleteRecursively()
        if (deleted) refreshBlocking()
        return deleted
    }

    /**
     * Renames a diarization speaker in both `transcript.json` and `meta.json`. When no
     * transcript exists yet, the speaker list in `meta.json` is used. Returns false when the
     * meeting, transcript/meta speaker list, or speaker id does not exist.
     */
    fun renameSpeaker(meetingId: String, speakerId: Int, displayName: String): Boolean {
        val dir = meetingDir(meetingId) ?: return false
        val name = displayName.trim()
        if (name.isBlank()) return false
        val meta = loadMeta(meetingId) ?: return false
        val transcript = loadTranscript(meetingId)
        val currentSpeakers = transcript?.speakers ?: meta.speakers
        if (currentSpeakers.none { it.id == speakerId }) return false
        val updatedSpeakers = currentSpeakers.map { speaker ->
            if (speaker.id == speakerId) speaker.copy(displayName = name) else speaker
        }
        if (transcript != null) {
            val updated = transcript.copy(speakers = updatedSpeakers)
            if (!writeTextAtomic(
                    File(dir, TRANSCRIPT_FILE),
                    MeetingJson.instance.encodeToString(updated),
                )
            ) {
                return false
            }
        }
        if (!writeTextAtomic(
                File(dir, META_FILE),
                MeetingJson.instance.encodeToString(meta.copy(speakers = updatedSpeakers)),
            )
        ) {
            return false
        }
        refreshBlocking()
        return true
    }

    fun updatePhase(
        meetingId: String,
        phase: MeetingPhase,
        error: String? = null,
    ): Boolean {
        val dir = meetingDir(meetingId) ?: return false
        val meta = readMeta(dir) ?: return false
        val saved = writeTextAtomic(
            File(dir, META_FILE),
            MeetingJson.instance.encodeToString(meta.copy(phase = phase, error = error)),
        )
        if (saved) refreshBlocking()
        return saved
    }

    /** Number of meetings, bytes used by all meeting directories and free space on the volume. */
    fun stats(): MeetingStorageStats {
        val dirs = meetingDirs()
        val totalBytes = dirs.sumOf { directorySize(it) }
        val available = generateSequence(rootDir) { it.parentFile }
            .firstOrNull { it.exists() }
            ?.usableSpace
            ?: 0L
        return MeetingStorageStats(
            meetingCount = dirs.count { File(it, META_FILE).isFile },
            totalBytes = totalBytes,
            availableBytes = available,
        )
    }

    private fun refreshBlocking() {
        _meetings.value = scanMeetings()
    }

    private fun scanMeetings(): List<MeetingListEntry> {
        return meetingDirs()
            .mapNotNull { dir ->
                val meta = readMeta(dir) ?: return@mapNotNull null
                val summary = File(dir, SUMMARY_FILE)
                MeetingListEntry(
                    id = meta.id,
                    title = meta.title,
                    createdAt = meta.createdAt,
                    durationMs = meta.durationMs,
                    dialect = meta.dialect,
                    speakerCount = meta.speakers.size,
                    hasSummary = summary.isFile,
                    phase = meta.phase,
                    summaryPreview = if (summary.isFile) readSummaryPreview(summary) else null,
                )
            }
            .sortedWith(
                compareByDescending<MeetingListEntry> { it.createdAt }
                    .thenByDescending { it.id },
            )
    }

    private fun meetingDirs(): List<File> {
        val children = runCatching { rootDir.listFiles() }.getOrNull() ?: return emptyList()
        val canonicalRoot = runCatching { rootDir.canonicalFile }.getOrNull() ?: return emptyList()
        return children.filter { dir ->
            dir.isDirectory &&
                isValidMeetingId(dir.name) &&
                runCatching { dir.canonicalFile.parentFile == canonicalRoot }.getOrDefault(false)
        }
    }

    private fun readMeta(dir: File): MeetingMeta? {
        val file = File(dir, META_FILE)
        if (!file.isFile) return null
        return runCatching {
            MeetingJson.instance.decodeFromString<MeetingMeta>(file.readText())
        }.getOrNull()?.takeIf { it.id == dir.name }
    }

    private fun readSummaryPreview(file: File): String? {
        return runCatching {
            file.bufferedReader().use { reader ->
                val preview = StringBuilder()
                while (preview.length < PREVIEW_LENGTH) {
                    val line = reader.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) continue
                    if (preview.isNotEmpty()) preview.append(' ')
                    preview.append(trimmed)
                }
                preview.take(PREVIEW_LENGTH).toString().ifBlank { null }
            }
        }.getOrNull()
    }

    private fun meetingDir(meetingId: String): File? {
        if (!isValidMeetingId(meetingId)) return null
        return runCatching {
            val root = rootDir.canonicalFile
            val target = File(root, meetingId).canonicalFile
            if (target.parentFile == root) target else null
        }.getOrNull()
    }

    private fun writeTextAtomic(target: File, content: String): Boolean {
        return runCatching {
            val parent = target.parentFile ?: return false
            if (!parent.exists() && !parent.mkdirs()) return false
            val tmp = File(parent, "${target.name}.tmp")
            FileOutputStream(tmp).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            val moved = try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            } catch (_: Exception) {
                false
            }
            if (!moved) {
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return false
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    companion object {
        const val MEETINGS_DIR: String = "meetings"
        const val META_FILE: String = "meta.json"
        const val AUDIO_FILE: String = "audio.wav"
        const val TRANSCRIPT_FILE: String = "transcript.json"
        const val SUMMARY_FILE: String = "summary.md"

        /** 16 kHz mono PCM16 is 32,000 bytes/second, i.e. about 1.92 MB per minute. */
        const val APPROX_AUDIO_BYTES_PER_MINUTE: Long = 1_920_000L

        private const val DEFAULT_TITLE = "未命名会议"
        private const val MAX_TITLE_LENGTH = 120
        private const val PREVIEW_LENGTH = 80
        private val ID_REGEX = Regex("^[A-Za-z0-9_-]{1,128}$")

        fun isValidMeetingId(id: String): Boolean = ID_REGEX.matches(id)
    }
}
