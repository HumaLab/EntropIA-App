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
  type CaptureLocation,
  type CapturePhotoResult,
  type DocumentSession,
} from "./capture";
import { parseCaptureLocation, photoCoords, sessionCoords, type Coordinates } from "./gps";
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
  const captureSession = deps.captureSession ?? captureDocumentSession;
  const gpsEnabled = await loadGps().catch(() => false);
  const session = await captureSession(gpsEnabled);
  const noFix =
    gpsEnabled &&
    session.paths.some(
      (_, index) => parseCaptureLocation(session, index) === "none",
    );
  return { paths: session.paths, gpsEnabled, noFix, session, coords: sessionCoords(session, gpsEnabled) };
}

/** Photo first capture: GPS setting travels, no-fix is reported. */
export async function captureFirstPhoto(
  deps: FirstPhotoDeps = {},
): Promise<FirstPhotoResult> {
  const loadGps = deps.loadGps ?? loadGpsEnabled;
  const captureSingle = deps.captureSingle ?? capturePhoto;
  const gpsEnabled = await loadGps().catch(() => false);
  const photo = await captureSingle(gpsEnabled);
  const noFix = shouldShowGpsNoFixNotice(
    gpsEnabled,
    parseCaptureLocation(photo),
  );
  return { path: photo.path, gpsEnabled, noFix, photo, coords: photoCoords(photo, gpsEnabled) };
}
