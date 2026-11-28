package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * T15 P2: deleting a model must first drop its loaded ORT session
 * ([OnnxEngine.release] under the engine lock, so an in-flight
 * inference finishes before the files go away) instead of only
 * refusing downloads in flight. The Models screen then reports the
 * real `{deleted}` outcome on files that are actually gone with no
 * session keeping them alive.
 */
class ModelDeleteSessionTest {

  private fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

  @Test
  fun `delete releases the loaded ORT session before removing files`() {
    Assume.assumeTrue(
      "desktop ORT jar must be on the test runtime classpath",
      OnnxEngine.isRuntimeAvailable()
    )
    val modelsDir = File(System.getenv("ENTROPIA_ML_MODELS") ?: "")
    val real = File(modelsDir, "pp-lcnet-doc-ori/inference.onnx")
    Assume.assumeTrue("missing phase-0 weights at $real", real.isFile)
    val bytes = real.readBytes()
    val sha = sha256Hex(bytes)
    val spec = ModelSpec(
      id = "test-delete-release",
      version = "t1",
      task = "doc-orientation",
      displayName = "Delete-release probe",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://example.invalid/LICENSE",
      sourceUrl = "https://example.invalid/model",
      files = listOf(
        ModelFile(
          name = "weights.onnx",
          url = "https://example.invalid/weights.onnx",
          bytes = bytes.size.toLong(),
          sha256 = sha
        )
      )
    )
    val root = Files.createTempDirectory("model-delete-session-test").toFile()
    try {
      val store = ModelStore(root, catalog = listOf(spec))
      assertEquals(
        DownloadResult.Installed,
        store.installFromStream(spec.id, "weights.onnx", ByteArrayInputStream(bytes))
      )
      val installed = store.installedFile(spec.id)
      Assume.assumeTrue("install did not land", installed != null && installed.isFile)
      OnnxEngine.releaseAll()
      val size = DocOrientationClassifier.INPUT_SIZE
      val out = OnnxEngine.infer(
        modelId = spec.id,
        modelFile = installed!!,
        expectedSha256 = sha,
        inputs = listOf(
          OnnxEngine.TensorInput(
            DocOrientationClassifier.INPUT_NAME,
            FloatArray(3 * size * size),
            longArrayOf(1L, 3L, size.toLong(), size.toLong())
          )
        ),
        outputNames = listOf(DocOrientationClassifier.OUTPUT_NAME)
      )
      assertTrue("zeros must infer, got $out", out is OnnxEngine.Outcome.Ok)
      assertEquals(1, OnnxEngine.cachedCount())
      assertTrue(store.delete(spec.id))
      assertEquals(
        "a deleted model keeps no loaded session",
        0,
        OnnxEngine.cachedCount()
      )
      assertTrue(store.status(spec.id) is ModelStatus.NotInstalled)
    } finally {
      OnnxEngine.releaseAll()
      root.deleteRecursively()
    }
  }
}
