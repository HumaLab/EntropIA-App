import { describe, expect, it } from "vitest";
import {
  QUICK_BATCH_SETTING_KEY,
  quickBatchName,
  resolveQuickBatchId,
} from "./quick-batch";

describe("quickBatchName", () => {
  it("names the batch in Spanish by default", () => {
    expect(quickBatchName("es")).toBe("Capturas rápidas");
  });

  it("names the batch in English when the app runs in English", () => {
    expect(quickBatchName("en")).toBe("Quick captures");
  });
});

describe("quick batch setting key", () => {
  it("identifies the batch by a stored id, never by name", () => {
    expect(QUICK_BATCH_SETTING_KEY).toBe("quick.batchId");
  });
});

describe("resolveQuickBatchId", () => {
  const batches = [{ id: "b-1" }, { id: "b-2" }];

  it("keeps the stored id when the batch still exists", () => {
    expect(resolveQuickBatchId("b-1", batches)).toBe("b-1");
  });

  it("returns null when nothing was ever stored", () => {
    expect(resolveQuickBatchId(null, batches)).toBeNull();
    expect(resolveQuickBatchId(undefined, batches)).toBeNull();
    expect(resolveQuickBatchId("", batches)).toBeNull();
  });

  it("returns null when the user deleted the batch, so it is created again", () => {
    expect(resolveQuickBatchId("deleted-id", batches)).toBeNull();
    expect(resolveQuickBatchId("deleted-id", [])).toBeNull();
  });

  it("ignores a renamed batch id only by identity, not by name", () => {
    // A rename keeps the id: resolution still hits.
    expect(resolveQuickBatchId("b-2", [{ id: "b-2" }])).toBe("b-2");
  });
});
