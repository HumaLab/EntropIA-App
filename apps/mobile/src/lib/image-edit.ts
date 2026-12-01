/**
 * Crop-corner math for the page editor (T3, S2c). TypeScript mirror of the
 * pure Kotlin `EditMath` object (`ImageEdit.kt`): same ordering, same
 * normalization, same validity rule. There is no JVM test harness in this
 * repo, so these Vitest cases are the executable spec for both sides —
 * keep the two files in sync by hand.
 *
 * Coordinates are normalized to [0, 1] relative to the source image.
 * A quad winds [topLeft, topRight, bottomRight, bottomLeft].
 */

export interface Point {
  x: number;
  y: number;
}

export interface Rect {
  x: number;
  y: number;
  width: number;
  height: number;
}

/** Clamp to [0, 1]. */
export function clampUnit(value: number): number {
  if (value < 0) return 0;
  if (value > 1) return 1;
  return value;
}

/** Normalize degrees to [0, 360). */
export function normalizeRotation(degrees: number): number {
  return ((degrees % 360) + 360) % 360;
}

/** Quarter turns for a right-angle rotation (0–3). */
export function rotationSteps(degrees: number): 0 | 1 | 2 | 3 {
  const turns = Math.round(normalizeRotation(degrees) / 90) % 4;
  return turns as 0 | 1 | 2 | 3;
}

/**
 * Order four unordered normalized corners as [TL, TR, BR, BL] by
 * comparing against the centroid: TL is the point most up-left, and the
 * rest follow clockwise. Throws unless given exactly four points.
 */
export function orderCorners(points: Point[]): [Point, Point, Point, Point] {
  if (points.length !== 4) throw new Error("orderCorners needs exactly four points");
  const cx = (points[0].x + points[1].x + points[2].x + points[3].x) / 4;
  const cy = (points[0].y + points[1].y + points[2].y + points[3].y) / 4;
  const top = points.filter((p) => p.y <= cy).sort((a, b) => a.x - b.x);
  const bottom = points.filter((p) => p.y > cy).sort((a, b) => a.x - b.x);
  if (top.length !== 2 || bottom.length !== 2) {
    // Degenerate layout (e.g. a line): fall back to angular sort.
    const sorted = [...points].sort((a, b) => {
      const aa = Math.atan2(a.y - cy, a.x - cx);
      const bb = Math.atan2(b.y - cy, b.x - cx);
      return aa - bb;
    });
    // Angular sort starts at +x axis; rotate so the topmost comes first.
    let start = 0;
    for (let i = 1; i < sorted.length; i++) {
      if (
        sorted[i].y < sorted[start].y ||
        (sorted[i].y === sorted[start].y && sorted[i].x < sorted[start].x)
      ) {
        start = i;
      }
    }
    const wound = [0, 1, 2, 3].map((k) => sorted[(start + k) % 4]);
    return wound as [Point, Point, Point, Point];
  }
  return [top[0], top[1], bottom[1], bottom[0]];
}

/** Shoelace area of a quad (absolute, in unit²). */
export function quadArea(quad: Point[]): number {
  if (quad.length !== 4) return 0;
  let sum = 0;
  for (let i = 0; i < 4; i++) {
    const a = quad[i];
    const b = quad[(i + 1) % 4];
    sum += a.x * b.y - b.x * a.y;
  }
  return Math.abs(sum) / 2;
}

/** True when the four corners are distinct, in range, and non-degenerate. */
export function isValidQuad(quad: Point[]): boolean {
  if (quad.length !== 4) return false;
  for (const p of quad) {
    if (!(p.x >= 0 && p.x <= 1 && p.y >= 0 && p.y <= 1)) return false;
  }
  const distinct =
    new Set(quad.map((p) => `${p.x.toFixed(6)},${p.y.toFixed(6)}`)).size === 4;
  if (!distinct) return false;
  if (quadArea(quad) <= 1e-6) return false;
  // T10 S6c: self-intersecting bow-ties can still pass the area gate
  // in rare near-symmetric layouts, so simplicity is part of validity.
  return isSimpleQuad(quad);
}

