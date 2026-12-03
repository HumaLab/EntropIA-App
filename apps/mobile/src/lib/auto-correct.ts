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
  type MlOrientationRequest,
} from "./capture";
import { clampCropRect, defaultFullCrop } from "./crop-box";
import { defaultInsetQuad, pointsFromEditQuad } from "./quad-editor";
import { loadAutoCorrectSettings, loadGpsEnabled, loadMlSettings } from "./settings";
import type { AutoCorrectSettings, MlSettings } from "./settings";
import { clampStraightenAngle } from "./straighten-dial";
import {
  addEdited,
  getEditState,
  getItem,
  getSetting,
  listBatches,
  listItems,
  registerFile,
  removePageEdited,
  removePhotoEdited,
  setEditState,
  setSetting,
} from "./store";
import {
  editParamsToOptions,
  emptyEditParams,
  parseEditParams,
  serializeEditParams,
  type EditParams,
} from "./edit-params";

/** What the native `auto_correct` command returns. */
export interface NativeAutoCorrect {
  quad: EditQuad | null;
  straightenDegrees: number;
  /**
   * T22 S5/D8 straighten provenance: which deskew stage produced
   * `straightenDegrees` (`"none" | "projection" | "projection-fine" |
   * "projection-wide"`, absent on old natives). Stored in
   * `edit_state.edit_json` under `processing.straighten` (phone-local,
   * never exported).
   */
  straightenMethod?: string | null;
  crop?: EditCrop | null;
  confidence: number;
  /**
   * R9d quarter-turn correction that makes the page upright
   * (0/90/180/270, the existing `rotationDegrees` edit param; 0 when
   * the orientation gate fails). The editor shows it and Restablecer
   * undoes it.
   */
  rotationDegrees?: number;
  /** R9d |ascender score| for the decision log (0 when gated). */
  orientationConfidence?: number;
  /**
   * T6 S7/D8 phase-1c orientation provenance: which engine decided the
   * rotation (`"neural" | "classic" | "none"`, absent on old
   * natives), plus the model id/version/sha256 and the max-class
   * probability when the neural model decided. Stored in
   * `edit_state.edit_json` under `processing.orientation` (phone-local,
   * never exported).
   */
  orientationSource?: string | null;
  orientationModelId?: string | null;
  orientationModelVersion?: string | null;
  orientationModelSha256?: string | null;
  orientationProbability?: number | null;
  /**
   * B/D8 consulted vote: true when the native side consulted the
   * neural model (model present and a warp to vote on), even when
   * the vote lost or inference failed (vote fields then missing).
   * Absent on old natives and in classic mode.
   */
  orientationNeuralConsulted?: boolean | null;
  /** Raw neural vote: rotation the model voted for (0/90/180/270). */
  orientationNeuralRotation?: number | null;
  /** Raw neural vote: max-class probability of that vote. */
  orientationNeuralProbability?: number | null;
  /**
   * T5c/T9 A: scope of the orientation decision (`"full-frame"`
   * when the rotation was decided on the whole unwarped frame with
   * no quad; absent on the page path and on old natives.
   */
  orientationScope?: string | null;
  /**
   * T5/T6 S5-S6/D8 corner provenance: which engine decided the
   * corners (`"classic+model-hull"` when the hull applied,
   * `"model-rescue"` when the outset model quad applied alone, else
   * `"none"`), plus the corner model id/version/sha256, its
   * confidence, the quad IoU the agreement gate read (hull only) and
   * the safety outset percent (rescue only). Stored in
   * `edit_state.edit_json` under `processing.corners` (phone-local,
   * never exported).
   */
  cornerSource?: string | null;
  cornerModelId?: string | null;
  cornerModelVersion?: string | null;
  cornerModelSha256?: string | null;
  cornerModelConfidence?: number | null;
  cornerAgreementIoU?: number | null;
  /**
   * Safety outset in percent of the page diagonal: the rescue outset
   * (1) on the rescue path, the hull outset (2.4) on the hull path,
   * 0 when no outset quad applied.
   */
  cornerOutsetPct?: number | null;
  /**
   * T26 S5/S6 aspect-guard provenance: which size estimate won
   * (`"projective"` | `"edge-null"` | `"edge-disagreement"` |
   * `"none"` when no quad applied), plus the two compared estimates.
   * Absent on old natives.
   */
  aspectDecision?: string | null;
  aspectProjective?: number | null;
  aspectEdge?: number | null;
  /**
   * D6 step 3: the «Recorte automático» slider level (1..5) the native
   * side applied, plus the measured gates of that preset. Present only
   * when a corner model ran; absent on old natives and in classic mode.
   */
  cornerPolicyLevel?: number | null;
  /**
   * T19 S5-S8: preset-table identity (`"legacy-v1"` | `"v3-v1"` |
   * `"v4-v1"`)
   * of the calibration that produced the stored crop. Present exactly
   * when the other policy keys are; absent on old natives.
   */
  cornerPolicyTable?: string | null;
  cornerPolicyAgreementIou?: number | null;
  cornerPolicyModelConfidence?: number | null;
  /** Null when the high-agreement path is off (L1 «Prudente»). */
  cornerPolicyHighAgreementIou?: number | null;
  /** Null when the rescue is off (L1 «Prudente»). */
  cornerPolicyRescueConfidence?: number | null;
  cornerPolicyRescueOutsetPct?: number | null;
  /**
   * D6 step 4: the hull/agreement-quad safety outset (% of the page
   * diagonal) of the applied preset. Present exactly when the other
   * policy keys are; absent on old natives.
   */
  cornerPolicyHullOutsetPct?: number | null;
  /**
   * T30-B S5/S6: the background worker decided the automatic flatten
   * (frozen A7 variant, reversible `dewarp` edit param). Present only
   * in Advanced auto mode with the grid weights; absent/false on old
   * natives and outside it.
   */
  dewarpAuto?: boolean | null;
  /** T30-B S6 provenance of the flatten weights that will run. */
  dewarpModelId?: string | null;
  dewarpModelVersion?: string | null;
  dewarpModelSha256?: string | null;
  /** T30-B S5 rectangle-rule tau and margin of the A7 grid path. */
  dewarpTau?: number | null;
  dewarpMargin?: number | null;
  /**
   * T5/T6 S6/D8: true when a corner model was present and ran on the
   * detection input, even when the vote lost (abstain, S6) or
   * inference failed. Absent on old natives and in classic mode.
   */
  cornerConsulted?: boolean | null;
  /**
   * T12 A: best-candidate quad on policy abstain (additive). The
   * editor button reads it; the background job never applies it.
   * Absent on old natives and in classic mode.
   */
  cornerCandidateQuad?: EditQuad | null;
  cornerCandidateSource?: string | null;
  cornerCandidateConfidence?: number | null;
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
  /** T6 S7 phase-1c: the effective ml mode travels to the native job. */
  loadMlSettings?: () => Promise<MlSettings>;
  correctFn?: (path: string, jobKey: string, ml?: MlOrientationRequest) => Promise<NativeAutoCorrect>;
  editFn?: (src: string, options: EditOptions, gps: boolean) => Promise<EditedPhoto>;
  loadGps?: () => Promise<boolean>;
  persistEdited?: (target: AutoCorrectTarget, editedPath: string) => Promise<void>;
  saveParams?: (targetId: string, json: string) => Promise<void>;
  cancelFn?: (jobKey: string) => Promise<void>;
  /**
   * R9e manual re-run from the «Más opciones» menu: the user asked
   * explicitly, so the Documents/Photos settings toggle is bypassed.
   */
  manual?: boolean;
  /**
   * R9 field diagnosis: every enqueue decision lands here (logcat shows
   * it via the Tauri console bridge). Defaults to `console.info`; tests
   * inject a silent spy. The capture flow itself stays silent by design.
   */
  log?: (message: string) => void;
}

