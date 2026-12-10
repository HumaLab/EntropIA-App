/**
 * Pure zoom/pan math for the fullscreen photo viewer (T3/T4 blur fix).
 *
 * The item/page view shows a natively generated ~2048 px preview (cached
 * under `cacheDir/thumbs`, so the `$APPCACHE/thumbs/**` asset scope keeps
 * working); lists keep the small 512 px thumbnails. The viewer zooms that
 * same preview file with CSS transforms — full images never cross the
 * IPC bridge.
 */

export const MIN_ZOOM = 1;
export const MAX_ZOOM = 4;

export const LIST_THUMB_MAX_DIMENSION = 512;
export const DETAIL_PREVIEW_MAX_DIMENSION = 2048;

export type PreviewKind = "list" | "detail";

/**
 * Native max side (px) for each context: lists stay small, the item/page
 * view is screen-size.
 */
export function previewMaxDimension(kind: PreviewKind): number {
  return kind === "detail" ? DETAIL_PREVIEW_MAX_DIMENSION : LIST_THUMB_MAX_DIMENSION;
}

/** Clamp a zoom factor to [MIN_ZOOM, MAX_ZOOM]; non-finite falls back to 1. */
export function clampScale(scale: number): number {
  if (!Number.isFinite(scale)) return MIN_ZOOM;
  return Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, scale));
}

export interface Pan {
  x: number;
  y: number;
}

export interface Size {
  width: number;
  height: number;
}

function clampAxis(offset: number, scaled: number, viewport: number): number {
  if (!Number.isFinite(offset)) return 0;
  const overflow = (scaled - viewport) / 2;
  if (overflow <= 0) return 0;
  return Math.min(overflow, Math.max(-overflow, offset));
}

/**
 * Clamp a pan offset (px) so the scaled image never leaves empty space
 * beyond its edges: when the scaled side fits the viewport the offset is
 * 0 (centered); otherwise it stays within ±(scaled − viewport)/2.
 */
export function clampPan(
  pan: Pan,
  imageSize: Size,
  viewportSize: Size,
  scale: number,
): Pan {
  const s = clampScale(scale);
  return {
    x: clampAxis(pan.x, imageSize.width * s, viewportSize.width),
    y: clampAxis(pan.y, imageSize.height * s, viewportSize.height),
  };
}

/** Pinch helper: apply a finger-distance ratio to the current zoom. */
export function zoomByPinch(current: number, ratio: number): number {
  if (!Number.isFinite(current) || !Number.isFinite(ratio) || ratio <= 0) {
    return clampScale(current);
  }
  return clampScale(current * ratio);
}

/**
 * I4 S12 (07 `s-visor`): double-tap toggles 100 % <-> 200 %; any other
 * zoom double-taps back to the 200 % step (artboard prototype rule).
 */
export const DOUBLE_TAP_ZOOM = 2;

export function toggleDoubleTapZoom(scale: number): number {
  return clampScale(scale) === DOUBLE_TAP_ZOOM ? MIN_ZOOM : DOUBLE_TAP_ZOOM;
}

/** I4 S12 (07 `s-visor`): −/+ buttons step ±50 %, clamped to [1, 4]. */
export const ZOOM_STEP = 0.5;

export function stepZoom(scale: number, direction: 1 | -1): number {
  const stepped = clampScale(scale) + direction * ZOOM_STEP;
  // Halves stay exact in binary; round anyway so 1.5 − 0.5 reads 1.
  return clampScale(Math.round(stepped * 2) / 2);
}

/** I4 S12 (07 `s-visor`): zoom tag text, e.g. `100 %`, `200 %`. */
export function formatZoomPercent(scale: number): string {
  return `${Math.round(clampScale(scale) * 100)} %`;
}
