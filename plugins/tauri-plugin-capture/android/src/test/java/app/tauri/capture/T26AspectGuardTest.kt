package app.tauri.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T26 S5/S6: aspect-guard RED-first fixtures (synthetic quads only, no
 * user photos). The failing geometry reproduces the AGN 1921 distortions
 * (00286 open spread squashed to 2.06, 00299 cover stretched to 0.42,
 * 00295/00290/00298 near-square) at the [EditMath] level.
 *
 * Guard contract (S6 "ante la duda, conservar"): the output size is
 * ALWAYS either today's projective size or today's null-estimate
 * fallback size — never a novel third value. On violent projective vs
 * edge disagreement the projective estimate is discarded in favour of
 * the stable edge fallback, unless the projective estimate snaps to
 * standard paper (then it stays). Degenerate quads (edge ratio beyond
 * anything in the 249 user quads) abstain via [AutoCorrect.acceptQuadAt].
 */
class T26AspectGuardTest {

  // Full-res device frame (S22 lot, 3060x4080).
  private val w = 3060
  private val h = 4080

  /** Python-00299-like rescue quad: proj ~0.29 vs edge ~0.565 (49 % off). */
  private val f299 = listOf(
    EditMath.NPoint(0.2541, 0.1939),
    EditMath.NPoint(0.6799, 0.1766),
    EditMath.NPoint(0.6753, 0.7285),
    EditMath.NPoint(0.2709, 0.7452)
  )

  /** JVM-00295 rescue quad: proj ~1.005 vs edge ~1.12 (10 % off). */
  private val f295 = listOf(
    EditMath.NPoint(0.0198, 0.1750),
    EditMath.NPoint(0.9764, 0.1923),
    EditMath.NPoint(0.9534, 0.8084),
    EditMath.NPoint(0.0918, 0.7747)
  )

  /** JVM-00286 hull quad: proj ~1.365 vs edge ~1.376 (agree, 0.8 %). */
  private val f286 = listOf(
    EditMath.NPoint(0.0638, 0.2594),
    EditMath.NPoint(0.8902, 0.2597),
    EditMath.NPoint(0.8840, 0.7101),
    EditMath.NPoint(0.0962, 0.6884)
  )

  /** JVM-00298 rescue quad: projective estimate is null, edge ~1.085. */
  private val f298 = listOf(
    EditMath.NPoint(0.0670, 0.2258),
    EditMath.NPoint(0.8976, 0.1909),
    EditMath.NPoint(0.8781, 0.7719),
    EditMath.NPoint(0.0743, 0.7753)
  )

  /** JVM-00290 containment quad: proj ~1.269 vs edge ~1.342 (5 % off). */
  private val f290 = listOf(
    EditMath.NPoint(0.0553, 0.2061),
    EditMath.NPoint(0.9348, 0.2206),
    EditMath.NPoint(0.9246, 0.7076),
    EditMath.NPoint(0.0657, 0.6905)
  )

  /**
   * Hull-mix wild quad (F286 with BR pulled up 0.2, the device-00286
   * class): proj ~2.96 vs edge ~1.82 (63 % off). Today's code warps it
   * to a 2529x855 sliver; the guard must fall back to 2529x1753.
   */
  private val wild = listOf(
    EditMath.NPoint(0.0638, 0.2594),
    EditMath.NPoint(0.8902, 0.2597),
    EditMath.NPoint(0.8840, 0.5101),
    EditMath.NPoint(0.0962, 0.6884)
  )

  /** Mild orientation flip (proj ~1.013 vs edge ~0.993, 1k square frame). */
  private val flipMild = listOf(
    EditMath.NPoint(0.2, 0.2),
    EditMath.NPoint(0.7989, 0.1922),
    EditMath.NPoint(0.8, 0.8),
    EditMath.NPoint(0.2, 0.8)
  )

  /** Tilted A4 fixture (existing): proj snaps to paper, edge 11 % off. */
  private val a4tilt = listOf(
    EditMath.NPoint(0.3769475955253341, 0.3639262889028854),
    EditMath.NPoint(0.5996114437352287, 0.35846532218972293),
    EditMath.NPoint(0.6102468604828234, 0.6219130947237376),
    EditMath.NPoint(0.4170650851203298, 0.6178395374723953)
  )

  @Test
  fun `wild projective estimate falls back to the edge size`() {
    val d = EditMath.quadAspectDecision(f299, w, h, null)
    assertEquals(EditMath.ASPECT_PATH_EDGE_DISAGREEMENT, d.path)
    // Today's code emits the squashed 653x2252 sliver (0.29 aspect).
    assertEquals(Pair(1305, 2252), EditMath.quadTargetSize(f299, w, h, null))
  }

  @Test
  fun `hull-mix explosion falls back to the edge size`() {
    val d = EditMath.quadAspectDecision(wild, w, h, null)
    assertEquals(EditMath.ASPECT_PATH_EDGE_DISAGREEMENT, d.path)
    // Today's code emits the 2529x855 sliver (device-00286 class).
    assertEquals(Pair(2529, 1753), EditMath.quadTargetSize(wild, w, h, null))
  }

  @Test
  fun `ten percent disagreement falls back to the edge size`() {
    val d = EditMath.quadAspectDecision(f295, w, h, null)
    assertEquals(EditMath.ASPECT_PATH_EDGE_DISAGREEMENT, d.path)
    // Today's code emits the near-square 2928x2913.
    assertEquals(Pair(2928, 2515), EditMath.quadTargetSize(f295, w, h, null))
  }