/**
 * S9d live-refresh event: a background job for this target reached
 * «done» (edited file + stored params). Screens showing the target
 * reload it (getItem) and re-fetch its previews; the editor defers
 * while it owns the page (see `autoCorrectRefreshAction`).
 */
export interface AutoCorrectDoneEvent {
  target: AutoCorrectTarget;
  targetId: string;
}

export type AutoCorrectDoneListener = (event: AutoCorrectDoneEvent) => void;

const doneListeners = new Set<AutoCorrectDoneListener>();

/**
 * S9d: subscribe to background completions. Returns an unsubscribe.
 * Listeners never throw into the job (failures are swallowed).
 */
export function onAutoCorrectDone(listener: AutoCorrectDoneListener): () => void {
  doneListeners.add(listener);
  return () => {
    doneListeners.delete(listener);
  };
}

function notifyAutoCorrectDone(target: AutoCorrectTarget): void {
  const targetId = targetIdOf(target);
  const event: AutoCorrectDoneEvent = { target, targetId };
  for (const listener of Array.from(doneListeners)) {
    try {
      listener(event);
    } catch {
      // A screen refresh failure never breaks the job or other screens.
    }
  }
}

/**
 * S9d screen decision: should this open screen reload now, defer until
 * its editor closes, or ignore the event? Pure (tested in vitest):
 * - kind mismatch or a target not on screen → "ignore";
 * - the editor owns exactly this target → "defer" (its close refreshes);
 * - otherwise → "reload" (silent getItem + fresh previews, scroll kept).
 */
export type AutoCorrectOpenView =
  | { kind: "document"; pageIds: string[]; editingPageId: string | null }
  | { kind: "photo"; itemId: string; editing: boolean };

export function autoCorrectRefreshAction(
  event: AutoCorrectDoneEvent,
  open: AutoCorrectOpenView,
): "reload" | "defer" | "ignore" {
  if (event.target.kind !== open.kind) return "ignore";
  if (open.kind === "document") {
    if (event.target.kind !== "document") return "ignore";
    if (!open.pageIds.includes(event.targetId)) return "ignore";
    if (open.editingPageId === event.targetId) return "defer";
    return "reload";
  }
  if (event.target.kind !== "photo") return "ignore";
  if (event.targetId !== open.itemId) return "ignore";
  if (open.editing) return "defer";
  return "reload";
}

/** Latest-wins epoch per target: stale jobs never apply. */
const epochs = new Map<string, number>();

/**
 * R9e: true when replacing the current edit needs the plain «Reemplaza
 * la edición actual» confirmation first. No edited file means nothing to
 * replace; an `auto: true` edit is just refreshed silently; anything else
 * (a manual crop/straightening, or a legacy edit without stored params)
 * belongs to the user and asks first.
 */
export function needsReplaceConfirm(paramsJson: string | null, hasEdited: boolean): boolean {
  if (!hasEdited) return false;
  if (paramsJson == null) return true;
  return parseEditParams(paramsJson).auto !== true;
}

function targetIdOf(target: AutoCorrectTarget): string {
  return target.kind === "document" ? target.pageId : target.itemId;
}

function currentEpoch(targetId: string): number {
  return epochs.get(targetId) ?? 0;
}

/**
 * R9b: the removed-area fraction that counts as a correction (mirrors
 * the native `TRIM_MIN_SIGNIFICANT_AREA = 0.02`). Sub-percent slivers
 * are measurement noise: no chip, no edited file.
 */
export const AUTO_CORRECT_MIN_SIGNIFICANT_AREA = 0.02;

/** True when the native result changes the output (else apply nothing). */
export function hasAutoCorrection(result: NativeAutoCorrect): boolean {
  if (result.quad != null) return true;
  // R9d: a quarter-turn rotation is a correction on its own.
  if ((result.rotationDegrees ?? 0) !== 0) return true;
  const crop = result.crop;
  if (crop != null && crop.width > 0 && crop.height > 0) {
    const trimmed =
      crop.x > 0 ||
      crop.y > 0 ||
      crop.x + crop.width < 1 ||
      crop.y + crop.height < 1;
    // R9b: a crop that barely shaves the frame is noise, not a fix.
    if (trimmed && 1 - crop.width * crop.height >= AUTO_CORRECT_MIN_SIGNIFICANT_AREA) {
      return true;
    }
  }
  return Math.abs(result.straightenDegrees ?? 0) >= 0.5;
}

/**
 * Native params → editor params. R9d: the quarter-turn correction
 * travels as `quarterTurns` (the existing `rotationDegrees` edit
 * param); the filter stays `original` (never applies filters); the
 * trim travels either folded in the quad (perspective) or as a plain
 * rectangle crop. R9b: the result is marked `auto: true` so the
 * one-time repair can tell it apart from a manual crop.
 */
