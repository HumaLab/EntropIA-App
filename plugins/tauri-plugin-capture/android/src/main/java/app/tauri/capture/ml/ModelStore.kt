package app.tauri.capture.ml

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * T4 S4 integrity state of one catalog model on disk.
 */
sealed interface ModelStatus {
  /** Nothing usable on disk (a `.part` may exist; see [Partial]). */
  object NotInstalled : ModelStatus

  /** Bytes are present but the model is not fully installed and verified. */
  data class Partial(val bytesDone: Long, val total: Long) : ModelStatus

  /** Every file is installed and its sha256 was verified at install time. */
  object Installed : ModelStatus

  /** A final file exists but fails the cheap checks (size or marker). */
  data class Corrupt(val reason: String) : ModelStatus
}

/**
 * T4 S4 outcome of [ModelStore.download] and [ModelStore.installFromStream].
 */
sealed interface DownloadResult {
  /** The model is fully installed and verified. */
  object Installed : DownloadResult

  /** Stopped via the cancel flag; the `.part` is kept for later resume. */
  data class Cancelled(val bytesDone: Long) : DownloadResult

  /** Not installed: network error, busy lock, bad server reply, and so on. */
  data class Failed(val reason: String) : DownloadResult

  /** Bytes downloaded but size or sha256 mismatched; the `.part` is deleted. */
  object ChecksumMismatch : DownloadResult
}

/**
 * T15 P2: which outcome a finished `download_model` task reports.
 * A finished install always wins: `cancel_model_download` only
 * interrupts an in-flight download, so a cancel flag that landed
 * after the last byte verified must not rewrite `installed` as
 * `cancelled`. Any other outcome keeps the cancel flag's vote (a
 * genuinely cancelled or failed download still reads that way).
 * Pure (JVM-tested in `DownloadSettleTest`).
 */
fun settleDownloadOutcome(
  outcome: DownloadResult,
  cancelled: Boolean,
  bytesDone: Long
): DownloadResult {
  if (outcome is DownloadResult.Installed) return outcome
  if (cancelled) return DownloadResult.Cancelled(bytesDone)
  return outcome
}

/**
 * T4 S4/S6 central model manager (pure JVM, no Android imports).
 *
 * Layout under [root] is `<id>/<version>/<name>`, with downloads staged
 * as `<name>.part` and integrity tracked by a small `<name>.verified`
 * marker holding the catalog sha256 plus the file size and mtime. The
 * marker makes [installedFile] cheap (size + mtime); [verify] re-hashes
 * on demand and deletes the marker when the content no longer matches.
 *
 * Rules: downloads resume with `Range` from the `.part` length and fall
 * back to a full restart when the server answers `200`; size AND sha256
 * are verified before an atomic rename; a mismatch deletes the `.part`
 * and reports [DownloadResult.ChecksumMismatch]; cancellation keeps the
 * `.part`; a per-id lock rejects a second concurrent download with
 * `Failed("busy")`; a claimed total above twice the catalog size is
 * rejected; redirects and URLs outside `https` are never followed.
 * [usageBytes] counts everything under [root], including `.part` files
 * and old versions; [delete] removes the whole `<id>/` directory.
 *
 * @param catalog model list, defaulting to [ModelCatalog.all]; exposed so
 * tests can inject small fixtures without network access.
 */
