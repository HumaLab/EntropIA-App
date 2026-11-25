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
  parseCaptureLocation,
  photoCoords,
  sessionCoords,
  sessionCoordsList,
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
  session: DocumentSession;
  /** R6 S6 first usable session fix; null with GPS off or no fix. */
  coords: Coordinates | null;
}

export interface FirstPhotoResult {
  path: string;
  gpsEnabled: boolean;
  noFix: boolean;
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
  session: DocumentSession;
  /** R6 S6 per-shot fixes, parallel to `paths`; null with GPS off or no fix. */
  coordsList: (Coordinates | null)[];
  /** R6 S6 first usable burst fix; null with GPS off or no fix. */
  coords: Coordinates | null;
}

/** Pure notice rule shared with Document/Photo screens. */
export function shouldShowGpsNoFixNotice(
  gpsEnabled: boolean,
  location: CaptureLocation,
): boolean {
  return gpsEnabled && location === "none";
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
  const noFix =
    gpsEnabled &&
    session.paths.some(
      (_, index) => parseCaptureLocation(session, index) === "none",
    );
  return { paths: session.paths, gpsEnabled, noFix, session, coords: sessionCoords(session, gpsEnabled) };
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
  const noFix =
    gpsEnabled &&
    paths.some((_, index) => parseCaptureLocation(session, index) === "none");
  return {
    paths,
    gpsEnabled,
    noFix,
    session,
    coordsList: sessionCoordsList(session, gpsEnabled),
    coords: sessionCoords(session, gpsEnabled),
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
  const noFix = shouldShowGpsNoFixNotice(
    gpsEnabled,
    parseCaptureLocation(photo),
  );
  return { path: photo.path, gpsEnabled, noFix, photo, coords: photoCoords(photo, gpsEnabled) };
}
