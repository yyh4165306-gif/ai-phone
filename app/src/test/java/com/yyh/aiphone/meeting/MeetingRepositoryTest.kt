package com.yyh.aiphone.meeting

import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingRepositoryTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val root: File by lazy { File(temporaryFolder.root, "meetings") }
    private val repository: MeetingRepository by lazy { MeetingRepository(root) }

    @Test
    fun `createMeeting writes meta and loads it back`() {
        val meta = repository.createMeeting(MeetingDialect.SICHUAN, "  产品周会  ")

        assertTrue(MeetingRepository.isValidMeetingId(meta.id))
        assertEquals("产品周会", meta.title)
        assertEquals(MeetingDialect.SICHUAN, meta.dialect)
        assertEquals(MeetingPhase.IDLE, meta.phase)
        assertEquals(SummaryStatus.NOT_STARTED, meta.summaryStatus)
        assertEquals(DiarizationStatus.DISABLED, meta.diarizationStatus)
        assertEquals(MEETING_SCHEMA_VERSION, meta.schemaVersion)
        assertTrue(File(root, "${meta.id}/${MeetingRepository.META_FILE}").isFile)
        assertEquals(meta, repository.loadMeta(meta.id))

        val entry = runBlocking { repository.listMeetings().first() }.single()
        assertEquals(meta.id, entry.id)
        assertEquals("产品周会", entry.title)
        assertEquals(MeetingDialect.SICHUAN, entry.dialect)
        assertFalse(entry.hasSummary)
        assertEquals(0, entry.speakerCount)
    }

    @Test
    fun `blank title falls back to a default`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "   ")
        assertEquals("未命名会议", meta.title)
    }

    @Test
    fun `invalid ids and path traversal are rejected`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "安全")

        assertNull(repository.loadMeta("../escape"))
        assertNull(repository.loadMeta("a/b"))
        assertNull(repository.loadMeta(".."))
        assertNull(repository.loadMeta(""))
        assertFalse(repository.saveMeta(meta.copy(id = "../escape")))
        assertFalse(repository.deleteMeeting("../escape"))
        assertFalse(repository.updatePhase("../escape", MeetingPhase.RECORDING))
        assertFalse(MeetingRepository.isValidMeetingId("../escape"))
        assertFalse(MeetingRepository.isValidMeetingId("a b"))
        assertTrue(MeetingRepository.isValidMeetingId(meta.id))
    }

    @Test
    fun `corrupt json does not crash and is ignored by the list`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "损坏")
        File(root, "${meta.id}/${MeetingRepository.META_FILE}").writeText("{not-json")

        assertNull(repository.loadMeta(meta.id))
        assertTrue(runBlocking { repository.listMeetings().first() }.isEmpty())
    }

    @Test
    fun `transcript roundtrips and updates meta counts`() {
        val meta = repository.createMeeting(MeetingDialect.CANTONESE, "粤语会")
        val transcript = MeetingTranscript(
            meetingId = meta.id,
            segments = listOf(
                TranscriptSegment("s1", 0L, 1_000L, "大家好", speakerId = 1),
                TranscriptSegment("s2", 1_000L, 2_000L, "开始", speakerId = 2),
            ),
            speakers = listOf(
                SpeakerInfo(1, "说话人 1"),
                SpeakerInfo(2, "说话人 2"),
            ),
        )

        assertTrue(repository.saveTranscript(meta.id, transcript))
        assertEquals(transcript, repository.loadTranscript(meta.id))

        val updatedMeta = repository.loadMeta(meta.id)!!
        assertEquals(2, updatedMeta.segmentCount)
        assertEquals(2, updatedMeta.speakers.size)

        val entry = runBlocking { repository.listMeetings().first() }.single()
        assertEquals(2, entry.speakerCount)
    }

    @Test
    fun `transcript with mismatched meeting id is rejected`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        val transcript = MeetingTranscript(meetingId = "another", segments = emptyList())
        assertFalse(repository.saveTranscript(meta.id, transcript))
        assertNull(repository.loadTranscript(meta.id))
    }

    @Test
    fun `corrupt transcript returns null`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        File(root, "${meta.id}/${MeetingRepository.TRANSCRIPT_FILE}").writeText("{bad")
        assertNull(repository.loadTranscript(meta.id))
    }

    @Test
    fun `renameSpeaker updates transcript and meta`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        repository.saveTranscript(
            meta.id,
            MeetingTranscript(
                meetingId = meta.id,
                speakers = listOf(SpeakerInfo(1, "说话人 1")),
            ),
        )

        assertTrue(repository.renameSpeaker(meta.id, 1, "  张三  "))
        assertEquals("张三", repository.loadTranscript(meta.id)!!.speakers.single().displayName)
        assertEquals("张三", repository.loadMeta(meta.id)!!.speakers.single().displayName)
        assertFalse(repository.renameSpeaker(meta.id, 99, "不存在"))
        assertFalse(repository.renameSpeaker(meta.id, 1, "   "))
    }

    @Test
    fun `renameSpeaker works from meta before a transcript exists`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        repository.saveMeta(
            meta.copy(speakers = listOf(SpeakerInfo(1, "说话人 1"))),
        )

        assertTrue(repository.renameSpeaker(meta.id, 1, "李四"))
        assertEquals("李四", repository.loadMeta(meta.id)!!.speakers.single().displayName)
        assertNull(repository.loadTranscript(meta.id))
    }

    @Test
    fun `summary save and load updates list preview`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        val summary = "# 会议摘要\n\n- 确定发布计划\n- 下周复盘"

        assertTrue(repository.saveSummary(meta.id, summary))
        assertEquals(summary, repository.loadSummary(meta.id))
        assertEquals(SummaryStatus.READY, repository.loadMeta(meta.id)!!.summaryStatus)
        assertEquals(MeetingRepository.SUMMARY_FILE, repository.loadMeta(meta.id)!!.summaryFile)

        val entry = runBlocking { repository.listMeetings().first() }.single()
        assertTrue(entry.hasSummary)
        assertNotNull(entry.summaryPreview)
        assertTrue(entry.summaryPreview!!.contains("会议摘要"))
        assertTrue(entry.summaryPreview!!.contains("发布计划"))
    }

    @Test
    fun `updatePhase persists phase and error`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        assertTrue(repository.updatePhase(meta.id, MeetingPhase.FAILED, "麦克风不可用"))
        val loaded = repository.loadMeta(meta.id)!!
        assertEquals(MeetingPhase.FAILED, loaded.phase)
        assertEquals("麦克风不可用", loaded.error)

        assertTrue(repository.updatePhase(meta.id, MeetingPhase.COMPLETED))
        assertNull(repository.loadMeta(meta.id)!!.error)
    }

    @Test
    fun `deleteAudio clears meta fields and deleteMeeting removes the directory`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        val dir = File(root, meta.id)
        val audio = File(dir, MeetingRepository.AUDIO_FILE)
        audio.writeBytes(ByteArray(3200))
        repository.saveMeta(meta.copy(audioFile = MeetingRepository.AUDIO_FILE, audioBytes = 3200L))

        assertTrue(repository.deleteAudio(meta.id))
        assertFalse(audio.exists())
        assertNull(repository.loadMeta(meta.id)!!.audioFile)
        assertEquals(0L, repository.loadMeta(meta.id)!!.audioBytes)
        assertTrue(repository.deleteAudio(meta.id))

        assertTrue(repository.deleteMeeting(meta.id))
        assertFalse(dir.exists())
        assertNull(repository.loadMeta(meta.id))
        assertFalse(repository.deleteMeeting(meta.id))
    }

    @Test
    fun `stats counts meetings and bytes`() {
        val first = repository.createMeeting(MeetingDialect.MANDARIN, "一")
        val second = repository.createMeeting(MeetingDialect.SICHUAN, "二")
        File(root, first.id).resolve(MeetingRepository.AUDIO_FILE).writeBytes(ByteArray(1_000))
        File(root, second.id).resolve(MeetingRepository.TRANSCRIPT_FILE)
            .writeText("x".repeat(500))

        val stats = repository.stats()
        assertEquals(2, stats.meetingCount)
        assertTrue(stats.totalBytes >= 1_500L)
        assertTrue(stats.availableBytes >= 0L)
    }

    @Test
    fun `atomic writes leave no temp files behind`() {
        val meta = repository.createMeeting(MeetingDialect.MANDARIN, "会议")
        repository.saveSummary(meta.id, "摘要")
        val leftovers = File(root, meta.id).listFiles()?.filter { it.name.endsWith(".tmp") }
            ?: emptyList()
        assertTrue(leftovers.isEmpty())
    }

    @Test
    fun `recoverable meetings include interrupted finalizing audio and skip empty ones`() {
        val pending = repository.createMeeting(MeetingDialect.SICHUAN, "中断的会议")
        File(root, pending.id).resolve(MeetingRepository.AUDIO_FILE).writeBytes(ByteArray(100))
        repository.updatePhase(pending.id, MeetingPhase.FINALIZING)

        val empty = repository.createMeeting(MeetingDialect.MANDARIN, "空录音")
        File(root, empty.id).resolve(MeetingRepository.AUDIO_FILE).writeBytes(ByteArray(10))
        repository.updatePhase(empty.id, MeetingPhase.FINALIZING)

        val done = repository.createMeeting(MeetingDialect.MANDARIN, "完成")
        File(root, done.id).resolve(MeetingRepository.AUDIO_FILE).writeBytes(ByteArray(100))
        repository.updatePhase(done.id, MeetingPhase.COMPLETED)

        val recovered = repository.recoverableMeetings()
        assertEquals(listOf(pending.id), recovered.map { it.id })
    }
}
