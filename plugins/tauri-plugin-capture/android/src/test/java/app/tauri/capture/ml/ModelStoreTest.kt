package app.tauri.capture.ml

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * T4 S4/S6 model store behavior (JVM, no Android imports, no network):
 * resumable downloads with sha256 verification, cancel keeping the
 * `.part` for resume, restart when the server ignores Range, offline
 * install from a user-picked file, integrity status plus a full recheck,
 * space accounting and deletion. A fake [HttpFetcher] stands in for HTTP.
 */
class ModelStoreTest {

  private lateinit var root: File

  @Before
  fun setUp() {
    root = Files.createTempDirectory("model-store-test").toFile()
  }

  @After
  fun tearDown() {
    root.deleteRecursively()
  }

  // ---- fixtures ----

  private fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

  private fun payload(size: Int = 256 * 1024): ByteArray {
    val rnd = Random(0x5EEDL)
    return ByteArray(size).also { rnd.nextBytes(it) }
  }

  private fun specFor(bytes: ByteArray, id: String = "test-doc-ori"): ModelSpec = ModelSpec(
    id = id,
    version = "abc1234",
    task = "doc-orientation",
    displayName = "Test orientation",
    tier = ModelTier.INTELLIGENT,
    format = "onnx",
    license = "Apache-2.0",
    licenseUrl = "https://example.com/LICENSE",
    sourceUrl = "https://example.com/model",
    files = listOf(
      ModelFile(
        name = "weights.bin",
        url = "https://example.com/weights.bin",
        bytes = bytes.size.toLong(),
        sha256 = sha256Hex(bytes)
      )
    )
  )

  private fun storeFor(
    bytes: ByteArray,
    fetcher: HttpFetcher,
    id: String = "test-doc-ori"
  ): Pair<ModelStore, ModelSpec> {
    val spec = specFor(bytes, id)
    return ModelStore(root, fetcher, listOf(spec)) to spec
  }

  private fun partFile(spec: ModelSpec): File =
    File(File(File(root, spec.id), spec.version), spec.files.single().name + ".part")

  private fun finalFile(spec: ModelSpec): File =
    File(File(File(root, spec.id), spec.version), spec.files.single().name)

  /** Fake HTTP transport: serves fixed bytes, optionally ignoring Range. */
  private class FakeFetcher(val content: Map<String, ByteArray>) : HttpFetcher {
    var honorRange: Boolean = true
    var failure: IOException? = null
    var totalOverride: Long? = null
    var enteredLatch: CountDownLatch? = null
    var gateLatch: CountDownLatch? = null
    val requestedFrom = mutableListOf<Long>()

    override fun open(url: String, fromByte: Long): HttpBody {
      enteredLatch?.countDown()
      gateLatch?.let { check(it.await(30, TimeUnit.SECONDS)) { "gate not released" } }
      failure?.let { throw it }
      val full = content[url] ?: throw IOException("unexpected url $url")
      synchronized(requestedFrom) { requestedFrom.add(fromByte) }
      if (fromByte > 0 && honorRange) {
        val rest = full.copyOfRange(fromByte.toInt(), full.size)
        return HttpBody(206, rest.size.toLong(), totalOverride ?: full.size.toLong(), ByteArrayInputStream(rest))
      }
      return HttpBody(200, full.size.toLong(), totalOverride ?: full.size.toLong(), ByteArrayInputStream(full))
    }
  }

  private fun noProgress(): (Long, Long) -> Unit = { _, _ -> }

  // ---- verifier findings (T4 S4) ----

  @Test
  fun `delete rejects ids outside the catalog and never leaves the root`() {
    val (store, _) = storeFor(payload(), FakeFetcher(emptyMap()))
    val victim = File(root.parentFile, "victim-${root.name}").apply { mkdirs() }
    val keep = File(victim, "keep.txt").apply { writeText("keep") }
    File(root, "stray").apply { mkdirs() }
    try {
      assertFalse(store.delete("../${victim.name}"))
      assertFalse(store.delete(""))
      assertFalse(store.delete("."))
      assertFalse(store.delete("stray"))
      assertTrue(keep.isFile)
      assertTrue(File(root, "stray").isDirectory)
    } finally {
      victim.deleteRecursively()
    }
  }

  @Test
  fun `a complete part file is promoted without another request`() {
    val bytes = payload()
    val fetcher = FakeFetcher(emptyMap()).apply { failure = IOException("http 416") }
    val (store, spec) = storeFor(bytes, fetcher)
    partFile(spec).apply { parentFile.mkdirs(); writeBytes(bytes) }
    assertEquals(
      DownloadResult.Installed,
      store.download(spec.id, noProgress(), AtomicBoolean(false))
    )
    assertEquals(ModelStatus.Installed, store.status(spec.id))
    assertArrayEquals(bytes, finalFile(spec).readBytes())
    assertFalse(partFile(spec).exists())
  }

  @Test
  fun `a complete but corrupt part file restarts from zero`() {
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    val (store, spec) = storeFor(bytes, fetcher)
    partFile(spec).apply { parentFile.mkdirs(); writeBytes(ByteArray(bytes.size)) }
    assertEquals(
      DownloadResult.Installed,
      store.download(spec.id, noProgress(), AtomicBoolean(false))
    )
    assertEquals(listOf(0L), fetcher.requestedFrom)
    assertArrayEquals(bytes, finalFile(spec).readBytes())
  }

  // ---- status ----

  @Test
  fun `fresh model reports NotInstalled`() {
    val (store, _) = storeFor(payload(), FakeFetcher(emptyMap()))
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
    assertTrue(store.installed().isEmpty())
  }