function orientation(a: Point, b: Point, c: Point): number {
  const v = (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x);
  if (v > 1e-12) return 1;
  if (v < -1e-12) return -1;
  return 0;
}

function onSegment(a: Point, b: Point, c: Point): boolean {
  return (
    Math.min(a.x, c.x) - 1e-9 <= b.x &&
    b.x <= Math.max(a.x, c.x) + 1e-9 &&
    Math.min(a.y, c.y) - 1e-9 <= b.y &&
    b.y <= Math.max(a.y, c.y) + 1e-9
  );
}

function segmentsIntersect(a: Point, b: Point, c: Point, d: Point): boolean {
  const o1 = orientation(a, b, c);
  const o2 = orientation(a, b, d);
  const o3 = orientation(c, d, a);
  const o4 = orientation(c, d, b);
  if (o1 !== o2 && o3 !== o4) return true;
  if (o1 === 0 && onSegment(a, c, b)) return true;
  if (o2 === 0 && onSegment(a, d, b)) return true;
  if (o3 === 0 && onSegment(c, a, d)) return true;
  if (o4 === 0 && onSegment(c, b, d)) return true;
  return false;
}

/**
 * T10 S6c: true when no two non-adjacent edges cross. Adjacent edges
 * share a corner, so only the two opposite pairs are tested. Mirrors
 * `EditMath.isSimpleQuad` exactly.
 */
export function isSimpleQuad(quad: Point[]): boolean {
  if (quad.length !== 4) return false;
  return (
    !segmentsIntersect(quad[0], quad[1], quad[2], quad[3]) &&
    !segmentsIntersect(quad[1], quad[2], quad[3], quad[0])
  );
}

/**
 * Apply gate for perspective mode: the shared validity (range, distinct
 * corners, area, no self-intersection). The UI disables Apply while this
 * is false. Mirrors the Kotlin gate used by `ImageEdit.apply`.
 */
export function isUsableQuad(quad: Point[]): boolean {
  return isValidQuad(quad);
}

/** Axis-aligned rect to a [TL, TR, BR, BL] quad. */
export function rectToQuad(rect: Rect): [Point, Point, Point, Point] {
  return [
    { x: rect.x, y: rect.y },
    { x: rect.x + rect.width, y: rect.y },
    { x: rect.x + rect.width, y: rect.y + rect.height },
    { x: rect.x, y: rect.y + rect.height },
  ];
}

/** Hard cap mirrored from the native `ImageEdit.MAX_PIXELS` (100 MP). */
export const MAX_PIXELS = 100_000_000;

function edgePx(a: Point, b: Point, imageW: number, imageH: number): number {
  const dx = (a.x - b.x) * imageW;
  const dy = (a.y - b.y) * imageH;
  return Math.sqrt(dx * dx + dy * dy);
}

/**
 * T9 S6b: width/height of the photographed sheet (Zhang & He,
 * "Whiteboard scanning and image enhancement", 2007, rectangle from a
 * single view with the principal point at the image center). Own
 * implementation from the paper (idea only from DocuScan's `WarpTarget`,
 * which ports Apache code and is not copied).
 *
 * The unit square maps to the centered quad through H = [a b c; d e f;
 * g h 1]. Orthogonality gives the aspect |K⁻¹h₁| / |K⁻¹h₂|.
 *
 * R9c S9a: with a KNOWN focal length in pixels (`focalPx`, from the
 * original's EXIF, principal point = image center after orientation
 * bake) the estimate is well-conditioned: aspect² =
 * ((a²+d²)/f² + g²) / ((b²+e²)/f² + h²). This stays valid with a single
 * vanishing point at infinity (strong foreshortening along one axis),
 * where the unknown-f path must give up. A null/NaN/non-positive
 * `focalPx` keeps the legacy unknown-f path: f² = -(a·b + d·e)/(g·h).
 *
 * Returns null when degenerate so the caller falls back to side lengths:
 * bad input, tiny edges, unsolvable homography, non-finite, or ratio
 * outside [0.2, 5]. Mirrors `EditMath.estimateAspect` exactly (same
 * order, same epsilons).
 */
