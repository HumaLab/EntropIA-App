/**
 * Persisted edit parameters (R7a S7). The editor state (rotation,
 * straighten, crop/quad, filter) survives reopening: it is stored per
 * page (documents) or per item (photos) as JSON in the phone-local
 * `edit_state` table — never in the exported manifest.
 *
 * Lenient by design: missing or corrupt values fall back to the empty
 * (identity) edit, exactly like `parseEditFilter` and the inset quad.
 */

import { clampCropRect, cropRectToPercent, defaultFullCrop } from "./crop-box";
import type { EditOptions } from "./capture";
import { parseEditFilter, type EditFilter, type Point } from "./image-edit";
import {
  buildEditOptions,
  defaultInsetQuad,
  isUsableQuad,
  type EditMode,
} from "./quad-editor";
import { clampStraightenAngle } from "./straighten-dial";

export interface EditCropState {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface EditParams {
  quarterTurns: 0 | 1 | 2 | 3;
  straighten: number;
  useCrop: boolean;
  crop: EditCropState;
  mode: EditMode;
  quad: [Point, Point, Point, Point];
  filter: EditFilter;
}

/** Identity edit: reopening shows the original untouched. */
export function emptyEditParams(): EditParams {
  return {
    quarterTurns: 0,
    straighten: 0,
    useCrop: false,
    crop: defaultFullCrop(),
    mode: "rectangle",
    quad: defaultInsetQuad(),
    filter: "original",
  };
}

function isPoint(value: unknown): value is Point {
  if (typeof value !== "object" || value === null) return false;
  const point = value as { x?: unknown; y?: unknown };
  return (
    typeof point.x === "number" &&
    Number.isFinite(point.x) &&
    typeof point.y === "number" &&
    Number.isFinite(point.y)
  );
}

function parseCrop(value: unknown): EditCropState {
  if (typeof value === "object" && value !== null) {
    const rect = value as Record<string, unknown>;
    const parts = [rect.x, rect.y, rect.width, rect.height];
    if (parts.every((part) => typeof part === "number" && Number.isFinite(part))) {
      const clamped = clampCropRect({
        x: rect.x as number,
        y: rect.y as number,
        width: rect.width as number,
        height: rect.height as number,
      });
      return clamped;
    }
  }
  return defaultFullCrop();
}

function parseQuad(value: unknown): [Point, Point, Point, Point] {
  if (Array.isArray(value) && value.length === 4 && value.every(isPoint)) {
    const quad = (value as Point[]).map((point) => ({ x: point.x, y: point.y }));
    if (isUsableQuad(quad)) return quad as [Point, Point, Point, Point];
  }
  return defaultInsetQuad();
}

/**
 * Parse stored params (a JSON string, a plain object, null or garbage).
 * Anything missing or invalid falls back to the identity edit.
 */
export function parseEditParams(raw: unknown): EditParams {
  const fallback = emptyEditParams();
  let source: Record<string, unknown> | null = null;
  if (typeof raw === "string") {
    try {
      const parsed: unknown = JSON.parse(raw);
      if (typeof parsed === "object" && parsed !== null) {
        source = parsed as Record<string, unknown>;
      }
    } catch {
      source = null;
    }
  } else if (typeof raw === "object" && raw !== null) {
    source = raw as Record<string, unknown>;
  }
  if (!source) return fallback;
  const turns = source.quarterTurns;
  const quarterTurns = (
    typeof turns === "number" && Number.isFinite(turns)
      ? ((Math.round(turns) % 4) + 4) % 4
      : 0
  ) as 0 | 1 | 2 | 3;
  const straightenRaw = source.straighten;
  const straighten =
    typeof straightenRaw === "number" && Number.isFinite(straightenRaw)
      ? clampStraightenAngle(straightenRaw)
      : 0;
  return {
    quarterTurns,
    straighten,
    useCrop: source.useCrop === true,
    crop: parseCrop(source.crop),
    mode: source.mode === "perspective" ? "perspective" : "rectangle",
    quad: parseQuad(source.quad),
    filter: parseEditFilter(source.filter),
  };
}

/** Params → the JSON stored in `edit_state`. */
export function serializeEditParams(params: EditParams): string {
  return JSON.stringify({
    quarterTurns: params.quarterTurns,
    straighten: params.straighten,
    useCrop: params.useCrop,
    crop: params.crop,
    mode: params.mode,
    quad: params.quad,
    filter: params.filter,
  });
}

/** Params → the `EditOptions` wire shape for `edit_photo`. */
export function editParamsToOptions(
  params: EditParams,
  showFilter: boolean,
): EditOptions {
  return buildEditOptions({
    mode: params.mode,
    rotationDegrees: params.quarterTurns * 90,
    straightenDegrees: params.straighten,
    useCrop: params.useCrop,
    crop: cropRectToPercent(clampCropRect(params.crop)),
    quad: params.quad,
    filter: params.filter,
    showFilter,
  });
}

/** True when the params change the output (Reset has something to undo). */
export function hasEdits(params: EditParams): boolean {
  return (
    params.quarterTurns !== 0 ||
    params.straighten !== 0 ||
    params.useCrop ||
    params.mode === "perspective" ||
    params.filter !== "original"
  );
}
