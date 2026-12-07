package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T4 S4 catalog integrity (JVM, no Android imports): every entry pins
 * https URLs to a fixed revision, records a full sha256 and a positive
 * size, and carries a permissive license. Phase 1 ships a single entry
 * (PP-LCNet_x1_0_doc_ori); the checks hold for every future entry.
 */
class ModelCatalogTest {

  private val allowedLicenses = setOf("Apache-2.0", "MIT", "BSD-2-Clause", "BSD-3-Clause")
  private val shaPattern = Regex("[0-9a-f]{64}")
  // Fixed-revision pins: Hugging Face `/resolve/<sha>/` or GitHub
  // `/raw/<sha>/` (the DocQuad weights live in a git repo, whose raw
  // route pins the blob to the commit). Both keep the no-branch rule.
  private val pinnedRevision = Regex("/(?:resolve|raw)/[0-9a-f]{7,40}/")

  @Test
  fun `phase 1 ships the doc orientation model with measured values`() {
    val spec = ModelCatalog.byId("pp-lcnet-doc-ori")
    assertNotNull(spec)
    spec!!
    assertEquals("7330ab7", spec.version)
    assertEquals("doc-orientation", spec.task)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
    assertEquals("onnx", spec.format)
    assertEquals("Apache-2.0", spec.license)
    assertEquals(1, spec.files.size)
    val file = spec.files.single()
    assertEquals("inference.onnx", file.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-LCNet_x1_0_doc_ori_onnx" +
        "/resolve/7330ab7039123e46af2dc03154b9969aa412c61d/inference.onnx",
      file.url
    )
    assertEquals(6788069L, file.bytes)
    assertEquals(
      "af9a0a4f317ff0709ce752067807f819cb15d883f8ecad89f28df1c6ee2d9c92",
      file.sha256
    )
    assertEquals(6788069L, spec.totalBytes)
  }

  @Test
  fun `phase 2 ships docquadnet-256 v4 with measured values`() {
    val spec = ModelCatalog.byId("docquadnet-256")
    assertNotNull(spec)
    spec!!
    assertEquals("cb76c2f", spec.version)
    assertEquals("page-corners", spec.task)
    assertEquals("Bordes de la página", spec.displayName)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
    assertEquals("onnx", spec.format)
    assertEquals("Apache-2.0", spec.license)
    assertEquals("https://github.com/egdels/makeacopy/blob/main/LICENSE", spec.licenseUrl)
    assertEquals("https://huggingface.co/agusnieto77/docquadnet-256-entropia", spec.sourceUrl)
    assertEquals(1, spec.files.size)
    val file = spec.files.single()
    assertEquals("docquadnet256-entropia-v4.onnx", file.name)
    assertEquals(
      "https://huggingface.co/agusnieto77/docquadnet-256-entropia" +
        "/resolve/cb76c2faba994e330e6f272ea5f1af24d388c926" +
        "/docquadnet256-entropia-v4.onnx",
      file.url
    )
    assertEquals(13317188L, file.bytes)
    assertEquals(
      "700b533eb6069342c4ab661ac308c5cd38fefcf483443883d8375d3905ef9021",
      file.sha256
    )
    assertEquals(13317188L, spec.totalBytes)
  }

  @Test
  fun `superseded v3 corner keeps its measured weights`() {
    val old = ModelCatalog.v3Corner
    assertEquals("docquadnet-256", old.id)
    assertEquals("3af429a", old.version)
    assertEquals("onnx", old.format)
    assertEquals("docquadnet256-entropia-v3.onnx", old.files.single().name)
    assertEquals(13317188L, old.files.single().bytes)
    assertEquals(
      "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7",
      old.files.single().sha256
    )
    assertEquals(old, ModelCatalog.legacyFor("docquadnet-256"))
    assertEquals(
      listOf("3af429a", "a72a7cf"),
      ModelCatalog.legacySpecsFor("docquadnet-256").map { it.version }
    )
    assertTrue(ModelCatalog.legacySpecsFor("pp-lcnet-doc-ori").isEmpty())
  }

  @Test
  fun `legacy corner keeps the superseded ort weights`() {
    val old = ModelCatalog.legacyCorner
    assertEquals("docquadnet-256", old.id)
    assertEquals("a72a7cf", old.version)
    assertEquals("ort", old.format)
    assertEquals("docquadnet256_trained_opset17.ort", old.files.single().name)
    assertEquals(13404960L, old.files.single().bytes)
    assertEquals(
      "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a",
      old.files.single().sha256
    )
    assertEquals(old, ModelCatalog.legacySpecsFor("docquadnet-256").last())
    assertNull(ModelCatalog.legacyFor("pp-lcnet-doc-ori"))
  }

  @Test
  fun `byId finds entries and returns null otherwise`() {
    assertNotNull(ModelCatalog.byId("pp-lcnet-doc-ori"))
    assertNotNull(ModelCatalog.byId("docquadnet-256"))
    assertNull(ModelCatalog.byId("no-such-model"))
    assertTrue(ModelCatalog.all.isNotEmpty())
  }

