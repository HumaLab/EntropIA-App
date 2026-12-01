package app.tauri.capture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import app.tauri.capture.raster.BlackWhite
import app.tauri.capture.raster.Enhance
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Filter for the EDITED output only (T8 S6a): `ORIGINAL` leaves the pixels
 * exactly as the pre-filter pipeline produced them (the default, and the
 * only option for photos); `ENHANCED` lifts the paper and the ink;
 * `BW` binarizes to pure black and white. The original file is never
 * touched: the filter runs on the edited bitmap before it is encoded.
 * The wire values are `original | enhanced | bw`.
 */
enum class EditFilter(val wire: String, val isOriginal: Boolean) {
  ORIGINAL("original", true),
  ENHANCED("enhanced", false),
  BW("bw", false);

  companion object {
    /** Missing (null) means ORIGINAL; anything else unknown is rejected. */
    fun parse(value: String?): EditFilter {
      if (value == null) return ORIGINAL
      return when (value) {
        "original" -> ORIGINAL
        "enhanced" -> ENHANCED
        "bw" -> BW
        else -> throw ImageEdit.EditFailure("Filtro no válido: $value")
      }
    }
  }
}

/**
 * Pure crop-corner math for the page editor (T3, S2c). No Android
 * dependencies: the executable spec lives in the mirrored Vitest suite
 * (`apps/mobile/src/lib/image-edit.test.ts`) and in the JVM suite
 * (`src/test/.../EditMathTest.kt`). Keep the three files in sync by hand.
 *
 * Coordinates are normalized to [0, 1] relative to the source image.
 * A quad winds [topLeft, topRight, bottomRight, bottomLeft].
 */
object EditMath {
  data class NPoint(val x: Double, val y: Double)

  /**
   * Documented apply order, mirrored in `quad-editor.ts` EDIT_APPLY_ORDER:
   * the quad runs on the EXIF-oriented original, quarter-turn rotation
   * next, then the small straightening angle, then the edited-output filter.
   */
  val APPLY_ORDER: List<String> = listOf(
    "oriented-original", "quad", "rotation", "straighten", "filter"
  )

  fun clampUnit(value: Double): Double = value.coerceIn(0.0, 1.0)

  fun normalizeRotation(degrees: Double): Double {
    val wrapped = degrees % 360.0
    return if (wrapped < 0) wrapped + 360.0 else wrapped
  }

  /** Quarter turns for a right-angle rotation (0-3). */
  fun rotationSteps(degrees: Double): Int {
    return (kotlin.math.round(normalizeRotation(degrees) / 90.0).toInt()) % 4
  }

  /**
   * Orders four unordered normalized corners as [TL, TR, BR, BL].
   * Throws [IllegalArgumentException] unless given exactly four points.
   */
  fun orderCorners(points: List<NPoint>): List<NPoint> {
    require(points.size == 4) { "orderCorners needs exactly four points" }
    val cx = points.sumOf { it.x } / 4.0
    val cy = points.sumOf { it.y } / 4.0
    val top = points.filter { it.y <= cy }.sortedBy { it.x }
    val bottom = points.filter { it.y > cy }.sortedBy { it.x }
    if (top.size == 2 && bottom.size == 2) {
      return listOf(top[0], top[1], bottom[1], bottom[0])
    }
    // Degenerate layout (e.g. nearly collinear): angular fallback.
    val sorted = points.sortedBy { atan2(it.y - cy, it.x - cx) }
    var start = 0
    for (i in 1 until sorted.size) {
      val a = sorted[i]
      val b = sorted[start]
      if (a.y < b.y || (a.y == b.y && a.x < b.x)) start = i
    }
    return (0 until 4).map { sorted[(start + it) % 4] }
  }

  /** Shoelace area of a quad (absolute, in unit²). */
  fun quadArea(quad: List<NPoint>): Double {
    if (quad.size != 4) return 0.0
    var sum = 0.0
    for (i in 0 until 4) {
      val a = quad[i]
      val b = quad[(i + 1) % 4]
      sum += a.x * b.y - b.x * a.y
    }
    return abs(sum) / 2.0
  }

  /** True when the corners are distinct, in range, and non-degenerate. */
  fun isValidQuad(quad: List<NPoint>): Boolean {
    if (quad.size != 4) return false
    for (p in quad) {
      if (!(p.x in 0.0..1.0 && p.y in 0.0..1.0)) return false
    }
    val distinct = quad.map { "${"%.6f".format(it.x)},${"%.6f".format(it.y)}" }.toSet().size == 4
    if (!distinct) return false
    if (quadArea(quad) <= 1e-6) return false
    // T10 S6c: self-intersecting bow-ties can still pass the area gate
    // in rare near-symmetric layouts, so simplicity is part of validity.
    return isSimpleQuad(quad)
  }

