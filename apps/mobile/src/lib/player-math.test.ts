import { describe, expect, it } from "vitest";

import {
  clampPlayerPosition,
  formatPlayerRange,
  formatPlayerTime,
  fromSliderSeconds,
  sliderPercent,
  stepForward10,
  stepBack10,
  toSliderSeconds,
} from "./player-math";

describe("formatPlayerTime (I2 player, mono time)", () => {
  it("formats zero and sub-minute positions", () => {
    expect(formatPlayerTime(0)).toBe("0:00");
    expect(formatPlayerTime(999)).toBe("0:00");
    expect(formatPlayerTime(5000)).toBe("0:05");
  });

  it("formats the 42:10 interview from the artboard", () => {
    expect(formatPlayerTime(2530 * 1000)).toBe("42:10");
    expect(formatPlayerTime(61 * 1000)).toBe("1:01");
  });

  it("adds hours only past one hour", () => {
    expect(formatPlayerTime(3723 * 1000)).toBe("1:02:03");
    expect(formatPlayerTime(3600 * 1000)).toBe("1:00:00");
    expect(formatPlayerTime(3599 * 1000)).toBe("59:59");
  });

  it("never formats a negative or non-finite value", () => {
    expect(formatPlayerTime(-5000)).toBe("0:00");
    expect(formatPlayerTime(Number.NaN)).toBe("0:00");
    expect(formatPlayerTime(Number.POSITIVE_INFINITY)).toBe("0:00");
  });
});

describe("formatPlayerRange (I2 player, «00:00 de 42:10»)", () => {
  it("joins position and duration in Spanish", () => {
    expect(formatPlayerRange(0, 2530 * 1000, "es")).toBe("0:00 de 42:10");
  });

  it("joins position and duration in English", () => {
    expect(formatPlayerRange(0, 2530 * 1000, "en")).toBe("0:00 of 42:10");
  });
});

describe("clampPlayerPosition", () => {
  it("clamps into 0..duration", () => {
    expect(clampPlayerPosition(-100, 90000)).toBe(0);
    expect(clampPlayerPosition(5000, 90000)).toBe(5000);
    expect(clampPlayerPosition(120000, 90000)).toBe(90000);
  });

  it("treats non-finite input as zero", () => {
    expect(clampPlayerPosition(Number.NaN, 90000)).toBe(0);
    expect(clampPlayerPosition(5000, Number.NaN)).toBe(0);
  });
});

describe("±10 s steps (I2 player)", () => {
  it("steps back ten seconds without going negative", () => {
    expect(stepBack10(25000)).toBe(15000);
    expect(stepBack10(5000)).toBe(0);
    expect(stepBack10(0)).toBe(0);
  });

  it("steps forward ten seconds without passing the duration", () => {
    expect(stepForward10(0, 2530 * 1000)).toBe(10000);
    expect(stepForward10(2525000, 2530 * 1000)).toBe(2530000);
    expect(stepForward10(2530000, 2530 * 1000)).toBe(2530000);
  });
});

describe("seek slider helpers (I2 player, seconds slider like the artboard)", () => {
  it("converts milliseconds to whole slider seconds", () => {
    // The artboard seek bar runs 0..2530 for 42:10.
    expect(toSliderSeconds(2530 * 1000)).toBe(2530);
    expect(toSliderSeconds(1500)).toBe(1);
  });

  it("converts slider seconds back to clamped milliseconds", () => {
    expect(fromSliderSeconds(10, 2530 * 1000)).toBe(10000);
    expect(fromSliderSeconds(99999, 2530 * 1000)).toBe(2530000);
    expect(fromSliderSeconds(-3, 2530 * 1000)).toBe(0);
  });

  it("reports progress as a 0..100 percent", () => {
    expect(sliderPercent(0, 2530 * 1000)).toBe(0);
    expect(sliderPercent(2530 * 1000, 2530 * 1000)).toBe(100);
    expect(sliderPercent(1265000, 2530 * 1000)).toBe(50);
    expect(sliderPercent(5000, 0)).toBe(0);
  });
});
