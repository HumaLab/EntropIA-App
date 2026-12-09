package app.tauri.capture.ml

import app.tauri.capture.ml.asr.MoonshineAsr
import app.tauri.capture.ml.asr.SileroVad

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
 *
 * T39 S4: multi-file specs (the `ocr` entry ships two ONNX nets with
 * different input shapes) override the shared [inputs] per file name
 * via [perFileInputs]; files with no entry use [inputs]. Non-model
 * files (the `character_dict` yml) never run: [ModelStore] skips
 * anything that is not `.onnx`/`.ort`.
 */
data class SmokeCheck(
  val inputs: List<SmokeInput>,
  val outputNames: List<String>,
  val perFileInputs: Map<String, List<SmokeInput>> = emptyMap()
)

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
    ),
    ModelSpec(
      // T39 S4/S6/S8: candidate A of T38 (PP-OCRv6 tiny det + small
      // rec, pinned to the T38 bench revisions, verified 2026-12-07
      // with curl: HTTP 200, sizes and sha256 below byte-identical to
      // `scripts/ml-bench/ocr/fetch_ocr_models.py` + models.json).
      // The character dictionary the rec head needs to decode comes
      // from the rec repo itself (`inference.yml`, `character_dict`):
      // no invented dict. INTELLIGENT tier so the Models screen lists
      // it with the other on-demand models, but the recognize command
      // never gates on the mode (D1): installed + runtime is enough.
      id = "ocr",
      version = "2ba1506+b8f84f0",
      task = "text-recognition",
      displayName = "Reconocimiento de texto",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE",
      sourceUrl = "https://github.com/PaddlePaddle/PaddleOCR",
      files = listOf(
        ModelFile(
          name = OcrEngine.DET_FILE_NAME,
          url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_det_onnx" +
            "/resolve/2ba1506c0380b8f0b03dd142459aac66d4421f6c/inference.onnx",
          bytes = 1780590L,
          sha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8"
        ),
        ModelFile(
          name = OcrEngine.REC_FILE_NAME,
          url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx" +
            "/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.onnx",
          bytes = 21159378L,
          sha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634"
        ),
        ModelFile(
          name = OcrEngine.DICT_FILE_NAME,
          url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx" +
            "/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.yml",
          bytes = 150579L,
          sha256 = "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1"
        )
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("x", longArrayOf(1L, 3L, 256L, 256L))),
        outputNames = listOf("fetch_name_0"),
        // The det net rejects tiny heights at the Resize node (a
        // shared 48x320 probe fails), so each net smokes at its own
        // shape; the yml is not a net and never runs (see
        // `ModelStore.smokeInputsFor`).
        perFileInputs = mapOf(
          OcrEngine.REC_FILE_NAME to
            listOf(SmokeInput("x", longArrayOf(1L, 3L, 48L, 320L)))
        )
      )
    ),
    ModelSpec(
      // T1 S3/S4/S8: Moonshine streaming tiny-es int8 (the five benched
      // graphs: fp32 frontend + int8 encoder/adapter/cross_kv/decoder_kv
      // + tokenizer.json), pinned to the T1 bench revision
      // (Masterx/moonshine-streaming-tiny-es-ONNX@8779ea4, verified
      // 2026-12-09 with curl: every URL below served byte-identical
      // content to /tmp/entropia-ml/asr/models). Greedy int8 decode of
      // FLEURS es_419 is the phone path (see `MoonshineAsr`); the file
      // roles are shared with the engine via its FILE_* constants. No
      // smoke contract: frontend/adapter/decoder take int64 tensors
      // (`sample_len`, `pos_offset`, `token`) which the float32-only
      // `OnnxEngine` install check cannot feed — size AND sha256 still
      // gate every install, and `MoonshineAsr` drives the graphs via
      // `AsrOrt`.
      id = "asr-moonshine-tiny-es",
      version = "8779ea4",
      task = "speech-transcription",
      displayName = "Transcripci\u00f3n de voz",
      tier = ModelTier.ADVANCED,
      format = "onnx",
      license = "MIT",
      licenseUrl = "https://github.com/moonshine-ai/moonshine/blob/main/LICENSE",
      sourceUrl = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX",
      files = listOf(
        ModelFile(
          name = MoonshineAsr.FILE_FRONTEND,
          url = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX" +
            "/resolve/8779ea4b55053cb4ed0343399e2f30d02ba2f994/frontend.onnx",
          bytes = 8307058L,
          sha256 = "7c4841836f757f9fb599aa3883e280412b8da369ceb4f6eb8f339c438fdf4352"
        ),
        ModelFile(
          name = MoonshineAsr.FILE_ENCODER,
          url = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX" +
            "/resolve/8779ea4b55053cb4ed0343399e2f30d02ba2f994/encoder_int8.onnx",
          bytes = 7937712L,
          sha256 = "2704f7f16da468185770a3b597f4c1160e10b0ec99012aaae7efdb1798a7d22c"
        ),
        ModelFile(
          name = MoonshineAsr.FILE_ADAPTER,
          url = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX" +
            "/resolve/8779ea4b55053cb4ed0343399e2f30d02ba2f994/adapter_int8.onnx",
          bytes = 5249620L,
          sha256 = "4452db64e64a3f40fd57d82733a972b677dbeaccc20ca57a7df56957d1c6efbe"
        ),
        ModelFile(
          name = MoonshineAsr.FILE_CROSS_KV,
          url = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX" +
            "/resolve/8779ea4b55053cb4ed0343399e2f30d02ba2f994/cross_kv_int8.onnx",
          bytes = 1283179L,
          sha256 = "31d060c8959fce3d4c5f052ac3594e57c172869eb1175d6abeb93d5298f78ea2"
        ),
        ModelFile(
          name = MoonshineAsr.FILE_DECODER,
          url = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX" +
            "/resolve/8779ea4b55053cb4ed0343399e2f30d02ba2f994/decoder_kv_int8.onnx",
          bytes = 27416345L,
          sha256 = "1f29a09e63982fe3f730db0a29c24b18428e9b58efacb3df90c6bf061c85ece6"
        ),
        ModelFile(
          name = MoonshineAsr.FILE_TOKENIZER,
          url = "https://huggingface.co/Masterx/moonshine-streaming-tiny-es-ONNX" +
            "/resolve/8779ea4b55053cb4ed0343399e2f30d02ba2f994/tokenizer.json",
          bytes = 476245L,
          sha256 = "e8dae7af9c2b6e5a1f413819db1eb70837ff4cf53b5a482a37f2ffc608b8b977"
        )
      )
    ),
    ModelSpec(
      // T1 S3/S4/S8: Silero VAD v5 (the `silero_vad.onnx` the bench
      // feeds in `vad_segment.py`), pinned to the v5.0 tag commit
      // (snakers4/silero-vad@5cd2ba5, verified 2026-12-09 with curl:
      // the commit-sha raw URL below served byte-identical content
      // to /tmp/entropia-ml/models/silero-vad-v5). Driven by
      // `SileroVad` with the bench params (threshold/min-speech/
      // min-silence/max-speech). No smoke contract: the `sr` input is
      // int64, which the float32-only `OnnxEngine` install check
      // cannot feed — size AND sha256 still gate every install.
      id = "vad-silero-v5",
      version = "5cd2ba5",
      task = "voice-activity-detection",
      displayName = "Detecci\u00f3n de voz",
      tier = ModelTier.ADVANCED,
      format = "onnx",
      license = "MIT",
      licenseUrl = "https://github.com/snakers4/silero-vad/blob/master/LICENSE",
      sourceUrl = "https://github.com/snakers4/silero-vad",
      files = listOf(
        ModelFile(
          name = SileroVad.FILE_NAME,
          url = "https://github.com/snakers4/silero-vad" +
            "/raw/5cd2ba54db059f961e7545d4f211b44f005a6dfb/files/silero_vad.onnx",
          bytes = 2313101L,
          sha256 = "6b99cbfd39246b6706f98ec13c7c50c6b299181f2474fa05cbc8046acc274396"
        )
      )
    ),
    ModelSpec(
      // T1 S3/S4/S8: pyannote segmentation 3.0 (MIT upstream) as the
      // k2-fsa release tarball it ships in (no direct model.onnx URL
      // exists; see `scripts/ml-bench/diar/fetch_models.py`), pinned
      // to the fixed `speaker-segmentation-models` release asset
      // (verified 2026-12-09 with curl: byte-identical to
      // /tmp/entropia-ml/asr/models, 6 958 444 B, sha256 below).
      // The diarization engine (T3) extracts `model.onnx` from it at
      // runtime (5992913 B, sha256
      // 220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079).
      // No smoke contract: a tarball is not an ONNX net (`ModelStore`
      // skips non-onnx files the same way) — size AND sha256 gate it.
      id = "diar-pyannote-seg-3",
      version = "3.0",
      task = "speaker-segmentation",
      displayName = "Segmentaci\u00f3n de hablantes",
      tier = ModelTier.ADVANCED,
      format = "onnx",
      license = "MIT",
      licenseUrl = "https://github.com/pyannote/pyannote-audio/blob/develop/LICENSE",
      sourceUrl = "https://github.com/k2-fsa/sherpa-onnx",
      files = listOf(
        ModelFile(
          name = "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
          url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
            "speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
          bytes = 6958444L,
          sha256 = "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065862db5b02e76e4996488"
        )
      )
    ),
    ModelSpec(
      // T1 S3/S4/S8: WeSpeaker ResNet34 embeddings (voxceleb) from
      // the k2-fsa release both bench scripts pin (note the upstream
      // `speaker-recongition-models` tag typo), verified 2026-12-09
      // with curl: the release asset below is byte-identical to
      // /tmp/entropia-ml/asr/models/wespeaker_en_voxceleb_resnet34.onnx.
      // Float-only (`feats` [B,T,80] -> `embs` [B,256]), so the dummy
      // zeros smoke runs on the install path like every other net.
      id = "diar-wespeaker-resnet34",
      version = "resnet34",
      task = "speaker-embedding",
      displayName = "Huellas de voz",
      tier = ModelTier.ADVANCED,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://github.com/wenet-e2e/wespeaker/blob/master/LICENSE",
      sourceUrl = "https://github.com/wenet-e2e/wespeaker",
      files = listOf(
        ModelFile(
          name = "wespeaker_en_voxceleb_resnet34.onnx",
          url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
            "speaker-recongition-models/wespeaker_en_voxceleb_resnet34.onnx",
          bytes = 26534404L,
          sha256 = "6928c40c3b5c695352998c261cb6f2250c4e52a991e324c0f63c2e10fe7c31f8"
        )
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("feats", longArrayOf(1L, 10L, 80L))),
        outputNames = listOf("embs")
      )
    ),
    ModelSpec(
      // T50 S4/S6/S8: fast OCR (candidate B of T38: PP-OCRv6 tiny det +
      // tiny rec, pinned to the T38 bench revisions, verified 2026-12-07
      // by downloading into /tmp/ocr-fast-verify: sizes and sha256
      // byte-identical to `scripts/ml-bench/ocr/fetch_ocr_models.py` +
      // models.json). Same tiny det weights as `ocr` (same URL, revision
      // and sha, separate install dir); the rec head needs its own
      // dictionary: the tiny rec `inference.yml` holds 6904 entries vs
      // 18708 for the small rec (parsed from each yml, never assumed).
      // Task id `text-recognition-fast` so the Models screen lists it as
      // the fast OCR (the TS label lands with the parent).
      id = "ocr-fast",
      version = "2ba1506+2612ab3",
      task = "text-recognition-fast",
      displayName = "Reconocimiento r\u00e1pido de texto",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://github.com/PaddlePaddle/PaddleOCR/blob/main/LICENSE",
      sourceUrl = "https://github.com/PaddlePaddle/PaddleOCR",
      files = listOf(
        ModelFile(
          name = OcrEngine.DET_FILE_NAME,
          url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_det_onnx" +
            "/resolve/2ba1506c0380b8f0b03dd142459aac66d4421f6c/inference.onnx",
          bytes = 1780590L,
          sha256 = "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8"
        ),
        ModelFile(
          name = OcrEngine.FAST_REC_FILE_NAME,
          url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_rec_onnx" +
            "/resolve/2612ab37152ae0a677521bae4e1e3d4fb4cf7c30/inference.onnx",
          bytes = 4462639L,
          sha256 = "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6"
        ),
        ModelFile(
          name = OcrEngine.FAST_DICT_FILE_NAME,
          url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_rec_onnx" +
            "/resolve/2612ab37152ae0a677521bae4e1e3d4fb4cf7c30/inference.yml",
          bytes = 55571L,
          sha256 = "66170210bad538e83fff3c4a3867e547d6bf20b50d64b20347c4b913f3034ea1"
        )
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("x", longArrayOf(1L, 3L, 256L, 256L))),
        outputNames = listOf("fetch_name_0"),
        // Same split as `ocr`: the det net rejects tiny heights, so the
        // tiny rec net smokes at its own 48x320 shape; the yml never runs.
        perFileInputs = mapOf(
          OcrEngine.FAST_REC_FILE_NAME to
            listOf(SmokeInput("x", longArrayOf(1L, 3L, 48L, 320L)))
        )
      )
    )
  )

  fun byId(id: String): ModelSpec? = all.find { it.id == id }
}