export function autoCorrectResultToEditParams(result: NativeAutoCorrect): EditParams {
  const base = emptyEditParams();
  const straighten = clampStraightenAngle(result.straightenDegrees ?? 0);
  const rawTurns = Math.round((result.rotationDegrees ?? 0) / 90) % 4;
  const quarterTurns = ((rawTurns + 4) % 4) as 0 | 1 | 2 | 3;
  if (result.quad != null) {
    const [tl, tr, br, bl] = pointsFromEditQuad(result.quad);
    return {
      ...base,
      quarterTurns,
      straighten,
      mode: "perspective",
      quad: [tl, tr, br, bl],
      auto: true,
      // T30-B S6: the worker-decided automatic flatten travels as
      // the reversible `dewarp` step (like the manual editor path);
      // the best-effort `edit_photo` applies it or keeps the
      // geometric edit. Absent/false on old natives: no flatten.
      ...(result.dewarpAuto === true &&
      typeof result.dewarpModelVersion === "string" &&
      typeof result.dewarpModelSha256 === "string"
        ? {
            dewarp: {
              model: result.dewarpModelId ?? "uvdoc",
              version: result.dewarpModelVersion,
              sha256: result.dewarpModelSha256,
            },
          }
        : {}),
    };
  }
  if (result.crop != null) {
    return {
      ...base,
      quarterTurns,
      straighten,
      useCrop: true,
      crop: clampCropRect({
        x: result.crop.x,
        y: result.crop.y,
        width: result.crop.width,
        height: result.crop.height,
      }),
      auto: true,
    };
  }
  return { ...base, quarterTurns, straighten, auto: true };
}

/**
 * T6 S7/D8 phase-1c orientation provenance stored in `edit_state`
 * under `processing.orientation` (phone-local, never exported).
 */
export type OrientationSource = "neural" | "classic" | "none";

export interface OrientationProvenance {
  source: OrientationSource;
  model?: string;
  version?: string;
  sha256?: string;
  probability: number;
  /**
   * B/D8: true when the native side consulted the neural model for
   * this decision, even when the vote lost (source "none") or
   * inference failed (then without `vote`). Absent in classic mode,
   * where the merge stays byte-identical to the pre-B shape.
   */
  consulted?: boolean;
  /** Raw neural vote, present when the consultation produced one. */
  vote?: OrientationVote;
  /** Agreement-policy name, recorded beside a consulted vote. */
  policy?: string;
  /** Agreement-policy abstain-branch gate, recorded beside a vote. */
  threshold?: number;
  /**
   * T5c/T9 A: `"full-frame"` when the rotation was decided on the
   * whole unwarped frame (no quad applied); absent on the page path
   * and on old natives, where the merge stays byte-identical.
   */
  scope?: string;
}

/** Raw neural vote: the rotation voted and its max-class probability. */
export interface OrientationVote {
  rotation: number;
  probability: number;
}

/**
 * B/D8: the agreement policy the native side applies (Kotlin
 * `AutoCorrect`): the neural vote only wins on agreement with the
 * classic pipeline, or alone above the threshold on classic
 * abstention; disagreement preserves the source (S6). Recorded next
 * to a consulted vote so a later reader knows which rule produced
 * the stored rotation.
 */
export const ORIENTATION_POLICY_AGREEMENT = "agreement";

/**
 * B/D8: neural-abstain gate of the agreement policy. Mirrors Kotlin
 * `AutoCorrect.ORIENTATION_NEURAL_THRESHOLD` (0.90); kept as a
 * literal beside the policy name so the stored provenance is
 * self-describing even if the native constant ever moves.
 */
export const ORIENTATION_POLICY_THRESHOLD = 0.9;

/**
 * Merges the native orientation provenance into stored edit params
 * under `processing.orientation`, e.g.
 * `{"processing":{"orientation":{"source":"neural",
 * "model":"pp-lcnet-doc-ori","version":"7330ab7",
 * "sha256":"…","probability":0.91}}}`.
 * The merge keeps every existing `processing` sibling (and every edit
 * param) untouched; the lenient `parseEditParams` keeps ignoring the
 * extra key, and `edit_state` never travels in the export package
 * (phone-local, like every other edit param). Unknown wire sources
 * normalize to `"none"`.
 */
export function withOrientationProvenance(
  paramsJson: string,
  native: NativeAutoCorrect,
): string {
  let params: Record<string, unknown>;
  try {
    const parsed: unknown = JSON.parse(paramsJson);
    params =
      typeof parsed === "object" && parsed !== null
        ? { ...(parsed as Record<string, unknown>) }
        : {};
  } catch {
    params = {};
  }
  const orientation: OrientationProvenance = {
    source: toOrientationSource(native.orientationSource),
    probability: normalizeProbability(native.orientationProbability),
  };
  if (native.orientationModelId != null) orientation.model = native.orientationModelId;
  if (native.orientationModelVersion != null) orientation.version = native.orientationModelVersion;
  if (native.orientationModelSha256 != null) orientation.sha256 = native.orientationModelSha256;
  // B/D8: the consulted vote is recorded whenever the native side
  // consulted the model — including when the vote lost (source
  // "none") or inference failed (no `vote` key then). Unconsulted
  // (classic mode, old natives) adds nothing: byte-identical to the
  // pre-B merge.
  if (native.orientationNeuralConsulted === true) {
    orientation.consulted = true;
    const rotation = native.orientationNeuralRotation;
    const probability = native.orientationNeuralProbability;
    if (
      typeof rotation === "number" &&
      Number.isFinite(rotation) &&
      typeof probability === "number" &&
      Number.isFinite(probability)
    ) {
      orientation.vote = { rotation, probability };
    }
    orientation.policy = ORIENTATION_POLICY_AGREEMENT;
    orientation.threshold = ORIENTATION_POLICY_THRESHOLD;
  }
  // T5c/T9 A: the full-frame scope travels beside the provenance;
  // old natives and the page path omit it (byte-identical).
  if (native.orientationScope === "full-frame") orientation.scope = "full-frame";
  const existing = params.processing;
  const processing: Record<string, unknown> =
    typeof existing === "object" && existing !== null
      ? { ...(existing as Record<string, unknown>) }
      : {};
  processing.orientation = orientation;
  params.processing = processing;
  return JSON.stringify(params);
}

