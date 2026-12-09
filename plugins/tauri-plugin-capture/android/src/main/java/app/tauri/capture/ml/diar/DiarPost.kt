package app.tauri.capture.ml.diar

import kotlin.math.roundToInt

/** One diarization segment in seconds (raw pipeline output). */
data class DiarRawSegment(val startSec: Float, val endSec: Float, val speaker: Int)

/**
 * T3 S4: segmentation post-processing ported from sherpa-onnx v2.0.3
 * `offline-speaker-diarization-pyannote-impl.h`.
 *
 * - [powersetMapping]: pyannote powerset encoding for 3 speakers and
 *   up to 2 simultaneous speakers (7 classes).
 * - [toMultiLabel]: per-frame argmax (first max wins, like Eigen
 *   `maxCoeff`) mapped through the powerset table.
 * - [speakersPerFrame]: window-averaged speaker activity rounded to
 *   the nearest count (pyannote `diarization.py` aggregation).
 * - [chunkSpeakerIntervals]: per (chunk, local speaker) non-overlap
 *   active runs as sample intervals (frames with >= [minFrames]
 *   active frames; the trailing open run ends at `numFrames - 1`,
 *   exactly like sherpa).
 * - [relabel]: copies local-speaker frames into global cluster
 *   columns via the (chunk, speaker) -> cluster map.
 * - [speakerCounts]: vote accumulation across overlapping windows,
 *   trimmed to `numSamples / rfShift` rows when the last chunk was
 *   partial (zero-padded).
 * - [finalizeLabels]: top-k voted speakers per frame (vote ties go
 *   to the lowest speaker index; deterministic).
 * - [buildSegments]: frame runs to (start, end) seconds with the
 *   receptive-field scale/offset, gap merging below
 *   [minDurationOff] and dropping runs of at most [minDurationOn].
 * - [trimOneChunk]: the single-chunk special case (short audio never
 *   trims: `(n - window) % shift` is never positive there).
 *
 * All integer math mirrors C++ int32 (truncation, truncated `%`).
 * Pure Kotlin, deterministic.
 */
object DiarPost {

  fun powersetMapping(numClasses: Int = 7, numSpeakers: Int = 3, maxPowerset: Int = 2): Array<IntArray> {
    val m = Array(numClasses) { IntArray(numSpeakers) }
    var k = 1
    for (i in 1..maxPowerset) {
      if (i == 1) {
        for (j in 0 until numSpeakers) {
          m[k][j] = 1
          k++
        }
      } else if (i == 2) {
        for (j in 0 until numSpeakers) {
          for (h in j + 1 until numSpeakers) {
            m[k][j] = 1
            m[k][h] = 1
            k++
          }
        }
      }
    }
    return m
  }

  fun toMultiLabel(frames: Array<FloatArray>, mapping: Array<IntArray>): Array<IntArray> {
    return Array(frames.size) { r ->
      val row = frames[r]
      var best = 0
      for (c in 1 until row.size) {
        if (row[c] > row[best]) best = c
      }
      mapping[best].copyOf()
    }
  }

  fun speakersPerFrame(
    labels: List<Array<IntArray>>,
    windowSize: Int,
    windowShift: Int,
    rfShift: Int
  ): IntArray {
    val numChunks = labels.size
    val numFrames = (windowSize + (numChunks - 1) * windowShift) / rfShift + 1
    val count = FloatArray(numFrames)
    val weight = FloatArray(numFrames)
    for (i in labels.indices) {
      val start = ((i.toFloat() * windowShift / rfShift).roundToInt())
      val rows = labels[i]
      for (r in rows.indices) {
        val f = start + r
        if (f >= numFrames) break
        var s = 0
        for (v in rows[r]) s += v
        count[f] += s.toFloat()
        weight[f] += 1.0f
      }
    }
    return IntArray(numFrames) { f -> ((count[f] / (weight[f] + 1e-12f)) + 0.5f).toInt() }
  }

  fun chunkSpeakerIntervals(
    labels: List<Array<IntArray>>,
    windowSize: Int,
    windowShift: Int,
    numSpeakers: Int,
    minFrames: Int = 10
  ): Pair<List<Pair<Int, Int>>, List<List<Pair<Int, Int>>>> {
    val pairs = mutableListOf<Pair<Int, Int>>()
    val intervals = mutableListOf<List<Pair<Int, Int>>>()
    var chunkIndex = 0
    for (label in labels) {
      val numFrames = label.size
      val sampleOffset = chunkIndex * windowShift
      for (speaker in 0 until numSpeakers) {
        var active = 0
        for (r in 0 until numFrames) {
          // ExcludeOverlap: drop frames with 2+ active speakers.
          var s = 0
          for (v in label[r]) s += v
          if (s < 2 && label[r][speaker] != 0) active++
        }
        if (active < minFrames) continue
        val runs = mutableListOf<Pair<Int, Int>>()
        var isActive = false
        var startIndex = 0
        for (k in 0 until numFrames) {
          var s = 0
          for (v in label[k]) s += v
          val on = s < 2 && label[k][speaker] != 0
          if (on) {
            if (!isActive) {
              isActive = true
              startIndex = k
            }
          } else if (isActive) {
            isActive = false
            val startSamples = (startIndex.toFloat() / numFrames * windowSize + sampleOffset).toInt()
            val endSamples = (k.toFloat() / numFrames * windowSize + sampleOffset).toInt()
            runs.add(Pair(startSamples, endSamples))
          }
        }
        if (isActive) {
          val startSamples = (startIndex.toFloat() / numFrames * windowSize + sampleOffset).toInt()
          val endSamples = ((numFrames - 1).toFloat() / numFrames * windowSize + sampleOffset).toInt()
          runs.add(Pair(startSamples, endSamples))
        }
        pairs.add(Pair(chunkIndex, speaker))
        intervals.add(runs)
      }
      chunkIndex++
    }
    return Pair(pairs, intervals)
  }

