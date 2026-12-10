package com.yyh.aiphone.meeting

import java.io.File

/**
 * One fixed diarization model download. [archiveEntryName] selects a file inside a tar.bz2
 * archive; plain ONNX downloads leave it null.
 */
data class DiarizationModelSpec(
    val id: String,
    val displayName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadFileName: String,
    val installedFileName: String,
    val archive: Boolean,
    val archiveEntryName: String? = null,
) {
    /** Alias for callers that treat the downloaded file as a generic file name. */
    val fileName: String get() = downloadFileName

    /** Non-null only for archive downloads. */
    val archiveName: String? get() = if (archive) downloadFileName else null
}

/**
 * Fixed, in-app diarization model metadata. Deliberately not fetched from a remote manifest so
 * the URL, size and SHA-256 cannot be swapped at runtime.
 *
 * The segmentation model is a tar.bz2 containing `model.int8.onnx`; it is installed under the
 * stable name `segmentation.onnx`. The embedding model is a plain ONNX file installed as
 * `embedding.onnx`.
 */
object DiarizationModelCatalog {

    const val SEGMENTATION_FILE = "segmentation.onnx"
    const val EMBEDDING_FILE = "embedding.onnx"
    const val SEGMENTATION_ARCHIVE_ENTRY = "model.int8.onnx"

    val segmentation: DiarizationModelSpec = DiarizationModelSpec(
        id = "sherpa-onnx-pyannote-segmentation-3-0",
        displayName = "说话人分割模型（pyannote 3.0）",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
            "speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
        sizeBytes = 6_958_444L,
        sha256 = "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488",
        downloadFileName = "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
        installedFileName = SEGMENTATION_FILE,
        archive = true,
        archiveEntryName = SEGMENTATION_ARCHIVE_ENTRY,
    )

    val embedding: DiarizationModelSpec = DiarizationModelSpec(
        id = "3dspeaker-campplus-zh-cn-16k-common",
        displayName = "说话人声纹模型（3D-Speaker CAM++）",
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
            "speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
        sizeBytes = 28_281_139L,
        sha256 = "e6af4d4c444f3dab01d991bb9d7d5af98eb979e329f6c8880a19d5553561ed25",
        downloadFileName = "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
        installedFileName = EMBEDDING_FILE,
        archive = false,
    )

    val all: List<DiarizationModelSpec> = listOf(segmentation, embedding)

    val segmentationModel: DiarizationModelSpec get() = segmentation
    val embeddingModel: DiarizationModelSpec get() = embedding

    val requiredFiles: List<String> = all.map { it.installedFileName }

    val totalBytes: Long = all.sumOf { it.sizeBytes }

    fun byId(id: String): DiarizationModelSpec? = all.firstOrNull { it.id == id }

    fun hasRequiredFiles(dir: File): Boolean {
        if (!dir.isDirectory) return false
        return requiredFiles.all { name -> File(dir, name).isFile }
    }
}
