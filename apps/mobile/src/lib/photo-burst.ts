/**
 * R11 S11 photo burst → items (pure orchestration, unit-tested).
 *
 * The camera stays open (`capture_photos`) and «Listo» returns every
 * shot; on return this module creates ONE photo item per shot in the
 * current batch (numbered titles via the store, R6 defaults, per-shot
 * GPS coords, auto-correct enqueue per item per settings). A shot that
 * fails to register never blocks the others: the result counts it in
 * `failed` so the caller shows a plain error and still opens the
 * surviving items.
 */

import type { DocumentSession } from "./capture";
import { stringsFor } from "./i18n";
import {
  approxMeters,
  gpsNoticeForShot,
  parseCaptureLocation,
  sessionAccuraciesList,
  sessionCoordsList,
  sessionTakenAtList,
  type CaptureLocation,
  type Coordinates,
} from "./gps";
import { buildNewItemDefaults, type FichaSettings } from "./defaults";
import type { Lang } from "./i18n";
import type { Route } from "./router";

/** One burst shot with its own location report, fix, accuracy and shutter time. */
export interface BurstShot {
  path: string;
  location: CaptureLocation;
  coords: Coordinates | null;
  /**
   * S6 coarse fallback: horizontal accuracy (m), or null when precise,
   * missing, or the native predates the accuracy channel. GPS off
   * always yields null.
   */
  accuracyM: number | null;
  /** Shutter-press epoch ms; null on older natives (falls back to the return time). */
  takenAtMs: number | null;
}

/**
 * One burst shot per session path, with its own location report and
 * fix (GPS off always yields null coords).
 */
export function burstShotsFromSession(
  session: DocumentSession,
  gpsEnabled: boolean,
): BurstShot[] {
  const paths = session.paths ?? [];
  const coordsList = sessionCoordsList(session, gpsEnabled);
  const accuracies = sessionAccuraciesList(session, gpsEnabled);
  const takenAtList = sessionTakenAtList(session);
  return paths.map((path, index) => ({
    path,
    location: parseCaptureLocation(session, index),
    coords: coordsList[index] ?? null,
    accuracyM: accuracies[index] ?? null,
    takenAtMs: takenAtList[index] ?? null,
  }));
}

/** Injectable creation pipeline (real store + plugin by default). */
export interface BurstItemPipeline {
  now?: () => Date;
  appLang?: Lang;
  loadDefaultsForm?: () => Promise<FichaSettings>;
  createItem?: (
    batchId: string,
    itemType: "photo",
    capturedAt: string,
    metadataJson: string,
    participantsJson: string | undefined,
    provisional: string[] | undefined,
  ) => Promise<{ id: string }>;
  registerFile?: (itemId: string, role: string, path: string) => Promise<unknown>;
  enqueueAutoCorrect?: (path: string, target: { kind: "photo"; itemId: string }) => void;
  /**
   * T51 S6/S7 automatic fast-OCR hook per saved photo (optional, fire
   * and forget). Absent in older callers and unit tests: the burst
   * still registers every shot.
   */
  enqueueAutoOcr?: (itemId: string, imagePath: string) => void;
}

export interface BurstRegisterResult {
  /** Surviving photo item ids, in shot order. */
  itemIds: string[];
  /** Shots that failed to register (the others still registered). */
  failed: number;
  /** True when GPS was on and any shot missed its fix. */
  noFix: boolean;
  /**
   * S6 coarse fallback: worst (max) approximate accuracy in whole
   * meters across shots with a known coarse fix; null when no shot is
   * approximate.
   */
  approxAccuracyM: number | null;
}

/**
 * Create ONE photo item per burst shot. Never throws for a single bad
 * shot: it counts in `failed` and the rest still register. Throws only
 * when NOTHING could be registered (the caller shows its plain error).
 */
export async function createPhotoBurstItems(
  batchId: string,
  session: DocumentSession,
  gpsEnabled: boolean,
  pipeline: BurstItemPipeline = {},
): Promise<BurstRegisterResult> {
  const {
    createItem,
    registerFile,
    enqueueAutoCorrect,
    enqueueAutoOcr,
    loadDefaultsForm,
    now: nowFn,
    appLang,
  } = pipeline;
  if (!createItem || !registerFile || !enqueueAutoCorrect || !loadDefaultsForm || !nowFn || !appLang) {
    throw new Error("Missing burst pipeline");
  }
  const shots = burstShotsFromSession(session, gpsEnabled);
  const now = nowFn();
  const settings = await loadDefaultsForm().catch(() => ({
    name: "",
    coverage: "",
    language: "",
    source: "",
    rights: "",
  }));
  const itemIds: string[] = [];
  let failed = 0;
  const noFix =
    gpsEnabled &&
    shots.some((shot) => gpsNoticeForShot(gpsEnabled, shot.location, shot.accuracyM) === "none");
  let approxAccuracyM: number | null = null;
  for (const shot of shots) {
    const meters = approxMeters(shot.location, shot.accuracyM);
    if (meters !== null && (approxAccuracyM === null || meters > approxAccuracyM)) {
      approxAccuracyM = meters;
    }
  }
  for (const shot of shots) {
    try {
      // Each item keeps its own shutter time (minute-precision ficha
      // date included); shots without one fall back to the return time.
      const at = new Date(shot.takenAtMs ?? now.getTime());
      const defaults = buildNewItemDefaults({
        itemType: "photo",
        now: at,
        coords: shot.coords,
        settings,
        appLang,
      });
      const item = await createItem(
        batchId,
        "photo",
        at.toISOString(),
        JSON.stringify(defaults.metadata),
        undefined,
        defaults.provisional,
      );
      await registerFile(item.id, "original", shot.path);
      // S9d: background correction per item, never blocking the flow.
      void enqueueAutoCorrect(shot.path, { kind: "photo", itemId: item.id });
      // T51 S6/S7: automatic fast OCR per saved photo (optional hook;
      // the setting + fast-model gate lives inside, never blocks).
      enqueueAutoOcr?.(item.id, shot.path);
      itemIds.push(item.id);
    } catch {
      failed += 1;
    }
  }
  if (itemIds.length === 0 && shots.length > 0) {
    // T15 P2 i18n: the failure message comes from the app language and is
    // a known `errors.ts` message, so neither language shows raw `Error:`.
    throw new Error(stringsFor(appLang).burstSaveError);
  }
  return { itemIds, failed, noFix, approxAccuracyM };
}

/**
 * Where to open after a burst: the single photo when exactly one shot
 * survived, otherwise the batch holding the new items.
 */
export function burstReturnRoute(batchId: string, itemIds: string[]): Route {
  if (itemIds.length === 1) {
    return { screen: "photo", itemId: itemIds[0] };
  }
  return { screen: "batch", batchId };
}
