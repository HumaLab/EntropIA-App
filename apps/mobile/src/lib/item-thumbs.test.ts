import { describe, expect, it } from "vitest";
import {
  documentCoverRelPath,
  isPreviewableType,
  photoThumbRelPath,
  preferredRelPath,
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