  private fun orient(a: NPoint, b: NPoint, c: NPoint): Int {
    val v = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x)
    return when {
      v > 1e-12 -> 1
      v < -1e-12 -> -1
      else -> 0
    }
  }

  private fun onSeg(a: NPoint, b: NPoint, c: NPoint): Boolean {
    return minOf(a.x, c.x) - 1e-9 <= b.x && b.x <= maxOf(a.x, c.x) + 1e-9 &&
      minOf(a.y, c.y) - 1e-9 <= b.y && b.y <= maxOf(a.y, c.y) + 1e-9
  }

  private fun segsCross(a: NPoint, b: NPoint, c: NPoint, d: NPoint): Boolean {
    val o1 = orient(a, b, c)
    val o2 = orient(a, b, d)
    val o3 = orient(c, d, a)
    val o4 = orient(c, d, b)
    if (o1 != o2 && o3 != o4) return true
    if (o1 == 0 && onSeg(a, c, b)) return true
    if (o2 == 0 && onSeg(a, d, b)) return true
    if (o3 == 0 && onSeg(c, a, d)) return true
    if (o4 == 0 && onSeg(c, b, d)) return true
    return false
  }

  /**
   * T10 S6c: true when no two non-adjacent edges cross. Adjacent edges
   * share a corner, so only the two opposite pairs are tested. Mirrors
   * `isSimpleQuad` in `image-edit.ts` exactly.
   */
  fun isSimpleQuad(quad: List<NPoint>): Boolean {
    if (quad.size != 4) return false
    return !segsCross(quad[0], quad[1], quad[2], quad[3]) &&
      !segsCross(quad[1], quad[2], quad[3], quad[0])
  }

  /** Clamps a straightening angle to ±[maxDegrees] (ImageEdit straighten bound). */
  fun clampStraighten(degrees: Double, maxDegrees: Double = 15.0): Double =
    degrees.coerceIn(-maxDegrees, maxDegrees)

  /** Axis-aligned rect to a [TL, TR, BR, BL] quad. */
  fun rectToQuad(x: Double, y: Double, width: Double, height: Double): List<NPoint> {
    return listOf(
      NPoint(x, y),
      NPoint(x + width, y),
      NPoint(x + width, y + height),
      NPoint(x, y + height)
    )
  }

  /**
   * S9c: fold a margin trim (fractions of the warped output, one per
   * side) into an accepted quad by moving the corners inward.
   *
   * Each inset corner is the bilinear point P(u, v) of the quad at
   * u in [left, 1 - right], v in [top, 1 - bottom]: exact for an
   * axis-aligned frame (the fold IS the inset rectangle there) and a
   * smooth approximation for perspective quads. Margins clamp to
   * [0, 0.45] so a wild trim can shrink the quad but never collapse or
   * invert it; the caller caps each side at 8 % well before that.
   */
  fun insetQuad(
    quad: List<NPoint>,
    left: Double,
    top: Double,
    right: Double,
    bottom: Double
  ): List<NPoint> {
    require(quad.size == 4) { "insetQuad needs exactly four points" }
    val l = left.coerceIn(0.0, 0.45)
    val t = top.coerceIn(0.0, 0.45)
    val r = right.coerceIn(0.0, 0.45)
    val b = bottom.coerceIn(0.0, 0.45)
    fun at(u: Double, v: Double): NPoint {
      val tl = quad[0]
      val tr = quad[1]
      val br = quad[2]
      val bl = quad[3]
      val w00 = (1 - u) * (1 - v)
      val w10 = u * (1 - v)
      val w11 = u * v
      val w01 = (1 - u) * v
      return NPoint(
        w00 * tl.x + w10 * tr.x + w11 * br.x + w01 * bl.x,
        w00 * tl.y + w10 * tr.y + w11 * br.y + w01 * bl.y
      )
    }
    return listOf(at(l, t), at(1 - r, t), at(1 - r, 1 - b), at(l, 1 - b))
  }

  /**
   * T9 S6b: width/height of the photographed sheet (Zhang & He,
   * "Whiteboard scanning and image enhancement", 2007, rectangle from a
   * single view with the principal point at the image center). Own
   * implementation from the paper (idea only from DocuScan's `WarpTarget`,
   * which ports Apache code and is not copied).
   *
   * The unit square (0,0)-(1,1) maps to the centered quad through a
   * homography H = [a b c; d e f; g h 1]. Orthogonality of the sheet
   * sides gives the aspect |K⁻¹h₁| / |K⁻¹h₂|.
   *
   * R9c S9a: with a KNOWN focal length in pixels ([focalPx], from the
   * original's EXIF, principal point = image center after orientation
   * bake) the estimate is well-conditioned: aspect² =
   * ((a²+d²)/f² + g²) / ((b²+e²)/f² + h²). This stays valid with a
   * single vanishing point at infinity (strong foreshortening along one
   * axis), where the unknown-f path below must give up: the focal length
   * is what that geometry leaves undetermined. A null/NaN/non-positive
   * [focalPx] keeps the legacy unknown-f path: f² = -(a·b + d·e)/(g·h).
   *
   * Returns null when the estimate is degenerate so the caller falls back
   * to side lengths: wrong point count or image size, tiny edges
   * (< 1 px), an unsolvable homography, a non-finite value, a ratio
   * outside [0.2, 5], or (unknown-f only) a vanishing point at infinity
   * (f² ≤ 0 or g·h ≈ 0 — the affine case included).
   */
  fun estimateAspect(
    quad: List<NPoint>,
    imageW: Int,
    imageH: Int,
    focalPx: Double? = null
  ): Double? {
    if (quad.size != 4 || imageW <= 0 || imageH <= 0) return null
    try {
      val xs = DoubleArray(4) { quad[it].x * imageW - imageW / 2.0 }
      val ys = DoubleArray(4) { quad[it].y * imageH - imageH / 2.0 }
      fun edge(i: Int, j: Int): Double {
        val dx = xs[i] - xs[j]
        val dy = ys[i] - ys[j]
        return sqrt(dx * dx + dy * dy)
      }
      val top = edge(0, 1)
      val bot = edge(2, 3)
      val left = edge(0, 3)
      val right = edge(1, 2)
      if (!top.isFinite() || !bot.isFinite() || !left.isFinite() || !right.isFinite()) return null
      val meanW = 0.5 * (top + bot)
      val meanH = 0.5 * (left + right)
      if (!meanW.isFinite() || !meanH.isFinite() || meanW < 1.0 || meanH < 1.0) return null
      val x0 = xs[0]; val x1 = xs[1]; val x2 = xs[2]; val x3 = xs[3]
      val y0 = ys[0]; val y1 = ys[1]; val y2 = ys[2]; val y3 = ys[3]
      val dx1 = x2 - x1
      val dx2 = x2 - x3
      val dy1 = y2 - y1
      val dy2 = y2 - y3
      val rhsx = x1 + x3 - x0 - x2
      val rhsy = y1 + y3 - y0 - y2
      val det = dx1 * dy2 - dx2 * dy1
      if (!det.isFinite() || abs(det) < 1e-9) return null
      val g = (rhsx * dy2 - dx2 * rhsy) / det
      val h = (dx1 * rhsy - rhsx * dy1) / det
      if (!g.isFinite() || !h.isFinite()) return null
      // Affine (both pairs near-parallel): perspective carries no depth,
      // so the side-length ratio IS the estimate.
      if (abs(g) < 1e-9 && abs(h) < 1e-9) {
        val ratio = meanW / meanH
        if (!ratio.isFinite() || ratio < 0.2 || ratio > 5.0) return null
        return ratio
      }
      val a = (g + 1.0) * x1 - x0
      val d = (g + 1.0) * y1 - y0
      val b = (h + 1.0) * x3 - x0
      val e = (h + 1.0) * y3 - y0
      if (!a.isFinite() || !d.isFinite() || !b.isFinite() || !e.isFinite()) return null
      if (focalPx != null && focalPx.isFinite() && focalPx > 0.0) {
        val fSq = focalPx * focalPx
        val num = (a * a + d * d) / fSq + g * g
        val den = (b * b + e * e) / fSq + h * h
        if (!num.isFinite() || !den.isFinite() || den < 1e-12 || num <= 0.0) return null
        val ratio = sqrt(num / den)
        if (!ratio.isFinite() || ratio < 0.2 || ratio > 5.0) return null
        return ratio
      }
      // Single vanishing point at infinity: focal length undetermined.
      if (abs(g) < 1e-9 || abs(h) < 1e-9) return null
      val denom = g * h
      if (!denom.isFinite() || abs(denom) < 1e-12) return null
      val fSq = -(a * b + d * e) / denom
      if (!fSq.isFinite() || fSq <= 0.0) return null
      val num = (a * a + d * d) / fSq + g * g
      val den = (b * b + e * e) / fSq + h * h
      if (!num.isFinite() || !den.isFinite() || den < 1e-12 || num <= 0.0) return null
      val ratio = sqrt(num / den)
      if (!ratio.isFinite() || ratio < 0.2 || ratio > 5.0) return null
      return ratio
    } catch (_: Exception) {
      return null
    }
  }

  /** Edge length in pixels between two normalized corners. */
  private fun edgePx(a: NPoint, b: NPoint, imageW: Int, imageH: Int): Double {
    val dx = (a.x - b.x) * imageW
    val dy = (a.y - b.y) * imageH
    return sqrt(dx * dx + dy * dy)
  }

  /**
   * R9c S9a: true when the quad is the whole frame within [IDENTITY_MARGIN].
   * A full-frame quad carries no sheet information (the perspective fix
   * is the identity), so [quadTargetSize] skips the paper snap for it:
   * resizing an untouched frame would betray the no-op. Any strictly
   * interior quad still snaps. Mirrors `isNearFullFrame` in
   * `image-edit.ts`; [AutoCorrect.isNearFullFrame] delegates here.
   */
  const val IDENTITY_MARGIN = 0.03

  fun isNearFullFrame(quad: List<NPoint>, margin: Double = IDENTITY_MARGIN): Boolean {
    if (quad.size != 4) return true
    val refX = doubleArrayOf(0.0, 1.0, 1.0, 0.0)
    val refY = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
    for (i in 0 until 4) {
      if (abs(quad[i].x - refX[i]) > margin) return false
      if (abs(quad[i].y - refY[i]) > margin) return false
    }
    return true
  }

  /**
   * R9c S9a: snap a sheet aspect to a standard paper ratio when it is
   * close (within ±[SNAP_TOLERANCE]): A4/A5 (1:√2), Oficio/Legal-AR
   * (216x340 → 1:1.574) and Carta/US-Letter (1:1.294). The estimate
   * carries the orientation: a landscape estimate snaps against the
   * reciprocals. Anything else (or a non-finite/non-positive input)
   * passes through unchanged. Mirrors `snapAspect` in `image-edit.ts`.
   */
  const val SNAP_TOLERANCE = 0.04

  fun snapAspect(aspect: Double): Double {
    if (!aspect.isFinite() || aspect <= 0.0) return aspect
    // Portrait w/h ratios of the standard sheets.
    val papers = doubleArrayOf(1.0 / sqrt(2.0), 216.0 / 340.0, 8.5 / 11.0)
    var best = aspect
    var bestErr = SNAP_TOLERANCE
    var found = false
    for (paper in papers) {
      for (c in doubleArrayOf(paper, 1.0 / paper)) {
        val err = abs(aspect - c) / c
        if (err <= SNAP_TOLERANCE && (!found || err < bestErr)) {
          best = c
          bestErr = err
          found = true
        }
      }
    }
    return best
  }

  /** Destination size with the projective aspect (T9 S6b). */
  fun quadTargetSize(quad: List<NPoint>, imageW: Int, imageH: Int): Pair<Int, Int> =
    quadTargetSize(quad, imageW, imageH, null, ImageEdit.MAX_PIXELS)

  /**
   * T26 S5/S6: relative tolerance between the projective aspect
   * ([estimateAspect]) and the stable edge aspect ([quadAspectEdge])
   * beyond which the projective estimate is discarded for the edge
   * fallback — unless it snaps to standard paper (then it stays).
   * Measured on the 249 user-annotated photos: 12 quads disagree beyond
   * 10 %, every one warp-verified improving-or-neutral under the guard
   * (4 clear projective failures fixed, 3 snapping projectives kept);
   * the AGN 1921 distortion class disagrees by 10-63 % (49 % for the
   * device-00286 class, 46 % for the 00299 model-quad variant).
   */
  const val ASPECT_DISAGREE_TOL = 0.10

  /** Provenance paths for [AspectDecision.path]. */
  const val ASPECT_PATH_PROJECTIVE = "projective"
  const val ASPECT_PATH_EDGE_NULL = "edge-null"
  const val ASPECT_PATH_EDGE_DISAGREEMENT = "edge-disagreement"
  const val ASPECT_PATH_NONE = "none"

  /**
   * T26 S5/S6: edge-length ratio rail for quad acceptance. The 249 user
   * quads peak at 2.67; 4.0 fires on nothing real (S6: only the truly
   * degenerate abstains). Pixel-space (imageW/H), since normalized
   * space distorts the ratio on non-square frames.
   */
  const val MAX_QUAD_EDGE_RATIO = 4.0

  /**
   * T26 S5/S6: which aspect estimate wins for [quadTargetSize]: the
   * projective estimate and the stable edge estimate side by side,
   * plus the winning path. Mirrors `AspectDecision` in `image-edit.ts`.
   */
  data class AspectDecision(
    val projective: Double?,
    val edge: Double?,
    val path: String
  )

  /**
   * T26 S5/S6: mean opposite-edge aspect (top+bottom over left+right),
   * the stable estimator the guard falls back to. Always defined for a
   * geometrically valid quad (unlike the projective estimate, null on
   * 42 % of the user quads); validated as the output-aspect ruler on
   * the user sets (by-type medians match physical paper in frame
   * orientation). Null on bad input, tiny edges or a ratio outside
   * [0.2, 5] (same domain as [estimateAspect]).
   */
  fun quadAspectEdge(quad: List<NPoint>, imageW: Int, imageH: Int): Double? {
    if (quad.size != 4 || imageW <= 0 || imageH <= 0) return null
    try {
      val top = edgePx(quad[0], quad[1], imageW, imageH)
      val bot = edgePx(quad[2], quad[3], imageW, imageH)
      val left = edgePx(quad[0], quad[3], imageW, imageH)
      val right = edgePx(quad[1], quad[2], imageW, imageH)
      if (!top.isFinite() || !bot.isFinite() || !left.isFinite() || !right.isFinite()) return null
      val meanW = 0.5 * (top + bot)
      val meanH = 0.5 * (left + right)
      if (!meanW.isFinite() || !meanH.isFinite() || meanW < 1.0 || meanH < 1.0) return null
      val ratio = meanW / meanH
      if (!ratio.isFinite() || ratio < 0.2 || ratio > 5.0) return null
      return ratio
    } catch (_: Exception) {
      return null
    }
  }

  /**
   * T26 S5/S6: which aspect estimate wins for [quadTargetSize]. Both
   * estimators are computed ([estimateAspect] with [focalPx], plus the
   * stable [quadAspectEdge]); a null projective estimate keeps the
   * legacy max-edge fallback ([ASPECT_PATH_EDGE_NULL]). When both are
   * defined but disagree beyond [ASPECT_DISAGREE_TOL], the projective
   * estimate is discarded — unless it snaps to standard paper within
   * ±4 % (then it stays): a snapped estimate is physical evidence the
   * edge mean cannot overrule. (An orientation flip across 1.0 is NOT
   * its own rule: measured on the 249 user quads + 862 applied v4
   * quads, sub-tolerance flips fire only on already-bad quads and the
   * fallback lands on the wrong side of 1.0 there; above-tolerance
   * flips are already caught by the disagreement gate.) The output size
   * is therefore ALWAYS either today's projective size or today's
   * null-estimate fallback size, never a novel third value (S6: the
   * guard can only replace a self-contradicting estimate with the
   * existing fallback).
   */
  fun quadAspectDecision(
    quad: List<NPoint>,
    imageW: Int,
    imageH: Int,
    focalPx: Double? = null
  ): AspectDecision {
    val edge = quadAspectEdge(quad, imageW, imageH)
    val projective = estimateAspect(quad, imageW, imageH, focalPx)
    if (projective == null) return AspectDecision(null, edge, ASPECT_PATH_EDGE_NULL)
    if (edge == null) return AspectDecision(projective, null, ASPECT_PATH_PROJECTIVE)
    if (abs(projective - edge) / edge <= ASPECT_DISAGREE_TOL) {
      return AspectDecision(projective, edge, ASPECT_PATH_PROJECTIVE)
    }
    // Paper arbitration: a snapping projective estimate carries
    // physical evidence, so it keeps today's output.
    if (snapAspect(projective) != projective) {
      return AspectDecision(projective, edge, ASPECT_PATH_PROJECTIVE)
    }
    return AspectDecision(projective, edge, ASPECT_PATH_EDGE_DISAGREEMENT)
  }

  /**
   * T26 S6: true when the quad geometry is degenerate (one side
   * dwarfing another beyond anything in the 249 user quads). Extreme
   * corner angles and self-near-collinearity are already gated by
   * [isValidQuad] + convexity + the 30–150° sanity check; the gap was
   * the edge-length ratio.
   */
  fun isDegenerateQuad(quad: List<NPoint>, imageW: Int, imageH: Int): Boolean {
    try {
      if (quad.size != 4 || imageW <= 0 || imageH <= 0) return true
      val edges = listOf(
        edgePx(quad[0], quad[1], imageW, imageH),
        edgePx(quad[2], quad[3], imageW, imageH),
        edgePx(quad[0], quad[3], imageW, imageH),
        edgePx(quad[1], quad[2], imageW, imageH)
      )
      if (edges.any { !it.isFinite() }) return true
      val shortest = edges.min()
      val longest = edges.max()
      if (!(shortest > 0.0)) return true
      return longest / shortest > MAX_QUAD_EDGE_RATIO
    } catch (_: Exception) {
      return true
    }
  }

  /**
   * Destination rectangle for a perspective fix: the longer measured
   * edge keeps its length, the other side derives from the projective
   * aspect ([estimateAspect], R9c S9a with a known [focalPx] in pixels
   * from EXIF when available), snapped to standard paper ratios when
   * within ±4 %; a degenerate estimate falls back to the legacy max-edge
   * size. Never exceeds [maxPixels] (scales down preserving the ratio).
   * The estimate carries the orientation: aspect >= 1 → landscape,
   * aspect < 1 → portrait.
   *
   * T26 S5/S6: [guardAspect] enables the aspect guard
   * ([quadAspectDecision]): a violently disagreeing projective estimate
   * falls back to the legacy max-edge size. The guard applies only to
   * model-path quads (the AutoCorrect page path passes
   * `cornerSource != "none"`, the editor autosave passes its flag);
   * classic and manual quads keep the legacy sizing (false).
   */
  fun quadTargetSize(
    quad: List<NPoint>,
    imageW: Int,
    imageH: Int,
    focalPx: Double?,
    maxPixels: Long = ImageEdit.MAX_PIXELS,
    guardAspect: Boolean = true
  ): Pair<Int, Int> {
    if (quad.size != 4 || imageW <= 0 || imageH <= 0) return Pair(1, 1)
    try {
      val top = edgePx(quad[0], quad[1], imageW, imageH)
      val bot = edgePx(quad[2], quad[3], imageW, imageH)
      val left = edgePx(quad[0], quad[3], imageW, imageH)
      val right = edgePx(quad[1], quad[2], imageW, imageH)
      if (!top.isFinite() || !bot.isFinite() || !left.isFinite() || !right.isFinite()) return Pair(1, 1)
      val longPx = maxOf(top, bot, left, right)
      if (!longPx.isFinite() || longPx < 1.0) return Pair(1, 1)
      // T26 S5/S6: the aspect guard decides which estimate wins — on
      // model-path quads only ([guardAspect]); classic and manual
      // quads keep the legacy projective sizing. A "projective"
      // decision keeps today's snapped projective size; any edge path
      // keeps the legacy max-edge fallback size, so the output is
      // always one of the two pre-guard outputs (S6).
      val estimated = if (!guardAspect) {
        estimateAspect(quad, imageW, imageH, focalPx)
      } else {
        val decision = quadAspectDecision(quad, imageW, imageH, focalPx)
        if (decision.path == ASPECT_PATH_PROJECTIVE) decision.projective else null
      }
      val aspect = estimated?.let {
        // A full-frame quad IS the frame: the fix is the identity, so no
        // paper snap (it would resize an untouched frame).
        if (isNearFullFrame(quad)) it else snapAspect(it)
      }
      val outW: Int
      val outH: Int
      if (aspect == null) {
        outW = maxOf(top, bot).roundToInt().coerceAtLeast(1)
        outH = maxOf(left, right).roundToInt().coerceAtLeast(1)
      } else if (aspect >= 1.0) {
        outW = longPx.roundToInt().coerceAtLeast(1)
        outH = (longPx / aspect).roundToInt().coerceAtLeast(1)
      } else {
        outH = longPx.roundToInt().coerceAtLeast(1)
        outW = (longPx * aspect).roundToInt().coerceAtLeast(1)
      }
      val pixels = outW.toLong() * outH
      if (pixels <= maxPixels) return Pair(outW, outH)
      val scale = sqrt(maxPixels.toDouble() / pixels)
      return Pair(
        (outW * scale).roundToInt().coerceAtLeast(1),
        (outH * scale).roundToInt().coerceAtLeast(1)
      )
    } catch (_: Exception) {
      return Pair(1, 1)
    }
  }
}

