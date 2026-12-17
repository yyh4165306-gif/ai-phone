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
        assertEquals(AsrModelFamily.STREAMING_TRANSDUCER, spec.family)
        assertEquals(spec, AsrModelCatalog.default)
    }

    @Test
    fun `dialect catalog exposes fixed metadata`() {
        val sichuan = AsrModelCatalog.sichuanParaformer
        assertEquals(AsrModelCatalog.SICHUAN_PARAFORMER_ID, sichuan.id)
        assertEquals(77_920_048L, sichuan.sizeBytes)
        assertEquals(
            "da92b3db5218c5be53aad53e57d1b6e63e7fc98a0e054fbdd6dbe18e9c6b1450",
            sichuan.sha256,
        )
        assertEquals(
            "sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2",
            sichuan.archiveName,
        )
        assertEquals(AsrModelFamily.OFFLINE_PARAFORMER, sichuan.family)
        assertTrue(sichuan.url.endsWith("/${sichuan.archiveName}"))

        val cantonese = AsrModelCatalog.cantoneseWenetSpeechYue
        assertEquals(AsrModelCatalog.CANTONESE_WENETSPEECH_YUE_ID, cantonese.id)
        assertEquals(117_203_117L, cantonese.sizeBytes)
        assertEquals(
            "8636295785a43538a1b4620f167bcb89c10ce5ebdcee61c72a388738b783f992",
            cantonese.sha256,
        )
        assertEquals(
            "sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-2025-09-10.tar.bz2",
            cantonese.archiveName,
        )
        assertEquals(AsrModelFamily.OFFLINE_WENET_CTC, cantonese.family)
        assertTrue(cantonese.url.endsWith("/${cantonese.archiveName}"))

        val senseVoice = AsrModelCatalog.senseVoice
        assertEquals(AsrModelFamily.OFFLINE_SENSE_VOICE, senseVoice.family)
        assertEquals(239_549_735L, senseVoice.sizeBytes)
        assertEquals(2, senseVoice.files.size)

        val funAsrNano = AsrModelCatalog.funAsrNano
        assertEquals(AsrModelCatalog.FUNASR_NANO_ID, funAsrNano.id)
        assertEquals(AsrModelFamily.OFFLINE_FUNASR_NANO, funAsrNano.family)
        assertEquals(264_471_717L, funAsrNano.sizeBytes)
        assertEquals(2, funAsrNano.files.size)
        assertEquals(263_531_902L, funAsrNano.files[0].sizeBytes)
        assertEquals(939_815L, funAsrNano.files[1].sizeBytes)

        assertEquals(5, AsrModelCatalog.all.size)
        assertEquals(sichuan, AsrModelCatalog.byId(sichuan.id))
        assertEquals(cantonese, AsrModelCatalog.byId(cantonese.id))
        assertEquals(senseVoice, AsrModelCatalog.byId(senseVoice.id))
        assertEquals(funAsrNano, AsrModelCatalog.byId(funAsrNano.id))
    }

    @Test
    fun `offline dialect models require model int8 and tokens`() {
        val folder = TemporaryFolder()
        folder.create()
        try {
            listOf(
                AsrModelCatalog.sichuanParaformer,
                AsrModelCatalog.cantoneseWenetSpeechYue,
                AsrModelCatalog.senseVoice,
                AsrModelCatalog.funAsrNano,
            ).forEach { model ->
                val dir = folder.newFolder(model.id)
                write(dir, "tokens.txt")
                write(dir, "model.int8.onnx")

                assertTrue(model.hasRequiredFiles(dir))

                assertTrue(java.io.File(dir, "model.int8.onnx").delete())
                assertFalse(model.hasRequiredFiles(dir))
            }
        } finally {
            folder.delete()
        }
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
