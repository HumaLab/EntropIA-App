/**
 * S9d automatic correction after capture (background job + apply flow).
 *
 * After each capture is registered (document pages via
 * `capture_document_session` results, single photos), the UI enqueues a
 * background job that computes the params natively (`auto_correct` on a
 * single daemon executor, one job at a time) and applies them through
 * the SAME path as the editor autosave: `edit_photo` from the ORIGINAL
 * file, then `addEdited`/`registerFile` plus `setEditState`, so the
 * editor opens with those params and «Restablecer» undoes them.
 *
 * UI contract: per-page/photo status chip «Corrigiendo…» while the job
 * runs, «Corregida automáticamente» when it applied, nothing when the
 * setting is off, the job failed, or the native found no correction
 * (the original stays, failures log without a scary error). The camera
 * flow is never blocked: callers fire and forget (`void`).
 *
 * Cancellation: deleting the page/item bumps the target epoch and
 * cancels the native job; a late native result never applies (the epoch
 * guard drops it silently).
 */

import { SvelteMap } from "svelte/reactivity";
import {
  autoCorrectPhoto,
  cancelAutoCorrectJob,
  editPhoto,
  type EditCrop,
  type EditedPhoto,
  type EditOptions,
  type EditQuad,
} from "./capture";
import { clampCropRect, defaultFullCrop } from "./crop-box";
import { defaultInsetQuad, pointsFromEditQuad } from "./quad-editor";
import { loadAutoCorrectSettings, loadGpsEnabled, type AutoCorrectSettings } from "./settings";
import { clampStraightenAngle } from "./straighten-dial";
import { addEdited, registerFile, setEditState } from "./store";
import {
  editParamsToOptions,
  emptyEditParams,
  serializeEditParams,
  type EditParams,
} from "./edit-params";

/** What the native `auto_correct` command returns. */
export interface NativeAutoCorrect {
  quad: EditQuad | null;
  straightenDegrees: number;
  crop?: EditCrop | null;
  confidence: number;
}

export type AutoCorrectTarget =
  | { kind: "document"; pageId: string }
  | { kind: "photo"; itemId: string };

export type AutoCorrectStatus = "working" | "done";

/**
 * Reactive per-target status for the «Corrigiendo…» / «Corregida
 * automáticamente» chips. Read directly in markup (`SvelteMap` stays
 * reactive in components); absent means no chip.
 */
export const autoCorrectStatuses = new SvelteMap<string, AutoCorrectStatus>();

export interface AutoCorrectDeps {
  loadSettings?: () => Promise<AutoCorrectSettings>;
  correctFn?: (path: string, jobKey: string) => Promise<NativeAutoCorrect>;
  editFn?: (src: string, options: EditOptions, gps: boolean) => Promise<EditedPhoto>;
  loadGps?: () => Promise<boolean>;
  persistEdited?: (target: AutoCorrectTarget, editedPath: string) => Promise<void>;
  saveParams?: (targetId: string, json: string) => Promise<void>;
  cancelFn?: (jobKey: string) => Promise<void>;
  /**
   * R9 field diagnosis: every enqueue decision lands here (logcat shows
   * it via the Tauri console bridge). Defaults to `console.info`; tests
   * inject a silent spy. The capture flow itself stays silent by design.
   */
  log?: (message: string) => void;
}

/** Latest-wins epoch per target: stale jobs never apply. */
const epochs = new Map<string, number>();

function targetIdOf(target: AutoCorrectTarget): string {
  return target.kind === "document" ? target.pageId : target.itemId;
}

function currentEpoch(targetId: string): number {
  return epochs.get(targetId) ?? 0;
}

/** True when the native result changes the output (else apply nothing). */
export function hasAutoCorrection(result: NativeAutoCorrect): boolean {
  if (result.quad != null) return true;
  const crop = result.crop;
  if (
    crop != null &&
    crop.width > 0 &&
    crop.height > 0 &&
    (crop.x > 0 || crop.y > 0 || crop.x + crop.width < 1 || crop.y + crop.height < 1)
  ) {
    return true;
  }
  return Math.abs(result.straightenDegrees ?? 0) >= 0.5;
}

/**
 * Native params → editor params. Quarter turns stay 0 and the filter
 * stays `original` (S9 never rotates 90°/180° and never applies
 * filters); the trim travels either folded in the quad (perspective)
 * or as a plain rectangle crop.
 */