  @Test
  fun `ids are unique`() {
    val ids = ModelCatalog.all.map { it.id }
    assertEquals(ids.size, ids.toSet().size)
  }

  @Test
  fun `every file pins an https url to a fixed revision`() {
    for (spec in ModelCatalog.all) {
      for (file in spec.files) {
        assertTrue("${spec.id}/${file.name}: ${file.url}", file.url.startsWith("https://"))
        assertTrue(
          "${spec.id}/${file.name} must pin a revision, got ${file.url}",
          pinnedRevision.containsMatchIn(file.url)
        )
        // No branch-tracking: the revision slot after /raw/ or /resolve/
        // (or a /blob/ or /tree/ view) must never name a branch. A bare
        // "/main/" substring check would false-positive on real path
        // segments (docquad lives under app/src/main/assets).
        val branchRoutes = listOf(
          "/raw/main/", "/raw/master/", "/resolve/main/", "/resolve/master/",
          "/blob/main/", "/blob/master/", "/tree/main/", "/tree/master/"
        )
        assertTrue(
          "${spec.id}/${file.name} must not track a branch, got ${file.url}",
          branchRoutes.none { file.url.contains(it) }
        )
      }
    }
  }

  @Test
  fun `every file has a 64-hex sha256 and a positive size`() {
    for (spec in ModelCatalog.all) {
      assertTrue("${spec.id} has no files", spec.files.isNotEmpty())
      val names = spec.files.map { it.name }
      assertEquals(names.size, names.toSet().size)
      for (file in spec.files) {
        assertTrue(
          "${spec.id}/${file.name}: ${file.sha256}",
          shaPattern.matches(file.sha256)
        )
        assertTrue("${spec.id}/${file.name} must be positive", file.bytes > 0)
      }
      assertEquals(spec.files.sumOf { it.bytes }, spec.totalBytes)
    }
  }

  @Test
  fun `every entry has a permissive license and https references`() {
    for (spec in ModelCatalog.all) {
      assertTrue("${spec.id}: ${spec.license}", spec.license in allowedLicenses)
      assertTrue(spec.licenseUrl, spec.licenseUrl.startsWith("https://"))
      assertTrue(spec.sourceUrl, spec.sourceUrl.startsWith("https://"))
    }
  }

  @Test
  fun `t12 ships uvdoc with measured values`() {
    // T30-B S4/S6/S8: the current uvdoc revision is the grid-exposing
    // weights (uvdoc-grid-entropia@8d5f0e6, verified without token:
    // HTTP 200, 31 684 290 B, sha256 e09d22de...); the 3bcf535
    // weights stay as the newest superseded revision, so legacy
    // installs keep the manual flatten until they explicitly update.
    val spec = ModelCatalog.byId("uvdoc")
    assertNotNull(spec)
    spec!!
    assertEquals("8d5f0e6", spec.version)
    assertEquals("page-dewarp", spec.task)
    assertEquals("Aplanar p\u00e1ginas curvas", spec.displayName)
    assertEquals(ModelTier.ADVANCED, spec.tier)
    assertEquals("onnx", spec.format)
    assertEquals("Apache-2.0", spec.license)
    assertEquals(1, spec.files.size)
    val file = spec.files.single()
    assertEquals("uvdoc-grid-entropia.onnx", file.name)
    assertEquals(
      "https://huggingface.co/agusnieto77/uvdoc-grid-entropia" +
        "/resolve/8d5f0e68db86a2acbb825260f0637a05d2cf0226" +
        "/uvdoc-grid-entropia.onnx",
      file.url
    )
    assertEquals(31684290L, file.bytes)
    assertEquals(
      "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
      file.sha256
    )
    assertEquals(31684290L, spec.totalBytes)
    assertTrue(spec.smoke!!.outputNames.contains("p2o.pd_op.add.41.0"))
    val legacy = ModelCatalog.legacySpecsFor("uvdoc").single()
    assertEquals("3bcf535", legacy.version)
    assertEquals("inference.onnx", legacy.files.single().name)
    assertEquals(31684150L, legacy.files.single().bytes)
    assertEquals(
      "54cab30dc2cf347b4f3d6971c833b1c3d84f5ef17280f1f6d15796bff20e63d6",
      legacy.files.single().sha256
    )
  }

