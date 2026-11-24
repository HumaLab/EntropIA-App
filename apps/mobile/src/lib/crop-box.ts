/**
 * Touch crop-box geometry (R2 S2). Pure helpers for the PageEditor
 * «Recorte» mode: dragging 4 corner + 4 edge handles and the box body
 * produces the same normalized `crop` rect (0-1 units) the old numeric
 * inputs produced via `buildEditOptions`.
 *
 * Coordinates are normalized to [0, 1] relative to the source image,
 * matching `EditOptions.crop` (`image-edit.ts` Rect).
 */

import type { Rect } from "./image-edit";

/** Draggable parts of the crop box (8 handles + body move). */
export type CropHandle = "nw" | "ne" | "sw" | "se" | "n" | "s" | "e" | "w" | "move";

/** Minimum box side in normalized units (keeps the rect usable). */
export const CROP_MIN_SIZE = 0.08;

/** Untouched crop: the full image (rectangle mode sends no crop). */
export function defaultFullCrop(): Rect {
  return { x: 0, y: 0, width: 1, height: 1 };
}

/** True when the box still covers the whole image. */
export function isFullCrop(rect: Rect): boolean {
  return (
    rect.x <= 0 && rect.y <= 0 && rect.x + rect.width >= 1 && rect.y + rect.height >= 1
  );
}

function clampUnit(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.min(1, Math.max(0, value));
}

/** Keep the box inside the image and above the minimum size. */
export function clampCropRect(rect: Rect): Rect {
  const width = Math.min(1, Math.max(CROP_MIN_SIZE, rect.width || 0));
  const height = Math.min(1, Math.max(CROP_MIN_SIZE, rect.height || 0));
  const x = Math.min(1 - width, Math.max(0, rect.x || 0));
  const y = Math.min(1 - height, Math.max(0, rect.y || 0));
  return { x, y, width, height };
}

/**
 * New box after dragging `handle` by a normalized delta. Corners keep
 * the opposite corner fixed, edges move one side, `move` translates the
 * whole box. Everything clamps to the image with the minimum size.
 */
export function dragCropRect(start: Rect, handle: CropHandle, dx: number, dy: number): Rect {
  const base = clampCropRect(start);
  const ddx = Number.isFinite(dx) ? dx : 0;
  const ddy = Number.isFinite(dy) ? dy : 0;
  switch (handle) {
    case "move": {
      return {
        x: Math.min(1 - base.width, Math.max(0, base.x + ddx)),
        y: Math.min(1 - base.height, Math.max(0, base.y + ddy)),
        width: base.width,
        height: base.height,
      };
    }
    case "nw":
    case "ne":
    case "sw":
    case "se": {
      const west = handle === "nw" || handle === "sw";
      const north = handle === "nw" || handle === "ne";
      const fixedRight = base.x + base.width;
      const fixedBottom = base.y + base.height;
      let x = base.x;
      let y = base.y;
      let width = base.width;
      let height = base.height;
      if (west) {
        x = clampUnit(base.x + ddx);
        const maxX = fixedRight - CROP_MIN_SIZE;
        if (x > maxX) x = Math.max(0, maxX);
        width = fixedRight - x;
      } else {
        width = Math.min(fixedRight + ddx, 1) - base.x;
        if (width < CROP_MIN_SIZE) width = CROP_MIN_SIZE;
      }
      if (north) {
        y = clampUnit(base.y + ddy);
        const maxY = fixedBottom - CROP_MIN_SIZE;
        if (y > maxY) y = Math.max(0, maxY);
        height = fixedBottom - y;
      } else {
        height = Math.min(fixedBottom + ddy, 1) - base.y;
        if (height < CROP_MIN_SIZE) height = CROP_MIN_SIZE;
      }
      return clampCropRect({ x, y, width, height });
    }
    case "n": {
      const fixedBottom = base.y + base.height;
      let y = clampUnit(base.y + ddy);
      const maxY = fixedBottom - CROP_MIN_SIZE;
      if (y > maxY) y = Math.max(0, maxY);
      return clampCropRect({ x: base.x, y, width: base.width, height: fixedBottom - y });
    }
    case "s": {
      let height = base.y + base.height + ddy - base.y;
      height = Math.min(1 - base.y, Math.max(CROP_MIN_SIZE, height));
      return clampCropRect({ x: base.x, y: base.y, width: base.width, height });
    }
    case "w": {
      const fixedRight = base.x + base.width;
      let x = clampUnit(base.x + ddx);
      const maxX = fixedRight - CROP_MIN_SIZE;
      if (x > maxX) x = Math.max(0, maxX);
      return clampCropRect({ x, y: base.y, width: fixedRight - x, height: base.height });
    }
    case "e": {
      let width = base.x + base.width + ddx - base.x;
      width = Math.min(1 - base.x, Math.max(CROP_MIN_SIZE, width));
      return clampCropRect({ x: base.x, y: base.y, width, height: base.height });
    }
  }
}

export interface CropPercent {
  x: number;
  y: number;
  width: number;
  height: number;
}

/**
 * Normalized rect → the `CropPercent` units (0-100) `buildEditOptions`
 * expects (the same values the removed numeric inputs produced).
 */
export function cropRectToPercent(rect: Rect): CropPercent {
  return {
    x: rect.x * 100,
    y: rect.y * 100,
    width: rect.width * 100,
    height: rect.height * 100,
  };
}
