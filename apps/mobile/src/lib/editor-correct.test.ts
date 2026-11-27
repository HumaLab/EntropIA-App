/**
 * T12 S5-S7 editor manual correction («Corregir automáticamente»).
 *
 * The PageEditor button runs the full native auto-correct on the
 * ORIGINAL with the user's current settings and loads the result into
 * the editor params — the user still adjusts before «Listo». Unlike
 * the background job, the editor button also accepts the native
 * best-candidate quad (policy abstain with a low-confidence proposal):
 * it opens in Perspectiva mode with a «poca seguridad» notice, while
 * the background job never applies the candidate. Nothing is saved
 * without the tap; originals are untouched; provenance records the
 * `manual` trigger (background jobs record `auto`).
 */

import { describe, expect, it } from "vitest";

import {
  applyCorrectionKeepingDewarp,
  clearDewarpStep,
  dewarpUnavailableReason,
  editOptionsForSave,
  editorCorrectionFromResult,
  formatDewarpUnavailable,
  isDewarpStranded,
  shouldShowDewarpRow,
  type EditorCorrection,
  withoutDewarpProvenance,
} from "./editor-correct";
import type { NativeAutoCorrect } from "./auto-correct";
import { withDewarpProvenance } from "./auto-correct";
import {
  emptyEditParams,
  parseEditParams,
  serializeEditParams,
  type EditParams,
} from "./edit-params";

function quadResult(): NativeAutoCorrect {
  return {
    quad: {
      topLeft: { x: 0.2, y: 0.15 },
      topRight: { x: 0.82, y: 0.22 },
      bottomRight: { x: 0.75, y: 0.88 },
      bottomLeft: { x: 0.12, y: 0.8 },
    },
    straightenDegrees: -3.5,
    crop: null,
    confidence: 0.87,
    rotationDegrees: 0,
    orientationConfidence: 0,
  };
}

function candidateOnly(): NativeAutoCorrect {
  return {
    quad: null,
    straightenDegrees: 0,
    crop: null,
    confidence: 0.2,
    rotationDegrees: 0,
    orientationConfidence: 0,
    cornerCandidateQuad: {
      topLeft: { x: 0.25, y: 0.2 },
      topRight: { x: 0.8, y: 0.2 },
      bottomRight: { x: 0.8, y: 0.9 },
      bottomLeft: { x: 0.25, y: 0.9 },
    },
    cornerCandidateSource: "classic",
    cornerCandidateConfidence: 0.65,
  };
}

describe("editorCorrectionFromResult (T12 A)", () => {
  it("loads an applied quad as a confident perspective edit", () => {
    const correction: EditorCorrection = editorCorrectionFromResult(quadResult());
    expect(correction.found).toBe(true);
    expect(correction.lowConfidence).toBe(false);
    expect(correction.params).not.toBeNull();
    expect(correction.params?.mode).toBe("perspective");
    expect(correction.params?.auto).toBe(true);
  });

  it("loads the abstain candidate as a low-confidence perspective proposal", () => {
    const correction: EditorCorrection = editorCorrectionFromResult(candidateOnly());
    expect(correction.found).toBe(true);
    expect(correction.lowConfidence).toBe(true);
    expect(correction.params).not.toBeNull();
    expect(correction.params?.mode).toBe("perspective");
    // The candidate quad preloads the handles for manual review.
    expect(correction.params?.quad[0]).toEqual({ x: 0.25, y: 0.2 });
  });

  it("prefers the applied quad over the candidate when both travel", () => {
    const both: NativeAutoCorrect = {
      ...quadResult(),
      cornerCandidateQuad: candidateOnly().cornerCandidateQuad ?? null,
      cornerCandidateSource: "classic",
      cornerCandidateConfidence: 0.65,
    };
    const correction: EditorCorrection = editorCorrectionFromResult(both);
    expect(correction.found).toBe(true);
    expect(correction.lowConfidence).toBe(false);
    expect(correction.params?.quad[0]).toEqual({ x: 0.2, y: 0.15 });
  });

  it("reports nothing found when neither a quad nor a candidate travels", () => {
    const correction: EditorCorrection = editorCorrectionFromResult({
      quad: null,
      straightenDegrees: 0,
      crop: null,
      confidence: 0,
      rotationDegrees: 0,
      orientationConfidence: 0,
    });
    expect(correction.found).toBe(false);
    expect(correction.params).toBeNull();
  });
});

const DEWARP_MODEL = { model: "uvdoc", version: "3bcf535", sha256: "abc123" };

function paramsWithDewarp(): EditParams {
  const stamped = withDewarpProvenance(
    serializeEditParams({ ...emptyEditParams(), dewarp: { ...DEWARP_MODEL } }),
    { ...DEWARP_MODEL, gateScore: 1 },
  );
  return parseEditParams(stamped);
}

