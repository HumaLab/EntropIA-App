package app.tauri.capture.ml.diar

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T3 S4/S8: post-processing of the pyannote segmentation ported from
 * sherpa-onnx v2.0.3 `offline-speaker-diarization-pyannote-impl.h`:
 * powerset to multilabel conversion, per-chunk local speakers,
 * embedding sample intervals, relabeling, label aggregation,
 * min_duration_on/off filtering and the one-chunk special case.
 * Expectations below are hand-computed from the C++ source.
 */
class DiarPostTest {

  @Test
  fun `powerset mapping matches pyannote for 3 speakers and pairs`() {
    val m = DiarPost.powersetMapping(numClasses = 7, numSpeakers = 3, maxPowerset = 2)
    val want = arrayOf(
      intArrayOf(0, 0, 0),
      intArrayOf(1, 0, 0),
      intArrayOf(0, 1, 0),
      intArrayOf(0, 0, 1),
      intArrayOf(1, 1, 0),
      intArrayOf(1, 0, 1),
      intArrayOf(0, 1, 1)
    )
    assertEquals(7, m.size)
    for (r in want.indices) assertArrayEquals("row $r", want[r], m[r])
  }

  @Test
  fun `multilabel takes the argmax row with first-max ties`() {
    val mapping = DiarPost.powersetMapping()
    val frames = arrayOf(
      floatArrayOf(0.05f, 0.8f, 0.05f, 0.02f, 0.03f, 0.02f, 0.03f), // class 1
      floatArrayOf(0.9f, 0.02f, 0.02f, 0.02f, 0.01f, 0.01f, 0.02f), // class 0: silence
      floatArrayOf(0.1f, 0.1f, 0.1f, 0.1f, 0.6f, 0.05f, 0.05f), // class 4: speakers 0+1
      floatArrayOf(0.5f, 0.5f, 0f, 0f, 0f, 0f, 0f) // tie -> first max -> class 0
    )
    val got = DiarPost.toMultiLabel(frames, mapping)
    assertArrayEquals(intArrayOf(1, 0, 0), got[0])
    assertArrayEquals(intArrayOf(0, 0, 0), got[1])
    assertArrayEquals(intArrayOf(1, 1, 0), got[2])
    assertArrayEquals(intArrayOf(0, 0, 0), got[3])
  }

  // windowSize=160, windowShift=16, rfShift=27, R=3 rows per chunk.
  private val tinyChunk0 = arrayOf(intArrayOf(1, 0), intArrayOf(1, 1), intArrayOf(0, 0))
  private val tinyChunk1 = arrayOf(intArrayOf(0, 1), intArrayOf(1, 0), intArrayOf(0, 0))

  @Test
  fun `speakers per frame averages overlapping windows`() {
    // start0=0 covers f0..f2; start1=round(16/27)=1 covers f1..f3;
    // num_frames=(160+16)/27+1=7. counts: f0=1,f1=2+1,f2=0+1,f3=0.
    val got = DiarPost.speakersPerFrame(listOf(tinyChunk0, tinyChunk1), 160, 16, 27)
    assertArrayEquals(intArrayOf(1, 2, 1, 0, 0, 0, 0), got)
  }

  @Test
  fun `chunk speaker intervals use frame fractions of the window`() {
    // Overlap frames are excluded first: chunk0 row1 [1,1] is dropped.
    val (pairs, intervals) = DiarPost.chunkSpeakerIntervals(
      listOf(tinyChunk0, tinyChunk1), 160, 16, numSpeakers = 2, minFrames = 1
    )
    assertEquals(
      listOf(Pair(0, 0), Pair(1, 0), Pair(1, 1)),
      pairs
    )
    // (0,0): frames [1,0,0]/3 of window 160 -> (0, 53).
    assertEquals(listOf(Pair(0, 53)), intervals[0])
    // (1,0): frames [0,1,0]/3 offset 16 -> (69, 122).
    assertEquals(listOf(Pair(69, 122)), intervals[1])
    // (1,1): frames [1,0,0]/3 offset 16 -> (16, 69).
    assertEquals(listOf(Pair(16, 69)), intervals[2])
  }

  @Test
  fun `trailing active run ends at the last frame index`() {
    // sherpa uses (num_frames-1) for a run that never closes.
    val labels = listOf(arrayOf(intArrayOf(0, 0), intArrayOf(1, 0)))
    val (pairs, intervals) = DiarPost.chunkSpeakerIntervals(
      labels, 160, 16, numSpeakers = 2, minFrames = 1
    )
    assertEquals(listOf(Pair(0, 0)), pairs)
    assertEquals(listOf(listOf(Pair(80, 80))), intervals)
  }

  @Test
  fun `short local speakers are skipped`() {
    val (pairs, _) = DiarPost.chunkSpeakerIntervals(
      listOf(tinyChunk0, tinyChunk1), 160, 16, numSpeakers = 2, minFrames = 10
    )
    assertTrue(pairs.isEmpty())
  }

