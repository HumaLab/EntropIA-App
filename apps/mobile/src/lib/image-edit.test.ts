import { describe, expect, it } from "vitest";
import {
  clampUnit,
  estimateAspect,
  isNearFullFrame,
  isValidQuad,
  normalizeRotation,
  orderCorners,
  quadArea,
  quadTargetSize,
  rectToQuad,
  rotationSteps,
  snapAspect,
} from "./image-edit";

describe("clampUnit", () => {
  it("clamps to [0, 1]", () => {
    expect(clampUnit(-0.5)).toBe(0);
    expect(clampUnit(1.5)).toBe(1);
    expect(clampUnit(0.25)).toBe(0.25);
  });
});

describe("normalizeRotation and rotationSteps", () => {
  it("normalizes arbitrary degrees to [0, 360)", () => {
    expect(normalizeRotation(450)).toBe(90);
    expect(normalizeRotation(-90)).toBe(270);
    expect(normalizeRotation(360)).toBe(0);
  });

  it("maps right angles to quarter turns", () => {
    expect(rotationSteps(90)).toBe(1);
    expect(rotationSteps(180)).toBe(2);
    expect(rotationSteps(270)).toBe(3);
    expect(rotationSteps(0)).toBe(0);
  });
});

describe("orderCorners", () => {
  it("orders an axis-aligned rectangle as TL, TR, BR, BL", () => {
    const shuffled = [
      { x: 0.8, y: 0.9 },
      { x: 0.1, y: 0.2 },
      { x: 0.8, y: 0.2 },
      { x: 0.1, y: 0.9 },
    ];
    expect(orderCorners(shuffled)).toEqual([
      { x: 0.1, y: 0.2 },
      { x: 0.8, y: 0.2 },
      { x: 0.8, y: 0.9 },
      { x: 0.1, y: 0.9 },
    ]);
  });

  it("keeps a rotated quad winding TL, TR, BR, BL", () => {
    const quad = [
      { x: 0.2, y: 0.1 },
      { x: 0.9, y: 0.3 },
      { x: 0.7, y: 0.9 },
      { x: 0.1, y: 0.7 },
    ];
    const [tl, tr, br, bl] = orderCorners(quad);
    // Top edge above bottom edge, left edge left of right edge.
    expect(tl.y + br.y).toBeLessThanOrEqual(tr.y + bl.y + 0.001);
    expect(tl.x).toBeLessThanOrEqual(tr.x);
    expect(bl.x).toBeLessThanOrEqual(br.x);
    expect(isValidQuad([tl, tr, br, bl])).toBe(true);
  });

  it("throws on anything but four points", () => {
    expect(() => orderCorners([{ x: 0, y: 0 }])).toThrow();
  });
});

describe("rectToQuad and quadArea", () => {
  it("converts a unit rect to four corners with positive area", () => {
    const quad = rectToQuad({ x: 0.1, y: 0.2, width: 0.5, height: 0.4 });
    expect(quad).toHaveLength(4);
    expect(quadArea(quad)).toBeGreaterThan(0);
  });

  it("rejects degenerate or out-of-range quads", () => {
    expect(isValidQuad(rectToQuad({ x: 0, y: 0, width: 1, height: 1 }))).toBe(true);
    expect(isValidQuad(rectToQuad({ x: 0, y: 0, width: 0, height: 1 }))).toBe(false);
    expect(
      isValidQuad([
        { x: 0, y: 0 },
        { x: 1, y: 0 },
        { x: 1, y: 1 },
        { x: 2, y: 1 },
      ]),
    ).toBe(false);
  });
});

