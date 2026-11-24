import { describe, expect, it } from "vitest";
import {
  PX_PER_DEGREE,
  STRAIGHTEN_MAX,
  STRAIGHTEN_MIN,
  angleFromDrag,
  clampStraightenAngle,
  formatStraightenAngle,
  rulerShiftPx,
  rulerTicksTransform,
  snapStraightenAngle,
} from "./straighten-dial";

describe("clampStraightenAngle", () => {
  it("clamps to [-15, 15]", () => {
    expect(clampStraightenAngle(-99)).toBe(STRAIGHTEN_MIN);
    expect(clampStraightenAngle(99)).toBe(STRAIGHTEN_MAX);
    expect(clampStraightenAngle(2.5)).toBe(2.5);
  });
});

describe("angleFromDrag", () => {
  it("maps finger travel to degrees in 0.5 steps", () => {
    // The artboard ruler moves 8 px per degree.
    expect(angleFromDrag(0, PX_PER_DEGREE)).toBe(1);
    expect(angleFromDrag(0, PX_PER_DEGREE / 2)).toBe(0.5);
    expect(angleFromDrag(0, PX_PER_DEGREE / 4)).toBe(0.5);
    expect(angleFromDrag(2, -PX_PER_DEGREE * 2)).toBe(0);
  });

  it("never leaves [-15, 15] while dragging", () => {
    expect(angleFromDrag(14, PX_PER_DEGREE * 100)).toBe(15);
    expect(angleFromDrag(-14, -PX_PER_DEGREE * 100)).toBe(-15);
  });
});

describe("snapStraightenAngle", () => {
  it("snaps to 0 within +/-0.5 degrees", () => {
    expect(snapStraightenAngle(0.4)).toBe(0);
    expect(snapStraightenAngle(-0.5)).toBe(0);
    expect(snapStraightenAngle(0)).toBe(0);
  });

  it("leaves larger angles untouched", () => {
    expect(snapStraightenAngle(0.6)).toBe(0.6);
    expect(snapStraightenAngle(-1)).toBe(-1);
  });
});

describe("rulerShiftPx", () => {
  it("centers 0 degrees (no shift under the fixed needle)", () => {
    expect(rulerShiftPx(0)).toBe(0);
  });

  it("moves the scale against the drag (positive angle shifts left)", () => {
    expect(rulerShiftPx(1)).toBe(-PX_PER_DEGREE);
    expect(rulerShiftPx(-2)).toBe(2 * PX_PER_DEGREE);
  });

  it("follows the live angle, clamped to the ruler range", () => {
    expect(rulerShiftPx(99)).toBe(-STRAIGHTEN_MAX * PX_PER_DEGREE);
    expect(rulerShiftPx(-99)).toBe(-STRAIGHTEN_MIN * PX_PER_DEGREE);
  });
});

describe("rulerTicksTransform", () => {
  it("keeps the strip centered at rest so 0 degrees sits under the needle", () => {
    const transform = rulerTicksTransform(0);
    expect(transform).toContain("translateX(-50%)");
    expect(transform).toContain("0.0px");
  });

  it("slides the centered strip by the shift", () => {
    expect(rulerTicksTransform(1)).toContain(`${(-PX_PER_DEGREE).toFixed(1)}px`);
  });
});

describe("formatStraightenAngle", () => {
  it("formats a signed one-decimal label", () => {
    expect(formatStraightenAngle(2.5)).toBe("+2.5°");
    expect(formatStraightenAngle(-1)).toBe("-1.0°");
    expect(formatStraightenAngle(0)).toBe("0.0°");
  });
});
