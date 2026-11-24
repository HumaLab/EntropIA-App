import { describe, expect, it } from "vitest";
import {
  PX_PER_DEGREE,
  STRAIGHTEN_MAX,
  STRAIGHTEN_MIN,
  angleFromDrag,
  clampStraightenAngle,
  formatStraightenAngle,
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

describe("formatStraightenAngle", () => {
  it("formats a signed one-decimal label", () => {
    expect(formatStraightenAngle(2.5)).toBe("+2.5°");
    expect(formatStraightenAngle(-1)).toBe("-1.0°");
    expect(formatStraightenAngle(0)).toBe("0.0°");
  });
});
