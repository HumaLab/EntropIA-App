import { describe, expect, it } from "vitest";

// RED T15 S6: ItemDelete arms with the revision prop taken at mount, so a
// silent refresh that bumps the revision leaves the travel warning stale.
import { isRecordPending, resolveDeleteWarning } from "./item-delete";
import type { ExportPackage } from "./export";
import type { PendingRecord } from "./pending-deletes";

function confirmedPackage(itemId: string, revision: number): ExportPackage {
  return {
    id: "e1",
    createdAt: "2026-11-24T03:00:00-03:00",
    zipRelPath: "export/a.entropia.zip",
    fingerprint: "a52dc5eb",
    expectedReceipt: "6408fdc5",
    confirmedAt: "2026-11-24T04:00:00-03:00",
    sizeBytes: 10,
    itemCount: 1,
    items: [{ itemId, revision }],
  };
}

describe("resolveDeleteWarning", () => {
  it("reads the fresh revision instead of the stale mounted prop", async () => {
    // Mounted at rev 3 (covered by the confirmed package), bumped to rev 4
    // by a silent refresh before arming: the delete must warn.
    const warning = await resolveDeleteWarning("item-1", 3, "b1", {
      getRevision: async () => 4,
      listPackages: async () => [confirmedPackage("item-1", 3)],
    });
    expect(warning).toBe(true);
  });

  it("stays quiet when the fresh revision is still covered", async () => {
    const warning = await resolveDeleteWarning("item-1", 3, "b1", {
      getRevision: async () => 3,
      listPackages: async () => [confirmedPackage("item-1", 3)],
    });
    expect(warning).toBe(false);
  });

  it("warns when nothing confirmed carries the fresh revision", async () => {
    const warning = await resolveDeleteWarning("item-1", 2, "b1", {
      getRevision: async () => 2,
      listPackages: async () => [],
    });
    expect(warning).toBe(true);
  });

  it("falls back to the mounted prop when the refresh read fails", async () => {
    const covered = await resolveDeleteWarning("item-1", 3, "b1", {
      getRevision: async () => {
        throw new Error("gone");
      },
      listPackages: async () => [confirmedPackage("item-1", 3)],
    });
    expect(covered).toBe(false);

    const stale = await resolveDeleteWarning("item-1", 9, "b1", {
      getRevision: async () => Number.NaN,
      listPackages: async () => [confirmedPackage("item-1", 3)],
    });
    expect(stale).toBe(true);
  });

  it("warns when the package list cannot be read", async () => {
    const warning = await resolveDeleteWarning("item-1", 3, "b1", {
      getRevision: async () => 3,
      listPackages: async () => {
        throw new Error("offline");
      },
    });
    expect(warning).toBe(true);
  });
});

describe("isRecordPending (I4 S14: lists hide pending deletes)", () => {
  const records: PendingRecord[] = [
    { kind: "item", id: "i1", label: "Acta", createdAt: "2026-01-01T00:00:00Z" },
    { kind: "page", id: "p1", label: "Página 1", createdAt: "2026-01-01T00:00:00Z" },
  ];

  it("matches kind and id together", () => {
    expect(isRecordPending(records, "item", "i1")).toBe(true);
    expect(isRecordPending(records, "page", "p1")).toBe(true);
  });

  it("never matches across kinds or unknown ids", () => {
    expect(isRecordPending(records, "page", "i1")).toBe(false);
    expect(isRecordPending(records, "item", "missing")).toBe(false);
    expect(isRecordPending([], "item", "i1")).toBe(false);
  });
});

describe("pending sibling filter (T37: swipe skips pending items)", () => {
  it("photo siblings exclude items hidden behind a pending delete", async () => {
    const { photoSiblingIds } = await import("./item-thumbs");
    const rows = [
      { id: "a", itemType: "photo" },
      { id: "b", itemType: "photo" },
      { id: "c", itemType: "photo" },
    ];
    const pending: PendingRecord[] = [
      { kind: "item", id: "b", label: "B", createdAt: "2026-01-01T00:00:00Z" },
    ];
    const visible = rows.filter((row) => !isRecordPending(pending, "item", row.id));
    expect(photoSiblingIds(visible, "a")).toEqual(["a", "c"]);
    expect(photoSiblingIds(visible, "c")).toEqual(["a", "c"]);
  });
});
