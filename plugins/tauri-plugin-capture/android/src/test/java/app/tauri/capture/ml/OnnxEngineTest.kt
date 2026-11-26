package app.tauri.capture.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * T5 S4: [OnnxEngine] tests.
 *
 * - The desktop ORT jar must be on the unit-test runtime classpath
 *   (same `ai.onnxruntime` API, Linux natives), while the Android AAR
 *   classes must NOT load there (they would pull the Android native
 *   library). `isRuntimeAvailable` proves the split.
 * - Missing files, sha256 mismatches and absent runtimes surface as a
 *   typed [OnnxEngine.Failure], never as a throw.
 * - `release`/`releaseAll` drop cached sessions (visible via
 *   [OnnxEngine.cachedCount]).
 * - Real inference is gated by `ENTROPIA_ML_MODELS` (phase-0 weights at
 *   `/tmp/entropia-ml/models`): zeros through PP-LCNet doc_ori must
 *   return one `[1,4]` float output.
 */
class OnnxEngineTest {

  @Test
  fun `runtime is available on the unit-test classpath`() {
    assertTrue(
      "desktop ORT jar must be on test runtime classpath",
      OnnxEngine.isRuntimeAvailable()
    )
  }

  @Test
  fun `missing model file is a typed failure, not a throw`() {
    val missing = File.createTempFile("missing-model", ".onnx").also { it.delete() }
    val out = OnnxEngine.infer(
      modelId = "nope",
      modelFile = missing,
      expectedSha256 = "00".repeat(32),
      inputs = listOf(OnnxEngine.TensorInput("x", FloatArray(3 * 224 * 224), longArrayOf(1, 3, 224, 224))),
      outputNames = listOf("fetch_name_0")
    )
    assertTrue(out is OnnxEngine.Outcome.Err)
    val failure = (out as OnnxEngine.Outcome.Err).failure
    assertTrue("expected InvalidInput, got $failure", failure is OnnxEngine.Failure.InvalidInput)
  }

  @Test
  fun `sha256 mismatch never loads the session`() {
    OnnxEngine.releaseAll()
    val tmp = File.createTempFile("fake-model", ".onnx")
    try {
      tmp.writeBytes(ByteArray(1024) { it.toByte() })
      val out = OnnxEngine.infer(
        modelId = "fake",
        modelFile = tmp,
        expectedSha256 = "ff".repeat(32),
        inputs = listOf(OnnxEngine.TensorInput("x", FloatArray(3 * 224 * 224), longArrayOf(1, 3, 224, 224))),
        outputNames = listOf("fetch_name_0")
      )
      assertTrue(out is OnnxEngine.Outcome.Err)
      val failure = (out as OnnxEngine.Outcome.Err).failure
      assertTrue("expected Integrity, got $failure", failure is OnnxEngine.Failure.Integrity)
      assertEquals(0, OnnxEngine.cachedCount())
    } finally {
      OnnxEngine.releaseAll()
      tmp.delete()
    }
  }

  @Test
  fun `real inference returns one 1x4 float output and release drops it`() {
    val modelsDir = (System.getenv("ENTROPIA_ML_MODELS") ?: "").trim()
    Assume.assumeTrue("needs ENTROPIA_ML_MODELS", modelsDir.isNotBlank())
    val model = File(modelsDir, "pp-lcnet-doc-ori/inference.onnx")
    Assume.assumeTrue("missing $model", model.isFile)
    val sha = sha256Hex(model)
    OnnxEngine.releaseAll()
    try {
      val out = OnnxEngine.infer(
        modelId = "pp-lcnet-doc-ori-test",
        modelFile = model,
        expectedSha256 = sha,
        inputs = listOf(OnnxEngine.TensorInput("x", FloatArray(3 * 224 * 224), longArrayOf(1, 3, 224, 224))),
        outputNames = listOf("fetch_name_0")
      )
      assertTrue("expected Ok, got $out", out is OnnxEngine.Outcome.Ok)
      val outputs = (out as OnnxEngine.Outcome.Ok).value
      assertEquals(1, outputs.size)
      assertEquals(4, outputs[0].data.size)
      assertEquals(listOf(1L, 4L), outputs[0].shape.toList())
      assertEquals(1, OnnxEngine.cachedCount())
      // A second call reuses the cached session.
      val again = OnnxEngine.infer(
        modelId = "pp-lcnet-doc-ori-test",
        modelFile = model,
        expectedSha256 = sha,
        inputs = listOf(OnnxEngine.TensorInput("x", FloatArray(3 * 224 * 224), longArrayOf(1, 3, 224, 224))),
        outputNames = listOf("fetch_name_0")
      )
      assertTrue(again is OnnxEngine.Outcome.Ok)
      assertEquals(1, OnnxEngine.cachedCount())
    } finally {
      OnnxEngine.release("pp-lcnet-doc-ori-test")
      OnnxEngine.releaseAll()
    }
    assertEquals(0, OnnxEngine.cachedCount())
    OnnxEngine.releaseAll()
  }

  private fun sha256Hex(file: File): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
      val buf = ByteArray(1 shl 16)
      while (true) {
        val n = stream.read(buf)
        if (n <= 0) break
        digest.update(buf, 0, n)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }
}
