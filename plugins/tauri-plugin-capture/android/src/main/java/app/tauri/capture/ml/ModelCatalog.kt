package app.tauri.capture.ml

/**
 * T4 S4 download tier: which capture mode may pull the model
 * (D4: models are downloaded on demand, never bundled in the APK).
 */
enum class ModelTier {
  INTELLIGENT,
  ADVANCED
}

/** T18 R1 one dummy input for the install-time load check (zeros). */
data class SmokeInput(val name: String, val shape: LongArray)

/**
 * R1 T18 install-time load check: zero input(s) plus expected outputs
 * for one dummy inference on the new weights before the superseded
 * revision is dropped. Null (fixtures, specs without a contract)
 * skips the check: size AND sha256 still gate every install.
 */
data class SmokeCheck(val inputs: List<SmokeInput>, val outputNames: List<String>)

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
  val files: List<ModelFile>,
  /**
   * R1 T18 install-time load check contract (null skips the check).
   * Mirrors the detector I/O: DocQuad `input` [1,3,256,256] ->
   * `corner_heatmaps` + `mask_logits`; orientation `x` [1,3,224,224]
   * -> `fetch_name_0`; UVDoc `image` [1,3,256,256] -> `fetch_name_0`.
   */
  val smoke: SmokeCheck? = null
) {
  val totalBytes: Long get() = files.sumOf { it.bytes }
}

/**
 * T4 S4 phase-1 model catalog. Sizes and sha256 values are measured over
 * the downloaded files (see `/tmp/entropia-ml/models/manifest.json`,
 * produced by `scripts/ml-bench/fetch_models.py`), never copied from
 * model cards. Without a downloaded model the app behaves as before.
 *
 * T25 S4/S6: the page-corner entry is the retrained DocQuadNet v4
 * (HF `agusnieto77/docquadnet-256-entropia`, same MobileNetV3+FPN I/O
 * contract as v3 and the previous `.ort` weights but ONNX). Both
 * previous revisions stay available as superseded specs (v3 `3af429a`,
 * legacy `a72a7cf`) so users who installed them keep working until
 * they explicitly update (see `ModelStore`).
 */
object ModelCatalog {
  /** T18 S4/S6 previous corner weights (a72a7cf `.ort`, 13 404 960 B). */
  val legacyCorner: ModelSpec = ModelSpec(
    id = "docquadnet-256",
    version = "a72a7cf",
    task = "page-corners",
    displayName = "Bordes de la página",
    tier = ModelTier.INTELLIGENT,
    format = "ort",
    license = "Apache-2.0",
    licenseUrl = "https://github.com/egdels/makeacopy/blob/main/LICENSE",
    sourceUrl = "https://github.com/egdels/makeacopy",
    files = listOf(
      ModelFile(
        name = "docquadnet256_trained_opset17.ort",
        url = "https://github.com/egdels/makeacopy/raw/" +
          "a72a7cfd9edeec888f6d02efad4f74790fc80777" +
          "/app/src/main/assets/docquad/docquadnet256_trained_opset17.ort",
        bytes = 13404960L,
        sha256 = "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a"
      )
    )
  )

  /**
   * T30-B S4/S6/S8 superseded page-dewarp weights (3bcf535
   * `inference.onnx`, 31 684 150 B). Kept for the manual «Aplanar
   * página» path: a user with only these weights installed flattens
   * by hand exactly like before, while the automatic flatten
   * requires the grid model and is skipped without it.
   */
  val legacyDewarp: ModelSpec = ModelSpec(
    id = "uvdoc",
    version = "3bcf535",
    task = "page-dewarp",
    displayName = "Aplanar páginas curvas",
    tier = ModelTier.ADVANCED,
    format = "onnx",
    license = "Apache-2.0",
    licenseUrl = "https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE",
    sourceUrl = "https://huggingface.co/PaddlePaddle/UVDoc_onnx",
    files = listOf(
      ModelFile(
        name = "inference.onnx",
        url = "https://huggingface.co/PaddlePaddle/UVDoc_onnx" +
          "/resolve/3bcf535371727d11e783101f79a504c68848aae3/inference.onnx",
        bytes = 31684150L,
        sha256 = "54cab30dc2cf347b4f3d6971c833b1c3d84f5ef17280f1f6d15796bff20e63d6"
      )
    ),
    smoke = SmokeCheck(
      inputs = listOf(SmokeInput("image", longArrayOf(1L, 3L, 256L, 256L))),
      outputNames = listOf("fetch_name_0")
    )
  )

