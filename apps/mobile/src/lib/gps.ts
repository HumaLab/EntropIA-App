/**
 * T4 S2 GPS helpers (pure, unit-tested): argument building for the
 * capture plugin and parsing of its location / permission results.
 *
 * The native side never reads the SQLite store: `gpsEnabled` travels
 * as an explicit argument on every capture/edit call.
 *
 * R6 S6: captures also report the fix behind the EXIF write so the
 * ficha can default the place to the capture position. GPS off never
 * yields coordinates: every extractor returns null then.
 */

export type CaptureLocation = "written" | "approximate" | "none";

/** A usable GPS fix: decimal degrees from the capture result. */
export interface Coordinates {
  latitude: number;
  longitude: number;
}

/** True for a real fix component; garbage from the bridge is not. */
function isCoordComponent(value: unknown): value is number {
  return typeof value === "number" && Number.isFinite(value);
}

/**
 * Default place for a fix: `"-34.90569, -56.16447"` (5 decimals).
 * Null when either component is not a finite number.
 */
export function formatCoordinates(latitude: unknown, longitude: unknown): string | null {
  if (!isCoordComponent(latitude) || !isCoordComponent(longitude)) return null;
  return `${latitude.toFixed(5)}, ${longitude.toFixed(5)}`;
}

/**
 * First usable fix of a document session (parallel `latitudes` /
 * `longitudes`, `null` where a page has no fix). GPS off always reads
 * null: with GPS off no coordinates are stored or shown.
 */
export function sessionCoords(
  result: { latitudes?: unknown; longitudes?: unknown },
  gpsEnabled: boolean,
): Coordinates | null {
  if (!gpsEnabled) return null;
  const { latitudes, longitudes } = result;
  if (!Array.isArray(latitudes) || !Array.isArray(longitudes)) return null;
  const count = Math.min(latitudes.length, longitudes.length);
  for (let index = 0; index < count; index++) {
    const latitude = latitudes[index];
    const longitude = longitudes[index];
    if (isCoordComponent(latitude) && isCoordComponent(longitude)) {
      return { latitude, longitude };
    }
  }
  return null;
}

/**
 * Per-shot fixes of a burst/session, parallel to `paths` (`null` where
 * a shot has no fix). GPS off always reads nulls: with GPS off no
 * coordinates are stored or shown.
 */
export function sessionCoordsList(
  result: { latitudes?: unknown; longitudes?: unknown },
  gpsEnabled: boolean,
): (Coordinates | null)[] {
  if (!gpsEnabled) {
    const count = Array.isArray(result.latitudes)
      ? result.latitudes.length
      : Array.isArray(result.longitudes)
        ? (result.longitudes as unknown[]).length
        : 0;
    return Array.from({ length: count }, () => null);
  }
  const { latitudes, longitudes } = result;
  if (!Array.isArray(latitudes) || !Array.isArray(longitudes)) return [];
  const count = Math.min(latitudes.length, longitudes.length);
  const out: (Coordinates | null)[] = [];
  for (let index = 0; index < count; index++) {
    const latitude = latitudes[index];
    const longitude = longitudes[index];
    if (isCoordComponent(latitude) && isCoordComponent(longitude)) {
      out.push({ latitude, longitude });
    } else {
      out.push(null);
    }
  }
  return out;
}

/**
 * Per-shot accuracies (horizontal meters) parallel to the session
 * `paths` (`null` where a shot has no fix or the native predates the
 * accuracy channel). GPS off always reads nulls: with GPS off no
 * coordinates are stored or shown.
 */
export function sessionAccuraciesList(
  result: { latitudes?: unknown; longitudes?: unknown; accuracies?: unknown },
  gpsEnabled: boolean,
): (number | null)[] {
  if (!gpsEnabled) {
    const count = Array.isArray(result.accuracies) ? result.accuracies.length : 0;
    return Array.from({ length: count }, () => null);
  }
  const { accuracies } = result;
  if (!Array.isArray(accuracies)) return [];
  return accuracies.map((entry) =>
    typeof entry === "number" && Number.isFinite(entry) ? entry : null,
  );
}

/**
 * Accuracy (horizontal meters) of a single photo capture. GPS off
 * always reads null.
 */
export function photoAccuracy(
  result: { latitude?: unknown; longitude?: unknown; accuracy?: unknown },
  gpsEnabled: boolean,
): number | null {
  if (!gpsEnabled) return null;
  const { accuracy } = result;
  return typeof accuracy === "number" && Number.isFinite(accuracy) ? accuracy : null;
}

/** Banner kind per shot: nothing, the milder approximate notice, or no-fix. */
export type GpsNotice = "ok" | "approximate" | "none";

/** A `written` fix less accurate than this still reads as approximate. */
const PRECISE_ACCURACY_CAP_M = 50;