  @Test
  fun `relabel copies local frames into global cluster columns`() {
    val mapping = mapOf(Pair(0, 0) to 1, Pair(1, 0) to 0, Pair(1, 1) to 1)
    // Note: relabel copies every active frame including overlaps
    // (chunk0 row1 is [1,1]), exactly like sherpa's ReLabel.
    val got = DiarPost.relabel(listOf(tinyChunk0, tinyChunk1), 2, mapping)
    assertArrayEquals(intArrayOf(0, 1), got[0][0])
    assertArrayEquals(intArrayOf(0, 1), got[0][1])
    assertArrayEquals(intArrayOf(0, 0), got[0][2])
    assertArrayEquals(intArrayOf(0, 1), got[1][0])
    assertArrayEquals(intArrayOf(1, 0), got[1][1])
    assertArrayEquals(intArrayOf(0, 0), got[1][2])
  }

  @Test
  fun `speaker counts accumulate and trim the padded tail`() {
    // chunk0 row1 keeps [0,1]: relabel copies overlap frames too.
    val relabeled = listOf(
      arrayOf(intArrayOf(0, 1), intArrayOf(0, 1), intArrayOf(0, 0)),
      arrayOf(intArrayOf(0, 1), intArrayOf(1, 0), intArrayOf(0, 0))
    )
    // n=161: has_last_chunk ((161-160)%16=1>0); last_frame=161/27=5 -> 6 rows.
    val got = DiarPost.speakerCounts(relabeled, 161, 160, 16, 27)
    assertEquals(6, got.size)
    assertArrayEquals(intArrayOf(0, 1), got[0])
    assertArrayEquals(intArrayOf(0, 2), got[1])
    assertArrayEquals(intArrayOf(1, 0), got[2])
    assertArrayEquals(intArrayOf(0, 0), got[3])
    assertArrayEquals(intArrayOf(0, 0), got[4])
    assertArrayEquals(intArrayOf(0, 0), got[5])
  }

  @Test
  fun `finalize keeps the top-k voted speakers per frame`() {
    val counts = arrayOf(
      intArrayOf(0, 1), intArrayOf(0, 2), intArrayOf(1, 0),
      intArrayOf(0, 0), intArrayOf(0, 0), intArrayOf(0, 0)
    )
    // k=2 on [0,2] keeps both speakers: [1,1].
    val got = DiarPost.finalizeLabels(counts, intArrayOf(1, 2, 1, 0, 0, 0))
    assertArrayEquals(intArrayOf(0, 1), got[0])
    assertArrayEquals(intArrayOf(1, 1), got[1])
    assertArrayEquals(intArrayOf(1, 0), got[2])
    for (r in 3..5) assertArrayEquals(intArrayOf(0, 0), got[r])
  }

  @Test
  fun `finalize breaks vote ties by lowest speaker index`() {
    // Deterministic choice; end-to-end parity with sherpa is covered by DER.
    val got = DiarPost.finalizeLabels(arrayOf(intArrayOf(2, 2)), intArrayOf(1))
    assertArrayEquals(intArrayOf(1, 0), got[0])
  }

  // scale=1600/16000=0.1 s/frame, offset=0.5*1600/16000=0.05 s.
  private fun col(vararg bits: Int) = Array(bits.size) { r -> intArrayOf(bits[r]) }

  @Test
  fun `segments merge across gaps shorter than min-duration-off`() {
    val labels = col(1, 1, 1, 1, 1, 0, 1, 1, 1, 1, 1)
    val got = DiarPost.buildSegments(labels, 1600, 1600, 16000, 0.3f, 0.5f)
    assertEquals(1, got.size)
    assertEquals(0.05f, got[0].startSec, 1e-6f)
    assertEquals(1.05f, got[0].endSec, 1e-6f)
    assertEquals(0, got[0].speaker)
  }

  @Test
  fun `segments stay split across longer gaps`() {
    val labels = col(1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1)
    val got = DiarPost.buildSegments(labels, 1600, 1600, 16000, 0.3f, 0.5f)
    assertEquals(2, got.size)
    assertEquals(0.55f, got[0].endSec, 1e-6f)
    assertEquals(1.15f, got[1].startSec, 1e-6f)
    assertEquals(1.55f, got[1].endSec, 1e-6f)
  }

  @Test
  fun `segments at most min-duration-on are dropped`() {
    val labels = col(1, 1)
    val got = DiarPost.buildSegments(labels, 1600, 1600, 16000, 0.3f, 0.5f)
    assertTrue(got.isEmpty())
  }

  @Test
  fun `one-chunk short audio never trims`() {
    // (100000-160000)%16000 is negative in C++/Kotlin: no trim, full rows.
    val labels = arrayOf(intArrayOf(1, 0, 0), intArrayOf(0, 1, 0))
    val got = DiarPost.trimOneChunk(labels, 100000, 160000, 16000, 270)
    assertEquals(2, got.size)
    assertArrayEquals(intArrayOf(1, 0, 0), got[0])
  }
}