/**
 * T22 S5-S6/D8 deskew-stage provenance. The native side
 * (`AutoCorrect.kt`) is the single source of truth; the TS side keeps
 * literal copies beside the stored `processing.straighten` so the
 * entry stays self-describing (mirrors the orientation policy
 * constants above). Pin-checked in `ml-constants-sync.test.ts`.
 */
export const STRAIGHTEN_METHOD_NONE = "none";
export const STRAIGHTEN_METHOD_PROJECTION = "projection";
export const STRAIGHTEN_METHOD_PROJECTION_FINE = "projection-fine";
export const STRAIGHTEN_METHOD_PROJECTION_WIDE = "projection-wide";

/** Which deskew stage produced the stored straightening angle. */
export type StraightenMethod =
  | "none"
  | "projection"
  | "projection-fine"
  | "projection-wide";

export interface StraightenProvenance {
  method: StraightenMethod;
}

/**
 * Merges the native straighten provenance into stored edit params
 * under `processing.straighten`, e.g.
 * `{"processing":{"straighten":{"method":"projection-fine"}}}`.
 * The merge keeps every existing `processing` sibling (and every edit
 * param) untouched; the lenient `parseEditParams` keeps ignoring the
 * extra key, and `edit_state` never travels in the export package
 * (phone-local, like every other edit param). Absent or unknown wire
 * methods add nothing: byte-identical to the pre-T22 merge.
 */
export function withStraightenProvenance(
  paramsJson: string,
  native: NativeAutoCorrect,
): string {
  let params: Record<string, unknown>;
  try {
    const parsed: unknown = JSON.parse(paramsJson);
    params =
      typeof parsed === "object" && parsed !== null
        ? { ...(parsed as Record<string, unknown>) }
        : {};
  } catch {
    params = {};
  }
  const method = native.straightenMethod;
  if (
    method === STRAIGHTEN_METHOD_NONE ||
    method === STRAIGHTEN_METHOD_PROJECTION ||
    method === STRAIGHTEN_METHOD_PROJECTION_FINE ||
    method === STRAIGHTEN_METHOD_PROJECTION_WIDE
  ) {
    const existing = params.processing;
    const processing: Record<string, unknown> =
      typeof existing === "object" && existing !== null
        ? { ...(existing as Record<string, unknown>) }
        : {};
    processing.straighten = { method } satisfies StraightenProvenance;
    params.processing = processing;
  }
  return JSON.stringify(params);
}

/**
 * T5/T6 S5-S6/D8 phase-2 corner provenance stored in `edit_state`
 * under `processing.corners` (phone-local, never exported).
 * T9 adds the `"model-rescue"` source with its safety outset.
 */
export type CornerSource = "classic+model-hull" | "model-rescue" | "none";

/**
 * T26 S5/S6: aspect-guard provenance. `decision` names the winning
 * size estimate (`"projective"` | `"edge-null"` |
 * `"edge-disagreement"` | `"none"` when no quad applied, mirroring
 * Kotlin `EditMath`); `projective`/`edge` are the two estimates the
 * guard compared (present only when the native computed them).
 * Phone-local under `processing.corners`, never exported; absent on
 * old natives, where the merge stays byte-identical.
 */
export type AspectDecision = "projective" | "edge-null" | "edge-disagreement" | "none";

export interface AspectProvenance {
  decision: AspectDecision;
  projective?: number;
  edge?: number;
}

export interface CornerProvenance {
  source: CornerSource;
  model?: string;
  version?: string;
  sha256?: string;
  confidence: number;
  agreementIoU?: number;
  /** T9 rescue safety outset in percent of the page diagonal. */
  outset?: number;
  /**
   * D6 step 3: the «Recorte automático» slider level (1..5) the native
   * side applied. Present only when the native reported it (new
   * natives with a corner model); absent on old natives, where the
   * merge stays byte-identical to the pre-level shape.
   */
  level?: number;
  /**
   * T19 S5-S8: preset-table identity (`"legacy-v1"` | `"v3-v1"` |
   * `"v4-v1"`)
   * of the calibration that produced the stored crop. Present exactly
   * when `level` is; absent on old natives.
   */
  table?: string;
  /**
   * D6 step 3: the measured gates of the applied level (null = that
   * path is off, e.g. L1 «Prudente» switches HI and rescue off).
   * Present exactly when `level` is.
   */
  policyParams?: CropPolicyParams;
  /**
   * B/D8: true when the native side consulted a corner model for
   * this decision — including when the vote lost (abstain, source
   * "none", S6) or inference failed (no `model` key then).
   * Unconsulted (classic mode, old natives) adds nothing:
   * byte-identical to the pre-corner merge.
   */
  consulted?: boolean;
  /** Hull- or rescue-agreement policy, recorded beside a consulted vote. */
  policy?: string;
  /** Policy gates, recorded beside a consulted vote. */
  thresholds?: { modelConfidence: number; agreementIoU?: number; outsetPct?: number };
  /**
   * T26 S5/S6: aspect-guard provenance (which size estimate won).
   * Present only when the native side reports it; absent on old
   * natives, where the merge stays byte-identical.
   */
  aspect?: AspectProvenance;
}

/**
 * D6 step 3: the measured gates of one «Recorte automático» level.
 * Mirrors Kotlin `AutoCorrect.CropPolicy` (the native side is the
 * single source of truth; the TS side only records what the native
 * reported, never its own copy of the table).
 */
export interface CropPolicyParams {
  agreementIoU: number;
  modelConfidence: number;
  /** Null = the high-agreement path is off (L1 «Prudente»: P4 only). */
  highAgreementIoU: number | null;
  /** Null = the rescue is off (L1 «Prudente»). */
  rescueConfidence: number | null;
  outsetPct: number;
  /** D6 step 4: the hull/agreement-quad safety outset of the level. */
  hullOutsetPct: number;
}

/**
 * B/D8: the hull-agreement policy the native side applies (Kotlin
 * `AutoCorrect`): the model quad applies only with a classic accept
 * AND model confidence >= 0.5 AND quad IoU >= 0.80, as the hull of
 * both; any disagreement abstains with no quad (S6). Recorded next
 * to a consulted vote so a later reader knows which rule produced
 * the stored corners.
 */