/**
 * Native page editor (T3/T4): crop (four-corner perspective or rectangle),
 * straighten (small angle) and rotate 90° steps. The transform runs on
 * Android Bitmap/Matrix, streams to a NEW JPEG file (default quality 90),
 * bakes the EXIF orientation into the pixels and writes no location: the
 * original file is only read, never written.
 *
 * Contract cap: images stay at or below 100 megapixels.
 */
object ImageEdit {
  const val MAX_MEGAPIXELS = 100.0
  const val MAX_PIXELS = 100_000_000L
  const val DEFAULT_QUALITY = 90
  /** Straightening is a small-angle fix; larger turns use rotation. */
  const val MAX_STRAIGHTEN_DEGREES = 15.0
  /**
   * Memory cap for the filtered edited output (T8 S6a): filtered pixels
   * stay at or below 24 MP. Peak Java-heap per pixel is the `int[]`
   * working copy handed to the raster (4 B) plus the filter scratch
   * (`Enhance` sharpening: 2 B of luma/blur; `BlackWhite` threshold: 1 B
   * of luma plus O(width) column sums), so ~6 B/px: 24 MP peaks near
   * 144 MB on the Java heap. Bitmap pixel memory itself is native: the
   * input (4 B/px) is released right after `getPixels` copies it out
   * (unless it is the caller's anchor), and the fresh result costs
   * another 4 B/px native. Above the cap the bitmap is downscaled before
   * filtering (still a JPEG `edited` file). An [OutOfMemoryError]
   * anywhere in the filter path — including the downscale — becomes an
   * [EditFailure], never a crash or a half-written file: the destination
   * is only opened for writing after the pixels are final.
   */
  const val MAX_FILTER_PIXELS = 24_000_000L

