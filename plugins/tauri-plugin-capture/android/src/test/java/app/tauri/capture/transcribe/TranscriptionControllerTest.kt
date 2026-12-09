package app.tauri.capture.transcribe

import app.tauri.capture.ml.ModelFile
import app.tauri.capture.ml.ModelSpec
import app.tauri.capture.ml.ModelStore
import app.tauri.capture.ml.ModelTier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * D2/D3: controller never strands RUNNING on an [Error], and concurrent
 * reservations admit exactly one winner.
 */
class TranscriptionControllerTest {

  private fun fakeInstalledStore(root: File): ModelStore {
    val ids = listOf("asr-moonshine-tiny-es", "vad-silero-v5")
    val specs = ids.map { id ->
      ModelSpec(
        id = id,
        version = "t",
        task = "test",
        displayName = id,
        tier = ModelTier.INTELLIGENT,
        format = "onnx",
        license = "MIT",
        licenseUrl = "https://example.invalid",
        sourceUrl = "https://example.invalid",
        files = listOf(ModelFile("m.onnx", "https://example.invalid/m.onnx", 1L, "aa"))
      )
    }
    val store = ModelStore(root, catalog = specs, legacy = emptyList())
    for (spec in specs) {
      val dir = File(File(root, spec.id), spec.version).apply { mkdirs() }
      val target = File(dir, "m.onnx")
      target.writeBytes(byteArrayOf(0x1))
      val marker = File(dir, "m.onnx.verified")
      marker.writeText("sha256=aa\nsize=${target.length()}\nmtime=${target.lastModified()}\n")
    }
    return store
  }

  @After
  fun teardown() {
    try {
      TranscriptionController.resetForTest()
    } catch (_: Throwable) {
    }
  }

  @Test
  fun `UnsatisfiedLinkError from load ends as error-internal and frees busy`() {
    TranscriptionController.resetForTest()
    val root = Files.createTempDirectory("tctrl").toFile()
    try {
      val store = fakeInstalledStore(root)
      TranscriptionController.enginesLoader = { _, _ ->
        throw UnsatisfiedLinkError("fake ort missing")
      }
      val cache = File(root, "cache").apply { mkdirs() }
      val audio = File(root, "in.aac").apply { writeText("fake") }
      val refused = TranscriptionController.start("item-1", audio, false, cache, store)
      assertEquals(null, refused)
      var snap = TranscriptionController.snapshot()
      val deadline = System.currentTimeMillis() + 10_000
      while (snap.state == TranscriptionController.STATE_RUNNING && System.currentTimeMillis() < deadline) {
        Thread.sleep(50)
        snap = TranscriptionController.snapshot()
      }
      assertEquals(TranscriptionController.STATE_ERROR, snap.state)
      assertEquals(TranscriptionErrors.INTERNAL, snap.errorCode)
      assertFalse(TranscriptionController.isBusy())
    } finally {
      root.deleteRecursively()
      TranscriptionController.resetForTest()
    }
  }

  @Test
  fun `concurrent reservations admit exactly one winner`() {
    TranscriptionController.resetForTest()
    val threads = 16
    val wins = AtomicInteger(0)
    val start = CountDownLatch(1)
    val done = CountDownLatch(threads)
    repeat(threads) {
      Thread {
        try {
          start.await()
          if (TranscriptionController.tryReserve()) wins.incrementAndGet()
        } catch (_: Throwable) {
        } finally {
          done.countDown()
        }
      }.apply { isDaemon = true; start() }
    }
    start.countDown()
    assertTrue(done.await(10, TimeUnit.SECONDS))
    assertEquals(1, wins.get())
    TranscriptionController.releaseReservation()
    assertFalse(TranscriptionController.isBusy())
    TranscriptionController.resetForTest()
  }
}
