import { describe, expect, it } from "vitest";
import {
  closedPageMenuAfterRetake,
  dropPageParams,
  resolveDocViewerSrc,
  targetPagePreviewUrl,
} from "./doc-viewer-nav";

const pageFilesEdited = [
  { role: "original", relPath: "p1-orig.jpg" },
  { role: "edited", relPath: "p1-edit.jpg" },
];
const pageFilesOriginalOnly = [{ role: "original", relPath: "p2-orig.jpg" }];

describe("targetPagePreviewUrl", () => {
  it("prefers the edited preview once ready", () => {
    expect(
      targetPagePreviewUrl(pageFilesEdited, {
        "p1-orig.jpg": "blob:orig",
        "p1-edit.jpg": "blob:edit",
      }),
    ).toBe("blob:edit");
  });

  it("never shows the unprocessed original while the edited preview loads", () => {
    expect(
      targetPagePreviewUrl(pageFilesEdited, { "p1-orig.jpg": "blob:orig" }),
    ).toBeNull();
  });

  it("falls back to the original only after the edited preview failed", () => {
    const failed = new Set(pageFilesEdited.filter((f) => f.role === "edited").map((f) => f.relPath));
    expect(
      targetPagePreviewUrl(pageFilesEdited, { "p1-orig.jpg": "blob:orig" }, failed),
    ).toBe("blob:orig");
  });

  it("returns null when nothing is cached or there are no files", () => {
    expect(targetPagePreviewUrl(pageFilesOriginalOnly, {})).toBeNull();
    expect(targetPagePreviewUrl([], { "p1-orig.jpg": "blob:orig" })).toBeNull();
  });
});

describe("resolveDocViewerSrc sibling navigation", () => {
  it("navigates to an uncached page as loading, never the previous page image", () => {
    const current = { pageId: "page-1", src: "blob:page-1" };
    const next = resolveDocViewerSrc(
      "page-2",
      pageFilesOriginalOnly,
      {},
      current,
    );
    expect(next.src).toBeNull();
    expect(next.loading).toBe(true);
    expect(next.src).not.toBe("blob:page-1");
  });

  it("does not leak the previous page cached thumbs into the target", () => {
    const current = { pageId: "page-1", src: "blob:page-1" };
    const next = resolveDocViewerSrc(
      "page-2",
      pageFilesOriginalOnly,
      { "p1-orig.jpg": "blob:page-1" },
      current,
    );
    expect(next.src).toBeNull();
    expect(next.loading).toBe(true);
  });

  it("shows the target preview as soon as it lands", () => {
    const next = resolveDocViewerSrc(
      "page-2",
      pageFilesOriginalOnly,
      { "p2-orig.jpg": "blob:page-2" },
      { pageId: "page-1", src: "blob:page-1" },
    );
    expect(next).toEqual({ src: "blob:page-2", loading: false });
  });

  it("keeps the SAME page image across the auto-correct reload gap", () => {
    const next = resolveDocViewerSrc(
      "page-1",
      pageFilesEdited,
      { "p1-orig.jpg": "blob:orig" },
      { pageId: "page-1", src: "blob:orig" },
    );
    expect(next).toEqual({ src: "blob:orig", loading: false });
  });
});

describe("retake clears the open per-page menu", () => {
  it("returns null whatever menu was open", () => {
    expect(closedPageMenuAfterRetake("page-7")).toBeNull();
    expect(closedPageMenuAfterRetake(null)).toBeNull();
  });
});

describe("dropPageParams", () => {
  it("removes only the deleted page entry", () => {
    const params: Record<string, string | null | undefined> = {
      "page-1": "a",
      "page-2": null,
    };
    const next = dropPageParams(params, "page-1");
    expect(next).toEqual({ "page-2": null });
    expect("page-1" in next).toBe(false);
  });

  it("leaves the map untouched when the page has no entry", () => {
    expect(dropPageParams({ "page-2": null }, "page-9")).toEqual({
      "page-2": null,
    });
  });
});