  @Test
  fun `fresh download installs and verifies`() {
    val bytes = payload()
    val (store, spec) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to bytes)))
    var calls = 0
    val result = store.download("test-doc-ori", { _, _ -> calls++ }, AtomicBoolean(false))
    assertEquals(DownloadResult.Installed, result)
    assertTrue("expected progress callbacks", calls > 0)
    assertEquals(ModelStatus.Installed, store.status("test-doc-ori"))
    val file = store.installedFile("test-doc-ori")
    assertNotNull(file)
    assertArrayEquals(bytes, file!!.readBytes())
    assertEquals(listOf(spec), store.installed())
    assertTrue(store.usageBytes() >= spec.totalBytes)
  }

  @Test
  fun `cancel keeps the part and resume finishes`() {
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    val (store, spec) = storeFor(bytes, fetcher)
    val cancel = AtomicBoolean(false)
    val result = store.download(
      "test-doc-ori",
      { done, _ -> if (done >= 64 * 1024) cancel.set(true) },
      cancel
    )
    assertTrue(result is DownloadResult.Cancelled)
    val part = partFile(spec)
    assertTrue(part.isFile)
    assertTrue(part.length() > 0)
    val partial = store.status("test-doc-ori")
    assertTrue(partial is ModelStatus.Partial)
    partial as ModelStatus.Partial
    assertEquals(part.length(), partial.bytesDone)
    assertEquals(spec.totalBytes, partial.total)

    val resumed = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertEquals(DownloadResult.Installed, resumed)
    assertTrue(fetcher.requestedFrom.any { it > 0 })
    assertArrayEquals(bytes, finalFile(spec).readBytes())
    assertEquals(ModelStatus.Installed, store.status("test-doc-ori"))
  }

  @Test
  fun `server ignoring Range restarts from scratch`() {
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    fetcher.honorRange = false
    val (store, spec) = storeFor(bytes, fetcher)
    // Stale prefix that must be discarded when the server answers 200.
    partFile(spec).parentFile?.mkdirs()
    partFile(spec).writeBytes(ByteArray(1024) { 0x41 })
    val result = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertEquals(DownloadResult.Installed, result)
    assertTrue(fetcher.requestedFrom.first() > 0)
    assertArrayEquals(bytes, finalFile(spec).readBytes())
  }

  @Test
  fun `checksum mismatch deletes the part`() {
    val bytes = payload()
    val tampered = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
    val (store, spec) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to tampered)))
    val result = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertEquals(DownloadResult.ChecksumMismatch, result)
    assertFalse(partFile(spec).exists())
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `size mismatch deletes the part`() {
    val bytes = payload()
    val short = bytes.copyOf(bytes.size / 2)
    val (store, spec) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to short)))
    val result = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertEquals(DownloadResult.ChecksumMismatch, result)
    assertFalse(partFile(spec).exists())
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `oversize total is rejected`() {
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    fetcher.totalOverride = bytes.size.toLong() * 3
    val (store, spec) = storeFor(bytes, fetcher)
    val result = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertTrue(result is DownloadResult.Failed)
    assertFalse(partFile(spec).exists())
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `network error returns Failed`() {
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    fetcher.failure = IOException("connection reset")
    val (store, _) = storeFor(bytes, fetcher)
    val result = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertTrue(result is DownloadResult.Failed)
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `pre-cancelled download reports Cancelled without installing`() {
    val bytes = payload()
    val (store, _) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to bytes)))
    val result = store.download("test-doc-ori", noProgress(), AtomicBoolean(true))
    assertTrue(result is DownloadResult.Cancelled)
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
    // A later attempt still works.
    val retry = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertEquals(DownloadResult.Installed, retry)
  }

  @Test
  fun `busy lock rejects a second download`() {
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    fetcher.enteredLatch = CountDownLatch(1)
    fetcher.gateLatch = CountDownLatch(1)
    val (store, _) = storeFor(bytes, fetcher)
    val first = AtomicReference<DownloadResult>()
    val thread = Thread { first.set(store.download("test-doc-ori", noProgress(), AtomicBoolean(false))) }
    thread.start()
    assertTrue(fetcher.enteredLatch!!.await(30, TimeUnit.SECONDS))
    val second = store.download("test-doc-ori", noProgress(), AtomicBoolean(false))
    assertTrue(second is DownloadResult.Failed)
    assertTrue((second as DownloadResult.Failed).reason.contains("busy"))
    fetcher.gateLatch!!.countDown()
    thread.join(30_000)
    assertEquals(DownloadResult.Installed, first.get())
  }

  @Test
  fun `delete removes versions and usage drops to zero`() {
    val bytes = payload()
    val (store, spec) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to bytes)))
    assertEquals(DownloadResult.Installed, store.download("test-doc-ori", noProgress(), AtomicBoolean(false)))
    // An old version counts toward usage until deleted.
    val old = File(File(root, spec.id), "old-version")
    old.mkdirs()
    File(old, "weights.bin").writeBytes(ByteArray(512))
    assertTrue(store.usageBytes() >= spec.totalBytes + 512)
    assertTrue(store.delete("test-doc-ori"))
    assertFalse(File(root, spec.id).exists())
    assertEquals(0L, store.usageBytes())
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
    assertFalse(store.delete("test-doc-ori"))
  }

  // ---- offline install ----

  @Test
  fun `installFromStream accepts the exact catalog bytes`() {
    val bytes = payload()
    val (store, _) = storeFor(bytes, FakeFetcher(emptyMap()))
    val result = ByteArrayInputStream(bytes).use { store.installFromStream("test-doc-ori", "weights.bin", it) }
    assertEquals(DownloadResult.Installed, result)
    assertEquals(ModelStatus.Installed, store.status("test-doc-ori"))
    assertNotNull(store.installedFile("test-doc-ori"))
  }

  @Test
  fun `installFromStream rejects tampered bytes`() {
    val bytes = payload()
    val tampered = bytes.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    val (store, _) = storeFor(bytes, FakeFetcher(emptyMap()))
    val result = ByteArrayInputStream(tampered).use { store.installFromStream("test-doc-ori", "weights.bin", it) }
    assertEquals(DownloadResult.ChecksumMismatch, result)
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `cancelled bytes and progress count the resumed prefix`() {
    // R3-003: a resumed download must report the already-resident `.part`
    // prefix in every (done, total) report and in Cancelled.bytesDone, so
    // progress is monotonic across cancel+resume and reaches the total.
    val bytes = payload()
    val fetcher = FakeFetcher(mapOf("https://example.com/weights.bin" to bytes))
    val (store, spec) = storeFor(bytes, fetcher)
    val total = spec.totalBytes
    val cancel1 = AtomicBoolean(false)
    val prog1 = mutableListOf<Pair<Long, Long>>()
    val r1 = store.download(
      "test-doc-ori",
      { done, tot -> prog1.add(done to tot); if (done >= 64 * 1024) cancel1.set(true) },
      cancel1
    )
    assertTrue(r1 is DownloadResult.Cancelled)
    val prefix = partFile(spec).length()
    assertTrue("cancel must leave a part file", prefix > 0)
    assertEquals(prefix, (r1 as DownloadResult.Cancelled).bytesDone)
    // Resume and cancel at the first progress report: the prefix is kept.
    val cancel2 = AtomicBoolean(false)
    val prog2 = mutableListOf<Pair<Long, Long>>()
    var first2 = true
    val r2 = store.download(
      "test-doc-ori",
      { done, tot -> prog2.add(done to tot); if (first2) { first2 = false; cancel2.set(true) } },
      cancel2
    )
    assertTrue(r2 is DownloadResult.Cancelled)
    assertEquals(partFile(spec).length(), (r2 as DownloadResult.Cancelled).bytesDone)
    // Finish: the last report reaches the catalog total.
    val prog3 = mutableListOf<Pair<Long, Long>>()
    assertEquals(
      DownloadResult.Installed,
      store.download("test-doc-ori", { done, tot -> prog3.add(done to tot) }, AtomicBoolean(false))
    )
    val all = prog1 + prog2 + prog3
    assertTrue("expected progress reports", all.isNotEmpty())
    assertTrue(all.all { it.second == total })
    for (i in 1 until all.size) {
      assertTrue(
        "progress went backwards at report $i: ${all[i - 1]} -> ${all[i]}",
        all[i].first >= all[i - 1].first
      )
    }
    assertEquals(total, all.last().first)
  }

  @Test
  fun `installFromStream rejects unknown names`() {
    val bytes = payload()
    val (store, _) = storeFor(bytes, FakeFetcher(emptyMap()))
    val result = ByteArrayInputStream(bytes).use { store.installFromStream("test-doc-ori", "other.bin", it) }
    assertTrue(result is DownloadResult.Failed)
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `installFromStream rejects a stream past twice the catalog size`() {
    // R3-005: an over-long stream must fail with a size reason (like the
    // network path), not ChecksumMismatch. This branch trips mid-stream.
    val bytes = payload()
    val (store, spec) = storeFor(bytes, FakeFetcher(emptyMap()))
    val big = bytes + ByteArray(bytes.size + 1)
    assertTrue(big.size > 2 * spec.files.single().bytes)
    val result = ByteArrayInputStream(big).use { store.installFromStream("test-doc-ori", "weights.bin", it) }
    assertTrue("expected Failed, got $result", result is DownloadResult.Failed)
    assertTrue(
      "expected a size reason, got $result",
      (result as DownloadResult.Failed).reason.contains("size")
    )
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `installFromStream rejects an over-length stream below twice the size`() {
    // R3-005: over-length but under the 2x cap trips the final size check.
    val bytes = payload()
    val (store, spec) = storeFor(bytes, FakeFetcher(emptyMap()))
    val long = bytes + ByteArray(1024)
    assertTrue(long.size > spec.files.single().bytes)
    assertTrue(long.size <= 2 * spec.files.single().bytes)
    val result = ByteArrayInputStream(long).use { store.installFromStream("test-doc-ori", "weights.bin", it) }
    assertTrue("expected Failed, got $result", result is DownloadResult.Failed)
    assertTrue(
      "expected a size reason, got $result",
      (result as DownloadResult.Failed).reason.contains("size")
    )
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  @Test
  fun `installFromStream rejects a short stream with a size reason`() {
    // R3-005: ChecksumMismatch is only for same-size wrong bytes; a
    // truncated stream is a size failure.
    val bytes = payload()
    val (store, _) = storeFor(bytes, FakeFetcher(emptyMap()))
    val short = bytes.copyOf(bytes.size / 2)
    val result = ByteArrayInputStream(short).use { store.installFromStream("test-doc-ori", "weights.bin", it) }
    assertTrue("expected Failed, got $result", result is DownloadResult.Failed)
    assertTrue(
      "expected a size reason, got $result",
      (result as DownloadResult.Failed).reason.contains("size")
    )
    assertEquals(ModelStatus.NotInstalled, store.status("test-doc-ori"))
  }

  // ---- tampering and recheck ----

  @Test
  fun `tampering is Corrupt and verify confirms it`() {
    val bytes = payload()
    val (store, spec) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to bytes)))
    assertEquals(DownloadResult.Installed, store.download("test-doc-ori", noProgress(), AtomicBoolean(false)))
    finalFile(spec).appendBytes(byteArrayOf(0x55))
    val status = store.status("test-doc-ori")
    assertTrue(status is ModelStatus.Corrupt)
    assertNull(store.installedFile("test-doc-ori"))
    val checked = store.verify("test-doc-ori")
    assertTrue(checked is ModelStatus.Corrupt)
    // The marker is gone, so the file stays unusable until re-downloaded.
    assertNull(store.installedFile("test-doc-ori"))
  }

  @Test
  fun `verify passes on an intact install`() {
    val bytes = payload()
    val (store, _) = storeFor(bytes, FakeFetcher(mapOf("https://example.com/weights.bin" to bytes)))
    assertEquals(DownloadResult.Installed, store.download("test-doc-ori", noProgress(), AtomicBoolean(false)))
    assertEquals(ModelStatus.Installed, store.verify("test-doc-ori"))
  }

  @Test
  fun `unknown id fails fast`() {
    val (store, _) = storeFor(payload(), FakeFetcher(emptyMap()))
    try {
      store.status("no-such-model")
      fail("expected IllegalArgumentException")
    } catch (e: IllegalArgumentException) {
      // Expected.
    }
  }

  @Test
  fun `plain http urls are refused without network`() {
    try {
      UrlConnectionFetcher().open("http://example.com/weights.bin", 0).close()
      fail("expected IOException")
    } catch (e: IOException) {
      // Expected: refused before connecting.
    }
  }

  @Test
  fun `offline install from real weights when ENTROPIA_ML_MODELS is set`() {
    val base = System.getenv("ENTROPIA_ML_MODELS")
    assumeTrue("ENTROPIA_ML_MODELS not set", base != null && base.isNotEmpty())
    val src = File(File(base!!, "pp-lcnet-doc-ori"), "inference.onnx")
    assumeTrue("real weights missing at $src", src.isFile)
    val store = ModelStore(root, FakeFetcher(emptyMap()))
    val result = src.inputStream().use { store.installFromStream("pp-lcnet-doc-ori", "inference.onnx", it) }
    assertEquals(DownloadResult.Installed, result)
    assertEquals(ModelStatus.Installed, store.status("pp-lcnet-doc-ori"))
    assertNotNull(store.installedFile("pp-lcnet-doc-ori", "inference.onnx"))
  }

  // ---- T18 upgrade: legacy keeps working, explicit install swaps ----

  private fun upgradeSpecs(oldBytes: ByteArray, newBytes: ByteArray): Triple<ModelSpec, ModelSpec, FakeFetcher> {
    val old = ModelSpec(
      id = "up-model",
      version = "old1",
      task = "page-corners",
      displayName = "Up",
      tier = ModelTier.INTELLIGENT,
      format = "ort",
      license = "Apache-2.0",
      licenseUrl = "https://example.invalid/LICENSE",
      sourceUrl = "https://example.invalid/old",
      files = listOf(ModelFile("old.onnx", "https://example.invalid/old.onnx", oldBytes.size.toLong(), sha256Hex(oldBytes)))
    )
    val new = ModelSpec(
      id = "up-model",
      version = "new1",
      task = "page-corners",
      displayName = "Up",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://example.invalid/LICENSE",
      sourceUrl = "https://example.invalid/new",
      files = listOf(ModelFile("new.onnx", "https://example.invalid/new.onnx", newBytes.size.toLong(), sha256Hex(newBytes)))
    )
    val fetcher = FakeFetcher(mapOf("https://example.invalid/new.onnx" to newBytes))
    return Triple(old, new, fetcher)
  }

  private fun installSpec(spec: ModelSpec, bytes: ByteArray) {
    val dir = File(File(root, spec.id), spec.version)
    dir.mkdirs()
    val target = File(dir, spec.files.single().name)
    target.writeBytes(bytes)
    // Marker mirrors ModelStore.writeMarker (sha + size + mtime).
    File(dir, spec.files.single().name + ".verified").writeText(
      "sha256=${spec.files.single().sha256}\nsize=${target.length()}\nmtime=${target.lastModified()}\n"
    )
  }

  @Test
  fun `legacy install keeps working and reports updateAvailable`() {
    val oldBytes = payload(64 * 1024)
    val newBytes = payload(32 * 1024)
    val (old, new, fetcher) = upgradeSpecs(oldBytes, newBytes)
    installSpec(old, oldBytes)
    val store = ModelStore(root, fetcher, listOf(new), listOf(old))
    assertEquals(ModelStatus.NotInstalled, store.status("up-model"))
    assertTrue(store.updateAvailable("up-model"))
    assertEquals("old1", store.installedVersion("up-model"))
    assertEquals(old, store.activeSpec("up-model"))
    val active = store.activeFile("up-model")
    assertNotNull(active)
    assertEquals(old.files.single().name, active!!.name)
    assertArrayEquals(oldBytes, active.readBytes())
  }

  @Test
  fun `successful download atomically replaces legacy`() {
    val oldBytes = payload(64 * 1024)
    val newBytes = payload(32 * 1024)
    val (old, new, fetcher) = upgradeSpecs(oldBytes, newBytes)
    installSpec(old, oldBytes)
    val store = ModelStore(root, fetcher, listOf(new), listOf(old))
    assertEquals(DownloadResult.Installed, store.download("up-model", noProgress(), AtomicBoolean(false)))
    assertEquals(ModelStatus.Installed, store.status("up-model"))
    assertFalse(store.updateAvailable("up-model"))
    assertEquals("new1", store.installedVersion("up-model"))
    assertEquals(new, store.activeSpec("up-model"))
    assertArrayEquals(newBytes, store.activeFile("up-model")!!.readBytes())
    // Atomic swap: the old version dir is gone, usage counts only new.
    assertFalse(File(File(root, "up-model"), "old1").exists())
    assertTrue(store.usageBytes() >= new.totalBytes)
  }

  @Test
  fun `failed download keeps legacy untouched`() {
    val oldBytes = payload(64 * 1024)
    val newBytes = payload(32 * 1024)
    val tampered = newBytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
    val (old, new, _) = upgradeSpecs(oldBytes, newBytes)
    installSpec(old, oldBytes)
    val badFetcher = FakeFetcher(mapOf("https://example.invalid/new.onnx" to tampered))
    val store = ModelStore(root, badFetcher, listOf(new), listOf(old))
    assertEquals(DownloadResult.ChecksumMismatch, store.download("up-model", noProgress(), AtomicBoolean(false)))
    // Old weights untouched and still backing inference.
    assertTrue(store.updateAvailable("up-model"))
    assertEquals("old1", store.installedVersion("up-model"))
    assertArrayEquals(oldBytes, store.activeFile("up-model")!!.readBytes())
    assertTrue(File(File(File(root, "up-model"), "old1"), "old.onnx").isFile)
  }

  @Test
  fun `real corner weights verify against the catalog when ENTROPIA_ML_MODELS is set`() {    val base = System.getenv("ENTROPIA_ML_MODELS")
    assumeTrue("ENTROPIA_ML_MODELS not set", base != null && base.isNotEmpty())
    val spec = ModelCatalog.byId("docquadnet-256")
    assumeTrue("docquadnet-256 missing from the catalog", spec != null)
    spec!!
    assumeTrue("catalog corner file must be .onnx", spec.files.single().name.endsWith(".onnx"))
    val src = File(File(base!!, "docquadnet-256"), spec.files.single().name)
    assumeTrue("real corner weights missing at $src", src.isFile)
    assertEquals(13317188L, src.length())
    val store = ModelStore(root, FakeFetcher(emptyMap()))
    val result = src.inputStream().use { store.installFromStream(spec.id, spec.files.single().name, it) }
    assertEquals(DownloadResult.Installed, result)
    assertEquals(ModelStatus.Installed, store.status(spec.id))
    assertEquals(spec.version, store.installedVersion(spec.id))
    assertFalse(store.updateAvailable(spec.id))
    assertNotNull(store.activeFile(spec.id))
  }

  // ---- R3-005: file install with legacy present swaps ----

  @Test
  fun `installFromStream with legacy present swaps to the new revision`() {
    val oldBytes = payload(64 * 1024)
    val newBytes = payload(32 * 1024)
    val (old, new, _) = upgradeSpecs(oldBytes, newBytes)
    installSpec(old, oldBytes)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(new), listOf(old))
    assertTrue(store.updateAvailable("up-model"))
    val result = ByteArrayInputStream(newBytes).use { store.installFromStream("up-model", "new.onnx", it) }
    assertEquals(DownloadResult.Installed, result)
    assertEquals(ModelStatus.Installed, store.status("up-model"))
    assertFalse(store.updateAvailable("up-model"))
    assertEquals("new1", store.installedVersion("up-model"))
    assertArrayEquals(newBytes, store.activeFile("up-model")!!.readBytes())
    // Atomic swap: the old version dir is gone.
    assertFalse(File(File(root, "up-model"), "old1").exists())
  }

  // ---- R1: the new revision must load before it retires the old one ----

  private fun upgradeSpecsWithSmoke(oldBytes: ByteArray, newBytes: ByteArray): Triple<ModelSpec, ModelSpec, FakeFetcher> {
    val (old, new, fetcher) = upgradeSpecs(oldBytes, newBytes)
    val smoked = new.copy(
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("input", longArrayOf(1L, 3L, 256L, 256L))),
        outputNames = listOf("corner_heatmaps", "mask_logits")
      )
    )
    return Triple(old, smoked, fetcher)
  }

  @Test
  fun `installFromStream new weights that do not load keep legacy active`() {
    // Corrupt-but-correct-length: size+sha verify by construction, but
    // ORT cannot load random bytes — the swap must not happen.
    val oldBytes = payload(64 * 1024)
    val garbage = payload(32 * 1024)
    val (old, new, _) = upgradeSpecsWithSmoke(oldBytes, garbage)
    installSpec(old, oldBytes)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(new), listOf(old))
    assertTrue(store.updateAvailable("up-model"))
    val result = ByteArrayInputStream(garbage).use { store.installFromStream("up-model", "new.onnx", it) }
    assertTrue("expected Failed, got $result", result is DownloadResult.Failed)
    assertTrue(
      "reason must name the load check, got ${(result as DownloadResult.Failed).reason}",
      result.reason.contains("failed to load")
    )
    // The superseded weights are untouched and still back inference.
    assertTrue(store.updateAvailable("up-model"))
    assertEquals("old1", store.installedVersion("up-model"))
    assertArrayEquals(oldBytes, store.activeFile("up-model")!!.readBytes())
    assertTrue(File(File(File(root, "up-model"), "old1"), "old.onnx").isFile)
    // The bad revision was discarded, not left behind.
    assertFalse(File(File(File(root, "up-model"), "new1"), "new.onnx").exists())
  }

  @Test
  fun `download new weights that do not load keeps legacy active`() {
    val oldBytes = payload(64 * 1024)
    val garbage = payload(32 * 1024)
    val (old, new, _) = upgradeSpecsWithSmoke(oldBytes, garbage)
    installSpec(old, oldBytes)
    val fetcher = FakeFetcher(mapOf("https://example.invalid/new.onnx" to garbage))
    val store = ModelStore(root, fetcher, listOf(new), listOf(old))
    val result = store.download("up-model", noProgress(), AtomicBoolean(false))
    assertTrue("expected Failed, got $result", result is DownloadResult.Failed)
    assertTrue(
      "reason must name the load check, got ${(result as DownloadResult.Failed).reason}",
      result.reason.contains("failed to load")
    )
    assertTrue(store.updateAvailable("up-model"))
    assertEquals("old1", store.installedVersion("up-model"))
    assertArrayEquals(oldBytes, store.activeFile("up-model")!!.readBytes())
    assertTrue(File(File(File(root, "up-model"), "old1"), "old.onnx").isFile)
  }

  @Test
  fun `real v4 install with a superseded revision present swaps after the load check`() {
    val base = System.getenv("ENTROPIA_ML_MODELS")
    assumeTrue("ENTROPIA_ML_MODELS not set", base != null && base.isNotEmpty())
    val spec = ModelCatalog.byId("docquadnet-256")
    assumeTrue("docquadnet-256 missing from the catalog", spec != null)
    spec!!
    val legacy = ModelCatalog.legacyFor(spec.id)
    assumeTrue("superseded corner spec missing", legacy != null)
    legacy!!
    val legacySrc = File(File(base!!, spec.id), legacy.files.single().name)
    assumeTrue("legacy weights missing at $legacySrc", legacySrc.isFile)
    val newSrc = File(File(base, spec.id), spec.files.single().name)
    assumeTrue("real v4 weights missing at $newSrc", newSrc.isFile)
    installSpec(legacy, legacySrc.readBytes())
    val store = ModelStore(root, FakeFetcher(emptyMap()))
    assertTrue(store.updateAvailable(spec.id))
    val result = newSrc.inputStream().use { store.installFromStream(spec.id, spec.files.single().name, it) }
    assertEquals(DownloadResult.Installed, result)
    assertFalse(store.updateAvailable(spec.id))
    assertEquals(spec.version, store.installedVersion(spec.id))
    assertEquals(spec.files.single().name, store.activeFile(spec.id)!!.name)
    // Atomic swap: the superseded version dir is gone.
    assertFalse(File(File(root, spec.id), legacy.version).exists())
    // Zeros infer through the installed weights (the warmed session works).
    OnnxEngine.releaseAll()
    try {
      val out = OnnxEngine.infer(
        modelId = spec.id,
        modelFile = store.activeFile(spec.id)!!,
        expectedSha256 = spec.files.single().sha256,
        inputs = listOf(
          OnnxEngine.TensorInput("input", FloatArray(3 * 256 * 256), longArrayOf(1L, 3L, 256L, 256L))
        ),
        outputNames = listOf("corner_heatmaps", "mask_logits")
      )
      assertTrue("expected Ok, got $out", out is OnnxEngine.Outcome.Ok)
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  @Test
  fun `real orientation and uvdoc installs pass the load check`() {
    val base = System.getenv("ENTROPIA_ML_MODELS")
    assumeTrue("ENTROPIA_ML_MODELS not set", base != null && base.isNotEmpty())
    val store = ModelStore(root, FakeFetcher(emptyMap()))
    for (id in listOf("pp-lcnet-doc-ori", "uvdoc")) {
      val spec = ModelCatalog.byId(id)
      assumeTrue("$id missing from the catalog", spec != null)
      spec!!
      val src = File(File(base!!, id), spec.files.single().name)
      assumeTrue("real weights missing at $src", src.isFile)
      val result = src.inputStream().use { store.installFromStream(spec.id, spec.files.single().name, it) }
      assertEquals("$id must load, got $result", DownloadResult.Installed, result)
      assertEquals(ModelStatus.Installed, store.status(spec.id))
    }
  }

  // ---- R3-002: the swap releases the loaded engine session ----
  @Test
  fun `successful install releases the loaded engine session`() {
    assumeTrue("desktop ORT must be on the test classpath", OnnxEngine.isRuntimeAvailable())
    val base = System.getenv("ENTROPIA_ML_MODELS")
    assumeTrue("ENTROPIA_ML_MODELS not set", base != null && base.isNotEmpty())
    val real = File(File(base!!, "pp-lcnet-doc-ori"), "inference.onnx")
    assumeTrue("missing phase-0 weights at $real", real.isFile)
    val bytes = real.readBytes()
    val size = 224
    OnnxEngine.releaseAll()
    val out = OnnxEngine.infer(
      modelId = "swap-probe",
      modelFile = real,
      expectedSha256 = sha256Hex(bytes),
      inputs = listOf(
        OnnxEngine.TensorInput("x", FloatArray(3 * size * size), longArrayOf(1L, 3L, size.toLong(), size.toLong()))
      ),
      outputNames = listOf("fetch_name_0")
    )
    assertTrue("zeros must infer, got $out", out is OnnxEngine.Outcome.Ok)
    assertEquals(1, OnnxEngine.cachedCount())
    try {
      val fixture = payload(1024)
      val (store, spec) = storeFor(fixture, FakeFetcher(emptyMap()), "swap-probe")
      val result = ByteArrayInputStream(fixture).use { store.installFromStream(spec.id, spec.files.single().name, it) }
      assertEquals(DownloadResult.Installed, result)
      assertEquals("no session may outlive the install", 0, OnnxEngine.cachedCount())
    } finally {
      OnnxEngine.releaseAll()
    }
  }

  // ---- R3-003: only a fully verified spec retires the old weights ----

  @Test
  fun `cleanup is gated on every file of the spec being verified`() {
    // Two-file spec: installing only the first file must not retire
    // the legacy weights (R3-003), even though that file verifies.
    val oldBytes = payload(16 * 1024)
    val partA = payload(8 * 1024)
    val partB = payload(8 * 1024)
    val old = ModelSpec(
      id = "two-file",
      version = "old1",
      task = "page-corners",
      displayName = "Two",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://example.invalid/LICENSE",
      sourceUrl = "https://example.invalid/old",
      files = listOf(
        ModelFile("old.onnx", "https://example.invalid/old.onnx", oldBytes.size.toLong(), sha256Hex(oldBytes))
      )
    )
    val new = ModelSpec(
      id = "two-file",
      version = "new1",
      task = "page-corners",
      displayName = "Two",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://example.invalid/LICENSE",
      sourceUrl = "https://example.invalid/new",
      files = listOf(
        ModelFile("a.onnx", "https://example.invalid/a.onnx", partA.size.toLong(), sha256Hex(partA)),
        ModelFile("b.onnx", "https://example.invalid/b.onnx", partB.size.toLong(), sha256Hex(partB))
      )
    )
    installSpec(old, oldBytes)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(new), listOf(old))
    val result = ByteArrayInputStream(partA).use { store.installFromStream("two-file", "a.onnx", it) }
    assertEquals(DownloadResult.Installed, result)
    // Legacy still present and still backing inference: the spec is
    // not fully installed, so no swap and the old weights stay active.
    assertTrue(File(File(File(root, "two-file"), "old1"), "old.onnx").isFile)
    assertArrayEquals(oldBytes, store.activeFile("two-file")!!.readBytes())
    assertEquals("old1", store.installedVersion("two-file"))
  }

  // ---- R3-006: failed cleanup deletions are logged ----

  @Test
  fun `failed cleanup deletions are logged and keep the install`() {
    assumeTrue("needs a non-root user (permissions gate the failure)", System.getProperty("user.name") != "root")
    val oldBytes = payload(16 * 1024)
    val newBytes = payload(8 * 1024)
    val (old, new, _) = upgradeSpecs(oldBytes, newBytes)
    installSpec(old, oldBytes)
    val legacyDir = File(File(root, "up-model"), "old1")
    assumeTrue("legacy dir missing", legacyDir.isDirectory)
    val logs = mutableListOf<String>()
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(new), listOf(old)) { logs.add(it) }
    assertTrue(legacyDir.setWritable(false))
    try {
      val result = ByteArrayInputStream(newBytes).use { store.installFromStream("up-model", "new.onnx", it) }
      assertEquals(DownloadResult.Installed, result)
      assertTrue("cleanup failure must be logged, got $logs", logs.any { it.contains("cleanup failed") && it.contains("old1") })
      assertTrue("legacy dir survives the failed cleanup", legacyDir.isDirectory)
    } finally {
      legacyDir.setWritable(true)
    }
  }

  // ---- T53 S4/S7: multi-file install matching ----

  @Test
  fun `resolveInstallCandidates matches exact catalog names`() {
    val spec = ModelCatalog.byId("ocr")!!
    val det = spec.files.single { it.name.endsWith("det.onnx") }
    assertEquals(listOf(det), ModelStore.resolveInstallCandidates(spec, det.name))
    val dict = spec.files.single { it.name.endsWith(".yml") }
    assertEquals(listOf(dict), ModelStore.resolveInstallCandidates(spec, dict.name))
  }

  @Test
  fun `resolveInstallCandidates accepts original HF names`() {
    // The catalog renames the HF files (inference.onnx -> per-net
    // names); a user picking the HF originals still matches.
    val spec = ModelCatalog.byId("ocr")!!
    val onnx = ModelStore.resolveInstallCandidates(spec, "inference.onnx")
    assertEquals(2, onnx.size)
    assertTrue(onnx.all { it.name.endsWith(".onnx") })
    val yml = ModelStore.resolveInstallCandidates(spec, "inference.yml")
    assertEquals(1, yml.size)
    assertTrue(yml.single().name.endsWith(".yml"))
  }

  @Test
  fun `resolveInstallCandidates returns empty for unknown names`() {
    val spec = ModelCatalog.byId("ocr")!!
    assertTrue(ModelStore.resolveInstallCandidates(spec, "weights.bin").isEmpty())
    assertTrue(ModelStore.resolveInstallCandidates(spec, "").isEmpty())
  }

  @Test
  fun `resolveInstallCandidates keeps single-file behavior`() {
    val spec = ModelCatalog.byId("pp-lcnet-doc-ori")!!
    assertEquals(
      listOf(spec.files.single()),
      ModelStore.resolveInstallCandidates(spec, spec.files.single().name)
    )
  }

  private fun twoFileSpec(a: ByteArray, b: ByteArray): ModelSpec = ModelSpec(
    id = "two-file",
    version = "new1",
    task = "text-recognition",
    displayName = "Two",
    tier = ModelTier.INTELLIGENT,
    format = "onnx",
    license = "Apache-2.0",
    licenseUrl = "https://example.invalid/LICENSE",
    sourceUrl = "https://example.invalid/new",
    files = listOf(
      ModelFile("a.onnx", "https://example.invalid/resolve/abc/a.onnx", a.size.toLong(), sha256Hex(a)),
      // The rec file is renamed in the catalog (HF original inference.onnx).
      ModelFile("b-rec.onnx", "https://example.invalid/other/inference.onnx", b.size.toLong(), sha256Hex(b))
    )
  )

  @Test
  fun `missingFiles tracks a partial multi-file install to completion`() {
    val a = payload(8 * 1024)
    val b = payload(16 * 1024)
    val spec = twoFileSpec(a, b)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(spec))
    assertEquals(listOf("a.onnx", "b-rec.onnx"), store.missingFiles("two-file"))
    assertEquals(
      DownloadResult.Installed,
      ByteArrayInputStream(a).use { store.installFromStream("two-file", "a.onnx", it) }
    )
    // The partial install is kept (resumable): one file verified, one missing.
    val partial = store.status("two-file")
    assertTrue("expected Partial, got $partial", partial is ModelStatus.Partial)
    assertEquals(listOf("b-rec.onnx"), store.missingFiles("two-file"))
    assertNotNull(store.installedFile("two-file", "a.onnx"))
    // Picking the missing file later completes the model.
    assertEquals(
      DownloadResult.Installed,
      ByteArrayInputStream(b).use { store.installFromStream("two-file", "b-rec.onnx", it) }
    )
    assertEquals(ModelStatus.Installed, store.status("two-file"))
    assertTrue(store.missingFiles("two-file").isEmpty())
  }

  @Test
  fun `multi-file checksum mismatch keeps the verified sibling`() {
    val a = payload(8 * 1024)
    val b = payload(16 * 1024)
    val spec = twoFileSpec(a, b)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(spec))
    assertEquals(
      DownloadResult.Installed,
      ByteArrayInputStream(a).use { store.installFromStream("two-file", "a.onnx", it) }
    )
    val tampered = b.copyOf().also { it[0] = (it[0] + 1).toByte() }
    assertEquals(
      DownloadResult.ChecksumMismatch,
      ByteArrayInputStream(tampered).use { store.installFromStream("two-file", "b-rec.onnx", it) }
    )
    // The verified sibling stays usable; only the bad file is missing.
    assertTrue(store.status("two-file") is ModelStatus.Partial)
    assertNotNull(store.installedFile("two-file", "a.onnx"))
    assertEquals(listOf("b-rec.onnx"), store.missingFiles("two-file"))
  }

  @Test
  fun `smoke gate only covers installed files`() {
    val a = payload(8 * 1024)
    val b = payload(16 * 1024)
    val spec = twoFileSpec(a, b)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(spec))
    assertTrue(store.smokeReadyFiles(spec).isEmpty())
    assertEquals(
      DownloadResult.Installed,
      ByteArrayInputStream(a).use { store.installFromStream("two-file", "a.onnx", it) }
    )
    assertEquals(listOf("a.onnx"), store.smokeReadyFiles(spec).map { it.name })
  }

  @Test
  fun `discardFile drops one file and keeps its verified sibling`() {
    val a = payload(8 * 1024)
    val b = payload(16 * 1024)
    val spec = twoFileSpec(a, b)
    val store = ModelStore(root, FakeFetcher(emptyMap()), listOf(spec))
    assertEquals(
      DownloadResult.Installed,
      ByteArrayInputStream(a).use { store.installFromStream("two-file", "a.onnx", it) }
    )
    assertEquals(
      DownloadResult.Installed,
      ByteArrayInputStream(b).use { store.installFromStream("two-file", "b-rec.onnx", it) }
    )
    store.discardFile(spec, spec.files[1])
    assertEquals(listOf("b-rec.onnx"), store.missingFiles("two-file"))
    assertNotNull(store.installedFile("two-file", "a.onnx"))
  }

  // ---- T39 S4: per-file smoke shapes for multi-net specs ----

  @Test
  fun `smokeInputsFor skips non-model files and honors per-file shapes`() {
    val store = ModelStore(root)
    val spec = ModelSpec(
      id = "ocr-test",
      version = "2ba1506+b8f84f0",
      task = "text-recognition",
      displayName = "Test OCR",
      tier = ModelTier.INTELLIGENT,
      format = "onnx",
      license = "Apache-2.0",
      licenseUrl = "https://example.com/license",
      sourceUrl = "https://example.com/ocr",
      files = listOf(
        ModelFile("det.onnx", "https://example.com/resolve/abc1234/det.onnx", 10, "0".repeat(64)),
        ModelFile("dict.yml", "https://example.com/resolve/abc1234/dict.yml", 10, "0".repeat(64)),
        ModelFile("rec.onnx", "https://example.com/resolve/abc1234/rec.onnx", 10, "0".repeat(64))
      ),
      smoke = SmokeCheck(
        inputs = listOf(SmokeInput("x", longArrayOf(1L, 3L, 256L, 256L))),
        outputNames = listOf("fetch_name_0"),
        perFileInputs = mapOf(
          "rec.onnx" to listOf(SmokeInput("x", longArrayOf(1L, 3L, 48L, 320L)))
        )
      )
    )
    // SmokeInput carries a LongArray (referential equals), so compare
    // shapes element-wise.
    val detSmoke = store.smokeInputsFor(spec, spec.files[0])
    assertNotNull(detSmoke)
    assertEquals("x", detSmoke!!.single().name)
    assertEquals(listOf(1L, 3L, 256L, 256L), detSmoke.single().shape.toList())
    // The character_dict yml is not a net and never runs.
    assertNull(store.smokeInputsFor(spec, spec.files[1]))
    val recSmoke = store.smokeInputsFor(spec, spec.files[2])
    assertNotNull(recSmoke)
    assertEquals("x", recSmoke!!.single().name)
    assertEquals(listOf(1L, 3L, 48L, 320L), recSmoke.single().shape.toList())
    // No smoke contract: every file skips.
    val plain = spec.copy(smoke = null)
    assertNull(store.smokeInputsFor(plain, plain.files[0]))
  }
}