export function estimateAspect(
  quad: Point[],
  imageW: number,
  imageH: number,
  focalPx?: number | null,
): number | null {
  try {
    if (quad.length !== 4 || !(imageW > 0) || !(imageH > 0)) return null;
    const xs = [0, 1, 2, 3].map((i) => quad[i].x * imageW - imageW / 2);
    const ys = [0, 1, 2, 3].map((i) => quad[i].y * imageH - imageH / 2);
    const edge = (i: number, j: number): number => {
      const dx = xs[i] - xs[j];
      const dy = ys[i] - ys[j];
      return Math.sqrt(dx * dx + dy * dy);
    };
    const top = edge(0, 1);
    const bot = edge(2, 3);
    const left = edge(0, 3);
    const right = edge(1, 2);
    if (![top, bot, left, right].every((v) => Number.isFinite(v))) return null;
    const meanW = 0.5 * (top + bot);
    const meanH = 0.5 * (left + right);
    if (!Number.isFinite(meanW) || !Number.isFinite(meanH) || meanW < 1 || meanH < 1) {
      return null;
    }
    const [x0, x1, x2, x3] = xs;
    const [y0, y1, y2, y3] = ys;
    const dx1 = x2 - x1;
    const dx2 = x2 - x3;
    const dy1 = y2 - y1;
    const dy2 = y2 - y3;
    const rhsx = x1 + x3 - x0 - x2;
    const rhsy = y1 + y3 - y0 - y2;
    const det = dx1 * dy2 - dx2 * dy1;
    if (!Number.isFinite(det) || Math.abs(det) < 1e-9) return null;
    const g = (rhsx * dy2 - dx2 * rhsy) / det;
    const h = (dx1 * rhsy - rhsx * dy1) / det;
    if (!Number.isFinite(g) || !Number.isFinite(h)) return null;
    if (Math.abs(g) < 1e-9 && Math.abs(h) < 1e-9) {
      const ratio = meanW / meanH;
      if (!Number.isFinite(ratio) || ratio < 0.2 || ratio > 5) return null;
      return ratio;
    }
    const a = (g + 1) * x1 - x0;
    const d = (g + 1) * y1 - y0;
    const b = (h + 1) * x3 - x0;
    const e = (h + 1) * y3 - y0;
    if (![a, d, b, e].every((v) => Number.isFinite(v))) return null;
    if (focalPx != null && Number.isFinite(focalPx) && focalPx > 0) {
      const fSq = focalPx * focalPx;
      const num = ((a * a + d * d) / fSq) + g * g;
      const den = ((b * b + e * e) / fSq) + h * h;
      if (!Number.isFinite(num) || !Number.isFinite(den) || den < 1e-12 || num <= 0) {
        return null;
      }
      const ratio = Math.sqrt(num / den);
      if (!Number.isFinite(ratio) || ratio < 0.2 || ratio > 5) return null;
      return ratio;
    }
    if (Math.abs(g) < 1e-9 || Math.abs(h) < 1e-9) return null;
    const denom = g * h;
    if (!Number.isFinite(denom) || Math.abs(denom) < 1e-12) return null;
    const fSq = -(a * b + d * e) / denom;
    if (!Number.isFinite(fSq) || fSq <= 0) return null;
    const num = ((a * a + d * d) / fSq) + g * g;
    const den = ((b * b + e * e) / fSq) + h * h;
    if (!Number.isFinite(num) || !Number.isFinite(den) || den < 1e-12 || num <= 0) {
      return null;
    }
    const ratio = Math.sqrt(num / den);
    if (!Number.isFinite(ratio) || ratio < 0.2 || ratio > 5) return null;
    return ratio;
  } catch {
    return null;
  }
}

/**
 * T26 S5/S6: relative tolerance between the projective aspect
 * (`estimateAspect`) and the stable edge aspect (`quadAspectEdge`)
 * beyond which the projective estimate is discarded for the edge
 * fallback — unless it snaps to standard paper (then it stays).
 * Measured on the 249 user-annotated photos: 12 quads disagree beyond
 * 10 %, every one warp-verified improving-or-neutral under the guard
 * (4 clear projective failures fixed, 3 snapping projectives kept);
 * the AGN 1921 distortion class disagrees by 10-63 % (49 % for the
 * device-00286 class, 46 % for the 00299 model-quad variant).
 * Mirrors `EditMath.ASPECT_DISAGREE_TOL` exactly.
 */
