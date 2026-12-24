package com.yyh.aiphone.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AsrModelCatalogTest {

    private val spec = AsrModelCatalog.default

    private val realEncoder = "encoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx"
    private val realDecoder = "decoder-epoch-20-avg-1-chunk-16-left-128.onnx"
    private val realJoiner = "joiner-epoch-20-avg-1-chunk-16-left-128.int8.onnx"

    @Test
    fun `catalog exposes fixed download metadata`() {
        assertEquals(
            "sherpa-onnx-streaming-zipformer-multi-zh-hans-int8",
            spec.id,
        )
        assertEquals(62_041_550L, spec.sizeBytes)
        assertEquals(
            "1a6a02447bc3e7904ff285e40446ca8f368a951f0c64ae435d389a3592faaea1",
            spec.sha256,
        )
        assertEquals(
            "sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13.tar.bz2",
            spec.archiveName,
        )
        assertTrue(spec.url.endsWith("/${spec.archiveName}"))
        assertTrue(spec.url.startsWith("https://github.com/k2-fsa/sherpa-onnx/"))
        assertTrue(spec.license.contains("Apache"))
        assertEquals(AsrModelCatalog.streamingZipformerMultiZhHans, spec)
        assertEquals(spec, AsrModelCatalog.byId(spec.id))
        assertEquals(spec, AsrModelCatalog.default)
    }

    @Test
    fun `required file rules match the real archive names`() {
        val rules = spec.requiredFileRules
        assertTrue(rules.any { it.matches("tokens.txt") })
        assertTrue(rules.any { it.matches(realEncoder) })
        assertTrue(rules.any { it.matches(realDecoder) })
        assertTrue(rules.any { it.matches(realJoiner) })

        // Plain fp32 variants are also accepted, and the decoder rule must not require int8.
        assertTrue(rules.any { it.matches("encoder-epoch-20-avg-1-chunk-16-left-128.onnx") })
        assertTrue(rules.any { it.matches("decoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx") })
        assertTrue(rules.any { it.matches("joiner-epoch-20-avg-1-chunk-16-left-128.onnx") })

        assertFalse(rules.any { it.matches("README.md") })
        assertFalse(rules.any { it.matches("encoder-epoch-20-avg-1-chunk-16-left-128.onnx.sha256") })
        assertFalse(rules.any { it.matches("prefix-encoder-epoch-20.int8.onnx") })
    }

    @Test
    fun `hasRequiredFiles accepts real mixed int8 and fp32 files`() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            val dir = folder.newFolder("model")
            write(dir, "tokens.txt")
            write(dir, realEncoder)
            write(dir, realDecoder)
            write(dir, realJoiner)

            assertTrue(spec.hasRequiredFiles(dir))

            assertTrue(java.io.File(dir, realDecoder).delete())
            assertFalse(spec.hasRequiredFiles(dir))
        } finally {
            folder.delete()
        }
    }

    private fun write(dir: java.io.File, name: String) {
        java.io.File(dir, name).writeText("x")
    }
}
