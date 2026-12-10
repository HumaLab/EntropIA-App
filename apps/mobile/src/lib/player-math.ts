/**
 * I2 player math (07 artboard `.player`): pure helpers for the
 * presentational `<Player/>` — mono time labels, ±10 s steps and the
 * seconds-based seek slider. The component owns no audio element; it
 * only calls these and forwards the callbacks.
 */

export type PlayerLang = "es" | "en";

/** Whole seconds, floored, never negative or non-finite. */
function wholeSeconds(totalMs: number): number {
  if (typeof totalMs !== "number" || !Number.isFinite(totalMs)) return 0;
  return Math.max(0, Math.floor(totalMs / 1000));
}

/**
 * Mono clock: `m:ss` under an hour (`42:10`), `h:mm:ss` past it
 * (`1:02:03`). Never negative, never non-finite.
 */
export function formatPlayerTime(totalMs: number): string {
  const totalSeconds = wholeSeconds(totalMs);
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  const pad = (value: number): string => String(value).padStart(2, "0");
  if (hours > 0) return `${hours}:${pad(minutes)}:${pad(seconds)}`;
  return `${minutes}:${pad(seconds)}`;
}

/**
 * Range line under the slider, e.g. `0:00 de 42:10` / `0:00 of 42:10`.
 */
export function formatPlayerRange(
  positionMs: number,
  durationMs: number,
  lang: PlayerLang = "es",
): string {
  const joiner = lang === "en" ? "of" : "de";
  return `${formatPlayerTime(positionMs)} ${joiner} ${formatPlayerTime(durationMs)}`;
}

/** Clamp a position into `0..durationMs` (unknown durations read 0). */
export function clampPlayerPosition(valueMs: number, durationMs: number): number {
  if (typeof valueMs !== "number" || !Number.isFinite(valueMs)) return 0;
  if (typeof durationMs !== "number" || !Number.isFinite(durationMs) || durationMs <= 0) {
    return 0;
  }
  return Math.min(durationMs, Math.max(0, valueMs));
}

/** «−10 s» step, floored at zero. */
export function stepBack10(positionMs: number): number {
  return Math.max(0, wholeSeconds(positionMs) * 1000 - 10000);
}

/** «+10 s» step, capped at the duration. */
export function stepForward10(positionMs: number, durationMs: number): number {
  const duration = wholeSeconds(durationMs) * 1000;
  const stepped = wholeSeconds(positionMs) * 1000 + 10000;
  if (duration <= 0) return stepped;
  return Math.min(duration, stepped);
}

/**
 * Slider value in whole seconds (the artboard seek bar runs 0..2530
 * for 42:10).
 */
export function toSliderSeconds(positionMs: number): number {
  return wholeSeconds(positionMs);
}

/** Slider seconds back to a clamped millisecond position. */
export function fromSliderSeconds(valueSeconds: number, durationMs: number): number {
  if (typeof valueSeconds !== "number" || !Number.isFinite(valueSeconds)) return 0;
  return clampPlayerPosition(Math.max(0, Math.floor(valueSeconds)) * 1000, durationMs);
}

/** Playback progress as a 0..100 percent for the slider fill. */
export function sliderPercent(positionMs: number, durationMs: number): number {
  const duration = wholeSeconds(durationMs);
  if (duration <= 0) return 0;
  const position = Math.min(duration, Math.max(0, wholeSeconds(positionMs)));
  return (position / duration) * 100;
}
