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
  private val pinnedRevision = Regex("/resolve/[0-9a-f]{7,40}/")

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
  fun `byId finds entries and returns null otherwise`() {
    assertNotNull(ModelCatalog.byId("pp-lcnet-doc-ori"))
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
        assertTrue(
          "${spec.id}/${file.name} must not track a branch, got ${file.url}",
          !file.url.contains("/main/") && !file.url.contains("/master/")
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
}
