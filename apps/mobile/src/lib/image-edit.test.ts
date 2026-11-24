import { describe, expect, it } from "vitest";
import {
  clampUnit,
  estimateAspect,
  isValidQuad,
  normalizeRotation,
  orderCorners,
  quadArea,
  quadTargetSize,
  rectToQuad,
  rotationSteps,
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