class ModelStore(
  private val root: File,
  private val fetcher: HttpFetcher = UrlConnectionFetcher(),
  private val catalog: List<ModelSpec> = ModelCatalog.all,
  private val legacy: List<ModelSpec> = ModelCatalog.legacy,
  /**
   * R3-006 sink for cleanup failures (defaults to stderr; tests inject
   * a recorder). Only failed deletions log — the happy path stays quiet.
   */
  private val log: (String) -> Unit = { System.err.println(it) }
) {

  private val inFlight = mutableSetOf<String>()

  private fun specOf(id: String): ModelSpec =
    catalog.find { it.id == id } ?: throw IllegalArgumentException("unknown model: $id")

  /** T25 S4/S6 superseded specs for [id], newest first (empty when it never rotated). */
  private fun legacySpecsOf(id: String): List<ModelSpec> = legacy.filter { it.id == id }

  /** T18 S4/S6 true when every file of [spec] is installed and verified. */
  private fun isSpecInstalled(spec: ModelSpec): Boolean {
    val dir = File(File(root, spec.id), spec.version)
    for (file in spec.files) {
      val target = File(dir, file.name)
      if (!target.isFile) return false
      if (target.length() != file.bytes || !markerMatches(dir, file, target)) return false
    }
    return spec.files.isNotEmpty()
  }

  /** T18 S4/S6 installed file of an explicit [spec] (null unless verified). */
  private fun specInstalledFile(spec: ModelSpec, name: String? = null): File? {
    val wanted = name ?: spec.files.singleOrNull()?.name ?: return null
    val file = spec.files.find { it.name == wanted } ?: return null
    val dir = File(File(root, spec.id), spec.version)
    val target = File(dir, file.name)
    if (!target.isFile) return null
    if (target.length() != file.bytes) return null
    if (!markerMatches(dir, file, target)) return null
    return target
  }

  /**
   * T25 S4/S6 installed version string: the current version when its
   * files verify, else the newest installed superseded version when a
   * previous revision is still on disk (v3 preferred over the legacy
   * `.ort`), else null. Never throws (unknown ids read null).
   */
  fun installedVersion(id: String): String? {
    val spec = catalog.find { it.id == id } ?: return null
    if (isSpecInstalled(spec)) return spec.version
    return legacySpecsOf(id).firstOrNull { isSpecInstalled(it) }?.version
  }

  /**
   * T25 S4/S6 true when a superseded revision is installed while the
   * current revision is not: the old model keeps working (see
   * [activeFile]) and the Models screen offers the update. Never throws.
   */
  fun updateAvailable(id: String): Boolean {
    val spec = catalog.find { it.id == id } ?: return false
    if (isSpecInstalled(spec)) return false
    return legacySpecsOf(id).any { isSpecInstalled(it) }
  }

  /**
   * T25 S4/S6 spec backing inference: the current revision when
   * installed, else the newest installed superseded revision, else
   * null (classic). The caller passes this spec's version/sha to the
   * detector so the provenance records the weights that actually ran.
   * Never throws.
   */
  fun activeSpec(id: String): ModelSpec? {
    val spec = catalog.find { it.id == id } ?: return null
    if (isSpecInstalled(spec)) return spec
    return legacySpecsOf(id).firstOrNull { isSpecInstalled(it) }
  }

  /**
   * T25 S4/S6 file backing inference (verified, current preferred,
   * then the newest installed superseded revision). Null unless a fully
   * installed revision exists. Never throws.
   */
  fun activeFile(id: String, name: String? = null): File? {
    val spec = catalog.find { it.id == id } ?: return null
    specInstalledFile(spec, name)?.let { return it }
    for (old in legacySpecsOf(id)) {
      specInstalledFile(old, name)?.let { return it }
    }
    return null
  }

  /**
   * T18 S6 atomic swap: after the new revision verifies, drop every
   * other version dir under `<id>/` so the old weights stop counting
   * toward [usageBytes]. Runs only on explicit user installs (download
   * or file install); a failed install never touches the old files.
   *
   * R3-002: the loaded ORT session for [spec.id] is released first
   * ([OnnxEngine.release] takes the engine lock, so an in-flight
   * inference finishes before the weights go away and no stale legacy
   * session outlives the swap while provenance records the new
   * revision). Item 1: the OCR nets run under derived engine ids, so
   * both go too (a no-op pair of releases for every other model).
   * R3-003: the swap only runs when every file of [spec]
   * is installed and verified — a partial file install never retires
   * the superseded weights. R3-006: failed deletions are logged.
   */
  private fun cleanupOldVersions(spec: ModelSpec) {
    if (!isSpecInstalled(spec)) return
    try {
      OnnxEngine.release(spec.id)
    } catch (_: Throwable) {
    }
    try {
      OcrEngine.releaseSessions(spec.id)
    } catch (_: Throwable) {
    }
    val idDir = File(root, spec.id)
    if (!idDir.isDirectory) return
    idDir.listFiles()?.forEach { child ->
      if (child.isDirectory && child.name != spec.version) {
        try {
          if (!child.deleteRecursively()) {
            log("cleanup failed for ${spec.id}/${child.name}")
          }
        } catch (e: Exception) {
          log("cleanup failed for ${spec.id}/${child.name}: ${e.message}")
        }
      }
    }
  }

  /**
   * T39 S4 smoke inputs for one catalog file: the spec-level inputs,
   * overridden per file name when the contract says so (the `ocr`
   * entry smokes each net at its own shape). Non-model files (the
   * `character_dict` yml) never run: null skips them. Internal for
   * tests; the private [smokeCheck] below is the only caller.
   */
  internal fun smokeInputsFor(spec: ModelSpec, file: ModelFile): List<SmokeInput>? {
    val smoke = spec.smoke ?: return null
    if (!file.name.endsWith(".onnx") && !file.name.endsWith(".ort")) return null
    return smoke.perFileInputs[file.name] ?: smoke.inputs
  }

  /**
   * R1 T18 load check: runs one dummy inference (zeros, [SmokeCheck]
   * shapes) over every file of the just-verified [spec], so weights
   * ORT cannot load never retire working legacy weights. Returns null
   * when the new revision loads — or when there is nothing meaningful
   * to check (specs without a smoke contract, or a runtime-less build
   * where ORT is compiled out and size+sha are the only gate) — else a
   * detail for the failure reason. Never throws.
   */
  companion object {
    /**
     * T53 S4/S7 file-name matching for the multi-file picker install:
     * an exact catalog file name wins; otherwise the original HF file
     * names the catalog renamed (the URL basename, e.g. `inference.onnx`
     * or `inference.yml`) match every catalog file shipped under that
     * name (the caller disambiguates by content). Anything else is
     * unknown: the caller skips and reports it, never installs it.
     * Pure (JVM-tested in `ModelStoreTest`).
     */
    @JvmStatic
    fun resolveInstallCandidates(spec: ModelSpec, pickedName: String): List<ModelFile> {
      if (pickedName.isEmpty()) return emptyList()
      val exact = spec.files.filter { it.name == pickedName }
      if (exact.isNotEmpty()) return exact
      return spec.files.filter { it.url.substringAfterLast('/') == pickedName }
    }
  }

  /**
   * T53 S4/S7 catalog file names of [id] with no verified install on
   * disk (empty when the model is usable). Partial file installs stay
   * installed, so picking the missing files later completes the model
   * (resumable). Throws for unknown ids, like [status].
   */
  fun missingFiles(id: String): List<String> {
    val spec = specOf(id)
    val dir = versionDir(spec)
    return spec.files.filter { file ->
      val target = File(dir, file.name)
      !(target.isFile && target.length() == file.bytes && markerMatches(dir, file, target))
    }.map { it.name }
  }

  /**
   * T53 S4/S7 installed and verified model files backing the
   * install-time load check. A partial multi-file install only ever
   * smokes the files already on disk: the missing siblings are
   * checked when they land, never failed upfront. Internal for tests;
   * the private [smokeCheck] below is the only other caller.
   */
  internal fun smokeReadyFiles(spec: ModelSpec): List<ModelFile> {
    val dir = versionDir(spec)
    return spec.files.filter { file ->
      val target = File(dir, file.name)
      target.isFile && target.length() == file.bytes && markerMatches(dir, file, target)
    }
  }

  /**
   * T53 S4/S7 drops one installed file plus its marker, keeping every
   * verified sibling: a load failure on the completing file of a
   * partial multi-file install never wipes the progress so far (the
   * user retries with the right bytes). Internal for tests; single-file
   * callers observe the same outcome as [discardVersion].
   */
  internal fun discardFile(spec: ModelSpec, file: ModelFile) {
    val dir = versionDir(spec)
    try {
      File(dir, file.name).delete()
    } catch (_: Exception) {
    }
    try {
      markerFor(dir, file).delete()
    } catch (_: Exception) {
    }
  }

  private fun smokeCheck(spec: ModelSpec): String? {
    val smoke = spec.smoke ?: return null
    if (!OnnxEngine.isRuntimeAvailable()) return null
    val dir = versionDir(spec)
    // T53: only the files already installed verify here; the missing
    // siblings of a partial install are checked when they land.
    for (file in smokeReadyFiles(spec)) {
      val inputs = smokeInputsFor(spec, file) ?: continue
      val target = File(dir, file.name)
      val tensors = inputs.map { entry ->
        val size = entry.shape.fold(1L) { acc, d -> acc * d }
        if (size <= 0L || size > Int.MAX_VALUE) return "${spec.id}/${file.name}: bad smoke shape ${entry.shape.toList()}"
        OnnxEngine.TensorInput(entry.name, FloatArray(size.toInt()), entry.shape)
      }
      // Item 1: the OCR nets run under derived engine ids in production;
      // smoke them under the same ids so one net never evicts the other
      // and no session lingers under the bare model id (other models map
      // to the bare id, unchanged).
      val engineId = OcrEngine.engineIdFor(spec.id, file.name)
      when (val out = OnnxEngine.infer(engineId, target, file.sha256, tensors, smoke.outputNames)) {
        is OnnxEngine.Outcome.Ok -> Unit
        is OnnxEngine.Outcome.Err -> return "${spec.id}/${file.name}: ${out.failure.reason}"
      }
    }
    return null
  }

  /** R1: discards the just-installed revision (files + markers) without
   * touching any other version dir (the superseded weights stay). */
  private fun discardVersion(spec: ModelSpec) {
    for (file in spec.files) discardFile(spec, file)
  }

  private fun tryBegin(id: String): Boolean = synchronized(inFlight) {
    if (!inFlight.add(id)) false else true
  }

  private fun end(id: String) = synchronized(inFlight) {
    inFlight.remove(id)
  }

  private fun versionDir(spec: ModelSpec): File = File(File(root, spec.id), spec.version)

  private fun partFor(dir: File, file: ModelFile): File = File(dir, file.name + ".part")

  private fun markerFor(dir: File, file: ModelFile): File = File(dir, file.name + ".verified")

  private fun markerMatches(dir: File, entry: ModelFile, target: File): Boolean {
    val marker = markerFor(dir, entry)
    if (!marker.isFile) return false
    return try {
      val fields = marker.readLines().associate { line ->
        val cut = line.indexOf('=')
        if (cut < 0) return@associate "" to ""
        line.substring(0, cut) to line.substring(cut + 1)
      }
      fields["sha256"] == entry.sha256 &&
        fields["size"] == target.length().toString() &&
        fields["mtime"] == target.lastModified().toString()
    } catch (e: IOException) {
      false
    }
  }

  private fun writeMarker(dir: File, file: ModelFile, target: File) {
    markerFor(dir, file).writeText(
      "sha256=${file.sha256}\nsize=${target.length()}\nmtime=${target.lastModified()}\n"
    )
  }

  private fun sha256HexOf(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
      val buffer = ByteArray(8192)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  /** T4 S4/S6 cheap integrity state; full re-hash lives in [verify]. */
  fun status(id: String): ModelStatus {
    val spec = specOf(id)
    val dir = versionDir(spec)
    var done = 0L
    var complete = true
    for (file in spec.files) {
      val target = File(dir, file.name)
      if (target.isFile) {
        if (target.length() != file.bytes || !markerMatches(dir, file, target)) {
          return ModelStatus.Corrupt("integrity check failed for ${spec.id}/${file.name}")
        }
        done += target.length()
      } else {
        complete = false
        val part = partFor(dir, file)
        if (part.isFile) done += part.length()
      }
    }
    if (complete) return ModelStatus.Installed
    if (done > 0) return ModelStatus.Partial(done, spec.totalBytes)
    return ModelStatus.NotInstalled
  }

  /**
   * T4 S6 installed file, or null unless the file is fully installed and
   * its marker (sha + size + mtime recorded at install) still matches.
   * With [name] null the single-file model's file is returned.
   */
  fun installedFile(id: String, name: String? = null): File? {
    val spec = catalog.find { it.id == id } ?: return null
    val wanted = name ?: spec.files.singleOrNull()?.name ?: return null
    val file = spec.files.find { it.name == wanted } ?: return null
    val target = File(versionDir(spec), file.name)
    if (!target.isFile) return null
    if (target.length() != file.bytes || !markerMatches(versionDir(spec), file, target)) return null
    return target
  }

  /**
   * T4 S6 full sha256 recheck of every installed file. A mismatch deletes
   * the marker so the file stays unusable until re-downloaded.
   */
  fun verify(id: String): ModelStatus {
    val spec = specOf(id)
    val dir = versionDir(spec)
    for (file in spec.files) {
      val target = File(dir, file.name)
      if (!target.isFile) return status(id)
      if (target.length() != file.bytes || sha256HexOf(target) != file.sha256) {
        try {
          markerFor(dir, file).delete()
        } catch (e: SecurityException) {
          // Report the corruption even if the marker cannot be removed.
        }
        return ModelStatus.Corrupt("sha256 mismatch for ${spec.id}/${file.name}")
      }
    }
    // Refresh markers (mtime may have been preserved by copies).
    for (file in spec.files) writeMarker(dir, file, File(dir, file.name))
    return ModelStatus.Installed
  }

  /**
   * T4 S4 resumable download of every missing file of [id]. Honors [cancel]
   * between chunks, reports `(done, total)` against the catalog total
   * counting already-resident `.part` prefix bytes (R3-003), and returns
   * [DownloadResult.Installed] only after size AND sha256 verify.
   */
  fun download(
    id: String,
    onProgress: (done: Long, total: Long) -> Unit,
    cancel: AtomicBoolean
  ): DownloadResult {
    val spec = specOf(id)
    if (!tryBegin(id)) return DownloadResult.Failed("busy")
    try {
      val dir = versionDir(spec)
      dir.mkdirs()
      var done = finishedBytes(spec, dir)
      for (file in spec.files) {
        val target = File(dir, file.name)
        if (target.isFile && target.length() == file.bytes && markerMatches(dir, file, target)) {
          continue
        }
        if (target.isFile) target.delete()
        if (cancel.get()) {
          // R3-003: count the already-resident prefix of this file so a
          // cancelled-then-resumed download reports monotonic progress.
          val prefix = partFor(dir, file).let { if (it.isFile) it.length().coerceAtMost(file.bytes) else 0L }
          return DownloadResult.Cancelled(done + prefix)
        }
        val outcome = downloadFile(spec, file, dir, cancel, onProgress, done)
        when (outcome) {
          is DownloadResult.Installed -> done += file.bytes
          is DownloadResult.Cancelled -> return DownloadResult.Cancelled(outcome.bytesDone)
          else -> return outcome
        }
      }
      // T18 S6 atomic swap: the new revision verified above — but only
      // size+sha so far. R1: run one dummy inference first; when the
      // new weights do not load, discard them, keep the superseded
      // weights active, and surface Failed (never the swap).
      val loadFailure = smokeCheck(spec)
      if (loadFailure != null) {
        discardVersion(spec)
        return DownloadResult.Failed("new weights failed to load, keeping previous version: $loadFailure")
      }
      // Only now may the superseded weights go (explicit user action,
      // never before verification + load check).
      cleanupOldVersions(spec)
      return DownloadResult.Installed
    } finally {
      end(id)
    }
  }

  private fun finishedBytes(spec: ModelSpec, dir: File): Long {
    var done = 0L
    for (file in spec.files) {
      val target = File(dir, file.name)
      if (target.isFile && target.length() == file.bytes && markerMatches(dir, file, target)) {
        done += target.length()
      }
    }
    return done
  }

  private fun downloadFile(
    spec: ModelSpec,
    file: ModelFile,
    dir: File,
    cancel: AtomicBoolean,
    onProgress: (Long, Long) -> Unit,
    doneBefore: Long
  ): DownloadResult {
    if (!file.url.startsWith("https://")) {
      return DownloadResult.Failed("refusing non-https url for ${spec.id}/${file.name}")
    }
    val part = partFor(dir, file)
    var fromByte = if (part.isFile) part.length() else 0L
    // A stale over-long part can never verify; restart instead of resuming.
    if (fromByte > 2 * file.bytes) {
      part.delete()
      fromByte = 0L
    }
    // A part that already holds every byte (cancelled after the last chunk,
    // or killed before the rename) needs no request: a Range starting at its
    // length would be refused. Promote it if it verifies, else start over.
    if (fromByte >= file.bytes) {
      if (fromByte == file.bytes && sha256HexOf(part) == file.sha256) {
        return promote(spec, file, dir, part)
      }
      part.delete()
      fromByte = 0L
    }
    val body: HttpBody
    try {
      body = fetcher.open(file.url, fromByte)
    } catch (e: IOException) {
      return DownloadResult.Failed("download failed for ${spec.id}/${file.name}: ${e.message}")
    } catch (e: RuntimeException) {
      return DownloadResult.Failed("download failed for ${spec.id}/${file.name}: ${e.message}")
    }
    body.use {
      val restart = it.statusCode != HttpURLConnection.HTTP_PARTIAL
      if (it.statusCode != HttpURLConnection.HTTP_OK && it.statusCode != HttpURLConnection.HTTP_PARTIAL) {
        return DownloadResult.Failed("http ${it.statusCode} for ${spec.id}/${file.name}")
      }
      val total = when {
        it.totalLength >= 0 -> it.totalLength
        restart -> it.contentLength
        else -> if (it.contentLength >= 0) fromByte + it.contentLength else -1L
      }
      if (total > 2 * file.bytes) {
        part.delete()
        return DownloadResult.Failed(
          "claimed size $total exceeds twice the catalog size for ${spec.id}/${file.name}"
        )
      }
      if (restart) {
        part.delete()
        fromByte = 0L
      }
      val digest = MessageDigest.getInstance("SHA-256")
      if (fromByte > 0) {
        // Seed the running hash with the resumed prefix so the final
        // digest covers the whole file in a single streaming pass.
        FileInputStream(part).use { prefix ->
          val buffer = ByteArray(8192)
          while (true) {
            val read = prefix.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
          }
        }
      }
      var written = fromByte
      try {
        FileOutputStream(part, fromByte > 0).use { out ->
          val buffer = ByteArray(8192)
          while (true) {
            // R3-003: `written` starts at the resumed prefix, so reports
            // and Cancelled bytes include it.
            if (cancel.get()) return DownloadResult.Cancelled(doneBefore + written)
            val read = it.stream.read(buffer)
            if (read < 0) break
            if (written + read > 2 * file.bytes) {
              part.delete()
              return DownloadResult.Failed(
                "size exceeds twice the catalog size for ${spec.id}/${file.name}"
              )
            }
            out.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            written += read
            onProgress(doneBefore + written, spec.totalBytes)
          }
        }
      } catch (e: IOException) {
        return DownloadResult.Failed("download failed for ${spec.id}/${file.name}: ${e.message}")
      }
      if (cancel.get()) return DownloadResult.Cancelled(doneBefore + written)
      if (written != file.bytes) {
        part.delete()
        return DownloadResult.ChecksumMismatch
      }
      if (digest.digest().joinToString("") { byte -> "%02x".format(byte) } != file.sha256) {
        part.delete()
        return DownloadResult.ChecksumMismatch
      }
      return promote(spec, file, dir, part)
    }
  }

  /** Moves a verified part into place and records its marker. */
  private fun promote(spec: ModelSpec, file: ModelFile, dir: File, part: File): DownloadResult {
    val target = File(dir, file.name)
    if (target.isFile) target.delete()
    try {
      try {
        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
      } catch (e: IOException) {
        if (!part.renameTo(target)) throw IOException("rename ${part.name} failed")
      }
    } catch (e: IOException) {
      return DownloadResult.Failed("install failed for ${spec.id}/${file.name}: ${e.message}")
    }
    writeMarker(dir, file, target)
    return DownloadResult.Installed
  }

  /**
   * T4 S4/D11 offline install from a user-picked file (no network): the
   * stream is hashed while copying and must match the catalog entry for
   * [name] exactly. R3-005: a size mismatch (over-long OR truncated, at
   * any point) is [DownloadResult.Failed] with a size reason, like the
   * network download path; [DownloadResult.ChecksumMismatch] is only for
   * same-size wrong bytes. Unknown names are rejected with
   * [DownloadResult.Failed].
   */
  fun installFromStream(id: String, name: String, input: InputStream): DownloadResult {
    val spec = specOf(id)
    val file = spec.files.find { it.name == name }
      ?: return DownloadResult.Failed("unknown file $name for model $id")
    if (!tryBegin(id)) return DownloadResult.Failed("busy")
    try {
      val dir = versionDir(spec)
      dir.mkdirs()
      val tmp = File(dir, "$name.install.tmp")
      val digest = MessageDigest.getInstance("SHA-256")
      var written = 0L
      try {
        FileOutputStream(tmp).use { out ->
          val buffer = ByteArray(8192)
          while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (written + read > 2 * file.bytes) {
              tmp.delete()
              return DownloadResult.Failed(
                "size exceeds twice the catalog size for ${spec.id}/${file.name}"
              )
            }
            out.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            written += read
          }
        }
      } catch (e: IOException) {
        tmp.delete()
        return DownloadResult.Failed("install failed for ${spec.id}/${file.name}: ${e.message}")
      }
      if (written != file.bytes) {
        tmp.delete()
        return DownloadResult.Failed(
          "size mismatch: got $written bytes, expected ${file.bytes} for ${spec.id}/${file.name}"
        )
      }
      if (digest.digest().joinToString("") { byte -> "%02x".format(byte) } != file.sha256
      ) {
        tmp.delete()
        return DownloadResult.ChecksumMismatch
      }
      val target = File(dir, file.name)
      if (target.isFile) target.delete()
      try {
        try {
          Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
          if (!tmp.renameTo(target)) throw IOException("rename ${tmp.name} failed")
        }
      } catch (e: IOException) {
        tmp.delete()
        return DownloadResult.Failed("install failed for ${spec.id}/${file.name}: ${e.message}")
      }
      writeMarker(dir, file, target)
      // R1: the stream verified (size+sha) — but only that. Run one
      // dummy inference before the swap; when the new weights do not
      // load, discard only this file and keep the superseded weights
      // plus any verified sibling active (T53: a load failure on the
      // completing file of a partial install never wipes the progress
      // so far; single-file callers observe the same outcome as before).
      val specLoadFailure = smokeCheck(spec)
      if (specLoadFailure != null) {
        discardFile(spec, file)
        return DownloadResult.Failed("new weights failed to load, keeping previous version: $specLoadFailure")
      }
      // T18 S6 atomic swap: verified + loads above; only now drop superseded weights.
      cleanupOldVersions(spec)
      return DownloadResult.Installed
    } finally {
      end(id)
    }
  }

  /**
   * T4 S4 removes every version under `<root>/<id>/`, including old
   * versions; true when anything was removed.
   */
  fun delete(id: String): Boolean {
    // Only catalog ids: an id from the UI must never reach outside the root.
    if (catalog.none { it.id == id }) return false
    if (synchronized(inFlight) { id in inFlight }) return false
    // T15 P2: drop the loaded ORT session first. `release` takes the
    // engine lock, so an in-flight inference finishes before the files
    // go away (instead of failing mid-load on deleted weights or
    // keeping a stale session alive until the 60 s idle release). The
    // Models screen then reports the real `{deleted}` outcome.
    try {
      OnnxEngine.release(id)
    } catch (_: Throwable) {
    }
    // Item 1: the OCR nets run under derived engine ids — drop both
    // too (a no-op pair of releases for every other model).
    try {
      OcrEngine.releaseSessions(id)
    } catch (_: Throwable) {
    }
    val dir = File(root, id)
    if (!dir.exists()) return false
    return dir.deleteRecursively()
  }

  /** T4 S4 disk use under [root], including `.part` files and old versions. */
  fun usageBytes(): Long {
    if (!root.isDirectory) return 0L
    var total = 0L
    root.walkTopDown().forEach { file ->
      if (file.isFile) total += file.length()
    }
    return total
  }

  /** T4 S4 catalog entries whose files are all installed and verified. */
  fun installed(): List<ModelSpec> =
    catalog.filter { status(it.id) is ModelStatus.Installed }
}
