/**
 * First-capture helpers for the batch view (App.svelte).
 *
 * A document or photo record is created only after the camera returns,
 * so the GPS setting must already travel on that FIRST capture — not just
 * on the retakes inside Document/Photo screens. The helpers default to the
 * real store + plugin calls and accept injectable doubles for tests.
 */

import {
  captureDocumentSession,
  capturePhoto,
  capturePhotos,
  type CaptureLocation,
  type CapturePhotoResult,
  type DocumentSession,
} from "./capture";
import {
  approxMeters,
  gpsNoticeForShot,
  parseCaptureLocation,
  photoAccuracy,
  photoCoords,
  sessionAccuraciesList,
  sessionCoords,
  sessionCoordsList,
  sessionTakenAtList,
  type Coordinates,
} from "./gps";
import { getLang } from "./i18n";
import { loadGpsEnabled } from "./settings";

export interface FirstDocumentDeps {
  loadGps?: () => Promise<boolean>;
  captureSession?: (gpsEnabled: boolean) => Promise<DocumentSession>;
}

export interface FirstPhotoDeps {
  loadGps?: () => Promise<boolean>;
  captureSingle?: (gpsEnabled: boolean) => Promise<CapturePhotoResult>;
}

export interface FirstDocumentResult {
  paths: string[];
  gpsEnabled: boolean;
  noFix: boolean;
  /**
   * S6 coarse fallback: worst (max) approximate accuracy in whole
   * meters across shots with a known coarse fix; null when no shot is
   * approximate. The screen shows the «sin señal» banner when `noFix`
   * is true, else the milder approximate notice with these meters.
   */
  approxAccuracyM: number | null;
  session: DocumentSession;
  /** R6 S6 first usable session fix; null with GPS off or no fix. */
  coords: Coordinates | null;
  /** Per-page shutter times (epoch ms), parallel to `paths`; empty on older natives. */
  takenAtList: (number | null)[];
}

export interface FirstPhotoResult {
  path: string;
  gpsEnabled: boolean;
  noFix: boolean;
  /** S6 coarse fallback: approximate meters, or null when precise/none. */
  approxAccuracyM: number | null;
  photo: CapturePhotoResult;
  /** R6 S6 photo fix; null with GPS off or no fix. */
  coords: Coordinates | null;
}

export interface FirstPhotoBurstDeps {
  loadGps?: () => Promise<boolean>;
  captureBurst?: (gpsEnabled: boolean) => Promise<DocumentSession>;
}

export interface FirstPhotoBurstResult {
  paths: string[];
  gpsEnabled: boolean;
  noFix: boolean;
  /**
   * S6 coarse fallback: worst (max) approximate accuracy in whole
   * meters across shots with a known coarse fix; null when no shot is
   * approximate.
   */
  approxAccuracyM: number | null;
  session: DocumentSession;
  /** R6 S6 per-shot fixes, parallel to `paths`; null with GPS off or no fix. */
  coordsList: (Coordinates | null)[];
  /** R6 S6 first usable burst fix; null with GPS off or no fix. */
  coords: Coordinates | null;
  /** Per-shot shutter times (epoch ms), parallel to `paths`; empty on older natives. */
  takenAtList: (number | null)[];
}

/** Pure notice rule shared with Document/Photo screens. */
export function shouldShowGpsNoFixNotice(
  gpsEnabled: boolean,
  location: CaptureLocation,
): boolean {
  return gpsEnabled && location === "none";
}

/**
 * F1 (settings button): true when a capture failure is a camera-denied
 * one — the raw native reject (`Permiso de cámara denegado`) or its
 * friendly mapping in either language. The denied banner (App.svelte
 * batch view) shows the system-settings button only then; every other
 * failure keeps the plain error banner.
 */
export function isCameraDeniedFailure(failure: unknown): boolean {
  const text = failure instanceof Error ? failure.message : String(failure ?? "");
  return /c[aá]mara.*denegad|Camera permission denied/i.test(text);
}

/**
 * Worst (max) approximate meters across per-shot (location, accuracy)
 * pairs, or null when no shot is approximate with a known accuracy.
 * Null accuracy (older natives) keeps the previous behavior: the shot
 * still counts as written/approximate by status, but contributes no
 * meters — never a fabricated number.
 */
