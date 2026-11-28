import { describe, expect, it } from "vitest";
import {
  missingPreviewRelPaths,
  neighborPreloadIds,
  resolveHeroSrc,
  resolveViewerSrc,
  targetPreviewUrl,
} from "./photo-viewer-nav";

const filesA = [
  { role: "original", relPath: "a-orig.jpg" },
  { role: "edited", relPath: "a-edit.jpg" },
];
const filesB = [{ role: "original", relPath: "b-orig.jpg" }];
const filesBEdited = [
  { role: "original", relPath: "b-orig.jpg" },
  { role: "edited", relPath: "b-edit.jpg" },
];

describe("targetPreviewUrl", () => {
  it("returns null when the target item has no cached preview", () => {
    expect(targetPreviewUrl(filesB, {})).toBeNull();
    expect(targetPreviewUrl(filesB, { "a-orig.jpg": "blob:a" })).toBeNull();
  });

  it("prefers the edited preview of the SAME item once ready", () => {
    expect(
      targetPreviewUrl(filesBEdited, {
        "b-orig.jpg": "blob:b-orig",
        "b-edit.jpg": "blob:b-edit",
      }),
    ).toBe("blob:b-edit");
  });

  it("falls back to the original of the SAME item (auto-correct gap)", () => {
    expect(targetPreviewUrl(filesBEdited, { "b-orig.jpg": "blob:b-orig" })).toBe(
      "blob:b-orig",
    );
  });
});

describe("resolveViewerSrc navigation A -> B", () => {
  it("never shows A's URL after navigating to B with empty target thumbs", () => {
    const current = { itemId: "a", src: "blob:a-edit" };
    const next = resolveViewerSrc("b", filesB, {}, current);
    expect(next.src).toBeNull();
    expect(next.loading).toBe(true);
    expect(next.src).not.toBe("blob:a-edit");
  });

  it("does not leak A's cached thumbs into B's viewer", () => {
    const current = { itemId: "a", src: "blob:a-edit" };
    const next = resolveViewerSrc(
      "b",
      filesB,
      { "a-edit.jpg": "blob:a-edit" },
      current,
    );
    expect(next.src).toBeNull();
    expect(next.loading).toBe(true);
  });

  it("shows B as soon as its preview arrives", () => {
    const current = { itemId: "b", src: null };
    const next = resolveViewerSrc(
      "b",
      filesB,
      { "b-orig.jpg": "blob:b-orig" },
      current,
    );
    expect(next).toEqual({ src: "blob:b-orig", loading: false });
  });

  it("keeps the SAME item image across the auto-correct reload gap", () => {
    const current = { itemId: "b", src: "blob:b-orig" };
    // Edited file added, its preview not landed yet: keep b-orig.
    const next = resolveViewerSrc(
      "b",
      filesBEdited,
      { "b-orig.jpg": "blob:b-orig" },
      current,
    );
    expect(next).toEqual({ src: "blob:b-orig", loading: false });
  });

  it("failure path: missing edited preview keeps the SAME original, never the previous item", () => {
    const current = { itemId: "a", src: "blob:a-edit" };
    const next = resolveViewerSrc(
      "b",
      filesBEdited,
      { "b-orig.jpg": "blob:b-orig" },
      current,
    );
    expect(next).toEqual({ src: "blob:b-orig", loading: false });
  });
});

describe("resolveHeroSrc scoping", () => {
  it("returns null (not A's image) after navigating to B with empty thumbs", () => {
    expect(
      resolveHeroSrc("b", filesB, {}, { itemId: "a", src: "blob:a" }),
    ).toBeNull();
  });

  it("keeps the SAME item hero across the reload gap", () => {
    expect(
      resolveHeroSrc(
        "b",
        filesBEdited,
        { "b-orig.jpg": "blob:b-orig" },
        { itemId: "b", src: "blob:b-orig" },
      ),
    ).toBe("blob:b-orig");
  });

  it("shows the edited hero once its preview lands", () => {
    expect(
      resolveHeroSrc(
        "b",
        filesBEdited,
        { "b-orig.jpg": "blob:b-orig", "b-edit.jpg": "blob:b-edit" },
        { itemId: "b", src: "blob:b-orig" },
      ),
    ).toBe("blob:b-edit");
  });
});

describe("neighborPreloadIds", () => {
  const ids = ["a", "b", "c", "d"];

  it("returns at most prev+next", () => {
    expect(neighborPreloadIds(ids, "b")).toEqual(["a", "c"]);
    expect(neighborPreloadIds(ids, "a")).toEqual(["b"]);
    expect(neighborPreloadIds(ids, "d")).toEqual(["c"]);
  });

  it("returns [] for unknown ids and singletons", () => {
    expect(neighborPreloadIds(ids, "zzz")).toEqual([]);
    expect(neighborPreloadIds(["solo"], "solo")).toEqual([]);
    expect(neighborPreloadIds([], "a")).toEqual([]);
  });
});

describe("missingPreviewRelPaths", () => {
  it("lists only relPaths without a cached preview", () => {
    expect(
      missingPreviewRelPaths(filesBEdited, { "b-orig.jpg": "blob:b" }),
    ).toEqual(["b-edit.jpg"]);
    expect(missingPreviewRelPaths(filesB, {})).toEqual(["b-orig.jpg"]);
    expect(
      missingPreviewRelPaths(filesB, { "b-orig.jpg": "blob:b" }),
    ).toEqual([]);
  });
});