export const CORNER_POLICY_HULL_AGREEMENT = "hull-agreement";

/**
 * T25 S4/S6 corner model version for provenance sync (mirrors the catalog:
 * retrained DocQuadNet v4, revision `cb76c2f`, INTELLIGENT tier, id
 * `docquadnet-256`). Sync-only: `withCornerProvenance` stores the
 * version+sha the native side reports for the weights that actually ran
 * (`native.cornerModelVersion`/`cornerModelSha256`, superseded `3af429a`
 * or legacy `a72a7cf` when those weights back inference) and never falls
 * back to this constant. Pinned in `ml-constants-sync.test.ts`.
 */
export const CORNER_MODEL_VERSION = "cb76c2f";

/**
 * P4 gates of the hull-agreement policy. Mirror Kotlin
 * `AutoCorrect.CORNER_MODEL_THRESHOLD` (0.50) and
 * `AutoCorrect.CORNER_AGREEMENT_IOU` (0.80); kept as literals beside
 * the policy name so the stored provenance is self-describing even
 * if the native constants ever move.
 */
export const CORNER_POLICY_THRESHOLDS = {
  modelConfidence: 0.5,
  agreementIoU: 0.8,
};

/**
 * T9: the DocQuad-alone rescue policy (Kotlin `AutoCorrect`): when
 * classic finds NO quad and model confidence >= 0.80, the outset model
 * quad (safety outset 1% of the page diagonal, clamped to the frame)
 * applies alone iff it passes `acceptQuad`; else abstain (S6).
 */
export const CORNER_POLICY_RESCUE = "model-rescue";

/**
 * Rescue gates. Mirror Kotlin `AutoCorrect.CORNER_RESCUE_THRESHOLD`
 * (0.80) and `AutoCorrect.CORNER_RESCUE_OUTSET_PCT` (1.0).
 */
export const CORNER_RESCUE_THRESHOLDS = {
  modelConfidence: 0.8,
  outsetPct: 1,
};

/**
 * Merges the native corner provenance into stored edit params under
 * `processing.corners`, e.g.
 * `{"processing":{"corners":{"source":"classic+model-hull",
 * "model":"docquadnet-256","version":"3af429a",
 * "sha256":"…","confidence":0.9,"agreementIoU":0.92,
 * "consulted":true,"policy":"hull-agreement",
 * "thresholds":{"modelConfidence":0.5,"agreementIoU":0.8}}}}`
 * and for a rescue
 * `{"processing":{"corners":{"source":"model-rescue",
 * "model":"docquadnet-256","version":"3af429a",
 * "sha256":"…","confidence":0.85,"outset":1,
 * "consulted":true,"policy":"model-rescue",
 * "thresholds":{"modelConfidence":0.8,"outsetPct":1}}}}`.
 * The merge keeps every existing `processing` sibling (and every edit
 * param) untouched; the lenient `parseEditParams` keeps ignoring the
 * extra key, and `edit_state` never travels in the export package
 * (phone-local, like every other edit param). Unknown wire sources
 * normalize to `"none"`.
 */
export function withCornerProvenance(
  paramsJson: string,
  native: NativeAutoCorrect,
): string {
  let params: Record<string, unknown>;
  try {
    const parsed: unknown = JSON.parse(paramsJson);
    params =
      typeof parsed === "object" && parsed !== null
        ? { ...(parsed as Record<string, unknown>) }
        : {};
  } catch {
    params = {};
  }
  const corners: CornerProvenance = {
    source: toCornerSource(native.cornerSource),
    confidence: normalizeProbability(native.cornerModelConfidence),
  };
  if (native.cornerModelId != null) corners.model = native.cornerModelId;
  if (native.cornerModelVersion != null) corners.version = native.cornerModelVersion;
  if (native.cornerModelSha256 != null) corners.sha256 = native.cornerModelSha256;
  // T26 S5/S6: aspect-guard provenance (which size estimate won).
  // Present only when the native side reports it; absent on old
  // natives, where the merge stays byte-identical.
  const aspect = toAspectProvenance(native);
  if (aspect !== null) corners.aspect = aspect;
  const agreementIoU = native.cornerAgreementIoU;
  if (typeof agreementIoU === "number" && Number.isFinite(agreementIoU)) {
    corners.agreementIoU = agreementIoU;
  }
  const outsetPct = native.cornerOutsetPct;
  if (
    corners.source === "model-rescue" &&
    typeof outsetPct === "number" &&
    Number.isFinite(outsetPct)
  ) {
    corners.outset = outsetPct;
  }
  // The consulted vote is recorded whenever the native side
  // consulted the model — including when the vote lost (abstain,
  // source "none") or inference failed (no `model` key then).
  // Unconsulted (classic mode, old natives) adds nothing:
  // byte-identical to the pre-corner merge.
  if (native.cornerConsulted === true) {
    corners.consulted = true;
    if (corners.source === "model-rescue") {
      corners.policy = CORNER_POLICY_RESCUE;
      corners.thresholds = { ...CORNER_RESCUE_THRESHOLDS };
    } else {
      corners.policy = CORNER_POLICY_HULL_AGREEMENT;
      corners.thresholds = { ...CORNER_POLICY_THRESHOLDS };
    }
    // D6 step 3: the slider level + its measured gates, exactly as
    // the native reported them (the native is the single source of
    // truth; no TS copy of the preset table). Old natives carry no
    // level, so the merge stays byte-identical to the pre-level shape.
    const level = native.cornerPolicyLevel;
    if (typeof level === "number" && Number.isFinite(level)) {
      corners.level = level;
      // T19 S5-S8: preset-table identity of the calibration that
      // produced the stored crop (native is the single source of
      // truth; TS only records it). Absent on old natives.
      if (typeof native.cornerPolicyTable === "string" && native.cornerPolicyTable !== "") {
        corners.table = native.cornerPolicyTable;
      }
      corners.policyParams = {
        agreementIoU: normalizeGate(native.cornerPolicyAgreementIou),
        modelConfidence: normalizeGate(native.cornerPolicyModelConfidence),
        highAgreementIoU: normalizeGateOrNull(native.cornerPolicyHighAgreementIou),
        rescueConfidence: normalizeGateOrNull(native.cornerPolicyRescueConfidence),
        outsetPct: normalizeGate(native.cornerPolicyRescueOutsetPct),
        hullOutsetPct: normalizeGate(native.cornerPolicyHullOutsetPct),
      };
    }
  }
  const existing = params.processing;
  const processing: Record<string, unknown> =
    typeof existing === "object" && existing !== null
      ? { ...(existing as Record<string, unknown>) }
      : {};
  processing.corners = corners;
  params.processing = processing;
  return JSON.stringify(params);
}

