package app.tauri.capture.ml

/**
 * T4 S4 download tier: which capture mode may pull the model
 * (D4: models are downloaded on demand, never bundled in the APK).
 */
enum class ModelTier {
  INTELLIGENT,
  ADVANCED
}

/** T4 S4 one downloadable weight file pinned to a fixed revision. */
data class ModelFile(
  val name: String,
  val url: String,
  val bytes: Long,
  val sha256: String
)

/** T4 S4 one model entry: identity, provenance and pinned files. */
data class ModelSpec(
  val id: String,
  val version: String,
  val task: String,
  val displayName: String,
  val tier: ModelTier,
  val format: String,
  val license: String,
  val licenseUrl: String,
  val sourceUrl: String,
  val files: List<ModelFile>
) {
  val totalBytes: Long get() = files.sumOf { it.bytes }
}

/**
 * T4 S4 phase-1 model catalog. Sizes and sha256 values are measured over
 * the downloaded files (see `/tmp/entropia-ml/models/manifest.json`,
 * produced by `scripts/ml-bench/fetch_models.py`), never copied from
 * model cards. Without a downloaded model the app behaves as before.
 */
object ModelCatalog {
  val all: List<ModelSpec> = listOf(
    ModelSpec(
      id = "pp-lcnet-doc-ori",
      version = "7330ab7",
      task = "doc-orientation",
      displayName = "Orientación de páginas",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE",
      sourceUrl = "https://huggingface.co/PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx",
      files = listOf(
        ModelFile(
          name = "inference.onnx",
          url = "https://huggingface.co/PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx" +
            "/resolve/7330ab7039123e46af2dc03154b9969aa412c61d/inference.onnx",
          bytes = 6788069L,
          sha256 = "af9a0a4f317ff0709ce752067807f819cb15d883f8ecad89f28df1c6ee2d9c92"
        )
      )
    )
  )

  fun byId(id: String): ModelSpec? = all.find { it.id == id }
}
