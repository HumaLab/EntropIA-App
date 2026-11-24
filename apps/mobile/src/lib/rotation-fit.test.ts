import { describe, expect, it } from "vitest";
import {
  clientDeltaToImageDelta,
  clientPointToImageNorm,
  containFit,
  normalizeDegrees,
  rotatedBoundingSize,
  rotationFitScale,
} from "./rotation-fit";

describe("normalizeDegrees", () => {
  it("wraps to [0, 360)", () => {
    expect(normalizeDegrees(0)).toBe(0);
    expect(normalizeDegrees(90)).toBe(90);
    expect(normalizeDegrees(360)).toBe(0);
    expect(normalizeDegrees(-90)).toBe(270);
    expect(normalizeDegrees(450)).toBe(90);
  });
});

describe("rotatedBoundingSize", () => {
  it("keeps the size at 0 degrees", () => {
    expect(rotatedBoundingSize(400, 200, 0)).toEqual({ width: 400, height: 200 });
  });

  it("swaps sides at 90 degrees", () => {
    const box = rotatedBoundingSize(400, 200, 90);
    expect(box.width).toBeCloseTo(200, 9);
    expect(box.height).toBeCloseTo(400, 9);
  });

  it("is symmetric at 270 and -90 degrees", () => {
    expect(rotatedBoundingSize(400, 200, 270)).toEqual(
      rotatedBoundingSize(400, 200, -90),
    );
  });

  it("grows the box for a small straighten angle", () => {
    const box = rotatedBoundingSize(400, 200, 15);
    expect(box.width).toBeGreaterThan(400);
    expect(box.height).toBeGreaterThan(200);
  });

  it("falls back to 1x1 on invalid input", () => {
    expect(rotatedBoundingSize(0, 200, 10)).toEqual({ width: 1, height: 1 });
    expect(rotatedBoundingSize(400, NaN, 10)).toEqual({ width: 1, height: 1 });
  });
});

describe("rotationFitScale", () => {
  it("returns 1 when the fitted image is not rotated", () => {
    expect(rotationFitScale(200, 100, 200, 100, 0)).toBe(1);
  });

  it("keeps a portrait image fully visible after a quarter turn", () => {
    // A 200x400 portrait contain-fitted into a 400x200 frame is 100x200;
    // turned 90° its box is 200x100 and still fits: no shrink.
    expect(rotationFitScale(200, 400, 400, 200, 90)).toBeCloseTo(1, 9);
    expect(rotationFitScale(100, 200, 400, 200, 90)).toBeCloseTo(1, 9);
  });

  it("shrinks a sideways landscape image so nothing clips", () => {
    // A 400x200 landscape contain-fitted into a 300x200 frame is 300x150;
    // turned 90° its box is 150x300: the frame height binds at 200/300.
    expect(rotationFitScale(300, 150, 300, 200, 90)).toBeCloseTo(2 / 3, 9);
  });

  it("never upscales and never returns 0", () => {
    expect(rotationFitScale(100, 100, 800, 800, 45)).toBe(1);
    expect(rotationFitScale(0, 0, 0, 0, 0)).toBe(1);
  });

  it("shrinks for a straighten angle so corners never clip", () => {
    expect(rotationFitScale(400, 300, 400, 300, 15)).toBeCloseTo(0.763, 2);
  });
});

describe("containFit", () => {
  it("fits the natural image inside the frame keeping the aspect", () => {
    expect(containFit(400, 200, 200, 200)).toEqual({ width: 200, height: 100 });
    expect(containFit(200, 400, 200, 200)).toEqual({ width: 100, height: 200 });
  });

  it("returns zeros on invalid input", () => {
    expect(containFit(0, 200, 200, 200)).toEqual({ width: 0, height: 0 });
  });
});

describe("clientDeltaToImageDelta", () => {
  it("passes deltas through when unrotated and unscaled", () => {
    expect(clientDeltaToImageDelta(10, 4, 0, 1, 200, 100)).toEqual({
      dx: 0.05,
      dy: 0.04,
    });
  });

  it("swaps axes for a 90-degree rotation", () => {
    // The photo's top edge now lies to the right of the screen, so a
    // screen move right travels towards the image top (negative y).
    const moved = clientDeltaToImageDelta(10, 0, 90, 1, 200, 100);
    expect(moved.dx).toBeCloseTo(0, 9);
    expect(moved.dy).toBeCloseTo(-0.1, 9);
  });

  it("divides by the fit scale", () => {
    expect(clientDeltaToImageDelta(10, 0, 0, 0.5, 200, 100)).toEqual({
      dx: 0.1,
      dy: 0,
    });
  });

  it("returns zeros on invalid input", () => {
    expect(clientDeltaToImageDelta(10, 0, 0, 1, 0, 100)).toEqual({ dx: 0, dy: 0 });
  });
});

describe("clientPointToImageNorm", () => {
  it("maps the stage center to the image center", () => {
    expect(clientPointToImageNorm(100, 100, 100, 100, 200, 100, 0, 1)).toEqual({
      x: expect.closeTo(0.5, 9),
      y: expect.closeTo(0.5, 9),
    });
  });

  it("maps the top-left stage corner to the image origin when unrotated", () => {
    // Stage 200x100, image fills it: corner (0,0) -> (0,0).
    expect(clientPointToImageNorm(0, 0, 100, 50, 200, 100, 0, 1)).toEqual({
      x: expect.closeTo(0, 9),
      y: expect.closeTo(0, 9),
    });
  });

  it("round-trips a 90-degree rotation around the center", () => {
    // A 200x100 image shown at fit scale 0.5 under 90° CW puts its
    // top-left corner at stage point (125, 0): mapping back gives (0,0).
    const mapped = clientPointToImageNorm(125, 0, 100, 50, 200, 100, 90, 0.5);
    expect(mapped.x).toBeCloseTo(0, 9);
    expect(mapped.y).toBeCloseTo(0, 9);
  });
});
