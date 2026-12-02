import { describe, expect, it, vi } from "vitest";

// RED T15 S6/S7: per-card export state does not exist yet.
// - share/sharePc/save/savePc gate on one flag (one card blocks the other).
// - the PC («para la PC») card is never cleared when its zip goes stale.
import {
  exportContentKey,
  isPcCardStale,
  packageCardView,
  runCardAction,
} from "./export-cards";
import type { ExportPlan } from "./export";

function planWith(
  toExport: { id: string; revision: number }[],
  excludedIds: string[] = [],
  freeBytes = 1_000_000,
): ExportPlan {
  return {
    batchId: "b1",
    batchName: "caja 12",
    toExport: toExport.map((e) => ({
      id: e.id,
      title: e.id,
      itemType: "document",
      revision: e.revision,
      bytes: 10,
    })),
    excluded: excludedIds.map((id) => ({
      id,
      title: id,
      itemType: "interview",
      reason: "consentimiento pendiente",
    })),
    totalBytes: toExport.length * 10,
    freeBytes,
    unreviewedCount: 0,
  };
}

describe("exportContentKey", () => {
  it("is stable for the same content in any order", () => {
    const a = planWith([
      { id: "x", revision: 1 },
      { id: "y", revision: 2 },
    ]);
    const b = planWith([
      { id: "y", revision: 2 },
      { id: "x", revision: 1 },
    ]);
    expect(exportContentKey(a)).toBe(exportContentKey(b));
  });

  it("changes when a revision bumps or items come and go", () => {
    const base = planWith([
      { id: "x", revision: 1 },
      { id: "y", revision: 2 },
    ]);
    const key = exportContentKey(base);
    expect(exportContentKey(planWith([{ id: "x", revision: 2 }, { id: "y", revision: 2 }]))).not.toBe(key);
    expect(exportContentKey(planWith([{ id: "x", revision: 1 }]))).not.toBe(key);
    expect(
      exportContentKey(
        planWith(
          [
            { id: "x", revision: 1 },
            { id: "y", revision: 2 },
          ],
          ["z"],
        ),
      ),
    ).not.toBe(key);
  });

  it("ignores free-space readings (the zip is unaffected)", () => {
    const a = planWith([{ id: "x", revision: 1 }], [], 1_000_000);
    const b = planWith([{ id: "x", revision: 1 }], [], 999);
    expect(exportContentKey(a)).toBe(exportContentKey(b));
  });
});

describe("isPcCardStale", () => {
  it("keeps the card when there is no stored key or the content matches", () => {
    const plan = planWith([{ id: "x", revision: 1 }]);
    expect(isPcCardStale(null, plan)).toBe(false);
    expect(isPcCardStale(exportContentKey(plan), plan)).toBe(false);
  });

  it("clears the card once the batch content moved on", () => {
    const built = planWith([{ id: "x", revision: 1 }]);
    const afterDelete = planWith([]);
    const afterEdit = planWith([{ id: "x", revision: 2 }]);
    expect(isPcCardStale(exportContentKey(built), afterDelete)).toBe(true);
    expect(isPcCardStale(exportContentKey(built), afterEdit)).toBe(true);
  });
});

describe("runCardAction", () => {
  it("runs the work and releases the card flag", async () => {
    let busy = false;
    const work = vi.fn(async () => {});
    const result = await runCardAction(
      () => busy,
      (b) => {
        busy = b;
      },
      work,
    );
    expect(result).toBe("ran");
    expect(work).toHaveBeenCalledTimes(1);
    expect(busy).toBe(false);
  });

  it("skips a second concurrent run on the same card", async () => {
    let busy = false;
    let calls = 0;
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const first = runCardAction(
      () => busy,
      (b) => {
        busy = b;
      },
      async () => {
        calls += 1;
        await gate;
      },
    );
    const second = runCardAction(
      () => busy,
      (b) => {
        busy = b;
      },
      async () => {
        calls += 1;
      },
    );
    release();
    const [r1, r2] = await Promise.all([first, second]);
    expect(calls).toBe(1);
    expect([r1, r2].sort()).toEqual(["ran", "skipped"]);
    expect(busy).toBe(false);
  });

  it("lets the other card run while one card is busy", async () => {
    let pkgBusy = false;
    let pcBusy = false;
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const pkg = runCardAction(
      () => pkgBusy,
      (b) => {
        pkgBusy = b;
      },
      () => gate,
    );
    const pc = await runCardAction(
      () => pcBusy,
      (b) => {
        pcBusy = b;
      },
      async () => {},
    );
    release();
    expect(pc).toBe("ran");
    expect(await pkg).toBe("ran");
  });

  it("releases the flag and propagates the error", async () => {
    let busy = false;
    await expect(
      runCardAction(
        () => busy,
        (b) => {
          busy = b;
        },
        async () => {
          throw new Error("nope");
        },
      ),
    ).rejects.toThrow("nope");
    expect(busy).toBe(false);
  });
});

describe("packageCardView (T28 S6: never the expected receipt)", () => {
  const pkg = {
    id: "e1",
    createdAt: "2026-11-24T04:00:00-03:00",
    zipRelPath: "export/caja 12.entropia.zip",
    fingerprint: "a52dc5eb",
    expectedReceipt: "6408fdc5",
    confirmedAt: null as string | null,
    sizeBytes: 128,
    itemCount: 2,
    items: [{ itemId: "item-1", revision: 3 }],
  };

  it("exposes the fingerprint for the Lite/Pro comparison", () => {
    const card = packageCardView(pkg);
    expect(card.fingerprint).toBe("a52dc5eb");
    expect(card.fileName).toBe("caja 12.entropia.zip");
    expect(card.confirmed).toBe(false);
    expect(card.itemCount).toBe(2);
  });

  it("never carries the expected receipt in any rendered string", () => {
    const card = packageCardView(pkg);
    expect(card).not.toHaveProperty("expectedReceipt");
    expect(JSON.stringify(card)).not.toContain("6408fdc5");
  });

  it("reflects the confirmation state", () => {
    expect(
      packageCardView({ ...pkg, confirmedAt: "2026-11-24T05:00:00-03:00" }).confirmed,
    ).toBe(true);
  });
});
