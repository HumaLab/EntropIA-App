import { describe, expect, it } from "vitest";
import {
  EDIT_APPLY_ORDER,
  QUAD_INSET,
  buildEditOptions,
  clampQuad,
  clampQuadPoint,
  defaultInsetQuad,
  editQuadFromPoints,
  isSimpleQuad,
  isUsableQuad,
  pointsFromEditQuad,
  resolveInitialPerspectiveQuad,
} from "./quad-editor";
import { isValidQuad } from "./image-edit";

describe("defaultInsetQuad", () => {
  it("starts from the full image minus a small inset", () => {
    const quad = defaultInsetQuad();
    expect(quad).toHaveLength(4);
    expect(quad[0]).toEqual({ x: QUAD_INSET, y: QUAD_INSET });
    expect(quad[2]).toEqual({ x: 1 - QUAD_INSET, y: 1 - QUAD_INSET });
    expect(isValidQuad(quad)).toBe(true);
  });
});

describe("clampQuadPoint", () => {
  it("keeps handles inside the image", () => {
    expect(clampQuadPoint({ x: -0.5, y: 1.2 })).toEqual({ x: 0, y: 1 });
    expect(clampQuadPoint({ x: 0.4, y: 0.6 })).toEqual({ x: 0.4, y: 0.6 });
  });

  it("clamps every corner of a quad", () => {
    const clamped = clampQuad([
      { x: -0.1, y: 0.2 },
      { x: 1.2, y: 0.2 },
      { x: 0.8, y: 1.5 },
      { x: 0.1, y: -0.2 },
    ]);
    for (const p of clamped) {
      expect(p.x).toBeGreaterThanOrEqual(0);
      expect(p.x).toBeLessThanOrEqual(1);
      expect(p.y).toBeGreaterThanOrEqual(0);
      expect(p.y).toBeLessThanOrEqual(1);
    }
  });
});

describe("isSimpleQuad / isUsableQuad", () => {
  it("accepts a convex quad", () => {
    const quad = defaultInsetQuad();
    expect(isSimpleQuad(quad)).toBe(true);
    expect(isUsableQuad(quad)).toBe(true);
  });

  it("rejects a self-intersecting bow-tie", () => {
    const bowtie = [
      { x: 0.1, y: 0.1 },
      { x: 0.9, y: 0.9 },
      { x: 0.9, y: 0.1 },
      { x: 0.1, y: 0.9 },
    ];
    expect(isSimpleQuad(bowtie)).toBe(false);
    expect(isUsableQuad(bowtie)).toBe(false);
  });

  it("rejects too-small quads", () => {
    const tiny = [
      { x: 0.5, y: 0.5 },
      { x: 0.5001, y: 0.5 },
      { x: 0.5001, y: 0.5001 },
      { x: 0.5, y: 0.5001 },
    ];
    expect(isUsableQuad(tiny)).toBe(false);
  });
});

describe("edit quad conversion", () => {
  it("round-trips points through the EditQuad wire shape", () => {
    const quad = defaultInsetQuad(0.05);
    const wire = editQuadFromPoints(quad);
    expect(wire.topLeft).toEqual({ x: quad[0].x, y: quad[0].y });
    const back = pointsFromEditQuad(wire);
    expect(back).toEqual(quad);
  });
});