  /** T25 S4/S6 superseded v3 corner weights (3af429a `.onnx`, 13 317 188 B). */
  val v3Corner: ModelSpec = ModelSpec(
    id = "docquadnet-256",
    version = "3af429a",
    task = "page-corners",
    displayName = "Bordes de la página",
    tier = ModelTier.INTELLIGENT,
    format = "onnx",
    license = "Apache-2.0",
    licenseUrl = "https://github.com/egdels/makeacopy/blob/main/LICENSE",
    sourceUrl = "https://huggingface.co/agusnieto77/docquadnet-256-entropia",
    files = listOf(
      ModelFile(
        name = "docquadnet256-entropia-v3.onnx",
        url = "https://huggingface.co/agusnieto77/docquadnet-256-entropia" +
          "/resolve/3af429a69cccc68a999f736ce73b38de7f425eaa" +
          "/docquadnet256-entropia-v3.onnx",
        bytes = 13317188L,
        sha256 = "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7"
      )
    ),
    smoke = SmokeCheck(
      inputs = listOf(SmokeInput("input", longArrayOf(1L, 3L, 256L, 256L))),
      outputNames = listOf("corner_heatmaps", "mask_logits")
    )
  )

  /** T25 S4/S6 superseded specs by id, newest first (corner v3, corner legacy, dewarp legacy). */
  val legacy: List<ModelSpec> = listOf(v3Corner, legacyCorner, legacyDewarp)

  /** T25 S4/S6 superseded specs for [id], newest first (empty when it never rotated). */
  fun legacySpecsFor(id: String): List<ModelSpec> = legacy.filter { it.id == id }

  /** T25 S4/S6 newest superseded spec for [id], or null when it never rotated. */
  fun legacyFor(id: String): ModelSpec? = legacy.find { it.id == id }

  val all: List<ModelSpec> = listOf(
    ModelSpec(
      id = "docquadnet-256",
      version = "cb76c2f",
      task = "page-corners",
      displayName = "Bordes de la página",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://github.com/egdels/makeacopy/blob/main/LICENSE",
      sourceUrl = "https://huggingface.co/agusnieto77/docquadnet-256-entropia",
      files = listOf(
        ModelFile(
          name = "docquadnet256-entropia-v4.onnx",
          url = "https://huggingface.co/agusnieto77/docquadnet-256-entropia" +
            "/resolve/cb76c2faba994e330e6f272ea5f1af24d388c926" +
            "/docquadnet256-entropia-v4.onnx",
          bytes = 13317188L,
          sha256 = "700b533eb6069342c4ab661ac308c5cd38fefcf483443883d8375d3905ef9021"
        )
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("input", longArrayOf(1L, 3L, 256L, 256L))),
        outputNames = listOf("corner_heatmaps", "mask_logits")
      )
    ),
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
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("x", longArrayOf(1L, 3L, 224L, 224L))),
        outputNames = listOf("fetch_name_0")
      )
    ),
    ModelSpec(
      id = "uvdoc",
      version = "8d5f0e6",
      task = "page-dewarp",
      displayName = "Aplanar páginas curvas",
      tier = ModelTier.ADVANCED,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE",
      sourceUrl = "https://huggingface.co/agusnieto77/uvdoc-grid-entropia",
      files = listOf(
        ModelFile(
          name = "uvdoc-grid-entropia.onnx",
          url = "https://huggingface.co/agusnieto77/uvdoc-grid-entropia" +
            "/resolve/8d5f0e68db86a2acbb825260f0637a05d2cf0226" +
            "/uvdoc-grid-entropia.onnx",
          bytes = 31684290L,
          sha256 = "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872"
        )
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("image", longArrayOf(1L, 3L, 256L, 256L))),
        outputNames = listOf("fetch_name_0", "p2o.pd_op.add.41.0")
      )
    )
  )

  fun byId(id: String): ModelSpec? = all.find { it.id == id }
}
