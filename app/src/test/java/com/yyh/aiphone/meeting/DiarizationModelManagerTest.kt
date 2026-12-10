package com.yyh.aiphone.meeting

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiarizationModelManagerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun manager(): DiarizationModelManager {
        val root = File(temporaryFolder.root, "diarization")
        val cache = File(temporaryFolder.root, "cache")
        return DiarizationModelManager(root, cache)
    }

    private fun writeModels(dir: File, segmentationBytes: Int = 100, embeddingBytes: Int = 200) {
        dir.mkdirs()
        File(dir, DiarizationModelCatalog.SEGMENTATION_FILE)
            .writeBytes(ByteArray(segmentationBytes))
        File(dir, DiarizationModelCatalog.EMBEDDING_FILE)
            .writeBytes(ByteArray(embeddingBytes))
    }

    @Test
    fun `initial state is not downloaded`() {
        val manager = manager()
        manager.refresh()

        assertEquals(DiarizationModelPhase.NOT_DOWNLOADED, manager.status.value.phase)
        assertFalse(manager.isReady())
        assertFalse(manager.verify())
        assertEquals(DiarizationModelPhase.ERROR, manager.status.value.phase)
    }

    @Test
    fun `refresh detects an installed model directory`() {
        val manager = manager()
        writeModels(manager.installedDir(), segmentationBytes = 300, embeddingBytes = 700)

        manager.refresh()

        assertTrue(manager.isReady())
        assertEquals(DiarizationModelPhase.READY, manager.status.value.phase)
        assertEquals(1f, manager.status.value.progress, 0.0001f)
        assertEquals(1_000L, manager.status.value.installedBytes)
        assertEquals(
            DiarizationModelCatalog.totalBytes,
            manager.status.value.downloadedBytes,
        )
        assertTrue(manager.segmentationFile().isFile)
        assertTrue(manager.embeddingFile().isFile)
        assertTrue(manager.verify())
        assertEquals(DiarizationModelPhase.READY, manager.status.value.phase)
    }

    @Test
    fun `verify reports error when one file is missing`() {
        val manager = manager()
        manager.installedDir().mkdirs()
        File(manager.installedDir(), DiarizationModelCatalog.SEGMENTATION_FILE)
            .writeBytes(ByteArray(10))

        assertFalse(manager.verify())
        assertEquals(DiarizationModelPhase.ERROR, manager.status.value.phase)
        assertFalse(manager.isReady())
        assertTrue(manager.status.value.message!!.contains("不完整"))
    }

    @Test
    fun `delete removes models and resets state`() {
        val manager = manager()
        writeModels(manager.installedDir())
        manager.refresh()
        assertTrue(manager.isReady())

        manager.delete()

        assertFalse(manager.installedDir().exists())
        assertFalse(manager.isReady())
        assertEquals(DiarizationModelPhase.NOT_DOWNLOADED, manager.status.value.phase)
        assertEquals(0L, manager.status.value.installedBytes)
        assertTrue(manager.status.value.message!!.contains("已删除"))
    }

    @Test
    fun `refresh recovers a completed backup swap`() {
        val manager = manager()
        val root = manager.installedDir().parentFile!!
        val backup = File(root, "models.old")
        writeModels(backup, segmentationBytes = 11, embeddingBytes = 22)

        manager.refresh()

        assertFalse(backup.exists())
        assertTrue(manager.isReady())
        assertEquals(33L, manager.status.value.installedBytes)
    }

    @Test
    fun `refresh keeps a valid model and drops a stale backup`() {
        val manager = manager()
        writeModels(manager.installedDir(), segmentationBytes = 5, embeddingBytes = 7)
        val backup = File(manager.installedDir().parentFile, "models.old")
        writeModels(backup, segmentationBytes = 1, embeddingBytes = 1)

        manager.refresh()

        assertFalse(backup.exists())
        assertTrue(manager.isReady())
        assertEquals(12L, manager.status.value.installedBytes)
    }

    @Test
    fun `refresh restores backup when the active install is incomplete`() {
        val manager = manager()
        manager.installedDir().mkdirs()
        File(manager.installedDir(), DiarizationModelCatalog.SEGMENTATION_FILE)
            .writeBytes(ByteArray(1))
        val backup = File(manager.installedDir().parentFile, "models.old")
        writeModels(backup, segmentationBytes = 40, embeddingBytes = 60)

        manager.refresh()

        assertFalse(backup.exists())
        assertTrue(manager.isReady())
        assertEquals(100L, manager.status.value.installedBytes)
    }

    @Test
    fun `installed directory is the documented models directory`() {
        val manager = manager()
        assertTrue(manager.installedDir().path.endsWith("diarization/models"))
    }
}
