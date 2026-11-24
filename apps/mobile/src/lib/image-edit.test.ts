import { describe, expect, it } from "vitest";
import {
  clampUnit,
  isValidQuad,
  normalizeRotation,
  orderCorners,
  quadArea,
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