// T9 S6b: Zhang & He projective aspect (own implementation). Shared
// fixtures with the JVM EditMathTest (e): same inputs, same results.
describe("estimateAspect", () => {
  it("fronto-parallel A4 returns 1/sqrt(2) within 1e-6", () => {
    const quad = rectToQuad({ x: 0.25, y: 0.1, width: 0.282842712474619, height: 0.4 });
    const aspect = estimateAspect(quad, 1000, 1000);
    expect(aspect).not.toBeNull();
    expect(aspect!).toBeCloseTo(1 / Math.sqrt(2), 6);
  });

  it("tilted A4 recovers the true ratio within 2%", () => {
    // Synthetic pinhole: f = image width, pitch 30 deg + yaw 10 deg,
    // A4 210x297 at z = 1000. Same numbers in the JVM mirror.
    const quad = [
      { x: 0.3769475955253341, y: 0.3639262889028854 },
      { x: 0.5996114437352287, y: 0.35846532218972293 },
      { x: 0.6102468604828234, y: 0.6219130947237376 },
      { x: 0.4170650851203298, y: 0.6178395374723953 },
    ];
    const aspect = estimateAspect(quad, 1000, 1000);
    expect(aspect).not.toBeNull();
    expect(aspect!).toBeCloseTo(210 / 297, 2);
    // 2% relative check (e): same bound as the JVM test.
    expect(Math.abs(aspect! - 210 / 297) / (210 / 297)).toBeLessThan(0.02);
  });

  it("tilted square returns ~1.0", () => {
    const quad = [
      { x: 0.38930845989319995, y: 0.41054606444745967 },
      { x: 0.5962062001406613, y: 0.40721767372062295 },
      { x: 0.6038528164753653, y: 0.5839273095574754 },
      { x: 0.41580918041484605, y: 0.5811945600289482 },
    ];
    const aspect = estimateAspect(quad, 1000, 1000);
    expect(aspect).not.toBeNull();
    expect(aspect!).toBeCloseTo(1, 2);
  });

  it("degenerate returns null without throwing", () => {
    const collinear = [
      { x: 0.1, y: 0.1 },
      { x: 0.3, y: 0.3 },
      { x: 0.5, y: 0.5 },
      { x: 0.7, y: 0.7 },
    ];
    expect(estimateAspect(collinear, 1000, 1000)).toBeNull();
    const tiny = [
      { x: 0.5, y: 0.5 },
      { x: 0.5001, y: 0.5 },
      { x: 0.5001, y: 0.5001 },
      { x: 0.5, y: 0.5001 },
    ];
    expect(estimateAspect(tiny, 1000, 1000)).toBeNull();
    expect(estimateAspect(collinear, 0, 1000)).toBeNull();
    expect(estimateAspect([{ x: 0, y: 0 }], 1000, 1000)).toBeNull();
  });
});

describe("quadTargetSize", () => {
  it("fronto-parallel matches the legacy max-edge size (no regression)", () => {
    const quad = rectToQuad({ x: 0.25, y: 0.1, width: 0.282842712474619, height: 0.4 });
    expect(quadTargetSize(quad, 1000, 1000)).toEqual({ width: 283, height: 400 });
  });

  it("tilted keeps the long side and derives the other from the aspect", () => {
    const quad = [
      { x: 0.3769475955253341, y: 0.3639262889028854 },
      { x: 0.5996114437352287, y: 0.35846532218972293 },
      { x: 0.6102468604828234, y: 0.6219130947237376 },
      { x: 0.4170650851203298, y: 0.6178395374723953 },
    ];
    expect(quadTargetSize(quad, 1000, 1000)).toEqual({ width: 186, height: 264 });
  });

  it("never exceeds MAX_PIXELS", () => {
    const quad = rectToQuad({ x: 0, y: 0, width: 1, height: 1 });
    const { width, height } = quadTargetSize(quad, 15000, 15000);
    expect(width * height).toBeLessThanOrEqual(100_000_000);
  });
});

// R9c S9a: Zhang & He with a known focal length (EXIF) + standard-paper
// snap. Shared fixtures with the JVM EditMathTest: same inputs, same
// results. The steep-tilt loose quad below is a synthetic S22 shot
// (f35 = 24 mm, pitch 45 deg + yaw 8 deg, A4 210x297, corners pushed
// outward 3 % with the left side 3 % further out, like a thumb
describe("estimateAspect with known focal", () => {
  // Synthetic S22 frame (3060x4080 downscaled to 765x1020, fPx = 680):
  // the unknown-f path returns null here while the known-f path lands
  // within 2 % of 1/sqrt(2). Same numbers in the JVM mirror.
  const looseQuad = [
    { x: 0.3894340030603214, y: 0.4269410881652562 },
    { x: 0.5833676885092378, y: 0.4267122299199624 },
    { x: 0.5912894181462264, y: 0.5608056092281803 },
    { x: 0.4309021496034363, y: 0.5612572246566437 },
  ];
  const W = 765;
  const H = 1020;
  const F_PX = 680;
  const A4 = 210 / 297;

  it("unknown focal returns null on the asymmetrically loose steep quad", () => {
    expect(estimateAspect(looseQuad, W, H)).toBeNull();
  });

  it("known focal recovers A4 within 2% on the same quad", () => {
    const aspect = estimateAspect(looseQuad, W, H, F_PX);
    expect(aspect).not.toBeNull();
    expect(Math.abs(aspect! - A4) / A4).toBeLessThan(0.02);
  });

  it("null, NaN or non-positive focal falls back to the unknown-f path", () => {
    const fr = rectToQuad({ x: 0.25, y: 0.1, width: 0.282842712474619, height: 0.4 });
    expect(estimateAspect(fr, 1000, 1000, null)).toBeCloseTo(1 / Math.sqrt(2), 6);
    expect(estimateAspect(fr, 1000, 1000, NaN)).toBeCloseTo(1 / Math.sqrt(2), 6);
    expect(estimateAspect(fr, 1000, 1000, 0)).toBeCloseTo(1 / Math.sqrt(2), 6);
    expect(estimateAspect(fr, 1000, 1000, -5)).toBeCloseTo(1 / Math.sqrt(2), 6);
  });

  it("known focal keeps the exact ratio on the existing tilted fixture", () => {
    const quad = [
      { x: 0.3769475955253341, y: 0.3639262889028854 },
      { x: 0.5996114437352287, y: 0.35846532218972293 },
      { x: 0.6102468604828234, y: 0.6219130947237376 },
      { x: 0.4170650851203298, y: 0.6178395374723953 },
    ];
    const aspect = estimateAspect(quad, 1000, 1000, 1000);
    expect(aspect).not.toBeNull();
    expect(Math.abs(aspect! - 210 / 297) / (210 / 297)).toBeLessThan(0.02);
  });
});