export const ASPECT_DISAGREE_TOL = 0.1;

/** Provenance paths for `AspectDecision.path` (mirrors `EditMath`). */
export const ASPECT_PATH_PROJECTIVE = "projective";
export const ASPECT_PATH_EDGE_NULL = "edge-null";
export const ASPECT_PATH_EDGE_DISAGREEMENT = "edge-disagreement";
export const ASPECT_PATH_NONE = "none";

export type AspectPath =
  | "projective"
  | "edge-null"
  | "edge-disagreement"
  | "none";

export interface AspectDecision {
  projective: number | null;
  edge: number | null;
  path: AspectPath;
}

/**
 * T26 S5/S6: edge-length ratio rail for quad acceptance. The 249 user
 * quads peak at 2.67; 4.0 fires on nothing real (S6: only the truly
 * degenerate abstains). Pixel-space (imageW/H), since normalized
 * space distorts the ratio on non-square frames. Mirrors
 * `EditMath.MAX_QUAD_EDGE_RATIO` exactly.
 */
export const MAX_QUAD_EDGE_RATIO = 4.0;

/**
 * T26 S5/S6: mean opposite-edge aspect (top+bottom over left+right),
 * the stable estimator the guard falls back to. Always defined for a
 * geometrically valid quad (unlike the projective estimate, null on
 * 42 % of the user quads); validated as the output-aspect ruler on
 * the user sets (by-type medians match physical paper in frame
 * orientation). Null on bad input, tiny edges or a ratio outside
 * [0.2, 5] (same domain as `estimateAspect`). Mirrors
 * `EditMath.quadAspectEdge` exactly.
 */
export function quadAspectEdge(
  quad: Point[],
  imageW: number,
  imageH: number,
): number | null {
  try {
    if (quad.length !== 4 || !(imageW > 0) || !(imageH > 0)) return null;
    const top = edgePx(quad[0], quad[1], imageW, imageH);
    const bot = edgePx(quad[2], quad[3], imageW, imageH);
    const left = edgePx(quad[0], quad[3], imageW, imageH);
    const right = edgePx(quad[1], quad[2], imageW, imageH);
    if (![top, bot, left, right].every((v) => Number.isFinite(v))) return null;
    const meanW = 0.5 * (top + bot);
    const meanH = 0.5 * (left + right);
    if (!Number.isFinite(meanW) || !Number.isFinite(meanH) || meanW < 1 || meanH < 1) {
      return null;
    }
    const ratio = meanW / meanH;
    if (!Number.isFinite(ratio) || ratio < 0.2 || ratio > 5) return null;
    return ratio;
  } catch {
    return null;
  }
}

/**
 * T26 S5/S6: which aspect estimate wins for `quadTargetSize`. Both
 * estimators are computed (`estimateAspect` with `focalPx`, plus the
 * stable `quadAspectEdge`); a null projective estimate keeps the
 * legacy max-edge fallback (`edge-null`). When both are defined but
 * disagree beyond `ASPECT_DISAGREE_TOL`, the projective estimate is
 * discarded — unless it snaps to standard paper within ±4 % (then it
 * stays): a snapping estimate is physical evidence the edge mean
 * cannot overrule. (An orientation flip across 1.0 is NOT its own
 * rule: measured on the 249 user quads + 862 applied v4 quads,
 * sub-tolerance flips fire only on already-bad quads and the fallback
 * lands on the wrong side of 1.0 there; above-tolerance flips are
 * already caught by the disagreement gate.) The output size is
 * therefore ALWAYS either today's projective size or today's
 * null-estimate fallback size, never a novel third value (S6: the
 * guard can only replace a self-contradicting estimate with the
 * existing fallback). Mirrors `EditMath.quadAspectDecision` exactly.
 */
