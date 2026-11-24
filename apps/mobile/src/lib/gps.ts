/**
 * T4 S2 GPS helpers (pure, unit-tested): argument building for the
 * capture plugin and parsing of its location / permission results.
 *
 * The native side never reads the SQLite store: `gpsEnabled` travels
 * as an explicit argument on every capture/edit call.
 */

export type CaptureLocation = "written" | "none";

export interface LocationPermissionResult {
  granted: boolean;
  precise: boolean;
}

/** Invoke payload for `capture_photo` / `capture_document_session`. */
export function buildCapturePhotoArgs(gpsEnabled: boolean): { gpsEnabled: boolean } {
  return { gpsEnabled };
}

export function buildDocumentSessionArgs(gpsEnabled: boolean): { gpsEnabled: boolean } {
  return { gpsEnabled };
}

export interface EditPhotoArgs {
  srcPath: string;
  rotationDegrees: number | null;
  straightenDegrees: number | null;
  crop: unknown;
  quad: unknown;
  quality: number | null;
  gpsEnabled: boolean;
}

/** Invoke payload for `edit_photo` (mirrors `capture.ts` shape + GPS). */
export function buildEditPhotoArgs(
  srcPath: string,
  options: {
    rotationDegrees?: number | null;
    straightenDegrees?: number | null;
    crop?: unknown;
    quad?: unknown;
    quality?: number | null;
  } = {},
  gpsEnabled: boolean,
): EditPhotoArgs {
  return {
    srcPath,
    rotationDegrees: options.rotationDegrees ?? null,
    straightenDegrees: options.straightenDegrees ?? null,
    crop: options.crop ?? null,
    quad: options.quad ?? null,
    quality: options.quality ?? null,
    gpsEnabled,
  };
}

/**
 * Parse the native `location` field (`"written" | "none"`).
 * Anything unknown (including a missing field from older natives)
 * means no location was written. For document sessions pass the
 * page `index` to read the parallel `locations[]` array.
 */
export function parseCaptureLocation(
  result: unknown,
  index?: number,
): CaptureLocation {
  if (result === null || typeof result !== "object") return "none";
  const record = result as Record<string, unknown>;
  if (typeof index === "number") {
    const locations = record.locations;
    if (Array.isArray(locations)) {
      const entry = locations[index];
      return entry === "written" ? "written" : "none";
    }
  }
  return record.location === "written" ? "written" : "none";
}

/** Parse the native location-permission result, requiring precise. */
export function parseLocationPermission(result: unknown): LocationPermissionResult {
  if (result === null || typeof result !== "object") {
    return { granted: false, precise: false };
  }
  const record = result as Record<string, unknown>;
  const granted = record.granted === true;
  const precise = record.precise === true;
  return { granted, precise };
}

/**
 * Decide the GPS toggle outcome after the permission request.
 * Turning on requires precise location; turning the toggle off
 * never needs permission. Denying precise keeps GPS off with
 * the `gpsPermissionDenied` message key.
 */
export function resolveGpsToggleAfterPermission(
  wantOn: boolean,
  preciseGranted: boolean,
): { enabled: boolean; errorKey?: "gpsPermissionDenied" } {
  if (!wantOn) return { enabled: false };
  if (preciseGranted) return { enabled: true };
  return { enabled: false, errorKey: "gpsPermissionDenied" };
}