  data class CropRect(val x: Double, val y: Double, val width: Double, val height: Double)
  data class Applied(val width: Int, val height: Int, val bytes: Long)

  class EditFailure(message: String) : Exception(message)

  fun newEditFile(dir: File): File {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    return File(dir, "edit-$stamp-${((Math.random() * 0xFFFFFF).toInt()).toString(16)}.jpg")
  }

  /**
   * Applies the edit and writes a new JPEG next to the source directory.
   * [crop] and [quad] are normalized to the oriented source image; when
   * both are given the quad wins. [rotationDegrees] snaps to quarter turns;
   * [straightenDegrees] is clamped to ±[MAX_STRAIGHTEN_DEGREES].
   *
   * T4 S2 GPS: [preserveGpsFrom] is the source to copy location from when
   * GPS is on (edits keep the original's location, EXIF-only). Null (GPS
   * off, default) strips any location, as before.
   *
   * T8 S6a: [filter] transforms only the EDITED output, after every
   * geometric step; ORIGINAL (default) skips the pixel work entirely.
   */
  @Throws(EditFailure::class)
  fun apply(
    src: File,
    dest: File,
    crop: CropRect? = null,
    quad: List<EditMath.NPoint>? = null,
    rotationDegrees: Int = 0,
    straightenDegrees: Double = 0.0,
    quality: Int = DEFAULT_QUALITY,
    preserveGpsFrom: File? = null,
    filter: EditFilter = EditFilter.ORIGINAL,
    /**
     * T26 S5/S6: enables the aspect guard ([EditMath.quadTargetSize]
     * with [EditMath.quadAspectDecision]). The editor autosave passes
     * true only for model-path quads (the bridge carries it); classic,
     * manual and measurement warps keep the legacy sizing (false).
     */
    guardAspect: Boolean = false
  ): Applied {
    if (!src.isFile || src.length() == 0L) throw EditFailure("No se encontró la foto")
    val q = quality.coerceIn(1, 100)
    val quadPoints = quad?.let {
      if (!EditMath.isValidQuad(it)) throw EditFailure("El recorte no es válido")
      EditMath.orderCorners(it)
    }
    val cropRect = crop?.let {
      val quadFromRect = EditMath.rectToQuad(it.x, it.y, it.width, it.height)
      if (!EditMath.isValidQuad(quadFromRect)) throw EditFailure("El recorte no es válido")
      quadFromRect
    }
    val active = quadPoints ?: cropRect

    val orientation = readOrientation(src)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(src.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw EditFailure("No se pudo leer la foto")
    // Work in oriented pixel space: EXIF orientations 5-8 swap the axes.
    val swapAxes = orientation in intArrayOf(5, 6, 7, 8)
    val orientedW = if (swapAxes) bounds.outHeight else bounds.outWidth
    val orientedH = if (swapAxes) bounds.outWidth else bounds.outHeight

    var sampleSize = 1
    while ((orientedW / sampleSize).toLong() * (orientedH / sampleSize) > MAX_PIXELS * 4) {
      sampleSize *= 2
    }
    val decode = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    var bitmap = BitmapFactory.decodeFile(src.absolutePath, decode)
      ?: throw EditFailure("No se pudo leer la foto")
    try {
      bitmap = bakeOrientation(bitmap, orientation)
      // R9c S9a: focal length in pixels of the oriented image for the
      // projective aspect (null keeps the unknown-f path).
      val focalPx = readFocalPixels(src, bitmap.width, bitmap.height)
      var working = bitmap
      if (active != null) {
        working = applyQuad(working, active, focalPx, guardAspect)
        if (working !== bitmap) bitmap.recycle()
      }
      // Quarter-turn rotation first, then the small straightening angle.
      val steps = EditMath.rotationSteps(rotationDegrees.toDouble())
      if (steps != 0) {
        val rotated = rotateBitmap(working, steps * 90f, Color.WHITE)
        if (rotated !== working) working.recycle()
        working = rotated
      }
      val straight = EditMath.clampStraighten(straightenDegrees, MAX_STRAIGHTEN_DEGREES)
      if (straight != 0.0) {
        val fixed = rotateBitmap(working, straight.toFloat(), Color.WHITE)
        if (fixed !== working) working.recycle()
        working = fixed
      }
      // Hard cap: never emit more than 100 MP.
      val pixels = working.width.toLong() * working.height
      var out = working
      if (pixels > MAX_PIXELS) {
        val scale = kotlin.math.sqrt(MAX_PIXELS.toDouble() / pixels)
        val w = (working.width * scale).roundToInt().coerceAtLeast(1)
        val h = (working.height * scale).roundToInt().coerceAtLeast(1)
        out = Bitmap.createScaledBitmap(working, w, h, true)
        if (out !== working) working.recycle()
      }
      dest.parentFile?.mkdirs()
      if (filter != EditFilter.ORIGINAL) {
        out = applyDocFilter(out, bitmap, filter)
      }
      dest.outputStream().use { stream ->
        if (!out.compress(Bitmap.CompressFormat.JPEG, q, stream)) {
          throw EditFailure("No se pudo guardar la edición")
        }
      }
      // A fresh encode carries no GPS, but strip defensively: some paths
      // preserve EXIF from the source container. With GPS on the edit
      // keeps the original's location (EXIF-only copy).
      stripLocation(dest)
      if (preserveGpsFrom != null) {
        try {
          CameraCapture.copyLocation(preserveGpsFrom, dest)
        } catch (_: Exception) {
        }
      }
      val result = Applied(out.width, out.height, dest.length())
      if (out !== bitmap) out.recycle()
      return result
    } finally {
      if (!bitmap.isRecycled) bitmap.recycle()
    }
  }

  private fun readOrientation(src: File): Int {
    return try {
      ExifInterface(src.absolutePath).getAttributeInt(
        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
      )
    } catch (_: Exception) {
      ExifInterface.ORIENTATION_NORMAL
    }
  }

  /** Bakes the EXIF orientation into the pixels; the output uses ORIENTATION_NORMAL. */
  private fun bakeOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> matrix.preRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.preRotate(90f)
        matrix.preScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> matrix.preRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.preRotate(270f)
        matrix.preScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> matrix.preRotate(270f)
      else -> return bitmap
    }
    val baked = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (baked !== bitmap) bitmap.recycle()
    return baked
  }

  /** Maps the normalized quad to an upright rectangle (perspective fix). */
  private fun applyQuad(bitmap: Bitmap, quad: List<EditMath.NPoint>, focalPx: Double? = null, guardAspect: Boolean = false): Bitmap {
    val w = bitmap.width.toFloat()
    val h = bitmap.height.toFloat()
    // T9 S6b (R9c S9a with focal): destination keeps the long measured
    // edge, the other side derives from the snapped projective aspect
    // (fallback: legacy max edges).
    val (finalW, finalH) = EditMath.quadTargetSize(quad, bitmap.width, bitmap.height, focalPx, MAX_PIXELS, guardAspect)
    val srcPts = floatArrayOf(
      (quad[0].x * w).toFloat(), (quad[0].y * h).toFloat(),
      (quad[1].x * w).toFloat(), (quad[1].y * h).toFloat(),
      (quad[2].x * w).toFloat(), (quad[2].y * h).toFloat(),
      (quad[3].x * w).toFloat(), (quad[3].y * h).toFloat()
    )
    // Render through an oversized canvas only when shrinking: draw the full
    // quad into the target size in one pass.
    val mapped = Matrix()
    if (!mapped.setPolyToPoly(srcPts, 0, floatArrayOf(
      0f, 0f, finalW.toFloat(), 0f, finalW.toFloat(), finalH.toFloat(), 0f, finalH.toFloat()
    ), 0, 4)) {
      throw EditFailure("El recorte no es válido")
    }
    val out = Bitmap.createBitmap(finalW, finalH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(Color.WHITE)
    canvas.drawBitmap(bitmap, mapped, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
    return out
  }

  /**
   * Filtered-output target size (T8 S6a, verification fix B1): pure size
   * math, JVM-tested in `DocFilterTargetTest`. At or below
   * [MAX_FILTER_PIXELS] the size is unchanged; above it the bitmap is
   * scaled down preserving the aspect ratio (never below 1 px per side).
   */
  fun filterTargetSize(width: Int, height: Int): Pair<Int, Int> {
    val pixels = width.toLong() * height
    if (pixels <= MAX_FILTER_PIXELS) return Pair(width, height)
    // Truncate, never round: (w*s)*(h*s) <= cap by construction, so the
    // result always fits the memory budget.
    val scale = kotlin.math.sqrt(MAX_FILTER_PIXELS.toDouble() / pixels)
    return Pair(
      (width * scale).toInt().coerceAtLeast(1),
      (height * scale).toInt().coerceAtLeast(1)
    )
  }

  /**
   * Edited-output filter (T8 S6a, verification fix B1): the filter never
   * calls `setPixels` on its input — with normal EXIF orientation the
   * input IS the immutable decoded bitmap, and mutating it throws
   * `IllegalStateException`. Instead the pixels are copied out with
   * `getPixels` (legal on immutable bitmaps), filtered in the `int[]`,
   * and returned in a fresh mutable bitmap from `Bitmap.createBitmap`,
   * so the result is always a new bitmap and the input is never written.
   * [edited] is an intermediate (never the source file); [anchor] is the
   * bitmap the `finally` block in [apply] owns and recycles, so it is
   * never recycled here even when it is also the filter input. Returns
   * the fresh bitmap to encode; every intermediate it supersedes is
   * recycled unless it is [anchor].
   */
  private fun applyDocFilter(edited: Bitmap, anchor: Bitmap, filter: EditFilter): Bitmap {
    var current = edited
    try {
      val (targetW, targetH) = filterTargetSize(current.width, current.height)
      if (targetW != current.width || targetH != current.height) {
        val smaller = Bitmap.createScaledBitmap(current, targetW, targetH, true)
        if (smaller !== current) {
          if (current !== anchor) current.recycle()
          current = smaller
        }
      }
      val w = current.width
      val h = current.height
      val argb = IntArray(w * h)
      current.getPixels(argb, 0, w, 0, 0, w, h)
      if (filter == EditFilter.ORIGINAL) return current
      // The pixels now live in `argb`: the source bitmap is no longer
      // needed. Release it before the filter allocates its scratch,
      // unless the caller still owns it ([anchor] is recycled by the
      // `finally` block in [apply]).
      if (current !== anchor) current.recycle()
      when (filter) {
        EditFilter.ENHANCED -> Enhance.apply(argb, w, h)
        EditFilter.BW -> BlackWhite.apply(argb, w, h)
        EditFilter.ORIGINAL -> throw AssertionError("unreachable")
      }
      return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    } catch (oom: OutOfMemoryError) {
      if (current !== edited && current !== anchor && !current.isRecycled) current.recycle()
      throw EditFailure("No hay memoria suficiente para aplicar el filtro")
    }
  }

  private fun rotateBitmap(bitmap: Bitmap, degrees: Float, fill: Int): Bitmap {
    val matrix = Matrix()
    matrix.preRotate(degrees)
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    // createBitmap sizes the canvas to the rotated bounds; uncovered
    // corners stay transparent — flatten onto white for JPEG.
    if (!rotated.hasAlpha()) return rotated
    val flat = Bitmap.createBitmap(rotated.width, rotated.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(flat)
    canvas.drawColor(fill)
    canvas.drawBitmap(rotated, 0f, 0f, null)
    rotated.recycle()
    return flat
  }

  /** Removes every location tag; the original pixels are never touched here. */
  fun stripLocation(file: File) {
    try {
      val exif = ExifInterface(file.absolutePath)
      exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, null)
      exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, null)
      exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, null)
      exif.setAttribute(ExifInterface.TAG_GPS_H_POSITIONING_ERROR, null)
      exif.setAttribute(ExifInterface.TAG_GPS_TIMESTAMP, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DATESTAMP, null)
      exif.setAttribute(ExifInterface.TAG_GPS_PROCESSING_METHOD, null)
      exif.setAttribute(ExifInterface.TAG_GPS_AREA_INFORMATION, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DOP, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DEST_LATITUDE, null)
      exif.setAttribute(ExifInterface.TAG_GPS_DEST_LONGITUDE, null)
      exif.saveAttributes()
    } catch (_: Exception) {
    }
  }

  /**
   * R9c S9a: focal length in pixels for an image of [imageW] x [imageH]
   * px (the size the normalized quads refer to), read from the ORIGINAL's
   * EXIF (orientation already baked, so the principal point is the image
   * center as [EditMath.estimateAspect] assumes). Prefers
   * `FocalLengthIn35mmFilm` (f_px ≈ f35/36 · long edge, the 36 mm film
   * width standing in for the long edge); falls back to `FocalLength`
   * plus the focal-plane pitch when the sensor tags exist. Null when
   * nothing usable is present: the caller keeps the unknown-f path.
   * Pure except for the EXIF + bounds reads; the ratio math lives in
   * [focalRatioFromExif] so it stays unit-testable.
   */
  fun readFocalPixels(src: File, imageW: Int, imageH: Int): Double? {
    if (imageW <= 0 || imageH <= 0) return null
    return try {
      val exif = ExifInterface(src.absolutePath)
      val f35 = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
      val focalMm = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, Double.NaN)
      val planeXRes = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_PLANE_X_RESOLUTION, Double.NaN)
      val planeUnit = exif.getAttributeInt(ExifInterface.TAG_FOCAL_PLANE_RESOLUTION_UNIT, 0)
      // Full-res long edge for the sensor-pitch scale: bounds only.
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(src.absolutePath, bounds)
      val fullMax = maxOf(bounds.outWidth, bounds.outHeight)
      val ratio = focalRatioFromExif(f35, focalMm, planeXRes, planeUnit, fullMax)
        ?: return null
      val focalPx = ratio * maxOf(imageW, imageH)
      if (!focalPx.isFinite() || focalPx <= 0.0) null else focalPx
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Pure EXIF focal-ratio math (f_px per unit of image long edge).
   * [f35mm]: `FocalLengthIn35mmFilm` (0/absent = missing); [focalMm]:
   * `FocalLength` in mm (NaN = missing); [planeXRes]/[planeUnit]:
   * `FocalPlaneXResolution` + `...ResolutionUnit` (2 = inch, 3 = cm,
   * 4 = mm, 5 = micron); [fullMaxPx]: full-res long edge in px (0/negative
   * = unknown). Returns null unless the f35 value is sane (10..200 mm)
   * or the sensor ratio lands in [0.2, 3.0].
   */
  fun focalRatioFromExif(
    f35mm: Int,
    focalMm: Double,
    planeXRes: Double,
    planeUnit: Int,
    fullMaxPx: Int
  ): Double? {
    if (f35mm in 10..200) return f35mm / 36.0
    if (focalMm.isFinite() && focalMm > 0.0 &&
      planeXRes.isFinite() && planeXRes > 0.0 && fullMaxPx > 0
    ) {
      val perMm = when (planeUnit) {
        2 -> planeXRes / 25.4
        3 -> planeXRes / 10.0
        4 -> planeXRes
        5 -> planeXRes * 1000.0
        else -> return null
      }
      if (!perMm.isFinite() || perMm <= 0.0) return null
      val ratio = focalMm * perMm / fullMaxPx
      if (ratio.isFinite() && ratio in 0.2..3.0) return ratio
      return null
    }
    return null
  }
}

