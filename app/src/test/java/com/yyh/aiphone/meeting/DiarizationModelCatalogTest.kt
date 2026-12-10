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
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
                "speaker-segmentation-models/" +
                "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
            spec.url,
        )
        assertEquals(6_958_444L, spec.sizeBytes)
        assertEquals(
            "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488",
            spec.sha256,
        )
        assertEquals(
            "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
            spec.downloadFileName,
        )
        assertEquals(DiarizationModelCatalog.SEGMENTATION_FILE, spec.installedFileName)
        assertEquals("segmentation.onnx", spec.installedFileName)
        assertTrue(spec.archive)
        assertEquals("model.int8.onnx", spec.archiveEntryName)
        assertNotNull(DiarizationModelCatalog.byId(spec.id))
    }

    @Test
    fun `catalog exposes fixed embedding metadata`() {
        val spec = DiarizationModelCatalog.embedding
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
                "speaker-recongition-models/" +
                "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
            spec.url,
        )
        assertEquals(28_281_139L, spec.sizeBytes)
        assertEquals(
            "e6af4d4c444f3dab01d991bb9d7d5af98eb979e329f6c8880a19d5553561ed25",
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
        assertEquals(35_239_583L, DiarizationModelCatalog.totalBytes)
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
