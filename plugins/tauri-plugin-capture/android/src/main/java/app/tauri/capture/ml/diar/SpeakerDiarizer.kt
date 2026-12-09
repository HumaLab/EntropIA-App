package app.tauri.capture.ml.diar

import app.tauri.capture.ml.OnnxEngine
import java.io.File
import kotlin.math.roundToLong

/**
 * T3 S4/S8: offline speaker diarization (pyannote segmentation 3.0 +
 * WeSpeaker ResNet34 + agglomerative clustering at distance 0.65),
 * ported from sherpa-onnx v2.0.3
 * `offline-speaker-diarization-pyannote-impl.h` onto the app's
 * [OnnxEngine] (ORT 1.32.0, CPU).
 *
 * - Input is 16 kHz mono float PCM supplied as a re-readable
 *   [PcmSource]: a whole interview (~230 MB/h as float) is never held
 *   in memory (clustering keeps one condensed float matrix per block of
 *   up to 4000 pairs, ~32 MB); segmentation windows stream through one 10 s buffer
 *   and each (chunk, local speaker) interval is read on demand.
 * - Windows: 10 s (160000 samples) every 1 s (16000), last partial
 *   window zero-padded; segmentation output `[1, R, 7]` argmaxed
 *   through the powerset table.
 * - Embeddings: [DiarFbank.normalizedFrames] over the concatenated
 *   clipped intervals of each pair, `[1, T, 80]` in, 256-dim out;
 *   NaN or too-short embeddings are skipped (sherpa aborts on the
 *   too-short case, which never happens past the 10-frame filter;
 *   skipping keeps the app alive where sherpa would crash).
 * - Clustering: known speaker count cuts to that many clusters,
 *   otherwise threshold [threshold] (default 0.65, the bench choice);
 *   embeddings below 20 % of the window as clean speech join the
 *   closest centroid.
 * - Output: segments in ms sorted by start, after the 0.3 s minimum
 *   duration and 0.5 s gap merging.
 *
 * Progress reports the `segmentation` windows then the `embedding`
 * pairs; [isCancelled] is checked between windows and pairs and
 * yields `Err("cancelled")`. Never throws: every failure (bad input,
 * missing runtime, model or inference error, cancellation) is an
 * [Outcome.Err].
 */
interface PcmSource {
  /** Total samples available (16 kHz mono float). */
  val lengthSamples: Int

  /**
   * Samples in `[offsetSamples, offsetSamples + count)` clamped to
   * the source length; shorter (never longer) than requested past
   * the end. Must be re-readable: the pipeline scans windows and
   * intervals in several passes.
   */
  fun read(offsetSamples: Int, count: Int): FloatArray
}

/** One diarized turn: `[startMs, endMs)` attributed to [speaker]. */
data class DiarSegment(val startMs: Long, val endMs: Long, val speaker: Int)

object SpeakerDiarizer {

  const val SAMPLE_RATE = 16000

  /** Segmentation window (10 s) and shift (1 s) in samples. */
  const val SEG_WINDOW = 160000
  const val SEG_SHIFT = 16000

  const val SEG_MODEL_ID = "diar-seg"
  const val EMB_MODEL_ID = "diar-emb"
  const val SEG_INPUT = "x"
  const val SEG_OUTPUT = "y"
  const val EMB_INPUT = "feats"
  const val EMB_OUTPUT = "embs"

  const val NUM_CLASSES = 7
  const val NUM_LOCAL_SPEAKERS = 3

  const val RF_SHIFT = 270
  const val RF_SIZE = 991
  const val EMB_DIM = 80
  const val EMB_OUT_DIM = 256

  const val MIN_ACTIVE_RATIO = 0.2f
  const val MIN_DURATION_ON = 0.3f
  const val MIN_DURATION_OFF = 0.5f
  const val DEFAULT_THRESHOLD = 0.65f

  sealed interface Outcome {
    data class Ok(val value: List<DiarSegment>) : Outcome
    data class Err(val reason: String) : Outcome
  }

