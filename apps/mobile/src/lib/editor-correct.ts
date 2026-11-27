/**
 * T12 A S5-S7 editor manual correction («Corregir automáticamente»).
 *
 * Pure helpers for the PageEditor button: the full native auto-correct
 * runs on the ORIGINAL with the user's current settings and the result
 * loads into the editor params (the user still adjusts before
 * «Listo»). Unlike the background job, the button also accepts the
 * native best-candidate quad (policy abstain with a low-confidence
 * proposal): it opens in Perspectiva mode with a «poca seguridad»
 * notice. Nothing is saved by these helpers (the editor autosave owns
 * persistence, exactly like every other gesture); originals are never
 * touched; provenance records the `manual` trigger via
 * {@link withTriggerProvenance}.
 */

import {
  autoCorrectResultToEditParams,
  withCornerProvenance,
  withOrientationProvenance,
  withTriggerProvenance,
  type NativeAutoCorrect,
} from "./auto-correct";
import { pointsFromEditQuad } from "./quad-editor";
import {
  editParamsToOptions,
  emptyEditParams,
  serializeEditParams,
  type EditParams,
} from "./edit-params";
import type { EditOptions } from "./capture";
import type { MlMode } from "./settings";

export interface EditorCorrection {
  /** Editor params to load (null when nothing was found). */
  params: EditParams | null;
  /** True when the params come from the abstain candidate. */
  lowConfidence: boolean;
  /** True when a quad or a candidate travelled. */
  found: boolean;
}

/**
 * Native result → editor params. An applied quad loads as a confident
 * perspective edit; otherwise the abstain candidate loads as a
 * low-confidence perspective proposal (the editor shows the «poca
 * seguridad» notice and the user reviews the handles). Neither quad
 * nor candidate means nothing found (the editor shows «no se encontró
 * la página»).
 */
export function editorCorrectionFromResult(
  native: NativeAutoCorrect,
): EditorCorrection {
  if (native.quad != null) {
    return {
      params: autoCorrectResultToEditParams(native),
      lowConfidence: false,
      found: true,
    };
  }
  if (native.cornerCandidateQuad != null) {
    const [tl, tr, br, bl] = pointsFromEditQuad(native.cornerCandidateQuad);
    return {
      params: {
        ...emptyEditParams(),
        mode: "perspective",
        quad: [tl, tr, br, bl],
        auto: true,
      },
      lowConfidence: true,
      found: true,
    };
  }
  return { params: null, lowConfidence: false, found: false };
}

/**
 * Serialized editor params for a manual correction: the correction
 * params plus orientation/corners provenance from the native result
 * and the `manual` trigger. Siblings in `processing` survive.
 */
export function serializeManualCorrection(
  params: EditParams,
  native: NativeAutoCorrect,
): string {
  const json = serializeEditParams(params);
  return withTriggerProvenance(
    withCornerProvenance(withOrientationProvenance(json, native), native),
    "manual",
  );
}

/**
 * True when the stored params carry the editor-owned dewarp step
 * (reversible via «Restablecer» like every other edit).
 */
export function hasDewarp(params: EditParams): boolean {
  return params.dewarp != null;
}

/**
 * T12 R3-02 stranded marker: the params request the dewarp step but
 * it is currently unavailable (the model was deleted or the mode left
 * Advanced). The save skips the step and the row stays visible so the
 * user can turn it off without a full «Restablecer».
 */
export function isDewarpStranded(params: EditParams, dewarpReady: boolean): boolean {
  return params.dewarp != null && !dewarpReady;
}

/**
 * T12 R3-02 row visibility: the toggle shows when ready, and also for
 * a stranded marker (disabled with the reason and a way to turn the
 * step off). Hidden only when there is nothing to disable.
 */
export function shouldShowDewarpRow(dewarpReady: boolean, params: EditParams): boolean {
  return dewarpReady || params.dewarp != null;
}

/** T12 R3-02 reason a dewarp step is unavailable (mode first, like native). */
export type DewarpUnavailableReason = "mode" | "model";

/** T12 R3-02: which gate blocks the step (`null` when available). */
export function dewarpUnavailableReason(
  mlMode: MlMode,
  dewarpModel: { model: string; version: string; sha256: string } | null,
): DewarpUnavailableReason | null {
  if (mlMode !== "advanced") return "mode";
  if (dewarpModel == null) return "model";
  return null;
}

/**
 * T12 R3-02/R3-04 save options: the effective mode travels only with
 * an available dewarp request (wire-only, never stored). A stranded
 * step strips out so the geometric edit still saves instead of
 * rejecting the whole edit.
 */
export function editOptionsForSave(
  params: EditParams,
  showFilter: boolean,
  mlMode: MlMode,
  dewarpReady: boolean,
): EditOptions {
  const options = editParamsToOptions(params, showFilter);
  if (params.dewarp != null) {
    if (dewarpReady) {
      options.mlMode = mlMode;
    } else {
      delete options.dewarp;
    }
  }
  return options;
}

/**
 * T12 R3-03: a manual correction never carries the dewarp step, so an
 * existing choice survives loading the correction result (marker plus
 * its provenance; the geometry and trigger come from the correction).
 * Without a prior step the correction loads unchanged.
 */
export function applyCorrectionKeepingDewarp(prev: EditParams, next: EditParams): EditParams {
  if (prev.dewarp == null) return next;
  const nextProcessing: Record<string, unknown> = {
    ...((next.processing ?? {}) as Record<string, unknown>),
  };
  const prevProcessing = (prev.processing ?? {}) as Record<string, unknown>;
  if ("dewarp" in prevProcessing) nextProcessing["dewarp"] = prevProcessing["dewarp"];
  const merged: EditParams = { ...next, dewarp: { ...prev.dewarp } };
  if (Object.keys(nextProcessing).length > 0) merged.processing = nextProcessing;
  return merged;
}

function withoutKey(
  processing: Record<string, unknown> | undefined,
  key: string,
): Record<string, unknown> | undefined {
  if (processing == null || !(key in processing)) return processing;
  const rest: Record<string, unknown> = { ...processing };
  delete rest[key];
  return Object.keys(rest).length > 0 ? rest : undefined;
}

/**
 * T12 R3-04: toggling the step off drops the marker and its confirmed
 * claim together; every other processing sibling (orientation, corners,
 * trigger) survives. Also clears a stale claim when no marker travels.
 */
export function clearDewarpStep(params: EditParams): EditParams {
  const processing = withoutKey(
    (params.processing ?? undefined) as Record<string, unknown> | undefined,
    "dewarp",
  );
  const cleared: EditParams = { ...params, dewarp: undefined };
  if (processing !== undefined) cleared.processing = processing;
  else delete cleared.processing;
  return cleared;
}

/**
 * T12 R3-04: a stranded save drops the unconfirmed provenance claim
 * (the stored file is geometric, not dewarped) while the marker stays
 * so the row can offer turning the step off.
 */
export function withoutDewarpProvenance(params: EditParams): EditParams {
  const processing = withoutKey(
    (params.processing ?? undefined) as Record<string, unknown> | undefined,
    "dewarp",
  );
  if (processing === params.processing) return params;
  const stripped: EditParams = { ...params };
  if (processing !== undefined) stripped.processing = processing;
  else delete stripped.processing;
  return stripped;
}

/**
 * T12 R3-02: fills the «Aplanado no disponible: {reason}» template.
 */
export function formatDewarpUnavailable(template: string, reason: string): string {
  return template.replace("{reason}", reason);
}
