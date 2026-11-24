/**
 * Rotation-fit math (R7a S7). Pure helpers for the page editor: when the
 * preview is rotated (quarter turns and the small straightening angle),
 * the whole rotated image must fit inside the frame (contain) instead of
 * clipping at the sides. The stage keeps a fixed size; the image +
 * overlays live in a centered wrapper with
 * `transform: rotate(total) scale(fit)`, and pointer deltas/points map
 * back to image-normalized units through the inverse transform.
 *
 * Screen coordinates use y-down (CSS pixels). A positive angle rotates
 * clockwise on screen, matching CSS `rotate()`.
 */

export interface FrameSize {
  width: number;
  height: number;
}

/** Normalize degrees to [0, 360). */
export function normalizeDegrees(degrees: number): number {
  if (!Number.isFinite(degrees)) return 0;
  return ((degrees % 360) + 360) % 360;
}

function validExtent(value: number): boolean {
  return Number.isFinite(value) && value > 0;
}

/**
 * Axis-aligned box of a `w × h` image rotated by `degrees`:
 * `|w·cos| + |h·sin|` by `|w·sin| + |h·cos|`. Invalid input → 1×1
 * (same fallback style as `quadTargetSize`).
 */
export function rotatedBoundingSize(
  width: number,
  height: number,
  degrees: number,
): FrameSize {
  if (!validExtent(width) || !validExtent(height) || !Number.isFinite(degrees)) {
    return { width: 1, height: 1 };
  }
  const radians = (normalizeDegrees(degrees) * Math.PI) / 180;
  const cos = Math.abs(Math.cos(radians));
  const sin = Math.abs(Math.sin(radians));
  return {
    width: width * cos + height * sin,
    height: width * sin + height * cos,
  };
}

/**
 * Scale (≤ 1, never 0) so the `imageW × imageH` picture rotated by
 * `degrees` fits inside `frameW × frameH` (contain). The caller passes
 * the already contain-fitted image size, so the unrotated case is 1.
 * Invalid input → 1 (show the image rather than hiding it).
 */
export function rotationFitScale(
  imageW: number,
  imageH: number,
  frameW: number,
  frameH: number,
  degrees: number,
): number {
  if (
    !validExtent(imageW) ||
    !validExtent(imageH) ||
    !validExtent(frameW) ||
    !validExtent(frameH) ||
    !Number.isFinite(degrees)
  ) {
    return 1;
  }
  const box = rotatedBoundingSize(imageW, imageH, degrees);
  const scale = Math.min(frameW / box.width, frameH / box.height);
  if (!Number.isFinite(scale) || scale <= 0) return 1;
  return Math.min(1, scale);
}

/**
 * Contain-fit of a natural `natW × natH` image inside a frame, keeping
 * the aspect. Invalid input → 0×0 (the caller shows a skeleton).
 */
export function containFit(
  natW: number,
  natH: number,
  frameW: number,
  frameH: number,
): FrameSize {
  if (
    !validExtent(natW) ||
    !validExtent(natH) ||
    !validExtent(frameW) ||
    !validExtent(frameH)
  ) {
    return { width: 0, height: 0 };
  }
  const scale = Math.min(frameW / natW, frameH / natH);
  if (!Number.isFinite(scale) || scale <= 0) return { width: 0, height: 0 };
  return { width: natW * scale, height: natH * scale };
}

function inverseRotate(
  dx: number,
  dy: number,
  totalDegrees: number,
): { x: number; y: number } {
  const radians = (normalizeDegrees(totalDegrees) * Math.PI) / 180;
  const cos = Math.cos(radians);
  const sin = Math.sin(radians);
  // Inverse of the screen-clockwise rotation.
  return { x: dx * cos + dy * sin, y: -dx * sin + dy * cos };
}

function validScale(value: number): boolean {
  return Number.isFinite(value) && value > 0;
}

/**
 * Client-pixel drag delta → image-normalized delta: undo the wrapper
 * `rotate(total) scale(fit)` and divide by the fitted image size.
 * Invalid input → {0, 0}.
 */
export function clientDeltaToImageDelta(
  dxPx: number,
  dyPx: number,
  totalDegrees: number,
  fitScale: number,
  imageW: number,
  imageH: number,
): { dx: number; dy: number } {
  if (
    !Number.isFinite(dxPx) ||
    !Number.isFinite(dyPx) ||
    !Number.isFinite(totalDegrees) ||
    !validScale(fitScale) ||
    !validExtent(imageW) ||
    !validExtent(imageH)
  ) {
    return { dx: 0, dy: 0 };
  }
  const local = inverseRotate(dxPx, dyPx, totalDegrees);
  return { dx: local.x / fitScale / imageW, dy: local.y / fitScale / imageH };
}

/**
 * Client-pixel point → image-normalized point. The fitted image is
 * centered at (`centerX`, `centerY`) and shown through the same wrapper
 * transform. Invalid input → {0, 0}.
 */
export function clientPointToImageNorm(
  px: number,
  py: number,
  centerX: number,
  centerY: number,
  imageW: number,
  imageH: number,
  totalDegrees: number,
  fitScale: number,
): { x: number; y: number } {
  if (
    !Number.isFinite(px) ||
    !Number.isFinite(py) ||
    !Number.isFinite(centerX) ||
    !Number.isFinite(centerY) ||
    !Number.isFinite(totalDegrees) ||
    !validScale(fitScale) ||
    !validExtent(imageW) ||
    !validExtent(imageH)
  ) {
    return { x: 0, y: 0 };
  }
  const local = inverseRotate(px - centerX, py - centerY, totalDegrees);
  return {
    x: local.x / fitScale / imageW + 0.5,
    y: local.y / fitScale / imageH + 0.5,
  };
}