  @Test
  fun `sub-tolerance flip keeps the projective size`() {
    // A sub-tolerance orientation flip is NOT its own rule (measured:
    // firing there flips already-bad quads to the wrong side of 1.0).
    // Above-tolerance flips are caught by the disagreement gate.
    val d = EditMath.quadAspectDecision(flipMild, 1000, 1000, null)
    assertEquals(EditMath.ASPECT_PATH_PROJECTIVE, d.path)
    assertEquals(Pair(608, 601), EditMath.quadTargetSize(flipMild, 1000, 1000, null))
  }

  @Test
  fun `agreement keeps the projective snapped size`() {
    val d = EditMath.quadAspectDecision(f286, w, h, null)
    assertEquals(EditMath.ASPECT_PATH_PROJECTIVE, d.path)
    assertEquals(Pair(2529, 1788), EditMath.quadTargetSize(f286, w, h, null))
  }

  @Test
  fun `small disagreement keeps the projective snapped size`() {
    val d = EditMath.quadAspectDecision(f290, w, h, null)
    assertEquals(EditMath.ASPECT_PATH_PROJECTIVE, d.path)
    assertEquals(Pair(2692, 2080), EditMath.quadTargetSize(f290, w, h, null))
  }

  @Test
  fun `null estimate keeps the legacy max-edge fallback`() {
    val d = EditMath.quadAspectDecision(f298, w, h, null)
    assertEquals(EditMath.ASPECT_PATH_EDGE_NULL, d.path)
    assertEquals(Pair(2546, 2371), EditMath.quadTargetSize(f298, w, h, null))
  }

  @Test
  fun `snapping projective estimate survives the disagreement`() {
    // Proj ~0.707 (A5, snaps) vs edge ~0.799 (11 % off): the paper
    // snap arbitrates for the projective estimate, so the size stays
    // the legacy 186x264.
    val d = EditMath.quadAspectDecision(a4tilt, 1000, 1000, null)
    assertEquals(EditMath.ASPECT_PATH_PROJECTIVE, d.path)
    assertEquals(Pair(186, 264), EditMath.quadTargetSize(a4tilt, 1000, 1000, null))
  }

  @Test
  fun `guard flag off keeps the legacy wild size`() {
    // F299 with the guard disabled: today's squashed sliver (the wire
    // default for classic/manual warps keeps them byte-identical).
    assertEquals(
      Pair(653, 2252),
      EditMath.quadTargetSize(f299, w, h, null, ImageEdit.MAX_PIXELS, false)
    )
  }

  @Test
  fun `edge aspect is the stable mean of opposite sides`() {
    assertEquals(0.5652, EditMath.quadAspectEdge(f299, w, h)!!, 0.001)
    assertEquals(1.376, EditMath.quadAspectEdge(f286, w, h)!!, 0.002)
  }

  @Test
  fun `degenerate rail rejects extreme edge ratios only`() {
    // 940x220 at 1000x1000: ratio 4.27, area 0.207 (in-gate) -> degenerate.
    val thin = EditMath.rectToQuad(0.02, 0.39, 0.94, 0.22)
    assertTrue(EditMath.isDegenerateQuad(thin, 1000, 1000))
    // Ratio 3.9 with in-gate area stays plausible.
    val wide = EditMath.rectToQuad(0.05, 0.385, 0.9, 0.23)
    assertFalse(EditMath.isDegenerateQuad(wide, 1000, 1000))
    // The 249 user quads peak at 2.67: a 2.7-ratio quad is plausible.
    val gtLike = EditMath.rectToQuad(0.09, 0.35, 0.81, 0.3)
    assertFalse(EditMath.isDegenerateQuad(gtLike, 1000, 1000))
  }

  @Test
  fun `acceptQuadAt rejects degenerate geometry with image dims`() {
    val thin = EditMath.rectToQuad(0.02, 0.39, 0.94, 0.22)
    // The classic gate alone accepts it (convex, sane angles, in area).
    assertTrue(AutoCorrect.acceptQuad(CornerDetect.SuggestResult(thin, 0.9)))
    // The T26 rail abstains with S6 ("ante la duda, conservar").
    assertFalse(AutoCorrect.acceptQuadAt(CornerDetect.SuggestResult(thin, 0.9), 1000, 1000))
    // A healthy quad passes both.
    assertTrue(AutoCorrect.acceptQuadAt(CornerDetect.SuggestResult(f286, 0.9), w, h))
  }

  @Test
  fun `correct records the aspect decision on rescue`() {
    // Uniform gray: classic finds nothing; the stub model returns the
    // wild F299-like quad with high confidence (v4 L5 rescue gate).
    val side = 160
    val gray = IntArray(side * side) { -0x777778 }
    val model = AutoCorrect.CornerModel { _, _, _ ->
      AutoCorrect.CornerGuess(f299, 0.85, "docquadnet-256", "cb76c2f", "x".repeat(64))
    }
    val policy = AutoCorrect.CropPolicy.fromLevel(5, "cb76c2f")
    val r = AutoCorrect.correct(gray, side, side, null, null, 0, 0, null, model, policy)
    assertEquals(AutoCorrect.CORNER_SOURCE_RESCUE, r.cornerSource)
    assertEquals(EditMath.ASPECT_PATH_EDGE_DISAGREEMENT, r.aspectDecision)
    assertTrue(AutoCorrect.describe(r).contains("aspectDecision=edge-disagreement"))
  }
}
