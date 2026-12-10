import { describe, expect, it } from "vitest";
import {
  canMoveDown,
  canMoveUp,
  canDeletePage,
  movePage,
  pageLabel,
  validateReorder,
} from "./document-pages";

describe("movePage", () => {
  it("moves a page up one slot without mutating the input", () => {
    const ids = ["a", "b", "c"];
    expect(movePage(ids, "b", -1)).toEqual(["b", "a", "c"]);
    expect(ids).toEqual(["a", "b", "c"]);
  });

  it("moves a page down one slot", () => {
    expect(movePage(["a", "b", "c"], "b", 1)).toEqual(["a", "c", "b"]);
  });

  it("leaves the first page in place when moving up", () => {
    expect(movePage(["a", "b"], "a", -1)).toEqual(["a", "b"]);
  });

  it("leaves the last page in place when moving down", () => {
    expect(movePage(["a", "b"], "b", 1)).toEqual(["a", "b"]);
  });

  it("leaves an unknown page id untouched", () => {
    expect(movePage(["a", "b"], "z", -1)).toEqual(["a", "b"]);
  });
});

describe("canMoveUp/canMoveDown", () => {
  it("reports the edges of the list", () => {
    expect(canMoveUp(["a", "b"], "a")).toBe(false);
    expect(canMoveUp(["a", "b"], "b")).toBe(true);
    expect(canMoveDown(["a", "b"], "a")).toBe(true);
    expect(canMoveDown(["a", "b"], "b")).toBe(false);
    expect(canMoveUp(["a"], "a")).toBe(false);
    expect(canMoveDown(["a"], "a")).toBe(false);
  });

  it("is false for unknown ids", () => {
    expect(canMoveUp(["a"], "z")).toBe(false);
    expect(canMoveDown(["a"], "z")).toBe(false);
  });
});

describe("validateReorder", () => {
  it("accepts a full permutation", () => {
    expect(validateReorder(["a", "b", "c"], ["c", "a", "b"])).toBeNull();
  });

  it("rejects a missing, extra or duplicated page", () => {
    expect(validateReorder(["a", "b"], ["a"])).toBe("incomplete");
    expect(validateReorder(["a", "b"], ["a", "b", "c"])).toBe("unknown");
    expect(validateReorder(["a", "b"], ["a", "a"])).toBe("duplicate");
    expect(validateReorder(["a", "b"], ["a", "z"])).toBe("unknown");
  });
});

describe("pageLabel", () => {
  it("numbers pages from 1 in Spanish", () => {
    expect(pageLabel(0, 3)).toBe("Página 1 de 3");
    expect(pageLabel(2, 3)).toBe("Página 3 de 3");
  });

  it("numbers pages in English when asked", () => {
    expect(pageLabel(0, 3, "en")).toBe("Page 1 of 3");
  });
});

describe("canDeletePage (07 ov-page-menu: last page protected)", () => {
  it("protects the last remaining page", () => {
    expect(canDeletePage(1)).toBe(false);
    expect(canDeletePage(0)).toBe(false);
  });

  it("allows deleting when pages remain", () => {
    expect(canDeletePage(2)).toBe(true);
    expect(canDeletePage(5)).toBe(true);
  });

  it("protects the last visible page when the rest is pending (T37)", async () => {
    const { isRecordPending } = await import("./item-delete");
    const all = ["p1", "p2"];
    const pending = [
      { kind: "page", id: "p2", label: "P\u00e1gina 2 de 2", createdAt: "2026-01-01T00:00:00Z" },
    ] as const;
    const visible = all.filter(
      (id) => !isRecordPending([...pending], "page", id),
    );
    expect(visible).toEqual(["p1"]);
    // The screen must pass the visible count: one visible page stays protected.
    expect(canDeletePage(visible.length)).toBe(false);
    expect(canDeletePage(all.length)).toBe(true);
  });
});
