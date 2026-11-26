import { describe, expect, it } from "vitest";
import { classifySwipe, neighborId, neighbors } from "./swipe-nav";

describe("classifySwipe", () => {
  it("maps a long left swipe to next (+1)", () => {
    expect(classifySwipe({ dx: -140, dy: 10, width: 400 })).toBe(1);
  });

  it("maps a long right swipe to previous (-1)", () => {
    expect(classifySwipe({ dx: 140, dy: -8, width: 400 })).toBe(-1);
  });

  it("ignores short swipes at or below a quarter of the width", () => {
    expect(classifySwipe({ dx: -100, dy: 0, width: 400 })).toBeNull();
    expect(classifySwipe({ dx: 99, dy: 0, width: 400 })).toBeNull();
  });

  it("ignores mostly-vertical gestures", () => {
    expect(classifySwipe({ dx: -140, dy: 60, width: 400 })).toBeNull();
    expect(classifySwipe({ dx: 140, dy: -60, width: 400 })).toBeNull();
  });

  it("ignores gestures without a usable width", () => {
    expect(classifySwipe({ dx: -200, dy: 0, width: 0 })).toBeNull();
    expect(classifySwipe({ dx: 200, dy: 0, width: -10 })).toBeNull();
  });
});

describe("neighborId", () => {
  const ids = ["a", "b", "c"];

  it("resolves the neighbor in batch/page order", () => {
    expect(neighborId(ids, "b", 1)).toBe("c");
    expect(neighborId(ids, "b", -1)).toBe("a");
  });

  it("returns null at the ends (no wrap)", () => {
    expect(neighborId(ids, "a", -1)).toBeNull();
    expect(neighborId(ids, "c", 1)).toBeNull();
  });

  it("returns null for unknown ids and empty lists", () => {
    expect(neighborId(ids, "zzz", 1)).toBeNull();
    expect(neighborId([], "a", 1)).toBeNull();
  });
});

describe("neighbors", () => {
  it("returns both neighbors of a middle entry", () => {
    expect(neighbors(["a", "b", "c"], "b")).toEqual({ prevId: "a", nextId: "c" });
  });

  it("returns null on the missing side at the ends", () => {
    expect(neighbors(["a", "b"], "a")).toEqual({ prevId: null, nextId: "b" });
    expect(neighbors(["a", "b"], "b")).toEqual({ prevId: "a", nextId: null });
  });
});