export function autoCorrectResultToEditParams(result: NativeAutoCorrect): EditParams {
  const base = emptyEditParams();
  const straighten = clampStraightenAngle(result.straightenDegrees ?? 0);
  if (result.quad != null) {
    const [tl, tr, br, bl] = pointsFromEditQuad(result.quad);
    return {
      ...base,
      straighten,
      mode: "perspective",
      quad: [tl, tr, br, bl],
    };
  }
  if (result.crop != null) {
    return {
      ...base,
      straighten,
      useCrop: true,
      crop: clampCropRect({
        x: result.crop.x,
        y: result.crop.y,
        width: result.crop.width,
        height: result.crop.height,
      }),
    };
  }
  return { ...base, straighten };
}

async function defaultPersistEdited(target: AutoCorrectTarget, editedPath: string): Promise<void> {
  if (target.kind === "document") {
    await addEdited(target.pageId, editedPath, "original");
  } else {
    await registerFile(target.itemId, "edited", editedPath);
  }
}

/**
 * Enqueue the background correction for a freshly registered capture.
 * Never throws: a failure (or a disabled setting, or an empty result)
 * leaves the original and clears the chip. Callers do not await this.
 */
export async function enqueueAutoCorrect(
  originalPath: string,
  target: AutoCorrectTarget,
  deps: AutoCorrectDeps = {},
): Promise<void> {
  const targetId = targetIdOf(target);
  const epoch = currentEpoch(targetId) + 1;
  epochs.set(targetId, epoch);
  autoCorrectStatuses.set(targetId, "working");
  const log = deps.log ?? ((message: string) => console.info(message));
  log(`[auto-correct] enqueue target=${targetId} kind=${target.kind} path=${originalPath}`);
  const settled = (status: AutoCorrectStatus | "none"): void => {
    if (currentEpoch(targetId) !== epoch) return;
    autoCorrectStatuses.delete(targetId);
    if (status !== "none") autoCorrectStatuses.set(targetId, status);
  };
  try {
    const loadSettings = deps.loadSettings ?? loadAutoCorrectSettings;
    const settings = await loadSettings().catch(() => ({ documents: true, photos: false }));
    const enabled = target.kind === "document" ? settings.documents : settings.photos;
    if (!enabled) {
      log(`[auto-correct] skipped-setting kind=${target.kind} target=${targetId}`);
      settled("none");
      return;
    }
    const correctFn = deps.correctFn ?? autoCorrectPhoto;
    const native = await correctFn(originalPath, targetId);
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    if (!hasAutoCorrection(native)) {
      log(
        `[auto-correct] none target=${targetId} reason=no-correction ` +
          `confidence=${native.confidence} quad=${native.quad ? "yes" : "no"} ` +
          `skew=${native.straightenDegrees} crop=${native.crop ? "yes" : "no"}`,
      );
      settled("none");
      return;
    }
    const params = autoCorrectResultToEditParams(native);
    const options = editParamsToOptions(params, target.kind === "document");
    const loadGps = deps.loadGps ?? loadGpsEnabled;
    const gps = await loadGps().catch(() => false);
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    const editFn = deps.editFn ?? editPhoto;
    const edited = await editFn(originalPath, options, gps);
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    await (deps.persistEdited ?? defaultPersistEdited)(target, edited.path);
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    await (deps.saveParams ?? setEditState)(targetId, serializeEditParams(params));
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    log(`[auto-correct] applied target=${targetId} edited=${edited.path}`);
    settled("done");
  } catch (error) {
    // A failure just leaves the original (log, no scary error).
    log(`[auto-correct] none target=${targetId} reason=failed ${String(error)}`);
    settled("none");
  }
}

/**
 * Drop the job for a deleted page/item: the native worker is cancelled
 * (best-effort) and any late result is ignored via the epoch bump.
 */
export function cancelAutoCorrectFor(
  targetId: string,
  deps: Pick<AutoCorrectDeps, "cancelFn"> = {},
): void {
  epochs.set(targetId, currentEpoch(targetId) + 1);
  autoCorrectStatuses.delete(targetId);
  void (deps.cancelFn ?? cancelAutoCorrectJob)(targetId).catch(() => {});
}

/** Drop the chip (the editor now owns the params). */
export function clearAutoCorrectFor(targetId: string): void {
  autoCorrectStatuses.delete(targetId);
}
