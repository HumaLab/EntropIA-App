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
import { emptyEditParams, serializeEditParams, type EditParams } from "./edit-params";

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
