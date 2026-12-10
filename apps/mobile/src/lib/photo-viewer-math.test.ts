import { describe, expect, it } from "vitest";
import {
  clampPan,
  clampScale,
  DETAIL_PREVIEW_MAX_DIMENSION,
  formatZoomPercent,
  LIST_THUMB_MAX_DIMENSION,
  MAX_ZOOM,
  MIN_ZOOM,
  previewMaxDimension,
  stepZoom,
  toggleDoubleTapZoom,
  zoomByPinch,
} from "./photo-viewer-math";

describe("previewMaxDimension", () => {
  it("keeps lists small and detail screen-size", () => {
    expect(previewMaxDimension("list")).toBe(512);
    expect(previewMaxDimension("detail")).toBe(2048);
    expect(LIST_THUMB_MAX_DIMENSION).toBe(512);
    expect(DETAIL_PREVIEW_MAX_DIMENSION).toBe(2048);
  });
});

describe("clampScale", () => {
  it("clamps zoom to [1, 4]", () => {
    expect(clampScale(1)).toBe(1);
    expect(clampScale(2.5)).toBe(2.5);
    expect(clampScale(0.2)).toBe(MIN_ZOOM);
    expect(clampScale(10)).toBe(MAX_ZOOM);
  });

  it("falls back to 1× for non-finite input", () => {
    expect(clampScale(Number.NaN)).toBe(1);
    expect(clampScale(Number.POSITIVE_INFINITY)).toBe(1);
  });
});

describe("clampPan", () => {
  it("centers when the scaled image fits the viewport", () => {
    expect(
      clampPan({ x: 30, y: -20 }, { width: 200, height: 100 }, { width: 400, height: 400 }, 1),
    ).toEqual({ x: 0, y: 0 });
  });

  it("clamps panning within ±(scaled − viewport)/2", () => {
    // 200 px wide at 4× = 800; viewport 400 → range ±200.
    expect(
      clampPan({ x: 500, y: 0 }, { width: 200, height: 100 }, { width: 400, height: 400 }, 4),
    ).toEqual({ x: 200, y: 0 });
    expect(
      clampPan({ x: -500, y: 50 }, { width: 200, height: 100 }, { width: 400, height: 400 }, 4),
    ).toEqual({ x: -200, y: 0 });
    // Inside the range it passes through.
    expect(
      clampPan({ x: 120, y: 0 }, { width: 200, height: 100 }, { width: 400, height: 400 }, 4),
    ).toEqual({ x: 120, y: 0 });
  });

  it("treats NaN offsets as centered", () => {
    expect(
      clampPan(
        { x: Number.NaN, y: Number.NaN },
        { width: 200, height: 200 },
        { width: 100, height: 100 },
        4,
      ),
    ).toEqual({ x: 0, y: 0 });
  });
});

describe("zoomByPinch", () => {
  it("applies the finger-distance ratio clamped to 4×", () => {
    expect(zoomByPinch(1, 2)).toBe(2);
    expect(zoomByPinch(2, 3)).toBe(4);
    expect(zoomByPinch(2, 0.25)).toBe(1);
  });

  it("ignores invalid ratios", () => {
    expect(zoomByPinch(2, 0)).toBe(2);
    expect(zoomByPinch(2, Number.NaN)).toBe(2);
  });
});

describe("I4 visor zoom (07 s-visor: tag %, double-tap, −/100 %/+)", () => {
  it("toggles 100 % <-> 200 % on double-tap", () => {
    expect(toggleDoubleTapZoom(1)).toBe(2);
    expect(toggleDoubleTapZoom(2)).toBe(1);
    // Any other zoom double-taps back to the 200 % step.
    expect(toggleDoubleTapZoom(3)).toBe(2);
  });

  it("steps ±50 % clamped to the viewer range", () => {
    expect(stepZoom(1, 1)).toBe(1.5);
    expect(stepZoom(1.5, -1)).toBe(1);
    expect(stepZoom(4, 1)).toBe(MAX_ZOOM);
    expect(stepZoom(1, -1)).toBe(MIN_ZOOM);
  });

  it("formats the zoom tag as a percent", () => {
    expect(formatZoomPercent(1)).toBe("100 %");
    expect(formatZoomPercent(2)).toBe("200 %");
    expect(formatZoomPercent(1.5)).toBe("150 %");
  });
});
