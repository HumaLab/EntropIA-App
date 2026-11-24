import { describe, expect, it } from "vitest";
import {
  CROP_MIN_SIZE,
  clampCropRect,
  cropRectToPercent,
  defaultFullCrop,
  dragCropRect,
  isFullCrop,
  type CropHandle,
} from "./crop-box";

describe("defaultFullCrop", () => {
  it("starts from the full image (no crop sent until the user drags)", () => {
    expect(defaultFullCrop()).toEqual({ x: 0, y: 0, width: 1, height: 1 });
    expect(isFullCrop(defaultFullCrop())).toBe(true);
  });
});

describe("clampCropRect", () => {
  it("keeps the box inside the image", () => {
    const clamped = clampCropRect({ x: -0.2, y: 1.1, width: 0.5, height: 0.5 });
    expect(clamped.x).toBeGreaterThanOrEqual(0);
    expect(clamped.y).toBeGreaterThanOrEqual(0);
    expect(clamped.x + clamped.width).toBeLessThanOrEqual(1);
    expect(clamped.y + clamped.height).toBeLessThanOrEqual(1);
  });

  it("enforces the minimum size", () => {
    const clamped = clampCropRect({ x: 0.4, y: 0.4, width: 0.001, height: 0.001 });
    expect(clamped.width).toBeGreaterThanOrEqual(CROP_MIN_SIZE);
    expect(clamped.height).toBeGreaterThanOrEqual(CROP_MIN_SIZE);
  });
});

describe("dragCropRect corners", () => {
  const start = { x: 0.2, y: 0.2, width: 0.6, height: 0.6 };

  it.each([
    ["nw", -0.1, -0.1, { x: 0.1, y: 0.1, width: 0.7, height: 0.7 }],
    ["se", 0.1, 0.1, { x: 0.2, y: 0.2, width: 0.7, height: 0.7 }],
    ["ne", 0.1, -0.1, { x: 0.2, y: 0.1, width: 0.7, height: 0.7 }],
    ["sw", -0.1, 0.1, { x: 0.1, y: 0.2, width: 0.7, height: 0.7 }],
  ] as Array<[CropHandle, number, number, typeof start]>)(
    "%s drags the corner and keeps the opposite fixed",
    (handle, dx, dy, expected) => {
      const next = dragCropRect(start, handle, dx, dy);
      expect(next.x).toBeCloseTo(expected.x, 9);
      expect(next.y).toBeCloseTo(expected.y, 9);
      expect(next.width).toBeCloseTo(expected.width, 9);
      expect(next.height).toBeCloseTo(expected.height, 9);
    },
  );

  it("clamps the dragged corner at the image edge", () => {
    const next = dragCropRect(start, "nw", -0.5, -0.5);
    expect(next.x).toBe(0);
    expect(next.y).toBe(0);
    expect(next.width).toBeCloseTo(0.8, 9);
    expect(next.height).toBeCloseTo(0.8, 9);
  });

  it("never shrinks below the minimum size", () => {
    const next = dragCropRect(start, "se", -10, -10);
    expect(next.width).toBeGreaterThanOrEqual(CROP_MIN_SIZE);
    expect(next.height).toBeGreaterThanOrEqual(CROP_MIN_SIZE);
    expect(next.x).toBeCloseTo(start.x, 9);
    expect(next.y).toBeCloseTo(start.y, 9);
  });
});

describe("dragCropRect edges", () => {
  const start = { x: 0.2, y: 0.2, width: 0.6, height: 0.6 };

  it.each([
    ["n", 0, -0.1, { x: 0.2, y: 0.1, width: 0.6, height: 0.7 }],
    ["s", 0, 0.1, { x: 0.2, y: 0.2, width: 0.6, height: 0.7 }],
    ["w", -0.1, 0, { x: 0.1, y: 0.2, width: 0.7, height: 0.6 }],
    ["e", 0.1, 0, { x: 0.2, y: 0.2, width: 0.7, height: 0.6 }],
  ] as Array<[CropHandle, number, number, typeof start]>)(
    "%s drags one edge only",
    (handle, dx, dy, expected) => {
      const next = dragCropRect(start, handle, dx, dy);
      expect(next).toEqual({
        x: expect.closeTo(expected.x, 9),
        y: expect.closeTo(expected.y, 9),
        width: expect.closeTo(expected.width, 9),
        height: expect.closeTo(expected.height, 9),
      });
    },
  );

  it("clamps the edge at the image border", () => {
    const next = dragCropRect(start, "e", 10, 0);
    expect(next.x + next.width).toBeCloseTo(1, 9);
  });
});

describe("dragCropRect body", () => {
  it("moves the whole box and clamps at the borders", () => {
    const start = { x: 0.2, y: 0.2, width: 0.5, height: 0.5 };
    const moved = dragCropRect(start, "move", 0.1, -0.05);
    expect(moved).toEqual({
      x: expect.closeTo(0.3, 9),
      y: expect.closeTo(0.15, 9),
      width: expect.closeTo(0.5, 9),
      height: expect.closeTo(0.5, 9),
    });
    const clamped = dragCropRect(start, "move", 10, 10);
    expect(clamped.x + clamped.width).toBeCloseTo(1, 9);
    expect(clamped.y + clamped.height).toBeCloseTo(1, 9);
    expect(clamped.width).toBeCloseTo(0.5, 9);
  });
});

describe("cropRectToPercent", () => {
  it("maps the normalized rect to the CropPercent wire units (0-100)", () => {
    // Same units buildEditOptions expects from the old numeric inputs.
    expect(cropRectToPercent({ x: 0.1, y: 0.2, width: 0.5, height: 0.4 })).toEqual({
      x: 10,
      y: 20,
      width: 50,
      height: 40,
    });
  });
});