/** Lenient wire source: hull and rescue pass through, else none. */
function toCornerSource(raw: string | null | undefined): CornerSource {
  return raw === "classic+model-hull" || raw === "model-rescue" ? raw : "none";
}

/**
 * T26 S5/S6: lenient aspect-guard provenance. Known decisions pass
 * through with their estimates (finite numbers only); anything else
 * (old natives, classic mode without a quad) adds nothing, so the
 * merge stays byte-identical to the pre-guard shape.
 */
function toAspectProvenance(native: NativeAutoCorrect): AspectProvenance | null {
  const decision = native.aspectDecision;
  if (
    decision !== "projective" &&
    decision !== "edge-null" &&
    decision !== "edge-disagreement" &&
    decision !== "none"
  ) {
    return null;
  }
  const out: AspectProvenance = { decision };
  if (typeof native.aspectProjective === "number" && Number.isFinite(native.aspectProjective)) {
    out.projective = native.aspectProjective;
  }
  if (typeof native.aspectEdge === "number" && Number.isFinite(native.aspectEdge)) {
    out.edge = native.aspectEdge;
  }
  return out;
}

/** Lenient wire source: anything but neural/classic is none. */
function toOrientationSource(raw: string | null | undefined): OrientationSource {
  return raw === "neural" || raw === "classic" ? raw : "none";
}