  @Test
  fun `t39 ships ocr with the bench-pinned weights and per-net smoke shapes`() {
    // T39 S4/S6/S8: PP-OCRv6 tiny det + small rec + the rec dict yml,
    // pinned to the T38 bench revisions (verified 2026-12-07 with
    // curl: sizes and sha256 byte-identical to models.json).
    val spec = ModelCatalog.byId("ocr")
    assertNotNull(spec)
    spec!!
    assertEquals("2ba1506+b8f84f0", spec.version)
    assertEquals("text-recognition", spec.task)
    assertEquals("Reconocimiento de texto", spec.displayName)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
    assertEquals("onnx", spec.format)
    assertEquals("Apache-2.0", spec.license)
    assertEquals(3, spec.files.size)
    val det = spec.files[0]
    assertEquals(OcrEngine.DET_FILE_NAME, det.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_det_onnx" +
        "/resolve/2ba1506c0380b8f0b03dd142459aac66d4421f6c/inference.onnx",
      det.url
    )
    assertEquals(1780590L, det.bytes)
    assertEquals(
      "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      det.sha256
    )
    val rec = spec.files[1]
    assertEquals(OcrEngine.REC_FILE_NAME, rec.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx" +
        "/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.onnx",
      rec.url
    )
    assertEquals(21159378L, rec.bytes)
    assertEquals(
      "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
      rec.sha256
    )
    val dict = spec.files[2]
    assertEquals(OcrEngine.DICT_FILE_NAME, dict.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx" +
        "/resolve/b8f84f0b80c529de40b4fbb3544b84fa7233a513/inference.yml",
      dict.url
    )
    assertEquals(150579L, dict.bytes)
    assertEquals(
      "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1",
      dict.sha256
    )
    assertEquals(1780590L + 21159378L + 150579L, spec.totalBytes)
    // The det net rejects tiny heights at the Resize node, so the rec
    // net smokes at its own 48x320 shape; the dict yml never runs.
    val smoke = spec.smoke!!
    assertEquals(listOf("fetch_name_0"), smoke.outputNames)
    // SmokeInput carries a LongArray (referential equals), so compare
    // shapes element-wise.
    assertEquals(1, smoke.inputs.size)
    assertEquals("x", smoke.inputs.single().name)
    assertEquals(listOf(1L, 3L, 256L, 256L), smoke.inputs.single().shape.toList())
    assertEquals(setOf(OcrEngine.REC_FILE_NAME), smoke.perFileInputs.keys)
    val recSmoke = smoke.perFileInputs[OcrEngine.REC_FILE_NAME]!!
    assertEquals(1, recSmoke.size)
    assertEquals("x", recSmoke.single().name)
    assertEquals(listOf(1L, 3L, 48L, 320L), recSmoke.single().shape.toList())
  }

  @Test
  fun `t50 ships ocr-fast with the tiny rec weights and its own dict`() {
    // T50 S4/S6/S8: PP-OCRv6 tiny det (same weights as `ocr`) + tiny
    // rec + the tiny rec dict yml, pinned to the T38 bench revisions
    // (verified 2026-12-07 by downloading into /tmp/ocr-fast-verify:
    // sizes and sha256 byte-identical to models.json). The tiny dict
    // holds 6904 entries vs 18708 for small (parsed, never assumed).
    val spec = ModelCatalog.byId("ocr-fast")
    assertNotNull(spec)
    spec!!
    assertEquals("2ba1506+2612ab3", spec.version)
    assertEquals("text-recognition-fast", spec.task)
    assertEquals("Reconocimiento r\u00e1pido de texto", spec.displayName)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
    assertEquals("onnx", spec.format)
    assertEquals("Apache-2.0", spec.license)
    assertEquals(3, spec.files.size)
    val det = spec.files[0]
    assertEquals(OcrEngine.DET_FILE_NAME, det.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_det_onnx" +
        "/resolve/2ba1506c0380b8f0b03dd142459aac66d4421f6c/inference.onnx",
      det.url
    )
    assertEquals(1780590L, det.bytes)
    assertEquals(
      "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
      det.sha256
    )
    val rec = spec.files[1]
    assertEquals(OcrEngine.FAST_REC_FILE_NAME, rec.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_rec_onnx" +
        "/resolve/2612ab37152ae0a677521bae4e1e3d4fb4cf7c30/inference.onnx",
      rec.url
    )
    assertEquals(4462639L, rec.bytes)
    assertEquals(
      "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6",
      rec.sha256
    )
    val dict = spec.files[2]
    assertEquals(OcrEngine.FAST_DICT_FILE_NAME, dict.name)
    assertEquals(
      "https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_rec_onnx" +
        "/resolve/2612ab37152ae0a677521bae4e1e3d4fb4cf7c30/inference.yml",
      dict.url
    )
    assertEquals(55571L, dict.bytes)
    assertEquals(
      "66170210bad538e83fff3c4a3867e547d6bf20b50d64b20347c4b913f3034ea1",
      dict.sha256
    )
    assertEquals(1780590L + 4462639L + 55571L, spec.totalBytes)
    val smoke = spec.smoke!!
    assertEquals(listOf("fetch_name_0"), smoke.outputNames)
    assertEquals(1, smoke.inputs.size)
    assertEquals("x", smoke.inputs.single().name)
    assertEquals(listOf(1L, 3L, 256L, 256L), smoke.inputs.single().shape.toList())
    assertEquals(setOf(OcrEngine.FAST_REC_FILE_NAME), smoke.perFileInputs.keys)
    val fastRecSmoke = smoke.perFileInputs[OcrEngine.FAST_REC_FILE_NAME]!!
    assertEquals(1, fastRecSmoke.size)
    assertEquals("x", fastRecSmoke.single().name)
    assertEquals(listOf(1L, 3L, 48L, 320L), fastRecSmoke.single().shape.toList())
  }

}