function isCoarseAccuracy(value: number | null): value is number {
  return (
    typeof value === "number" && Number.isFinite(value) && value > PRECISE_ACCURACY_CAP_M
  );
}

/**
 * Pure banner choice per shot. GPS off never notices (`ok`). `none`
 * keeps the current «sin señal» banner; `approximate` takes the milder
 * «Ubicación aproximada (±N m)» notice; `ok` shows nothing. A
 * `written` fix whose recorded accuracy is coarse still reads as
 * approximate: forwarders that only know `written`/`none` collapse the
 * status, the accuracy survives. Unknown statuses read as `none`
 * (never a precise claim).
 */
export function gpsNoticeForShot(
  gpsEnabled: boolean,
  location: string,
  accuracyM: number | null,
): GpsNotice {
  if (!gpsEnabled) return "ok";
  if (location === "none") return "none";
  if (location === "approximate") return "approximate";
  if (location === "written") return isCoarseAccuracy(accuracyM) ? "approximate" : "ok";
  return "none";
}

/**
 * Whole meters for the approximate notice, or null when the shot is
 * not approximate with a known coarse accuracy (precise, missing, or
 * unknown). The native coarse tier always records its accuracy; a
 * null here means the accuracy channel did not survive, never a
 * fabricated number.
 */
export function approxMeters(
  location: string,
  accuracyM: number | null,
): number | null {
  if (typeof accuracyM !== "number" || !Number.isFinite(accuracyM)) return null;
  if (!isCoarseAccuracy(accuracyM)) return null;
  return gpsNoticeForShot(true, location, accuracyM) === "approximate"
    ? Math.round(accuracyM)
    : null;
}

/** Fill the `{m}` slot of the approximate notice template. */
export function formatApproxNotice(template: string, meters: number): string {
  return template.replace("{m}", String(meters));
}

/**
 * Per-shot shutter times (epoch ms) parallel to the session `paths`
 * (`null` where a shot's time is unknown). Older natives omit the
 * extra: every shot then reads null and the caller falls back to the
 * session-return time instead of fabricating one.
 */
export function sessionTakenAtList(result: { takenAt?: unknown }): (number | null)[] {
  const { takenAt } = result;
  if (!Array.isArray(takenAt)) return [];
  return takenAt.map((entry) =>
    typeof entry === "number" && Number.isFinite(entry) ? entry : null,
  );
}

/**
 * Fix of a single photo capture. GPS off always reads null: with GPS
 * off no coordinates are stored or shown.
 */
export function photoCoords(
  result: { latitude?: unknown; longitude?: unknown },
  gpsEnabled: boolean,
): Coordinates | null {
  if (!gpsEnabled) return null;
  const { latitude, longitude } = result;
  if (isCoordComponent(latitude) && isCoordComponent(longitude)) {
    return { latitude, longitude };
  }
  return null;
}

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

/**
 * I8 (a) app language for native dialogs (`es`/`en`). Anything else
 * reads null so the native side follows the device locale.
 */
export type AppLang = "es" | "en";

export function normalizeAppLang(lang: unknown): AppLang | null {
  return lang === "es" || lang === "en" ? lang : null;
}

/**
 * I8 (c) destination batch for the camera top bar («va a {lote}»).
 * Trimmed; blank or non-string reads null (no destination, the
 * native bar shows only the mode pill).
 */
export function normalizeBatchName(batchName: unknown): string | null {
  if (typeof batchName !== "string") return null;
  const batch = batchName.trim();
  return batch === "" ? null : batch;
}

/**
 * I8 (a) invoke payload for `request_location_permission`. The app
 * language travels only when known; an absent `lang` keeps the
 * legacy wire exactly so the native side uses the device locale.
 */
export function buildLocationPermissionArgs(
  enable?: boolean,
  lang?: AppLang | null,
): { enable?: boolean; lang?: AppLang } {
  const payload: { enable?: boolean; lang?: AppLang } = {};
  if (enable !== undefined) payload.enable = enable;
  const normalized = normalizeAppLang(lang);
  if (normalized !== null) payload.lang = normalized;
  return payload;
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
 * Parse the native `location` field (`"written"` precise, `"approximate"`
 * coarse with recorded accuracy, `"none"`). Anything unknown (including
 * a missing field from older natives) means no location was written.
 * For document sessions pass the page `index` to read the parallel
 * `locations[]` array.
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
      return parseLocationStatus(locations[index]);
    }
  }
  return parseLocationStatus(record.location);
}

/** Map one native status value: unknown (older natives) reads as none. */
function parseLocationStatus(entry: unknown): CaptureLocation {
  if (entry === "written") return "written";
  if (entry === "approximate") return "approximate";
  return "none";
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
