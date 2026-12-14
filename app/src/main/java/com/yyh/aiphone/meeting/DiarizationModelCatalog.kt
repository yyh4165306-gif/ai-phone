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
 * Both files are plain ONNX downloads from the HuggingFace mirror (the mirror is used because
 * GitHub release downloads are extremely slow on some mobile networks). The SHA-256 values are
 * pinned to the byte-identical files inside the upstream sherpa-onnx releases. The segmentation
 * model is installed under the stable name `segmentation.onnx`, and the embedding model as
 * `embedding.onnx`.
 */
object DiarizationModelCatalog {

    const val SEGMENTATION_FILE = "segmentation.onnx"
    const val EMBEDDING_FILE = "embedding.onnx"
    const val SEGMENTATION_ARCHIVE_ENTRY = "model.int8.onnx"

    val segmentation: DiarizationModelSpec = DiarizationModelSpec(
        id = "sherpa-onnx-pyannote-segmentation-3-0",
        displayName = "说话人分割模型（pyannote 3.0）",
        url = "https://hf-mirror.com/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0/" +
            "resolve/main/model.int8.onnx",
        sizeBytes = 1_540_506L,
        sha256 = "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d",
        downloadFileName = "sherpa-onnx-pyannote-segmentation-3-0-int8.onnx",
        installedFileName = SEGMENTATION_FILE,
        archive = false,
    )

    val embedding: DiarizationModelSpec = DiarizationModelSpec(
        id = "3dspeaker-campplus-zh-cn-16k-common",
        displayName = "说话人声纹模型（3D-Speaker CAM++）",
        url = "https://hf-mirror.com/csukuangfj/speaker-embedding-models/resolve/main/" +
            "3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
        sizeBytes = 28_281_139L,
        sha256 = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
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