function worstApproxMeters(
  locations: string[],
  accuracies: (number | null)[],
): number | null {
  let worst: number | null = null;
  for (let index = 0; index < locations.length; index++) {
    const meters = approxMeters(locations[index], accuracies[index] ?? null);
    if (meters !== null && (worst === null || meters > worst)) worst = meters;
  }
  return worst;
}

/** Document `captured_at`: the first page's own shutter time when the
 * native reported it, else the session-return time. Pure so the batch
 * creation site (App.svelte) stays a one-line call. */
export function documentCapturedAt(session: DocumentSession, fallback: Date): string {
  const first = Array.isArray(session.takenAt) ? session.takenAt[0] : undefined;
  if (typeof first === "number" && Number.isFinite(first)) {
    return new Date(first).toISOString();
  }
  return fallback.toISOString();
}

/** Document first capture: GPS setting travels, no-fix is reported. */
export async function captureFirstDocument(
  deps: FirstDocumentDeps = {},
): Promise<FirstDocumentResult> {
  const loadGps = deps.loadGps ?? loadGpsEnabled;
  const captureSession =
    deps.captureSession ?? ((gpsEnabled: boolean) => captureDocumentSession(gpsEnabled, getLang()));
  const gpsEnabled = await loadGps().catch(() => false);
  const session = await captureSession(gpsEnabled);
  const accuracies = sessionAccuraciesList(session, gpsEnabled);
  const statuses = session.paths.map((_, index) => parseCaptureLocation(session, index));
  const noFix = statuses.some((status, index) =>
    gpsNoticeForShot(gpsEnabled, status, accuracies[index] ?? null) === "none",
  );
  const approxAccuracyM = worstApproxMeters(statuses, accuracies);
  return { paths: session.paths, gpsEnabled, noFix, approxAccuracyM, session, coords: sessionCoords(session, gpsEnabled), takenAtList: sessionTakenAtList(session) };
}

/**
 * R11 S11 photo-burst first capture: the camera stays open and «Listo»
 * returns every shot. GPS travels on the burst; `noFix` is true when
 * GPS is on and any shot missed its fix. «Volver a sacar» stays on
 * {@link captureFirstPhoto} (single-shot).
 */
export async function captureFirstPhotos(
  deps: FirstPhotoBurstDeps = {},
): Promise<FirstPhotoBurstResult> {
  const loadGps = deps.loadGps ?? loadGpsEnabled;
  const captureBurst =
    deps.captureBurst ?? ((gpsEnabled: boolean) => capturePhotos(gpsEnabled, getLang()));
  const gpsEnabled = await loadGps().catch(() => false);
  const session = await captureBurst(gpsEnabled);
  const paths = session.paths ?? [];
  const accuracies = sessionAccuraciesList(session, gpsEnabled);
  const statuses = paths.map((_, index) => parseCaptureLocation(session, index));
  const noFix = statuses.some((status, index) =>
    gpsNoticeForShot(gpsEnabled, status, accuracies[index] ?? null) === "none",
  );
  const approxAccuracyM = worstApproxMeters(statuses, accuracies);
  return {
    paths,
    gpsEnabled,
    noFix,
    approxAccuracyM,
    session,
    coordsList: sessionCoordsList(session, gpsEnabled),
    coords: sessionCoords(session, gpsEnabled),
    takenAtList: sessionTakenAtList(session),
  };
}

/** Photo first capture: GPS setting travels, no-fix is reported. */
export async function captureFirstPhoto(
  deps: FirstPhotoDeps = {},
): Promise<FirstPhotoResult> {
  const loadGps = deps.loadGps ?? loadGpsEnabled;
  const captureSingle =
    deps.captureSingle ?? ((gpsEnabled: boolean) => capturePhoto(gpsEnabled, getLang()));
  const gpsEnabled = await loadGps().catch(() => false);
  const photo = await captureSingle(gpsEnabled);
  const accuracyM = photoAccuracy(photo, gpsEnabled);
  const notice = gpsNoticeForShot(gpsEnabled, parseCaptureLocation(photo), accuracyM);
  const noFix = notice === "none";
  const approxAccuracyM = approxMeters(parseCaptureLocation(photo), accuracyM);
  return { path: photo.path, gpsEnabled, noFix, approxAccuracyM, photo, coords: photoCoords(photo, gpsEnabled) };
}
