/**
 * R2-007/R2-008/R3-002/R3-003 Settings+Models download-state helpers
 * (pure, pinned in `models-download.test.ts`).
 *
 * The backend owns download state: `list_models` reports a `partial`
 * entry with `bytesDone`/`totalBytes` while a job runs, so every screen
 * derives progress/Cancel from the entries instead of tracking jobs
 * locally. A Settings-started download therefore shows up in the Models
 * screen (progress + Cancel) with no fire-and-forget bookkeeping, and
 * the Settings hint re-derives from the same entries on return.
 */

import { CORNER_MODEL_ID, DEWARP_MODEL_ID, isModelUsable, OCR_FAST_MODEL_ID, OCR_MODEL_ID, ORIENTATION_MODEL_ID, type ModelInfo } from "./models";

/**
 * R2-007 single source for the Settings hint: true only when the
 * orientation entry is installed (usable for inference).
 */
export function isOrientationInstalled(entries: ModelInfo[]): boolean {
  return entries.some(
    (entry) => entry.id === ORIENTATION_MODEL_ID && isModelUsable(entry),
  );
}

/**
 * T5/T6 single source for the Settings hint: true only when the
 * page-corner entry is installed (usable for inference).
 */
export function isCornerInstalled(entries: ModelInfo[]): boolean {
  return entries.some(
    (entry) => entry.id === CORNER_MODEL_ID && isModelUsable(entry),
  );
}

/**
 * T12 B single source for the Advanced hint: true only when the
 * page-dewarp entry is installed (usable for inference).
 */
export function isDewarpInstalled(entries: ModelInfo[]): boolean {
  return entries.some(
    (entry) => entry.id === DEWARP_MODEL_ID && isModelUsable(entry),
  );
}

/**
 * T42 S7 single source for the OCR hint: true only when the
 * text-recognition entry is installed (usable for inference).
 */
export function isOcrInstalled(entries: ModelInfo[]): boolean {
  return entries.some(
    (entry) => entry.id === OCR_MODEL_ID && isModelUsable(entry),
  );
}

/**
 * T51 S7 single source for the automatic-OCR hint: true only when the
 * fast text-recognition entry is installed (usable for inference).
 * Only the background automatic path uses it; the manual panel and
 * the batch action gate on the full model instead.
 */
export function isFastOcrInstalled(entries: ModelInfo[]): boolean {
  return entries.some(
    (entry) => entry.id === OCR_FAST_MODEL_ID && isModelUsable(entry),
  );
}

/**
 * R2-008/R3-002 true when the entry must show progress + Cancel: either
 * this screen started the job (local id) or the backend reports a
 * `partial` entry (a job started elsewhere, e.g. the Settings hint).
 */
export function isDownloadActive(
  entry: ModelInfo,
  localDownloading: ReadonlySet<string>,
): boolean {
  return localDownloading.has(entry.id) || entry.status === "partial";
}

/**
 * R3-003 `delete_model` reports success through the `deleted` flag: the
 * backend answers `{deleted:false}` when it removed nothing, which must
 * read as a failure, never as «Modelo borrado».
 */
export function deletionSucceeded(outcome: { deleted: boolean }): boolean {
  return outcome.deleted === true;
}

/**
 * T18 S4/S6 true when the entry offers an update: verified legacy
 * weights installed while the current revision is missing. The old
 * model stays usable, so the Models screen shows the installed state
 * plus the update banner (never a fresh Download).
 */
export function isUpdateOffer(
  entry: ModelInfo,
): boolean {
  return entry.updateAvailable === true && isModelUsable(entry);
}

/**
 * R3-004 true when the «Actualización disponible» banner shows: an
 * update offer in steady state only. While a download runs (locally
 * started or backend-reported partial) the banner hides — the entry
 * already shows progress + Cancel.
 */
export function showUpdateBanner(
  entry: ModelInfo,
  localDownloading: ReadonlySet<string>,
): boolean {
  return isUpdateOffer(entry) && !isDownloadActive(entry, localDownloading);
}
