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

/**
 * T12 B: reversible page-dewarp step (UVDoc, Advanced mode). Present
 * means `edit_photo` re-encodes the derived file through the dewarper
 * after perspective/rotation; absent keeps the geometric edit exactly
 * as before. Phone-local like every other edit param (never exported).
 */
export interface DewarpEditState {
  model: string;
  version: string;
  sha256: string;
}

export interface EditParams {
  quarterTurns: 0 | 1 | 2 | 3;
  straighten: number;
  useCrop: boolean;
  crop: EditCropState;
  mode: EditMode;
  quad: [Point, Point, Point, Point];
  filter: EditFilter;
  /**
   * R9b: true when these params were produced by the automatic
   * correction (never by a user gesture). Lets the one-time repair
   * tell a bogus auto trim apart from a manual crop; the editor clears
   * it on open (from then on the params are the user's).
   */
  auto: boolean;
  /**
   * T6 S6 (D8): provenance of the automatic steps (engine, model id,
   * version, sha256, confidence), e.g. `{ orientation: {...} }`. It is
   * history: a later manual edit keeps it so the record of which model
   * proposed the derived version is never lost. Absent on old rows.
   */
  processing?: Record<string, unknown>;
  /**
   * T12 B: reversible page-dewarp step (`edit_photo` applies UVDoc
   * after perspective/rotation when present). «Restablecer» drops it
   * with the rest of the params.
   */
  dewarp?: DewarpEditState;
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
    auto: false,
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
    dewarp: parseDewarp(source.dewarp),
    // R9b: only an explicit `auto: true` marks an auto edit. Old rows
    // (and manual crops) read `false`, so the repair never confuses a
    // user crop with a bogus auto trim.
    auto: source.auto === true,
    ...(isPlainObject(source.processing) ? { processing: source.processing } : {}),
  };
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/**
 * Lenient dewarp marker: all three strings non-empty, else absent.
 * Anything malformed reads as no dewarp step (the geometric edit).
 */
function parseDewarp(value: unknown): DewarpEditState | undefined {
  if (!isPlainObject(value)) return undefined;
  const model = value.model;
  const version = value.version;
  const sha256 = value.sha256;
  if (
    typeof model !== "string" ||
    model.length === 0 ||
    typeof version !== "string" ||
    version.length === 0 ||
    typeof sha256 !== "string" ||
    sha256.length === 0
  ) {
    return undefined;
  }
  return { model, version, sha256 };
}

/**
 * R7c R3-003: decide how the editor opens when an edited file may predate
 * the params table. Pages/photos edited before R7a have an edited file
 * but no `edit_state` row: the params behind that file are unknowable
 * (the file is the only record), so the editor opens from the identity
 * edit with a warning banner instead of silently replacing the file on
 * open. What IS known is prefilled: the stored `files.filter` for
 * documents (photos keep the pre-filter pipeline, always `original`).
 *
 * The editor additionally arms a gesture guard on `legacy: true` so the
 * first committed save only happens after a real user gesture (drag end,
 * ruler release, rotation, filter change) — browsing modes never replaces
 * the legacy file — and «Restablecer» keeps working from the identity.
 */
export interface LegacyEditInput {
  /** Persisted params (`store_get_edit_state`) or null for a fresh edit. */
  initialParamsJson: string | null;
  /** Whether an edited file already exists for this page/item. */
  hasEditedFile: boolean;
  /** Stored `files.filter` of the edited file (documents only). */
  storedFilter?: unknown;
}

export interface ResolvedInitialEdit {
  params: EditParams;
  /**
   * True for a pre-R7a edit: show «Esta página tiene una edición
   * anterior…» and guard the file until the first gesture.
   */
  legacy: boolean;
}

export function resolveInitialEdit(input: LegacyEditInput): ResolvedInitialEdit {
  const params = parseEditParams(input.initialParamsJson);
  // R9b: the editor now owns the params (the «corregida» chip goes with
  // it): a user-owned edit is never marked auto, so later saves from
  // here cannot be mistaken for automatic corrections.
  const owned = { ...params, auto: false };
  if (input.initialParamsJson !== null || !input.hasEditedFile) {
    return { params: owned, legacy: false };
  }
  return {
    params: { ...owned, filter: parseEditFilter(input.storedFilter) },
    legacy: true,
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
    // R9b: explicit so the repair can tell auto trims from user crops.
    auto: params.auto === true,
    // Only when present, so rows without provenance serialize as before.
    ...(params.processing ? { processing: params.processing } : {}),
    // T12 B: only when the dewarp step is on, so rows without it
    // serialize exactly as before.
    ...(params.dewarp ? { dewarp: params.dewarp } : {}),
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
    // T12 B: the dewarp step travels after perspective/rotation;
    // absent keeps the geometric edit exactly as before.
    ...(params.dewarp != null ? { dewarp: true as const } : {}),
  });
}

/** True when the params change the output (Reset has something to undo). */
export function hasEdits(params: EditParams): boolean {
  return (
    params.quarterTurns !== 0 ||
    params.straighten !== 0 ||
    params.useCrop ||
    params.mode === "perspective" ||
    params.filter !== "original" ||
    params.dewarp != null
  );
}
