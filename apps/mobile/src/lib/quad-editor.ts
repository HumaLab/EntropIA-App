/**
 * Perspective-quad editor logic (T10 S6c). Pure, unit-tested helpers for
 * `PageEditor.svelte`: the «Rectángulo / Perspectiva» mode switch, handle
 * clamping, quad validity for Apply, the wire conversion, the suggestion
 * preload (never auto-apply) and the edit builder that pins the legacy
 * rectangle path.
 *
 * Operation order (mirrors `ImageEdit.apply` in Kotlin — quad applies to
 * the oriented original, then rotation steps, then straighten, then the
 * filter — see EDIT_APPLY_ORDER):
 *   oriented-original → quad → rotation → straighten → filter
 */

import { isSimpleQuad, isUsableQuad, isValidQuad, type Point } from "./image-edit";
import type { EditCrop, EditOptions, EditQuad } from "./capture";

export { isSimpleQuad, isUsableQuad, isValidQuad };

export type EditMode = "rectangle" | "perspective";

/** Default perspective start: full image minus a small inset. */
export const QUAD_INSET = 0.03;

/**
 * Documented apply order, Kotlin `ImageEdit.apply` and this builder agree:
 * the quad runs on the EXIF-oriented original, quarter-turn rotation next,
 * then the small straightening angle, then the edited-output filter.
 */
export const EDIT_APPLY_ORDER = [
  "oriented-original",
  "quad",
  "rotation",
  "straighten",
  "filter",
] as const;

/** Full image minus `inset` as [TL, TR, BR, BL]. */
export function defaultInsetQuad(
  inset: number = QUAD_INSET,
): [Point, Point, Point, Point] {
  const a = Math.min(Math.max(inset, 0), 0.4);
  return [
    { x: a, y: a },
    { x: 1 - a, y: a },
    { x: 1 - a, y: 1 - a },
    { x: a, y: 1 - a },
  ];
}

/** Keep one dragged handle inside the image. */
export function clampQuadPoint(p: Point): Point {
  const x = Number.isFinite(p.x) ? Math.min(1, Math.max(0, p.x)) : 0;
  const y = Number.isFinite(p.y) ? Math.min(1, Math.max(0, p.y)) : 0;
  return { x, y };
}

/** Keep every corner inside the image. */
export function clampQuad(quad: Point[]): Point[] {
  return quad.map(clampQuadPoint);
}

/** Points [TL, TR, BR, BL] → the `EditQuad` wire shape. */
export function editQuadFromPoints(quad: Point[]): EditQuad {
  const [tl, tr, br, bl] = quad;
  return {
    topLeft: { x: tl.x, y: tl.y },
    topRight: { x: tr.x, y: tr.y },
    bottomRight: { x: br.x, y: br.y },
    bottomLeft: { x: bl.x, y: bl.y },
  };
}

/** `EditQuad` wire shape → points [TL, TR, BR, BL]. */
export function pointsFromEditQuad(q: EditQuad): [Point, Point, Point, Point] {
  return [
    { x: q.topLeft.x, y: q.topLeft.y },
    { x: q.topRight.x, y: q.topRight.y },
    { x: q.bottomRight.x, y: q.bottomRight.y },
    { x: q.bottomLeft.x, y: q.bottomLeft.y },
  ];
}

export interface InitialQuadResolution {
  quad: [Point, Point, Point, Point];
  /** True when the handles were preloaded from the auto suggestion. */
  fromSuggestion: boolean;
  /**
   * Always false: the suggestion only preloads the handles, the user
   * must still tap Apply (S6c: never auto-applies).
   */
  autoApplied: false;
}

/**
 * Initial handles for perspective mode: a valid prior quad wins (re-edit
 * keeps its corners), else a valid suggestion preloads the handles with
 * the «suggested» notice, else the inset default. Never auto-applies.
 */
export function resolveInitialPerspectiveQuad(args: {
  priorQuad: Point[] | null;
  suggestion: Point[] | null;
  inset?: number;
}): InitialQuadResolution {
  const inset = args.inset ?? QUAD_INSET;
  if (args.priorQuad && args.priorQuad.length === 4 && isUsableQuad(args.priorQuad)) {
    const [a, b, c, d] = args.priorQuad;
    return {
      quad: [
        { x: a.x, y: a.y },
        { x: b.x, y: b.y },
        { x: c.x, y: c.y },
        { x: d.x, y: d.y },
      ],
      fromSuggestion: false,
      autoApplied: false,
    };
  }
  if (args.suggestion && args.suggestion.length === 4 && isUsableQuad(args.suggestion)) {
    const [a, b, c, d] = args.suggestion;
    return {
      quad: [
        { x: a.x, y: a.y },
        { x: b.x, y: b.y },
        { x: c.x, y: c.y },
        { x: d.x, y: d.y },
      ],
      fromSuggestion: true,
      autoApplied: false,
    };
  }
  return { quad: defaultInsetQuad(inset), fromSuggestion: false, autoApplied: false };
}

export interface CropPercent {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface EditBuilderArgs {
  mode: EditMode;
  rotationDegrees: number;
  straightenDegrees: number;
  useCrop: boolean;
  crop: CropPercent;
  quad: Point[];
  filter: "original" | "enhanced" | "bw";
  showFilter: boolean;
  /** T12 B: when true the derived file is dewarped after geometry. */
  dewarp?: boolean;
}

function clampPercent(value: number): number {
  if (Number.isNaN(value)) return 0;
  return Math.min(100, Math.max(0, value));
}

/**
 * Builds the `EditOptions` for `edit_photo`. Rectangle mode is byte-for-
 * byte the legacy path (crop or nothing, never a quad); perspective mode
 * sends the quad and never the crop (the native side lets the quad win,
 * but the wire stays unambiguous).
 */
export function buildEditOptions(args: EditBuilderArgs): EditOptions {
  const quarterTurns = Math.round(args.rotationDegrees / 90);
  const options: EditOptions = {
    rotationDegrees: quarterTurns * 90,
    straightenDegrees: Math.min(15, Math.max(-15, args.straightenDegrees || 0)),
    quality: 90,
  };
  if (args.showFilter) options.filter = args.filter;
  // T12 B: the dewarp step travels after perspective/rotation;
  // absent keeps the geometric edit exactly as before.
  if (args.dewarp === true) options.dewarp = true;
  if (args.mode === "perspective") {
    const clamped = clampQuad(args.quad).slice(0, 4);
    if (clamped.length === 4) {
      const [tl, tr, br, bl] = clamped as [Point, Point, Point, Point];
      options.quad = editQuadFromPoints([tl, tr, br, bl]);
    }
    return options;
  }
  if (args.useCrop) {
    const x = clampPercent(args.crop.x) / 100;
    const y = clampPercent(args.crop.y) / 100;
    const w = clampPercent(args.crop.width) / 100;
    const h = clampPercent(args.crop.height) / 100;
    if (w > 0 && h > 0 && x + w <= 1.001 && y + h <= 1.001) {
      const crop: EditCrop = {
        x,
        y,
        width: Math.min(w, 1 - x),
        height: Math.min(h, 1 - y),
      };
      options.crop = crop;
    }
  }
  return options;
}
