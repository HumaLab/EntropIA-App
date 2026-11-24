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
  return quadArea(quad) > 1e-6;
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