export function quadAspectDecision(
  quad: Point[],
  imageW: number,
  imageH: number,
  focalPx?: number | null,
): AspectDecision {
  const edge = quadAspectEdge(quad, imageW, imageH);
  const projective = estimateAspect(quad, imageW, imageH, focalPx);
  if (projective === null) return { projective: null, edge, path: "edge-null" };
  if (edge === null) return { projective, edge: null, path: "projective" };
  if (Math.abs(projective - edge) / edge <= ASPECT_DISAGREE_TOL) {
    return { projective, edge, path: "projective" };
  }
  // Paper arbitration: a snapping projective estimate carries
  // physical evidence, so it keeps today's output.
  if (snapAspect(projective) !== projective) {
    return { projective, edge, path: "projective" };
  }
  return { projective, edge, path: "edge-disagreement" };
}

/**
 * T26 S6: true when the quad geometry is degenerate (one side
 * dwarfing another beyond anything in the 249 user quads). Extreme
 * corner angles and self-near-collinearity are already gated by
 * `isValidQuad` + convexity + the 30–150° sanity check; the gap was
 * the edge-length ratio. Mirrors `EditMath.isDegenerateQuad` exactly.
 */
export function isDegenerateQuad(
  quad: Point[],
  imageW: number,
  imageH: number,
): boolean {
  try {
    if (quad.length !== 4 || !(imageW > 0) || !(imageH > 0)) return true;
    const edges = [
      edgePx(quad[0], quad[1], imageW, imageH),
      edgePx(quad[2], quad[3], imageW, imageH),
      edgePx(quad[0], quad[3], imageW, imageH),
      edgePx(quad[1], quad[2], imageW, imageH),
    ];
    if (!edges.every((v) => Number.isFinite(v))) return true;
    const shortest = Math.min(...edges);
    const longest = Math.max(...edges);
    if (!(shortest > 0)) return true;
    return longest / shortest > MAX_QUAD_EDGE_RATIO;
  } catch {
    return true;
  }
}

/**
 * R9c S9a: true when the quad is the whole frame within
 * `IDENTITY_MARGIN`. A full-frame quad carries no sheet information (the
 * perspective fix is the identity), so `quadTargetSize` skips the paper
 * snap for it. Mirrors `EditMath.isNearFullFrame` exactly.
 */
export const IDENTITY_MARGIN = 0.03;

export function isNearFullFrame(quad: Point[], margin: number = IDENTITY_MARGIN): boolean {
  if (quad.length !== 4) return true;
  const refX = [0, 1, 1, 0];
  const refY = [0, 0, 1, 1];
  for (let i = 0; i < 4; i++) {
    if (Math.abs(quad[i].x - refX[i]) > margin) return false;
    if (Math.abs(quad[i].y - refY[i]) > margin) return false;
  }
  return true;
}

/**
 * R9c S9a: snap a sheet aspect to a standard paper ratio when it is
 * close (within ±`SNAP_TOLERANCE`): A4/A5 (1:√2), Oficio/Legal-AR
 * (216x340 → 1:1.574) and Carta/US-Letter (1:1.294). The estimate carries
 * the orientation: a landscape estimate snaps against the reciprocals.
 * Anything else (or a non-finite/non-positive input) passes through
 * unchanged. Mirrors `EditMath.snapAspect` exactly.
 */
export const SNAP_TOLERANCE = 0.04;

export function snapAspect(aspect: number): number {
  if (!Number.isFinite(aspect) || aspect <= 0) return aspect;
  // Portrait w/h ratios of the standard sheets.
  const papers = [1 / Math.sqrt(2), 216 / 340, 8.5 / 11];
  let best = aspect;
  let bestErr = SNAP_TOLERANCE;
  let found = false;
  for (const paper of papers) {
    for (const c of [paper, 1 / paper]) {
      const err = Math.abs(aspect - c) / c;
      if (err <= SNAP_TOLERANCE && (!found || err < bestErr)) {
        best = c;
        bestErr = err;
        found = true;
      }
    }
  }
  return best;
}