  fun relabel(
    labels: List<Array<IntArray>>,
    numClusters: Int,
    mapping: Map<Pair<Int, Int>, Int>
  ): List<Array<IntArray>> {
    val out = mutableListOf<Array<IntArray>>()
    var chunkIndex = 0
    for (label in labels) {
      if (label.isEmpty()) {
        out.add(Array(0) { IntArray(numClusters) })
        chunkIndex++
        continue
      }
      val cols = label[0].size
      val relabeled = Array(label.size) { IntArray(numClusters) }
      for (speaker in 0 until cols) {
        val global = mapping[Pair(chunkIndex, speaker)] ?: continue
        if (global < 0 || global >= numClusters) continue
        for (k in label.indices) {
          if (label[k][speaker] == 1) relabeled[k][global] = 1
        }
      }
      out.add(relabeled)
      chunkIndex++
    }
    return out
  }

  fun speakerCounts(
    labels: List<Array<IntArray>>,
    numSamples: Int,
    windowSize: Int,
    windowShift: Int,
    rfShift: Int
  ): Array<IntArray> {
    val numChunks = labels.size
    val cols = labels[0][0].size
    val numFrames = (windowSize + (numChunks - 1) * windowShift) / rfShift + 1
    val count = Array(numFrames) { IntArray(cols) }
    for (i in labels.indices) {
      val start = ((i.toFloat() * windowShift / rfShift).roundToInt())
      val rows = labels[i]
      for (r in rows.indices) {
        val f = start + r
        if (f >= numFrames) break
        for (c in 0 until cols) count[f][c] += rows[r][c]
      }
    }
    val hasLastChunk = ((numSamples - windowSize) % windowShift) > 0
    if (!hasLastChunk) return count
    var lastFrame = numSamples / rfShift
    if (lastFrame >= count.size) lastFrame = count.size - 1
    return count.copyOfRange(0, lastFrame + 1)
  }

  fun finalizeLabels(counts: Array<IntArray>, speakersPerFrame: IntArray): Array<IntArray> {
    val out = Array(counts.size) { IntArray(if (counts.isEmpty()) 0 else counts[0].size) }
    for (i in counts.indices) {
      val k = if (i < speakersPerFrame.size) speakersPerFrame[i] else 0
      if (k == 0) continue
      val top = topkIndex(counts[i], k)
      for (m in top) out[i][m] = 1
    }
    return out
  }

  /**
   * Lowest-index-first top-k (deterministic). sherpa's
   * `partial_sort` may order exact vote ties differently; the
   * end-to-end DER parity test covers the difference.
   */
  private fun topkIndex(row: IntArray, k: Int): List<Int> {
    return row.indices.sortedWith(compareByDescending<Int> { row[it] }.thenBy { it }).take(k)
  }

  fun buildSegments(
    finalLabels: Array<IntArray>,
    rfShift: Int,
    rfSize: Int,
    sampleRate: Int,
    minDurationOn: Float,
    minDurationOff: Float
  ): List<DiarRawSegment> {
    if (finalLabels.isEmpty()) return emptyList()
    val numSpeakers = finalLabels[0].size
    val numFrames = finalLabels.size
    val scale = rfShift.toFloat() / sampleRate
    val offset = 0.5f * rfSize / sampleRate
    val out = mutableListOf<DiarRawSegment>()
    for (speaker in 0 until numSpeakers) {
      val runs = mutableListOf<DiarRawSegment>()
      var isActive = finalLabels[0][speaker] > 0
      var startIndex = if (isActive) 0 else -1
      for (f in 1 until numFrames) {
        if (isActive) {
          if (finalLabels[f][speaker] == 0) {
            runs.add(DiarRawSegment(startIndex * scale + offset, f * scale + offset, speaker))
            isActive = false
          }
        } else if (finalLabels[f][speaker] == 1) {
          isActive = true
          startIndex = f
        }
      }
      if (isActive) {
        runs.add(DiarRawSegment(startIndex * scale + offset, (numFrames - 1) * scale + offset, speaker))
      }
      mergeSegments(runs, minDurationOff)
      for (seg in runs) {
        if (seg.endSec - seg.startSec > minDurationOn) out.add(seg)
      }
    }
    return out
  }

  private fun mergeSegments(segments: MutableList<DiarRawSegment>, minDurationOff: Float) {
    var changed = true
    while (changed) {
      changed = false
      var i = 0
      while (i < segments.size - 1) {
        val a = segments[i]
        val b = segments[i + 1]
        if (a.endSec < b.startSec && a.endSec + minDurationOff >= b.startSec) {
          segments[i] = DiarRawSegment(a.startSec, b.endSec, a.speaker)
          segments.removeAt(i + 1)
          changed = true
          break
        }
        i++
      }
    }
  }

  fun trimOneChunk(
    labels: Array<IntArray>,
    numSamples: Int,
    windowSize: Int,
    windowShift: Int,
    rfShift: Int
  ): Array<IntArray> {
    val hasLastChunk = ((numSamples - windowSize) % windowShift) > 0
    if (!hasLastChunk) return labels
    val keep = minOf(numSamples / rfShift, labels.size)
    return labels.copyOfRange(0, keep)
  }
}
