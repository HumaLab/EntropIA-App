import { describe, expect, it } from "vitest";

// RED T15 S6: ItemDelete arms with the revision prop taken at mount, so a
// silent refresh that bumps the revision leaves the travel warning stale.
import { resolveDeleteWarning } from "./item-delete";
import type { ExportPackage } from "./export";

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
