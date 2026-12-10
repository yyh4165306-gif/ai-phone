package com.yyh.aiphone.tts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TtsModelCatalogTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val spec = TtsModelCatalog.default

    @Test
    fun `catalog exposes fixed download metadata`() {
        assertEquals("matcha-zh-baker", spec.id)
        assertEquals(75_447_879L, spec.acoustic.sizeBytes)
        assertEquals(
            "842bb11e81b0b476fd39c98724afc32f3c596f92b7306ddeb42addccb759844d",
            spec.acoustic.sha256,
        )
        assertEquals("matcha-icefall-zh-baker.tar.bz2", spec.acoustic.fileName)
        assertTrue(spec.acoustic.archive)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/" +
                "matcha-icefall-zh-baker.tar.bz2",
            spec.acoustic.url,
        )

        assertEquals(53_884_024L, spec.vocoder.sizeBytes)
        assertEquals(
            "0574a135aa1db2de6e181050db2ec528496cacd4a4701fc5d7faf9f9804c0081",
            spec.vocoder.sha256,
        )
        assertEquals("vocos-22khz-univ.onnx", spec.vocoder.fileName)
        assertFalse(spec.vocoder.archive)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/" +
                "vocos-22khz-univ.onnx",
            spec.vocoder.url,
        )

        assertEquals(129_331_903L, spec.totalBytes)
        assertEquals(spec, TtsModelCatalog.byId(spec.id))
        assertTrue(spec.displayName.contains("Matcha"))
        assertTrue(spec.source.contains("sherpa-onnx"))
        assertTrue(spec.license.contains("非商用"))
    }

    @Test
    fun `required files match the installed layout`() {
        assertEquals(
            listOf(
                "model-steps-3.onnx",
                "vocos-22khz-univ.onnx",
                "lexicon.txt",
                "tokens.txt",
                "phone.fst",
                "date.fst",
                "number.fst",
            ),
            spec.requiredFiles,
        )
        assertEquals(listOf("dict"), spec.requiredDirectories)
    }

    @Test
    fun `hasRequiredFiles requires every file and the dict directory`() {
        val dir = temporaryFolder.newFolder("matcha-zh-baker")
        install(dir)
        assertTrue(spec.hasRequiredFiles(dir))

        for (name in spec.requiredFiles) {
            val file = File(dir, name)
            val content = file.readText()
            assertTrue(file.delete())
            assertFalse("missing $name should fail", spec.hasRequiredFiles(dir))
            file.writeText(content)
        }
        assertTrue(spec.hasRequiredFiles(dir))

        val dict = File(dir, "dict")
        dict.deleteRecursively()
        assertFalse("missing dict should fail", spec.hasRequiredFiles(dir))
        assertTrue(dict.mkdirs())
        assertTrue(spec.hasRequiredFiles(dir))
    }

    private fun install(dir: File) {
        spec.requiredFiles.forEach { name ->
            File(dir, name).apply {
                parentFile?.mkdirs()
                writeText("x")
            }
        }
        spec.requiredDirectories.forEach { name ->
            File(dir, name).mkdirs()
        }
    }
}
