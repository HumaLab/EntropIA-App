package app.tauri.capture.ml

import app.tauri.capture.AutoCorrect
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * T25 S4/S5/S6/S8: DocQuadNet v4 rotation (user accepted the 1.3-1.9%
 * margin cost, L44). The corner entry moves to v4 (`cb76c2f`,
 * `docquadnet256-entropia-v4.onnx`, 13 317 188 B, sha256 `700b533e…9021`)
 * while BOTH previous revisions stay recognized (v3 `3af429a`, legacy
 * `a72a7cf`) so existing installs keep working and offer the update.
 * Presets are keyed by the active model version (new `PRESETS_V4` with
 * the exact T24 evaluated gates); legacy and v3 tables stay
 * byte-identical; unknown versions fall back to the legacy table.
 */
class DocQuadV4Test {

  private lateinit var root: File

  @Before
  fun setUp() {
    root = Files.createTempDirectory("docquad-v4-test").toFile()
  }

  @After
  fun tearDown() {
    root.deleteRecursively()
  }

  private fun installSpec(spec: ModelSpec, bytes: ByteArray) {
    val dir = File(File(root, spec.id), spec.version)
    dir.mkdirs()
    val target = File(dir, spec.files.single().name)
    target.writeBytes(bytes)
    File(dir, spec.files.single().name + ".verified").writeText(
      "sha256=${spec.files.single().sha256}\nsize=${target.length()}\nmtime=${target.lastModified()}\n"
    )
  }

  @Test
  fun `catalog ships the v4 corner weights with measured values`() {
    val spec = ModelCatalog.byId("docquadnet-256")
    assertNotNull(spec)
    spec!!
    assertEquals("cb76c2f", spec.version)
    assertEquals("page-corners", spec.task)
    assertEquals("Bordes de la página", spec.displayName)
    assertEquals(ModelTier.INTELLIGENT, spec.tier)
    assertEquals("onnx", spec.format)
    assertEquals("Apache-2.0", spec.license)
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
  }

  @Test
  fun `catalog keeps both previous corner revisions recognized`() {
    val specs = ModelCatalog.legacySpecsFor("docquadnet-256")
    assertEquals(listOf("3af429a", "a72a7cf"), specs.map { it.version })
    val v3 = specs[0]
    assertEquals("docquadnet256-entropia-v3.onnx", v3.files.single().name)
    assertEquals(13317188L, v3.files.single().bytes)
    assertEquals(
      "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7",
      v3.files.single().sha256
    )
    val old = specs[1]
    assertEquals("a72a7cf", old.version)
    assertEquals("docquadnet256_trained_opset17.ort", old.files.single().name)
    assertEquals(13404960L, old.files.single().bytes)
    assertEquals(
      "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a",
      old.files.single().sha256
    )
  }