function normalizeProbability(value: number | null | undefined): number {
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

/** Lenient gate value: finite numbers pass through, anything else is 0. */
function normalizeGate(value: number | null | undefined): number {
  return typeof value === "number" && Number.isFinite(value) ? value : 0;
}

/**
 * Lenient gate value with an off state: finite numbers pass through,
 * missing/non-finite means the path is off (L1 «Prudente» omits the
 * high-agreement and rescue gates on the wire).
 */
function normalizeGateOrNull(value: number | null | undefined): number | null {
  return typeof value === "number" && Number.isFinite(value) ? value : null;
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
    // T34 S7: a load failure (or an unset key) reads OFF — a fresh
    // install never corrects before the one-time migration ran.
    const settings = await loadSettings().catch(() => ({ documents: false, photos: false }));
    const enabled = target.kind === "document" ? settings.documents : settings.photos;
    if (deps.manual === true && !enabled) {
      log(`[auto-correct] manual target=${targetId} kind=${target.kind} (settings bypassed)`);
    }
    if (!enabled && deps.manual !== true) {
      log(`[auto-correct] skipped-setting kind=${target.kind} target=${targetId}`);
      settled("none");
      return;
    }
    const correctFn = deps.correctFn ?? autoCorrectPhoto;
    const loadMl = deps.loadMlSettings ?? loadMlSettings;
    const ml = await loadMl().catch(
      () =>
        ({
          mode: "classic",
          docOrientation: true,
          pageCorners: true,
          cropLevel: 3,
          flattenAuto: true,
        }) as MlSettings,
    );
    const native = await correctFn(originalPath, targetId, {
      mode: ml.mode,
      docOrientation: ml.docOrientation,
      pageCorners: ml.pageCorners,
      cropLevel: ml.cropLevel,
      flattenAuto: ml.flattenAuto,
    });
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    if (!hasAutoCorrection(native)) {
      log(
        `[auto-correct] none target=${targetId} reason=no-correction ` +
          `confidence=${native.confidence} quad=${native.quad ? "yes" : "no"} ` +
          `skew=${native.straightenDegrees} rotation=${native.rotationDegrees ?? 0} ` +
          `orientationConfidence=${native.orientationConfidence ?? 0} crop=${native.crop ? "yes" : "no"}`,
      );
      settled("none");
      return;
    }
    const params = autoCorrectResultToEditParams(native);
    const options = editParamsToOptions(params, target.kind === "document");
    // T26 S5/S6: the aspect guard sizes the final warp only for
    // model-path quads (the native cornerSource names the engine that
    // decided the corners, including model-containment); classic and
    // manual quads omit the flag and keep the legacy sizing.
    if (native.cornerSource != null && native.cornerSource !== "none") {
      options.aspectGuard = true;
    }
    // T30-B S6: the auto flatten travels with the mode gate and a
    // best-effort flag, so a failed flatten keeps the geometric edit
    // (the response reports it) instead of failing the whole job.
    if (params.dewarp != null) {
      options.mlMode = ml.mode;
      options.dewarpBestEffort = true;
    }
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
    // T30-B S6: a best-effort flatten that fell back keeps no dewarp
    // step (else the editor would show a stranded «Aplanar página»)
    // and records no dewarp provenance. JD-A-004: only the edit
    // receipt proves the flatten (a missing or incomplete receipt is
    // NOT flattened), and the stored step/provenance name the weights
    // that produced this JPEG, never the earlier decision.
    const receipt =
      params.dewarp != null &&
      edited.dewarpApplied === true &&
      typeof edited.dewarpModelVersion === "string" &&
      edited.dewarpModelVersion !== "" &&
      typeof edited.dewarpModelSha256 === "string" &&
      edited.dewarpModelSha256 !== ""
        ? {
            model: edited.dewarpModelId || "uvdoc",
            version: edited.dewarpModelVersion,
            sha256: edited.dewarpModelSha256,
          }
        : null;
    const storedParams =
      receipt != null
        ? { ...params, dewarp: receipt }
        : { ...params, dewarp: undefined };
    let storedJson = withTriggerProvenance(
      withCornerProvenance(
        withOrientationProvenance(
          withStraightenProvenance(
            serializeEditParams(storedParams),
            native,
          ),
          native,
        ),
        native,
      ),
      "auto",
    );
    if (receipt != null) {
      storedJson = withDewarpProvenance(storedJson, {
        ...receipt,
        gateScore: 1,
        tau:
          typeof edited.dewarpTau === "number" ? edited.dewarpTau : undefined,
        margin:
          typeof edited.dewarpMargin === "number"
            ? edited.dewarpMargin
            : undefined,
      });
    }
    await (deps.saveParams ?? setEditState)(targetId, storedJson);
    if (currentEpoch(targetId) !== epoch) {
      log(`[auto-correct] none target=${targetId} reason=stale`);
      return;
    }
    log(`[auto-correct] applied target=${targetId} edited=${edited.path}`);
    settled("done");
    // S9d live refresh: exactly one «done» per applied job; stale jobs
    // returned above and never reach here, none/failed settle to "none".
    if (currentEpoch(targetId) === epoch) notifyAutoCorrectDone(target);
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

/** R9b repair guard: the bogus-trim sweep runs once per phone. */
export const AUTO_CORRECT_REPAIR_DONE_KEY = "autocorrect.repairR9bDone";

/**
 * R9b: true for a stored edit that is ONLY a trim (rectangle mode with a
 * plain crop, no rotation, no straightening, original filter). With no
 * quad the trim could never have measured a warped page: this is the
 * exact shape of the field-report bogus edits (`quad=null` + the 8 %
 * trim on every side).
 */
export function isTrimOnlyEdit(params: EditParams): boolean {
  if (params.mode !== "rectangle" || !params.useCrop) return false;
  if (params.quarterTurns !== 0) return false;
  if (Math.abs(params.straighten ?? 0) >= 0.5) return false;
  if (params.filter !== "original") return false;
  const crop = params.crop;
  if (!(crop.width > 0 && crop.height > 0)) return false;
  return (
    crop.x > 0 || crop.y > 0 || crop.x + crop.width < 1 || crop.y + crop.height < 1
  );
}

/**
 * R9b: true for a stored AUTO edit that is only a trim. The `auto`
 * mark (written since R9b, absent on every older row) tells a bogus
 * auto trim apart from a manual crop: without the mark the two look
 * identical, so unmarked rows are never touched.
 */
export function isRepairableBogusAutoTrim(params: EditParams): boolean {
  return params.auto === true && isTrimOnlyEdit(params);
}

export interface RepairTargetFile {
  role: string;
  relPath: string;
}

export interface RepairDeps {
  listBatches?: () => Promise<{ id: string }[]>;
  listItems?: (batchId: string) => Promise<{ id: string; itemType: string }[]>;
  getItem?: (itemId: string) => Promise<{
    pages: { pageId: string; files: RepairTargetFile[] }[];
    files: RepairTargetFile[];
  }>;
  getEditState?: (targetId: string) => Promise<string | null>;
  removePageEdited?: (pageId: string) => Promise<boolean>;
  removePhotoEdited?: (itemId: string) => Promise<boolean>;
  reenqueue?: (originalPath: string, target: AutoCorrectTarget) => void;
  getSetting?: (key: string) => Promise<string | null>;
  setSetting?: (key: string, value: string) => Promise<void>;
  log?: (message: string) => void;
}

export interface RepairReport {
  scanned: number;
  repaired: string[];
  /**
   * True when trim-only edits WITHOUT the auto mark were seen. The R9
   * field pages look exactly like this, so they are deliberately left
   * alone (indistinguishable from manual crops) and only reported here.
   */
  skippedUnmarked: boolean;
}

function originalOf(files: RepairTargetFile[] | undefined): string | null {
  return files?.find((file) => file.role === "original")?.relPath ?? null;
}

/**
 * R9b one-time repair, run on app start (fire and forget, never
 * blocking): drops the edited file of every stored auto trim-only edit
 * (the same path as «Restablecer») and re-enqueues the correction with
 * the fixed native pipeline. Old rows without the `auto` mark —
 * including the three R9 field pages — are skipped and reported: they
 * cannot be told apart from manual crops.
 */
export async function repairBogusAutoTrims(deps: RepairDeps = {}): Promise<RepairReport> {
  const report: RepairReport = { scanned: 0, repaired: [], skippedUnmarked: false };
  const log = deps.log ?? ((message: string) => console.info(message));
  const getSettingFn = deps.getSetting ?? getSetting;
  const setSettingFn = deps.setSetting ?? setSetting;
  try {
    if ((await getSettingFn(AUTO_CORRECT_REPAIR_DONE_KEY).catch(() => null)) === "true") {
      return report;
    }
  } catch {
    return report;
  }
  const markDone = async (): Promise<void> => {
    try {
      await setSettingFn(AUTO_CORRECT_REPAIR_DONE_KEY, "true");
    } catch {
      // A storage failure just reruns the (idempotent) sweep next time.
    }
  };
  try {
    const batches = await (deps.listBatches ?? listBatches)();
    for (const batch of batches) {
      const items = await (deps.listItems ?? listItems)(batch.id).catch(
        (): { id: string; itemType: string }[] => [],
      );
      for (const item of items) {
        if (item.itemType !== "document" && item.itemType !== "photo") continue;
        const detail = await (deps.getItem ?? getItem)(item.id).catch(() => null);
        if (!detail) continue;
        if (item.itemType === "document") {
          for (const page of detail.pages) {
            await repairOne(
              page.pageId,
              { kind: "document", pageId: page.pageId },
              originalOf(page.files),
              deps,
              report,
              log,
            );
          }
        } else {
          await repairOne(
            item.id,
            { kind: "photo", itemId: item.id },
            originalOf(detail.files),
            deps,
            report,
            log,
          );
        }
      }
    }
  } catch (error) {
    log(`[auto-correct] repair sweep failed ${String(error)}`);
  }
  await markDone();
  if (report.skippedUnmarked) {
    log(
      "[auto-correct] repair skipped trim-only edits without the auto mark " +
        "(pre-R9b rows look like manual crops; left alone)",
    );
  }
  if (report.repaired.length > 0) {
    log(`[auto-correct] repair re-enqueued ${report.repaired.length} target(s)`);
  }
  return report;
}

async function repairOne(
  targetId: string,
  target: AutoCorrectTarget,
  originalPath: string | null,
  deps: RepairDeps,
  report: RepairReport,
  log: (message: string) => void,
): Promise<void> {
  let raw: string | null;
  try {
    raw = await (deps.getEditState ?? getEditState)(targetId);
  } catch {
    return;
  }
  if (raw == null) return;
  const params = parseEditParams(raw);
  report.scanned += 1;
  if (isRepairableBogusAutoTrim(params)) {
    if (originalPath == null) {
      log(`[auto-correct] repair target=${targetId} skipped (no original)`);
      return;
    }
    try {
      if (target.kind === "document") {
        await (deps.removePageEdited ?? removePageEdited)(target.pageId);
      } else {
        await (deps.removePhotoEdited ?? removePhotoEdited)(target.itemId);
      }
    } catch (error) {
      log(`[auto-correct] repair target=${targetId} reset failed ${String(error)}`);
      return;
    }
    report.repaired.push(targetId);
    try {
      (deps.reenqueue ?? defaultReenqueue)(originalPath, target);
    } catch (error) {
      log(`[auto-correct] repair target=${targetId} re-enqueue failed ${String(error)}`);
    }
    return;
  }
  if (isTrimOnlyEdit(params)) {
    // A manual-looking trim: possibly a pre-R9b bogus auto edit, but
    // indistinguishable from a user crop — never touch it.
    report.skippedUnmarked = true;
  }
}

function defaultReenqueue(originalPath: string, target: AutoCorrectTarget): void {
  void enqueueAutoCorrect(originalPath, target);
}

/**
 * T12 S6: which surface produced the stored correction params. The
 * background job stamps `"auto"`; the PageEditor «Corregir
 * automáticamente» button stamps `"manual"`. Recorded in
 * `edit_state.edit_json` under `processing.trigger` (phone-local,
 * never exported), beside orientation/corners/dewarp.
 */
export type CorrectionTrigger = "manual" | "auto";

/**
 * T12 S6 dewarp provenance stored in `edit_state` under
 * `processing.dewarp` (phone-local, never exported), e.g.
 * `{"processing":{"dewarp":{"model":"uvdoc","version":"8d5f0e6",
 * "sha256":"…","gateScore":1,"confirmed":true}}}`.
 * `gateScore` is the curvature score (0/1) at apply time, or 1 for a
 * setting-confirmed auto flatten; `confirmed` is always true: the
 * manual gate only suggests and the user taps, the auto path runs on
 * the explicit Settings switch. `tau`/`margin` travel on the A7 grid
 * path (absent for legacy manual flattens).
 */
export interface DewarpProvenance {
  model: string;
  version: string;
  sha256: string;
  gateScore: number;
  confirmed: boolean;
  tau?: number;
  margin?: number;
}

/** Input for {@link withDewarpProvenance} (confirmed stamps itself). */
export interface DewarpProvenanceInput {
  model: string;
  version: string;
  sha256: string;
  gateScore: number;
  tau?: number;
  margin?: number;
}

/**
 * T30-B S5/S7 UVDoc version for provenance (mirrors the catalog:
 * grid revision `8d5f0e6`, ADVANCED tier, id `uvdoc`). The sha256
 * travels from the installed `list_models` entry at apply time,
 * never from a second copy here.
 */
export const DEWARP_MODEL_VERSION = "8d5f0e6";

/**
 * T30-B S5 mirrors of the frozen A7 geometry (`PageDewarpA7`): the
 * axis-aligned rectangle rule tau and the paper-margin fraction.
 * Recorded beside the auto-flatten provenance so the entry is
 * self-describing.
 */
export const A7_DEWARP_TAU = 0.9;
export const A7_DEWARP_MARGIN = 0.1;

/**
 * T12 S5/S7 mirrors of the native suggestion gate: `angleFan` reads
 * Kotlin `UvDocGate.T_ANG`, `mirrorTilt` reads `UvDocGate.T_TILT`
 * (the recommended operating point, `results.md` §4.1, recall-leaning).
 * The gate is advisory only (manual confirm); the TS side stores the
 * same numbers beside the provenance so the record is self-describing.
 */
export const UVDOC_GATE_THRESHOLDS = {
  angleFan: 0.005,
  mirrorTilt: 0.1,
};

/**
 * T12 S5/S7 mirror of Kotlin `UvDocDewarper.MAX_SIDE`: the dewarp
 * input long-side cap (px). The native side owns the cap; TS only
 * documents it for the Models screen size note.
 */
export const UVDOC_MAX_SIDE = 1600;

/**
 * Merges the dewarp provenance into stored edit params under
 * `processing.dewarp`. The merge keeps every existing `processing`
 * sibling (and every edit param) untouched; the lenient
 * `parseEditParams` keeps ignoring the extra key, and `edit_state`
 * never travels in the export package (phone-local, like every other
 * edit param).
 */
export function withDewarpProvenance(
  paramsJson: string,
  info: DewarpProvenanceInput,
): string {
  let params: Record<string, unknown>;
  try {
    const parsed: unknown = JSON.parse(paramsJson);
    params =
      typeof parsed === "object" && parsed !== null
        ? { ...(parsed as Record<string, unknown>) }
        : {};
  } catch {
    params = {};
  }
  const dewarp: DewarpProvenance = {
    model: info.model,
    version: info.version,
    sha256: info.sha256,
    gateScore: info.gateScore,
    confirmed: true,
  };
  if (typeof info.tau === "number" && Number.isFinite(info.tau)) {
    dewarp.tau = info.tau;
  }
  if (typeof info.margin === "number" && Number.isFinite(info.margin)) {
    dewarp.margin = info.margin;
  }
  const existing = params.processing;
  const processing: Record<string, unknown> =
    typeof existing === "object" && existing !== null
      ? { ...(existing as Record<string, unknown>) }
      : {};
  processing.dewarp = dewarp;
  params.processing = processing;
  return JSON.stringify(params);
}

/**
 * Stamps the `processing.trigger` (`"manual"` from the editor button,
 * `"auto"` from the background job), keeping every existing
 * `processing` sibling untouched.
 */
export function withTriggerProvenance(
  paramsJson: string,
  trigger: CorrectionTrigger,
): string {
  let params: Record<string, unknown>;
  try {
    const parsed: unknown = JSON.parse(paramsJson);
    params =
      typeof parsed === "object" && parsed !== null
        ? { ...(parsed as Record<string, unknown>) }
        : {};
  } catch {
    params = {};
  }
  const existing = params.processing;
  const processing: Record<string, unknown> =
    typeof existing === "object" && existing !== null
      ? { ...(existing as Record<string, unknown>) }
      : {};
  processing.trigger = trigger;
  params.processing = processing;
  return JSON.stringify(params);
}