  fun diarize(
    segModel: File,
    segSha256: String,
    embModel: File,
    embSha256: String,
    source: PcmSource,
    sampleRate: Int = SAMPLE_RATE,
    numSpeakers: Int? = null,
    threshold: Float = DEFAULT_THRESHOLD,
    onProgress: ((phase: String, done: Int, total: Int) -> Unit)? = null,
    isCancelled: (() -> Boolean)? = null
  ): Outcome {
    try {
      if (sampleRate != SAMPLE_RATE) {
        return Outcome.Err("only 16 kHz mono PCM is supported, got $sampleRate Hz")
      }
      val n = source.lengthSamples
      if (n <= 0) return Outcome.Ok(emptyList())
      if (isCancelled?.invoke() == true) return Outcome.Err("cancelled")

      val mapping = DiarPost.powersetMapping(NUM_CLASSES, NUM_LOCAL_SPEAKERS, 2)
      val labels = mutableListOf<Array<IntArray>>()
      if (n <= SEG_WINDOW) {
        val window = readWindow(source, 0, SEG_WINDOW, n)
        val frames = runSegmentation(segModel, segSha256, window)
          ?: return Outcome.Err("segmentation inference failed")
        labels.add(DiarPost.toMultiLabel(frames, mapping))
        onProgress?.invoke("segmentation", 1, 1)
      } else {
        val numChunks = (n - SEG_WINDOW) / SEG_SHIFT + 1
        val hasLast = ((n - SEG_WINDOW) % SEG_SHIFT) > 0
        val total = numChunks + if (hasLast) 1 else 0
        var offset = 0
        for (w in 0 until numChunks) {
          if (isCancelled?.invoke() == true) return Outcome.Err("cancelled")
          val window = readWindow(source, offset, SEG_WINDOW, n)
          val frames = runSegmentation(segModel, segSha256, window)
            ?: return Outcome.Err("segmentation inference failed at window $w")
          labels.add(DiarPost.toMultiLabel(frames, mapping))
          offset += SEG_SHIFT
          onProgress?.invoke("segmentation", w + 1, total)
        }
        if (hasLast) {
          if (isCancelled?.invoke() == true) return Outcome.Err("cancelled")
          val window = readWindow(source, offset, SEG_WINDOW, n)
          val frames = runSegmentation(segModel, segSha256, window)
            ?: return Outcome.Err("segmentation inference failed at last window")
          labels.add(DiarPost.toMultiLabel(frames, mapping))
          onProgress?.invoke("segmentation", total, total)
        }
      }

      if (labels.size == 1) {
        val trimmed = DiarPost.trimOneChunk(labels[0], n, SEG_WINDOW, SEG_SHIFT, RF_SHIFT)
        return Outcome.Ok(toMs(DiarPost.buildSegments(
          trimmed, RF_SHIFT, RF_SIZE, SAMPLE_RATE, MIN_DURATION_ON, MIN_DURATION_OFF
        )))
      }

      val speakersPerFrame = DiarPost.speakersPerFrame(labels, SEG_WINDOW, SEG_SHIFT, RF_SHIFT)
      if (speakersPerFrame.all { it == 0 }) return Outcome.Ok(emptyList())

      val (pairs, intervals) = DiarPost.chunkSpeakerIntervals(
        labels, SEG_WINDOW, SEG_SHIFT, NUM_LOCAL_SPEAKERS
      )
      val keptPairs = mutableListOf<Pair<Int, Int>>()
      val keptCounts = mutableListOf<Int>()
      val embeddings = mutableListOf<FloatArray>()
      for (idx in pairs.indices) {
        if (isCancelled?.invoke() == true) return Outcome.Err("cancelled")
        val concat = readIntervals(source, intervals[idx], n)
        val cleanSamples = concat.size
        val feats = DiarFbank.normalizedFrames(concat)
        if (feats.isEmpty()) {
          // Too few samples for one fbank frame: sherpa aborts here;
          // skip the pair instead (only reachable past the 10-frame
          // filter via end-clipping).
          onProgress?.invoke("embedding", idx + 1, pairs.size)
          continue
        }
        val emb = runEmbedding(embModel, embSha256, feats)
          ?: return Outcome.Err("embedding inference failed at pair $idx")
        if (emb.any { it.isNaN() }) {
          onProgress?.invoke("embedding", idx + 1, pairs.size)
          continue
        }
        keptPairs.add(pairs[idx])
        keptCounts.add(cleanSamples)
        embeddings.add(emb)
        onProgress?.invoke("embedding", idx + 1, pairs.size)
      }
      if (embeddings.isEmpty()) return Outcome.Ok(emptyList())

      val known = if (numSpeakers != null && numSpeakers > 0) numSpeakers else -1
      val clusterLabels = try {
        if (known > 0) DiarCluster.cluster(embeddings.toTypedArray(), known, threshold, isCancelled, { d, t -> onProgress?.invoke("clustering", d, t) })
        else DiarCluster.clusterPartial(embeddings.toTypedArray(), keptCounts.toIntArray(), (MIN_ACTIVE_RATIO * SEG_WINDOW).toInt(), -1, threshold, isCancelled, { d, t -> onProgress?.invoke("clustering", d, t) })
      } catch (e: DiarCluster.Cancelled) {
        return Outcome.Err("cancelled")
      }
      val maxCluster = clusterLabels.maxOrNull() ?: return Outcome.Ok(emptyList())
      val chunkToCluster = keptPairs.zip(clusterLabels.asList()).toMap()
      val relabeled = DiarPost.relabel(labels, maxCluster + 1, chunkToCluster)
      val counts = DiarPost.speakerCounts(relabeled, n, SEG_WINDOW, SEG_SHIFT, RF_SHIFT)
      val final = DiarPost.finalizeLabels(counts, speakersPerFrame)
      return Outcome.Ok(toMs(DiarPost.buildSegments(
        final, RF_SHIFT, RF_SIZE, SAMPLE_RATE, MIN_DURATION_ON, MIN_DURATION_OFF
      )))
    } catch (t: Throwable) {
      return Outcome.Err("diarize failed: ${t.message}")
    }
  }