  @Test
  fun `table selection follows the active corner version`() {
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("cb76c2f") === AutoCorrect.CropPolicy.PRESETS_V4_USER
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("3af429a") === AutoCorrect.CropPolicy.PRESETS_V3
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("a72a7cf") === AutoCorrect.CropPolicy.PRESETS
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor(null) === AutoCorrect.CropPolicy.PRESETS
    )
    assertTrue(
      AutoCorrect.CropPolicy.presetsFor("unknown") === AutoCorrect.CropPolicy.PRESETS
    )
    assertEquals("v4-user-v1", AutoCorrect.tableIdFor("cb76c2f"))
    assertEquals("v3-v1", AutoCorrect.tableIdFor("3af429a"))
    assertEquals("legacy-v1", AutoCorrect.tableIdFor("a72a7cf"))
    assertEquals("legacy-v1", AutoCorrect.tableIdFor(null))
    assertEquals("legacy-v1", AutoCorrect.tableIdFor("unknown"))
  }

  @Test
  fun `v4 table carries the exact T24 evaluated gates`() {
    val presets = AutoCorrect.CropPolicy.PRESETS_V4
    assertEquals(5, presets.size)
    // L1 identical to the v3 L1 (rescue off, 1.25 % outset).
    val l1 = presets[0]
    assertEquals(0.80, l1.agreementIou, 1e-9)
    assertEquals(0.40, l1.modelMinConf, 1e-9)
    assertNull(l1.highAgreementIou)
    assertNull(l1.rescueThreshold)
    assertEquals(1.25, l1.rescueOutsetPct, 1e-9)
    assertEquals(2.4, l1.hullOutsetPct, 1e-9)
    assertNull(l1.containmentThreshold)
    // L2-L5: rescue 0.45 -> 0.62, rescue outset 1.25 -> 2.0.
    val hi = listOf(0.93, 0.90, 0.88, 0.88)
    val hull = listOf(2.4, 2.4, 1.5, 0.5)
    for (i in 1..4) {
      val p = presets[i]
      assertEquals("L${i + 1} agreement", 0.80, p.agreementIou, 1e-9)
      assertEquals("L${i + 1} model floor", 0.40, p.modelMinConf, 1e-9)
      assertEquals("L${i + 1} HI", hi[i - 1], p.highAgreementIou!!, 1e-9)
      assertEquals("L${i + 1} rescue", 0.62, p.rescueThreshold!!, 1e-9)
      assertEquals("L${i + 1} rescue outset", 2.0, p.rescueOutsetPct, 1e-9)
      assertEquals("L${i + 1} hull", hull[i - 1], p.hullOutsetPct, 1e-9)
      assertEquals("L${i + 1} containment", 0.45, p.containmentThreshold!!, 1e-9)
    }
  }

  @Test
  fun `v3 install reports updateAvailable until v4 lands`() {
    val current = ModelCatalog.byId("docquadnet-256")!!
    val legacies = ModelCatalog.legacySpecsFor("docquadnet-256")
    assumeTrue("v3 legacy missing", legacies.any { it.version == "3af429a" })
    val v3 = legacies.first { it.version == "3af429a" }
    val v3bytes = ByteArray(v3.files.single().bytes.toInt())
    java.util.Random(0x5EEDL).nextBytes(v3bytes)
    installSpec(v3, v3bytes)
    val store = ModelStore(root, catalog = listOf(current), legacy = legacies)
    assertTrue(store.updateAvailable(current.id))
    assertEquals("3af429a", store.installedVersion(current.id))
    assertEquals(v3, store.activeSpec(current.id))
    assertEquals(v3.files.single().name, store.activeFile(current.id)!!.name)
  }

  @Test
  fun `legacy ort install keeps working and reports updateAvailable`() {
    val current = ModelCatalog.byId("docquadnet-256")!!
    val legacies = ModelCatalog.legacySpecsFor("docquadnet-256")
    assumeTrue("legacy ort missing", legacies.any { it.version == "a72a7cf" })
    val old = legacies.first { it.version == "a72a7cf" }
    val oldBytes = ByteArray(old.files.single().bytes.toInt())
    java.util.Random(0x5EEDL).nextBytes(oldBytes)
    installSpec(old, oldBytes)
    val store = ModelStore(root, catalog = listOf(current), legacy = legacies)
    assertTrue(store.updateAvailable(current.id))
    assertEquals("a72a7cf", store.installedVersion(current.id))
    assertEquals(old, store.activeSpec(current.id))
  }

  @Test
  fun `real v4 corner weights verify against the catalog when ENTROPIA_ML_MODELS is set`() {
    val base = System.getenv("ENTROPIA_ML_MODELS")
    assumeTrue("ENTROPIA_ML_MODELS not set", base != null && base.isNotEmpty())
    val spec = ModelCatalog.byId("docquadnet-256")
    assumeTrue("docquadnet-256 missing from the catalog", spec != null)
    spec!!
    assumeTrue("catalog corner file must be .onnx", spec.files.single().name.endsWith(".onnx"))
    val src = File(File(base!!, "docquadnet-256"), spec.files.single().name)
    assumeTrue("real v4 weights missing at $src", src.isFile)
    assertEquals(13317188L, src.length())
    val sha = MessageDigest.getInstance("SHA-256").digest(src.readBytes())
      .joinToString("") { "%02x".format(it) }
    assertEquals(spec.files.single().sha256, sha)
    val store = ModelStore(root)
    val result = src.inputStream().use { store.installFromStream(spec.id, spec.files.single().name, it) }
    assertEquals(DownloadResult.Installed, result)
    assertEquals(ModelStatus.Installed, store.status(spec.id))
    assertEquals(spec.version, store.installedVersion(spec.id))
    assertFalse(store.updateAvailable(spec.id))
    assertNotNull(store.activeFile(spec.id))
  }
}