describe("snapAspect", () => {
  it("snaps A4, Oficio and Carta within +-4% (both orientations)", () => {
    expect(snapAspect(0.7071)).toBe(1 / Math.sqrt(2));
    expect(snapAspect(1.4142)).toBe(Math.sqrt(2));
    expect(snapAspect(0.7071 * 1.03)).toBe(1 / Math.sqrt(2));
    expect(snapAspect(0.6353)).toBe(216 / 340);
    expect(snapAspect(1.574)).toBe(340 / 216);
    expect(snapAspect(0.7727)).toBe(8.5 / 11);
    expect(snapAspect(1.2941)).toBe(11 / 8.5);
  });

  it("leaves non-paper ratios alone", () => {
    expect(snapAspect(1.0)).toBe(1.0);
    expect(snapAspect(0.5)).toBe(0.5);
    expect(snapAspect(2.0)).toBe(2.0);
  });
});

describe("quadTargetSize with known focal", () => {
  const looseQuad = [
    { x: 0.3894340030603214, y: 0.4269410881652562 },
    { x: 0.5833676885092378, y: 0.4267122299199624 },
    { x: 0.5912894181462264, y: 0.5608056092281803 },
    { x: 0.4309021496034363, y: 0.5612572246566437 },
  ];

  it("falls back to a landscape side-length size without focal (the field bug)", () => {
    const { width, height } = quadTargetSize(looseQuad, 765, 1020);
    expect(width).toBeGreaterThan(height);
  });

  it("recovers a portrait A4-snapped size with focal", () => {
    const { width, height } = quadTargetSize(looseQuad, 765, 1020, 680);
    expect(height).toBeGreaterThan(width);
    expect(width / height).toBeCloseTo(1 / Math.sqrt(2), 2);
  });
});

describe("isNearFullFrame", () => {
  it("detects the whole frame within the margin", () => {
    expect(isNearFullFrame(rectToQuad({ x: 0, y: 0, width: 1, height: 1 }))).toBe(true);
    expect(isNearFullFrame(rectToQuad({ x: 0.02, y: 0.02, width: 0.96, height: 0.96 }))).toBe(
      true,
    );
    expect(isNearFullFrame(rectToQuad({ x: 0.2, y: 0.2, width: 0.6, height: 0.6 }))).toBe(false);
  });

  it("a full-frame quad maps to itself even with paper-like dims", () => {
    // 120x90 (4:3, within 4% of the Carta reciprocal): identity wins, no snap.
    expect(quadTargetSize(rectToQuad({ x: 0, y: 0, width: 1, height: 1 }), 120, 90)).toEqual({
      width: 120,
      height: 90,
    });
  });
});

describe("parseEditFilter", () => {
  it("defaults missing or unknown values to original", async () => {
    const { parseEditFilter } = await import("./image-edit");
    expect(parseEditFilter(null)).toBe("original");
    expect(parseEditFilter(undefined)).toBe("original");
    expect(parseEditFilter("sepia")).toBe("original");
    expect(parseEditFilter("")).toBe("original");
  });

  it("keeps the documented filter values", async () => {
    const { parseEditFilter } = await import("./image-edit");
    expect(parseEditFilter("original")).toBe("original");
    expect(parseEditFilter("enhanced")).toBe("enhanced");
    expect(parseEditFilter("bw")).toBe("bw");
  });
});

describe("editedFilter", () => {
  it("reads the persisted filter off the edited file", async () => {
    const { editedFilter } = await import("./image-edit");
    expect(
      editedFilter([
        { role: "original", filter: "original" },
        { role: "edited", filter: "bw" },
      ]),
    ).toBe("bw");
    expect(editedFilter([{ role: "edited", filter: "enhanced" }])).toBe("enhanced");
  });

  it("falls back to original without an edited file", async () => {
    const { editedFilter } = await import("./image-edit");
    expect(editedFilter([{ role: "original", filter: "original" }])).toBe("original");
    expect(editedFilter([])).toBe("original");
    expect(editedFilter([{ role: "edited", filter: "sepia" }])).toBe("original");
  });
});
