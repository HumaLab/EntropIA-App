/**
 * Pure photo helpers for the phase-0 camera comparison (S8d).
 *
 * `App.svelte` owns the Tauri commands; everything that can be decided
 * from a filename or numbers lives here so it can be unit-tested without
 * a phone. Labels take the UI language (`es` default keeps every existing
 * caller working).
 */

import type { Lang } from "./i18n";
import { stringsFor } from "./i18n";

export interface PhotoEntry {
  name: string;
  path: string;
  method: string;
  sizeBytes: number;
  format: string;
  mime: string;
  width: number;
  height: number;
  megapixels: number;
  hasGps: boolean;
  modifiedMs: number;
}

/** Label for the capture method, in the UI language, from the filename prefix. */
export function methodLabel(method: string, lang: Lang = "es"): string {
  const s = stringsFor(lang);
  switch (method) {
    case "camerax":
      return "CameraX";
    case "system":
      return s.methodSystem;
    case "mlkit":
      return s.methodMlkit;
    default:
      return s.methodOther;
  }
}

/** Same derivation from a filename (`camerax-…`, `system-…`, `mlkit-…`).
 * T3/T4 captures (`doc-…`, `photo-…`, `edit-…`) also come from CameraX. */
export function methodFromName(name: string): string {
  if (name.startsWith("camerax-")) return "camerax";
  if (name.startsWith("doc-")) return "camerax";
  if (name.startsWith("photo-")) return "camerax";
  if (name.startsWith("edit-")) return "camerax";
  if (name.startsWith("system-")) return "system";
  if (name.startsWith("mlkit-")) return "mlkit";
  return "other";
}

/** File size in MB with one decimal, e.g. `4.2 MB`. */
export function formatMegabytes(bytes: number): string {
  return `${(bytes / 1048576).toFixed(1)} MB`;
}

/** Resolution as `4000 × 3000`, or `—` when unknown. */
export function formatResolution(width: number, height: number): string {
  if (width <= 0 || height <= 0) return "—";
  return `${width} × ${height}`;
}

/** Megapixels with one decimal, e.g. `12.0 MP`. */
export function formatMegapixels(value: number): string {
  return `${value.toFixed(1)} MP`;
}

/** Label for the sniffed format, in the UI language. */
export function formatLabel(format: string, lang: Lang = "es"): string {
  switch (format) {
    case "jpeg":
      return "JPEG";
    case "heic":
      return "HEIC";
    default:
      return stringsFor(lang).formatOther;
  }
}

/** `sí`/`no` (or `yes`/`no`) for the GPS flag, in the UI language. */
export function gpsLabel(hasGps: boolean, lang: Lang = "es"): string {
  const s = stringsFor(lang);
  return hasGps ? s.gpsYes : s.gpsNo;
}