describe("dewarp row wiring (T12 R3-02)", () => {
  it("shows the row when ready, with or without a marker", () => {
    expect(shouldShowDewarpRow(true, emptyEditParams())).toBe(true);
    expect(shouldShowDewarpRow(true, paramsWithDewarp())).toBe(true);
  });

  it("keeps the row for a stranded marker when not ready", () => {
    expect(shouldShowDewarpRow(false, paramsWithDewarp())).toBe(true);
    expect(isDewarpStranded(paramsWithDewarp(), false)).toBe(true);
  });

  it("hides the row when not ready and no marker travels", () => {
    expect(shouldShowDewarpRow(false, emptyEditParams())).toBe(false);
    expect(isDewarpStranded(emptyEditParams(), false)).toBe(false);
    expect(isDewarpStranded(emptyEditParams(), true)).toBe(false);
    expect(isDewarpStranded(paramsWithDewarp(), true)).toBe(false);
  });

  it("names the unavailable reason: mode first, then the model", () => {
    // Not Advanced (even with the model present) reads as the mode gate.
    expect(dewarpUnavailableReason("classic", DEWARP_MODEL)).toBe("mode");
    expect(dewarpUnavailableReason("smart", DEWARP_MODEL)).toBe("mode");
    expect(dewarpUnavailableReason("classic", null)).toBe("mode");
    // Advanced without the model reads as the missing model.
    expect(dewarpUnavailableReason("advanced", null)).toBe("model");
    // Advanced with the model is available (no reason).
    expect(dewarpUnavailableReason("advanced", DEWARP_MODEL)).toBeNull();
  });

  it("fills the unavailable template with the reason", () => {
    expect(formatDewarpUnavailable("Aplanado no disponible: {reason}", "x")).toBe(
      "Aplanado no disponible: x",
    );
  });

  it("save options carry dewarp+mlMode only when available", () => {
    const ready = editOptionsForSave(paramsWithDewarp(), true, "advanced", true);
    expect(ready.dewarp).toBe(true);
    expect(ready.mlMode).toBe("advanced");
    const stranded = editOptionsForSave(paramsWithDewarp(), true, "classic", false);
    // A stranded step strips out: the geometric edit still saves.
    expect(stranded.dewarp ?? null).toBeNull();
    expect(stranded.mlMode ?? null).toBeNull();
    expect(stranded.rotationDegrees).toBe(0);
  });

  it("save options without a marker never carry dewarp or mlMode", () => {
    const options = editOptionsForSave(emptyEditParams(), true, "advanced", true);
    expect(options.dewarp ?? null).toBeNull();
    expect(options.mlMode ?? null).toBeNull();
  });
});

describe("correction keeps an existing dewarp choice (T12 R3-03)", () => {
  it("loads the correction geometry but keeps the marker and its provenance", () => {
    const prev = paramsWithDewarp();
    const next: EditParams = {
      ...emptyEditParams(),
      mode: "perspective",
      quad: [
        { x: 0.2, y: 0.15 },
        { x: 0.82, y: 0.22 },
        { x: 0.75, y: 0.88 },
        { x: 0.12, y: 0.8 },
      ],
      auto: true,
    };
    const merged = applyCorrectionKeepingDewarp(prev, next);
    expect(merged.mode).toBe("perspective");
    expect(merged.quad[0]).toEqual({ x: 0.2, y: 0.15 });
    expect(merged.dewarp).toEqual(DEWARP_MODEL);
    expect(
      (merged.processing as Record<string, unknown> | undefined)?.["dewarp"],
    ).toBeDefined();
  });

  it("loads the correction unchanged when no dewarp step travels", () => {
    const next: EditParams = { ...emptyEditParams(), mode: "perspective", auto: true };
    const merged = applyCorrectionKeepingDewarp(emptyEditParams(), next);
    expect(merged.dewarp ?? null).toBeNull();
    expect(merged.mode).toBe("perspective");
  });
});

describe("dewarp provenance lifecycle (T12 R3-04)", () => {
  it("toggling off drops the marker and its provenance, keeping siblings", () => {
    const prev = paramsWithDewarp();
    const cleared = clearDewarpStep(prev);
    expect(cleared.dewarp ?? null).toBeNull();
    expect(
      (cleared.processing as Record<string, unknown> | undefined)?.["dewarp"],
    ).toBeUndefined();
  });

  it("a stranded save drops the unconfirmed claim but keeps the marker", () => {
    const prev = paramsWithDewarp();
    const stripped = withoutDewarpProvenance(prev);
    expect(stripped.dewarp).toEqual(DEWARP_MODEL);
    expect(
      (stripped.processing as Record<string, unknown> | undefined)?.["dewarp"],
    ).toBeUndefined();
  });
});
