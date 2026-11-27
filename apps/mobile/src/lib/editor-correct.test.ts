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
  editorCorrectionFromResult,
  type EditorCorrection,
} from "./editor-correct";
import type { NativeAutoCorrect } from "./auto-correct";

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