/**
 * Small JPEG thumbnails in the cache dir (T3). The UI shows these; full
 * images never cross the bridge.
 */
object Thumbnails {
  const val DEFAULT_MAX_DIMENSION = 512

  data class Thumb(val file: File, val width: Int, val height: Int)

  @Throws(ImageEdit.EditFailure::class)
  fun make(src: File, cacheDir: File, maxDimension: Int = DEFAULT_MAX_DIMENSION): Thumb {
    if (!src.isFile || src.length() == 0L) throw ImageEdit.EditFailure("No se encontró la foto")
    val maxDim = maxDimension.coerceIn(64, 2048)
    // T15 P2: one naming source with the invalidation helper, so a
    // delete always finds what a write created.
    val dir = ThumbCache.thumbsDir(cacheDir).apply { mkdirs() }
    val dest = File(dir, ThumbCache.thumbNameFor(src.name, maxDim))
    if (dest.isFile && dest.lastModified() >= src.lastModified() && dest.length() > 0) {
      val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(dest.absolutePath, bounds)
      if (bounds.outWidth > 0 && bounds.outHeight > 0) {
        return Thumb(dest, bounds.outWidth, bounds.outHeight)
      }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(src.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      throw ImageEdit.EditFailure("No se pudo leer la foto")
    }
    val longest = maxOf(bounds.outWidth, bounds.outHeight)
    var sampleSize = 1
    while (longest / (sampleSize * 2) >= maxDim) sampleSize *= 2
    val decode = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val bitmap = BitmapFactory.decodeFile(src.absolutePath, decode)
      ?: throw ImageEdit.EditFailure("No se pudo leer la foto")
    try {
      val scale = maxDim.toDouble() / maxOf(bitmap.width, bitmap.height).toDouble()
      val w = if (scale >= 1.0) bitmap.width else (bitmap.width * scale).roundToInt().coerceAtLeast(1)
      val h = if (scale >= 1.0) bitmap.height else (bitmap.height * scale).roundToInt().coerceAtLeast(1)
      val scaled = if (w == bitmap.width && h == bitmap.height) bitmap
        else Bitmap.createScaledBitmap(bitmap, w, h, true)
      try {
        dest.outputStream().use { stream ->
          if (!scaled.compress(Bitmap.CompressFormat.JPEG, 80, stream)) {
            throw ImageEdit.EditFailure("No se pudo generar la miniatura")
          }
        }
        // T15 P2: bound the cache at ~150 MB (mtime-LRU, orphans age
        // out first). Already off the main thread: every caller runs
        // `make` on a daemon thread; the pass is one listing + lengths
        // with an early-out under the cap.
        try {
          ThumbCache.evictIfNeeded(cacheDir)
        } catch (_: Exception) {
        }
        return Thumb(dest, scaled.width, scaled.height)
      } finally {
        if (scaled !== bitmap) scaled.recycle()
      }
    } finally {
      bitmap.recycle()
    }
  }
}