  private fun toMs(raw: List<DiarRawSegment>): List<DiarSegment> {
    return raw.map {
      DiarSegment(
        (it.startSec * 1000).roundToLong(),
        (it.endSec * 1000).roundToLong(),
        it.speaker
      )
    }.filter { it.endMs > it.startMs }
      .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.speaker }))
  }

  private fun readWindow(source: PcmSource, offset: Int, size: Int, n: Int): FloatArray {
    val buf = FloatArray(size)
    if (offset >= n) return buf
    val avail = minOf(size, n - offset)
    val got = source.read(offset, avail)
    got.copyInto(buf, 0, 0, minOf(got.size, avail))
    return buf
  }

  private fun readIntervals(
    source: PcmSource,
    intervals: List<Pair<Int, Int>>,
    n: Int
  ): FloatArray {
    var total = 0
    for ((s, e) in intervals) {
      val end = minOf(e, n)
      if (end > s) total += end - s
    }
    val out = FloatArray(total)
    var pos = 0
    for ((s, e) in intervals) {
      val end = minOf(e, n)
      if (end > s) {
        val got = source.read(s, end - s)
        val take = minOf(got.size, end - s)
        got.copyInto(out, pos, 0, take)
        pos += take
      }
    }
    // A short source.read is a contract breach; shrink honestly.
    return if (pos == total) out else out.copyOf(pos)
  }

  private fun runSegmentation(model: File, sha: String, window: FloatArray): Array<FloatArray>? {
    val out = OnnxEngine.infer(
      modelId = SEG_MODEL_ID,
      modelFile = model,
      expectedSha256 = sha,
      inputs = listOf(OnnxEngine.TensorInput(SEG_INPUT, window, longArrayOf(1, 1, SEG_WINDOW.toLong()))),
      outputNames = listOf(SEG_OUTPUT)
    )
    val ok = out as? OnnxEngine.Outcome.Ok ?: return null
    val t = ok.value.firstOrNull() ?: return null
    if (t.shape.size != 3 || t.shape[0] != 1L || t.shape[2] != NUM_CLASSES.toLong()) return null
    val rows = t.shape[1].toInt()
    if (rows <= 0 || t.data.size != rows * NUM_CLASSES) return null
    return Array(rows) { r -> t.data.copyOfRange(r * NUM_CLASSES, (r + 1) * NUM_CLASSES) }
  }

  private fun runEmbedding(model: File, sha: String, feats: Array<FloatArray>): FloatArray? {
    val frames = feats.size
    val flat = FloatArray(frames * EMB_DIM)
    for (r in feats.indices) feats[r].copyInto(flat, r * EMB_DIM)
    val out = OnnxEngine.infer(
      modelId = EMB_MODEL_ID,
      modelFile = model,
      expectedSha256 = sha,
      inputs = listOf(OnnxEngine.TensorInput(EMB_INPUT, flat, longArrayOf(1, frames.toLong(), EMB_DIM.toLong()))),
      outputNames = listOf(EMB_OUTPUT)
    )
    val ok = out as? OnnxEngine.Outcome.Ok ?: return null
    val t = ok.value.firstOrNull() ?: return null
    if (t.data.size < EMB_OUT_DIM) return null
    return t.data.copyOf(EMB_OUT_DIM)
  }
}
