/**
 * Straighten-dial mapping (R2 S2). Pure helpers for the PageEditor
 * «Enderezar» ruler: finger travel → degrees in 0.5° steps over
 * [-15, 15], snapping to 0 within ±0.5°. Mirrors the artboard ruler
 * (`design/rediseno-tactil/01-archivo-nocturno.html`: 8 px per degree).
 */

/** Ruler range and step (degrees). */
export const STRAIGHTEN_MIN = -15;
export const STRAIGHTEN_MAX = 15;
export const STRAIGHTEN_STEP = 0.5;

/** Snap window around 0° (encaje al centro). */
export const STRAIGHTEN_SNAP = 0.5;

/** Finger travel per degree (artboard: 8 px/°). */
export const PX_PER_DEGREE = 8;

/** Round to the ruler step. */
export function roundToStep(value: number, step: number = STRAIGHTEN_STEP): number {
  if (!Number.isFinite(value)) return 0;
  return Math.round(value / step) * step;
}

/** Clamp to the ruler range. */
export function clampStraightenAngle(value: number): number {
  if (!Number.isFinite(value)) return 0;
  return Math.min(STRAIGHTEN_MAX, Math.max(STRAIGHTEN_MIN, value));
}

/**
 * Live angle while dragging: start angle plus finger travel, rounded to
 * the step and clamped to the range.
 */
export function angleFromDrag(
  startAngle: number,
  dxPx: number,
  pxPerDegree: number = PX_PER_DEGREE,
): number {
  const scale = Number.isFinite(pxPerDegree) && pxPerDegree > 0 ? pxPerDegree : PX_PER_DEGREE;
  const travel = Number.isFinite(dxPx) ? dxPx : 0;
  const base = Number.isFinite(startAngle) ? startAngle : 0;
  return clampStraightenAngle(roundToStep(base + travel / scale));
}

/** Snap to 0° when the finger releases inside the snap window. */
export function snapStraightenAngle(angle: number): number {
  if (!Number.isFinite(angle)) return 0;
  return Math.abs(angle) <= STRAIGHTEN_SNAP + 1e-9 ? 0 : angle;
}

/** Read-only label for the ruler output (e.g. "+2.5°", "-1.0°", "0.0°"). */
export function formatStraightenAngle(angle: number): string {
  const fixed = (Number.isFinite(angle) ? angle : 0).toFixed(1);
  return `${Number(fixed) > 0 ? "+" : ""}${fixed}°`;
}
