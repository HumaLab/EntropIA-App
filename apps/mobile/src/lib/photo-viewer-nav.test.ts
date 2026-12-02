import { describe, expect, it } from "vitest";
import {
  editorPreviewToFetch,
  isViewerControlTarget,
  siblingNavBase,
  missingPreviewRelPaths,
  neighborPreloadIds,
  nextThumbsLoad,
  pendingNeighborPreloads,
  resolveHeroSrc,
  resolveViewerSrc,
  shouldEndThumbsLoading,
  targetPreviewUrl,
  viewerGesturesEnabled,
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

  it("never falls back to the unprocessed original while the edited preview loads", () => {
    expect(targetPreviewUrl(filesBEdited, { "b-orig.jpg": "blob:b-orig" })).toBeNull();
  });

  it("falls back to the original of the SAME item only after the edited preview failed", () => {
    const failed = new Set(filesBEdited.filter((f) => f.role === "edited").map((f) => f.relPath));
    expect(targetPreviewUrl(filesBEdited, { "b-orig.jpg": "blob:b-orig" }, failed)).toBe(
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

  it("failure path: a failed edited preview shows the SAME original, never the previous item", () => {
    const current = { itemId: "a", src: "blob:a-edit" };
    const failed = new Set(filesBEdited.filter((f) => f.role === "edited").map((f) => f.relPath));
    const next = resolveViewerSrc(
      "b",
      filesBEdited,
      { "b-orig.jpg": "blob:b-orig" },
      current,
      failed,
    );
    expect(next).toEqual({ src: "blob:b-orig", loading: false });
  });

  it("pending edited preview shows loading, not the unprocessed original", () => {
    const current = { itemId: "a", src: "blob:a-edit" };
    const next = resolveViewerSrc("b", filesBEdited, { "b-orig.jpg": "blob:b-orig" }, current);
    expect(next).toEqual({ src: null, loading: true });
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

describe("zero-file items clear instead of keeping the old image", () => {
  it("viewer resolves to loading when the open item has no files", () => {
    expect(
      resolveViewerSrc("b", [], {}, { itemId: "b", src: "blob:b" }),
    ).toEqual({ src: null, loading: true });
  });

  it("hero resolves to null when the open item has no files", () => {
    expect(
      resolveHeroSrc("b", [], {}, { itemId: "b", src: "blob:b" }),
    ).toBeNull();
  });
});

describe("thumbs loading tokens (one load at a time per item)", () => {
  it("a second same-item load keeps the spinner up when the first lands", () => {
    let latest = nextThumbsLoad(null, "b");
    const first = latest;
    latest = nextThumbsLoad(latest, "b");
    const second = latest;
    expect(shouldEndThumbsLoading(latest, first, "b")).toBe(false);
    expect(shouldEndThumbsLoading(latest, second, "b")).toBe(true);
  });

  it("a stale item load never clears the new item spinner", () => {
    let latest = nextThumbsLoad(null, "a");
    const staleA = latest;
    latest = nextThumbsLoad(latest, "b");
    const freshB = latest;
    // A lands after navigating to the fully cached B: B stays settled.
    expect(shouldEndThumbsLoading(latest, staleA, "b")).toBe(false);
    expect(shouldEndThumbsLoading(latest, freshB, "b")).toBe(true);
    // A late arrival for a departed item clears nothing either.
    expect(shouldEndThumbsLoading(latest, staleA, "a")).toBe(false);
  });
});

describe("pendingNeighborPreloads", () => {
  it("requests unknown neighbors and skips fully cached ones", () => {
    const known: Record<string, readonly string[]> = {
      a: ["a-orig.jpg", "a-edit.jpg"],
      b: ["b-orig.jpg", "b-edit.jpg"],
    };
    const thumbs = {
      "a-orig.jpg": "blob:a",
      "b-orig.jpg": "blob:b",
      "b-edit.jpg": "blob:b-edit",
    };
    // b is fully cached: only a (edited preview missing) and c
    // (unknown files) stay pending.
    expect(
      pendingNeighborPreloads(["a", "b", "c"], known, thumbs),
    ).toEqual(["a", "c"]);
  });

  it("returns [] when every known neighbor is cached", () => {
    expect(
      pendingNeighborPreloads(["b"], { b: ["b-orig.jpg"] }, {
        "b-orig.jpg": "blob:b",
      }),
    ).toEqual([]);
  });
});

describe("viewerGesturesEnabled", () => {
  it("disables zoom/pan while the viewer source loads", () => {
    expect(viewerGesturesEnabled(null)).toBe(false);
    expect(viewerGesturesEnabled("blob:b")).toBe(true);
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

describe("viewer arrow buttons (rapid taps)", () => {
  const ids = ["a", "b", "c", "d"];
  it("bases the next tap on the pending target while the route catches up", () => {
    expect(siblingNavBase("b", "a", ids)).toBe("b");
  });
  it("falls back to the open photo once the route arrived or the pending id is gone", () => {
    expect(siblingNavBase("b", "b", ids)).toBe("b");
    expect(siblingNavBase(null, "c", ids)).toBe("c");
    expect(siblingNavBase("zz", "c", ids)).toBe("c");
  });
  it("treats touches that start on a button as controls, never as gestures", () => {
    const onButton = { closest: (sel: string) => (sel === "button" ? {} : null) };
    const onImage = { closest: () => null };
    expect(isViewerControlTarget(onButton as unknown as EventTarget)).toBe(true);
    expect(isViewerControlTarget(onImage as unknown as EventTarget)).toBe(false);
    expect(isViewerControlTarget(null)).toBe(false);
  });
});

describe("only the last processing layer is shown or fetched", () => {
  const files = [
    { role: "original", relPath: "o.jpg" },
    { role: "edited", relPath: "e.jpg" },
  ];
  it("does not show the original while the edited preview is pending", () => {
    expect(targetPreviewUrl(files, { "o.jpg": "blob:o" })).toBeNull();
    expect(resolveViewerSrc("x", files, { "o.jpg": "blob:o" }, null)).toEqual({
      src: null,
      loading: true,
    });
    expect(resolveHeroSrc("x", files, { "o.jpg": "blob:o" }, null)).toBeNull();
  });
  it("shows the edited preview as soon as it is ready", () => {
    expect(targetPreviewUrl(files, { "o.jpg": "blob:o", "e.jpg": "blob:e" })).toBe("blob:e");
  });
  it("falls back to the original only after the edited preview failed", () => {
    const failed = new Set(["e.jpg"]);
    expect(targetPreviewUrl(files, { "o.jpg": "blob:o" }, failed)).toBe("blob:o");
  });
  it("fetches only the final version, and the original only after a failure", () => {
    expect(missingPreviewRelPaths(files, {})).toEqual(["e.jpg"]);
    expect(missingPreviewRelPaths(files, { "e.jpg": "blob:e" })).toEqual([]);
    expect(missingPreviewRelPaths(files, {}, new Set(["e.jpg"]))).toEqual(["o.jpg"]);
    expect(missingPreviewRelPaths([{ role: "original", relPath: "o.jpg" }], {})).toEqual(["o.jpg"]);
  });
});

describe("editor needs the unprocessed original preview", () => {
  const files = [
    { role: "original", relPath: "o.jpg" },
    { role: "edited", relPath: "e.jpg" },
  ];
  it("asks for the original when only the final layer is cached", () => {
    expect(editorPreviewToFetch(files, { "e.jpg": "blob:e" })).toBe("o.jpg");
  });
  it("asks for nothing once the original is cached or there is no original", () => {
    expect(editorPreviewToFetch(files, { "o.jpg": "blob:o" })).toBeNull();
    expect(editorPreviewToFetch([{ role: "edited", relPath: "e.jpg" }], {})).toBeNull();
  });
});