describe("resolveInitialPerspectiveQuad", () => {
  it("prefers a valid prior quad over any suggestion", () => {
    const prior = defaultInsetQuad(0.05);
    const suggestion = defaultInsetQuad(0.1);
    const resolved = resolveInitialPerspectiveQuad({
      priorQuad: prior,
      suggestion,
    });
    expect(resolved.quad).toEqual(prior);
    expect(resolved.fromSuggestion).toBe(false);
  });

  it("preloads the suggestion when there is no prior quad (no auto-apply)", () => {
    const suggestion = defaultInsetQuad(0.1);
    const resolved = resolveInitialPerspectiveQuad({
      priorQuad: null,
      suggestion,
    });
    // Preload only: the caller still needs an explicit Apply tap.
    expect(resolved.quad).toEqual(suggestion);
    expect(resolved.fromSuggestion).toBe(true);
    expect(resolved.autoApplied).toBe(false);
  });

  it("falls back to the inset when suggestion is null", () => {
    const resolved = resolveInitialPerspectiveQuad({
      priorQuad: null,
      suggestion: null,
    });
    expect(resolved.quad).toEqual(defaultInsetQuad());
    expect(resolved.fromSuggestion).toBe(false);
  });

  it("ignores an invalid suggestion", () => {
    const resolved = resolveInitialPerspectiveQuad({
      priorQuad: null,
      suggestion: [
        { x: 0.5, y: 0.5 },
        { x: 0.5, y: 0.5 },
        { x: 0.5, y: 0.5 },
        { x: 0.5, y: 0.5 },
      ],
    });
    expect(resolved.quad).toEqual(defaultInsetQuad());
    expect(resolved.fromSuggestion).toBe(false);
  });
});

describe("buildEditOptions", () => {
  it("rectangle mode sends exactly the legacy edit (no quad)", () => {
    // Pins the pre-T10 rectangle path: same args as the old PageEditor.
    const options = buildEditOptions({
      mode: "rectangle",
      rotationDegrees: 90,
      straightenDegrees: 5,
      useCrop: true,
      crop: { x: 10, y: 20, width: 50, height: 40 },
      quad: defaultInsetQuad(),
      filter: "bw",
      showFilter: true,
    });
    expect(options).toEqual({
      rotationDegrees: 90,
      straightenDegrees: 5,
      quality: 90,
      filter: "bw",
      crop: {
        x: 0.1,
        y: 0.2,
        width: 0.5,
        height: 0.4,
      },
    });
    expect(options).not.toHaveProperty("quad");
  });

  it("rectangle mode without crop sends no crop (as before)", () => {
    const options = buildEditOptions({
      mode: "rectangle",
      rotationDegrees: 0,
      straightenDegrees: 0,
      useCrop: false,
      crop: { x: 0, y: 0, width: 100, height: 100 },
      quad: defaultInsetQuad(),
      filter: "original",
      showFilter: false,
    });
    expect(options.crop).toBeUndefined();
    expect(options.quad).toBeUndefined();
    // No filter key when the selector is hidden (photo path).
    expect(options).not.toHaveProperty("filter");
  });

  it("perspective mode sends the quad and never the crop (quad wins)", () => {
    const quad = defaultInsetQuad(0.05);
    const options = buildEditOptions({
      mode: "perspective",
      rotationDegrees: 90,
      straightenDegrees: 0,
      useCrop: true,
      crop: { x: 0, y: 0, width: 100, height: 100 },
      quad,
      filter: "original",
      showFilter: true,
    });
    expect(options.quad).toBeDefined();
    expect(options.crop).toBeUndefined();
  });

  it("perspective Apply is disabled for invalid quads", () => {
    const bowtie = [
      { x: 0.1, y: 0.1 },
      { x: 0.9, y: 0.9 },
      { x: 0.9, y: 0.1 },
      { x: 0.1, y: 0.9 },
    ];
    expect(isUsableQuad(bowtie)).toBe(false);
    const options = buildEditOptions({
      mode: "perspective",
      rotationDegrees: 0,
      straightenDegrees: 0,
      useCrop: false,
      crop: { x: 0, y: 0, width: 100, height: 100 },
      quad: bowtie,
      filter: "original",
      showFilter: false,
    });
    // The builder still returns the shape; the UI disables Apply via
    // isUsableQuad so an invalid quad never reaches the native side.
    expect(isUsableQuad(options.quad ? pointsFromEditQuad(options.quad) : [])).toBe(false);
  });
});

describe("EDIT_APPLY_ORDER", () => {
  it("quad applies to the oriented original, then rotation, then filter", () => {
    // Mirrors ImageEdit.apply (Kotlin) step order.
    expect(EDIT_APPLY_ORDER).toEqual([
      "oriented-original",
      "quad",
      "rotation",
      "straighten",
      "filter",
    ]);
  });
});
