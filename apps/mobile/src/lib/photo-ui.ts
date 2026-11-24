/**
 * Pure photo helpers for the phase-0 camera comparison (S8d).
 *
 * `App.svelte` owns the Tauri commands; everything that can be decided
 * from a filename or numbers lives here so it can be unit-tested without
 * a phone.
 */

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

/** Spanish label for the capture method, derived from the filename prefix. */
export function methodLabel(method: string): string {
  switch (method) {
    case "camerax":
      return "CameraX";
    case "system":
      return "Cámara del sistema";
    case "mlkit":
      return "Escáner ML Kit";
    default:
      return "Otra";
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

/** Spanish label for the sniffed format. */
export function formatLabel(format: string): string {
  switch (format) {
    case "jpeg":
      return "JPEG";
    case "heic":
      return "HEIC";
    default:
      return "Otro";
  }
}

/** Spanish `sí`/`no` for the GPS flag. */
export function gpsLabel(hasGps: boolean): string {
  return hasGps ? "sí" : "no";
}