/**
 * Destination rectangle for a perspective fix (T9 S6b, R9c S9a with a
 * known `focalPx` in pixels from EXIF when available): the longer
 * measured edge keeps its length, the other derives from the snapped
 * projective aspect; a null estimate falls back to the legacy max-edge
 * size. Never exceeds `maxPixels`. The estimate carries the orientation:
 * aspect ≥ 1 → landscape, aspect < 1 → portrait.
 *
 * T26 S5/S6: `guardAspect` enables the aspect guard
 * (`quadAspectDecision`). The guard applies only to model-path quads
 * (the AutoCorrect page path passes `cornerSource != "none"`, the
 * editor autosave passes its flag); classic and manual quads keep the
 * legacy sizing (false). Mirrors `EditMath.quadTargetSize` exactly.
 */
export function quadTargetSize(
  quad: Point[],
  imageW: number,
  imageH: number,
  focalPx?: number | null,
  maxPixels: number = MAX_PIXELS,
  guardAspect: boolean = true,
): { width: number; height: number } {
  try {
    if (quad.length !== 4 || !(imageW > 0) || !(imageH > 0)) {
      return { width: 1, height: 1 };
    }
    const top = edgePx(quad[0], quad[1], imageW, imageH);
    const bot = edgePx(quad[2], quad[3], imageW, imageH);
    const left = edgePx(quad[0], quad[3], imageW, imageH);
    const right = edgePx(quad[1], quad[2], imageW, imageH);
    if (![top, bot, left, right].every((v) => Number.isFinite(v))) {
      return { width: 1, height: 1 };
    }
    const longPx = Math.max(top, bot, left, right);
    if (!Number.isFinite(longPx) || longPx < 1) return { width: 1, height: 1 };
    // T26 S5/S6: the aspect guard decides which estimate wins — on
    // model-path quads only (`guardAspect`); classic and manual quads
    // keep the legacy projective sizing. A "projective" decision keeps
    // today's snapped projective size; any edge path keeps the legacy
    // max-edge fallback size, so the output is always one of the two
    // pre-guard outputs (S6).
    const decision = quadAspectDecision(quad, imageW, imageH, focalPx);
    const legacyEstimated = estimateAspect(quad, imageW, imageH, focalPx);
    const estimated = !guardAspect
      ? legacyEstimated
      : decision.path === ASPECT_PATH_PROJECTIVE
        ? decision.projective
        : null;
    // A full-frame quad IS the frame: the fix is the identity, so no
    // paper snap (it would resize an untouched frame).
    const aspect = estimated === null ? null : isNearFullFrame(quad) ? estimated : snapAspect(estimated);
    let outW: number;
    let outH: number;
    if (aspect === null) {
      outW = Math.max(1, Math.round(Math.max(top, bot)));
      outH = Math.max(1, Math.round(Math.max(left, right)));
    } else if (aspect >= 1) {
      outW = Math.max(1, Math.round(longPx));
      outH = Math.max(1, Math.round(longPx / aspect));
    } else {
      outH = Math.max(1, Math.round(longPx));
      outW = Math.max(1, Math.round(longPx * aspect));
    }
    if (outW * outH <= maxPixels) return { width: outW, height: outH };
    const scale = Math.sqrt(maxPixels / (outW * outH));
    return {
      width: Math.max(1, Math.round(outW * scale)),
      height: Math.max(1, Math.round(outH * scale)),
    };
  } catch {
    return { width: 1, height: 1 };
  }
}

/**
 * Edited-output filter (T8 S6a): `original` keeps the pre-filter pipeline
 * (the default, and the only option for photos); `enhanced` lifts the
 * paper and the ink; `bw` binarizes. Applies to the edited file only.
 */
export type EditFilter = "original" | "enhanced" | "bw";

export const EDIT_FILTERS: EditFilter[] = ["original", "enhanced", "bw"];

/** Missing or unknown values fall back to `original` (never a rejection). */
export function parseEditFilter(value: unknown): EditFilter {
  if (value === "enhanced" || value === "bw") return value;
  return "original";
}

/**
 * Filter persisted with the page edit: the edited file's filter, or
 * `original` when there is no edited file yet (or it carries junk).
 * Re-editing starts from this value so the selector shows the current one.
 */
export function editedFilter(
  files: Array<{ role: string; filter?: string | null }>,
): EditFilter {
  const edited = files.find((file) => file.role === "edited");
  return parseEditFilter(edited?.filter ?? null);
}
