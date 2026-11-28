import { describe, expect, it } from "vitest";
import {
  documentCoverRelPath,
  isPreviewableType,
  photoSiblingIds,
  photoThumbRelPath,
  preferredRelPath,
  resolveHeroPreviewUrl,
  resolvePhotoViewerUrl,
} from "./item-thumbs";

describe("preferredRelPath", () => {
  it("prefers the edited file over the original", () => {
    expect(
      preferredRelPath([
        { role: "original", relPath: "orig.jpg" },
        { role: "edited", relPath: "edit.jpg" },
      ]),
    ).toBe("edit.jpg");
  });

  it("falls back to the original when no edit exists", () => {
    expect(preferredRelPath([{ role: "original", relPath: "orig.jpg" }])).toBe(
      "orig.jpg",
    );
  });

  it("returns null when no usable file exists", () => {
    expect(preferredRelPath([])).toBeNull();
    expect(preferredRelPath([{ role: "audio", relPath: "a.m4a" }])).toBeNull();
  });
});

describe("photoThumbRelPath", () => {
  it("shows the edited photo when present, else the original", () => {
    expect(
      photoThumbRelPath([
        { role: "original", relPath: "orig.jpg" },
        { role: "edited", relPath: "edit.jpg" },
      ]),
    ).toBe("edit.jpg");
    expect(photoThumbRelPath([{ role: "original", relPath: "orig.jpg" }])).toBe(
      "orig.jpg",
    );
    expect(photoThumbRelPath([])).toBeNull();
  });
});

describe("documentCoverRelPath", () => {
  it("uses the first page with files (edited over original)", () => {
    expect(
      documentCoverRelPath([
        { pageId: "p1", files: [] },
        {
          pageId: "p2",
          files: [
            { role: "original", relPath: "p2-orig.jpg" },
            { role: "edited", relPath: "p2-edit.jpg" },
          ],
        },
        { pageId: "p3", files: [{ role: "original", relPath: "p3.jpg" }] },
      ]),
    ).toBe("p2-edit.jpg");
  });

  it("returns null when no page has a usable file", () => {
    expect(documentCoverRelPath([])).toBeNull();
    expect(documentCoverRelPath([{ pageId: "p1", files: [] }])).toBeNull();
  });
});

describe("isPreviewableType", () => {
  it("marks photos and documents as previewable, interviews not", () => {
    expect(isPreviewableType("photo")).toBe(true);
    expect(isPreviewableType("document")).toBe(true);
    expect(isPreviewableType("interview")).toBe(false);
    expect(isPreviewableType("other")).toBe(false);
  });
});

describe("photoSiblingIds", () => {
  const rows = [
    { id: "a", itemType: "photo" },
    { id: "b", itemType: "document" },
    { id: "c", itemType: "photo" },
    { id: "d", itemType: "photo" },
    { id: "e", itemType: "interview" },
  ];

  it("keeps batch order and filters to photo items only", () => {
    expect(photoSiblingIds(rows, "a")).toEqual(["a", "c", "d"]);
    expect(photoSiblingIds(rows, "c")).toEqual(["a", "c", "d"]);
  });

  it("falls back to the self id when the list misses it", () => {
    expect(photoSiblingIds(rows, "zzz")).toEqual(["a", "c", "d", "zzz"]);
    expect(photoSiblingIds([], "solo")).toEqual(["solo"]);
  });
});

describe("resolveHeroPreviewUrl", () => {
  const withEdit = [
    { role: "original", relPath: "orig.jpg" },
    { role: "edited", relPath: "edit.jpg" },
  ];
  const originalOnly = [{ role: "original", relPath: "orig.jpg" }];

  it("keeps the original on screen while the edited preview loads", () => {
    // RED: auto-correct adds an edited file with a new relPath. The
    // naive `thumbs[preferred]` is undefined until its previewPhoto
    // lands, which empties the hero box. The hero must keep the
    // original preview until the edited one arrives.
    const thumbs = { "orig.jpg": "blob:orig" };
    expect(resolveHeroPreviewUrl(withEdit, thumbs, "blob:orig")).toBe(
      "blob:orig",
    );
  });

  it("prefers the edited preview once it arrives", () => {
    const thumbs = {
      "orig.jpg": "blob:orig",
      "edit.jpg": "blob:edit",
    };
    expect(resolveHeroPreviewUrl(withEdit, thumbs, "blob:orig")).toBe(
      "blob:edit",
    );
  });

  it("falls back to the original preview only when the edited load failed", () => {
    // The edited preview failed (rotated image, missing file): only then
    // may the original stand in for the processed version.
    const thumbs = { "orig.jpg": "blob:orig" };
    expect(resolveHeroPreviewUrl(withEdit, thumbs, null, new Set(["edit.jpg"]))).toBe(
      "blob:orig",
    );
  });

  it("never shows the unprocessed original while the final version is pending", () => {
    // User report: browsing showed the binarized and the unprocessed
    // version of the same photo one after the other. Only the last
    // processing layer may be shown.
    const thumbs = { "orig.jpg": "blob:orig" };
    expect(resolveHeroPreviewUrl(withEdit, thumbs, null)).toBeNull();
  });

  it("keeps the previous image instead of leaving the box empty", () => {
    expect(resolveHeroPreviewUrl(withEdit, {}, "blob:prev")).toBe(
      "blob:prev",
    );
    expect(resolveHeroPreviewUrl(originalOnly, {}, null)).toBeNull();
  });
});

describe("resolvePhotoViewerUrl", () => {
  const filesA = [
    { role: "original", relPath: "a-orig.jpg" },
    { role: "edited", relPath: "a-edit.jpg" },
  ];
  const filesB = [{ role: "original", relPath: "b-orig.jpg" }];

  it("prefers the edited preview when its thumbnail is ready", () => {
    const thumbs = { "a-edit.jpg": "blob:a-edit", "a-orig.jpg": "blob:a-orig" };
    expect(resolvePhotoViewerUrl(filesA, thumbs, null)).toBe("blob:a-edit");
  });

  it("keeps the previous photo on screen while the next preview loads", () => {
    // RED: navigating A -> B changes the hash before B's async
    // previewPhoto lands. The naive `thumbs[preferredRelPath]` is
    // undefined here, which unmounts PhotoViewer and drops the
    // viewer (Play bug: swipe closes the viewer instead of showing B).
    // The viewer must stay mounted on the fallback until B arrives.
    const thumbsOnlyA = { "a-edit.jpg": "blob:a-edit" };
    expect(resolvePhotoViewerUrl(filesB, thumbsOnlyA, "blob:a-edit")).toBe(
      "blob:a-edit",
    );
  });

  it("switches to the next photo as soon as its thumbnail arrives", () => {
    const thumbs = {
      "a-edit.jpg": "blob:a-edit",
      "b-orig.jpg": "blob:b-orig",
    };
    expect(resolvePhotoViewerUrl(filesB, thumbs, "blob:a-edit")).toBe(
      "blob:b-orig"
    );
  });

  it("returns null only when neither the target nor a fallback exists", () => {
    expect(resolvePhotoViewerUrl(filesB, {}, null)).toBeNull();
    expect(resolvePhotoViewerUrl([], {}, "blob:a-edit")).toBe("blob:a-edit");
  });
});
