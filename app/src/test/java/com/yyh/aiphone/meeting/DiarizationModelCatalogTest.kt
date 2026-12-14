package com.yyh.aiphone.meeting

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiarizationModelCatalogTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `catalog exposes fixed segmentation metadata`() {
        val spec = DiarizationModelCatalog.segmentation
        assertEquals(
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/" +
                "resolve/main/model.int8.onnx",
            spec.url,
        )
        assertEquals(1_540_506L, spec.sizeBytes)
        assertEquals(
            "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d",
            spec.sha256,
        )
        assertEquals(
            "sherpa-onnx-pyannote-segmentation-3-0-int8.onnx",
            spec.downloadFileName,
        )
        assertEquals(DiarizationModelCatalog.SEGMENTATION_FILE, spec.installedFileName)
        assertEquals("segmentation.onnx", spec.installedFileName)
        assertFalse(spec.archive)
        assertEquals(null, spec.archiveEntryName)
        assertNotNull(DiarizationModelCatalog.byId(spec.id))
    }

    @Test
    fun `catalog exposes fixed embedding metadata`() {
        val spec = DiarizationModelCatalog.embedding
        assertEquals(
            "https://hf-mirror.com/csukuangfj/speaker-embedding-models/resolve/main/" +
                "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
            spec.url,
        )
        assertEquals(28_281_139L, spec.sizeBytes)
        assertEquals(
            "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
            spec.sha256,
        )
        assertEquals(
            "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
            spec.downloadFileName,
        )
        assertEquals(DiarizationModelCatalog.EMBEDDING_FILE, spec.installedFileName)
        assertEquals("embedding.onnx", spec.installedFileName)
        assertFalse(spec.archive)
        assertEquals(null, spec.archiveEntryName)
    }

    @Test
    fun `required files and total size are stable`() {
        assertEquals(
            listOf("segmentation.onnx", "embedding.onnx"),
            DiarizationModelCatalog.requiredFiles,
        )
        assertEquals(29_821_645L, DiarizationModelCatalog.totalBytes)
        assertEquals(2, DiarizationModelCatalog.all.size)
    }

    @Test
    fun `hasRequiredFiles requires both installed files`() {
        val dir = temporaryFolder.newFolder("models")
        assertFalse(DiarizationModelCatalog.hasRequiredFiles(dir))

        File(dir, DiarizationModelCatalog.SEGMENTATION_FILE).writeBytes(ByteArray(10))
        assertFalse(DiarizationModelCatalog.hasRequiredFiles(dir))

        File(dir, DiarizationModelCatalog.EMBEDDING_FILE).writeBytes(ByteArray(10))
        assertTrue(DiarizationModelCatalog.hasRequiredFiles(dir))

        File(dir, DiarizationModelCatalog.EMBEDDING_FILE).delete()
        assertFalse(DiarizationModelCatalog.hasRequiredFiles(dir))
    }
}
