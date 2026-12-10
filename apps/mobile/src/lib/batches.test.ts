import { describe, expect, it } from "vitest";
import { formatSpace, otherBatches, validateBatchName } from "./batches";
import type { BatchSummary } from "./store";

describe("validateBatchName", () => {
  it("accepts a normal name", () => {
    expect(validateBatchName("Archivo General, caja 12")).toBeNull();
  });

  it("rejects empty or blank names", () => {
    expect(validateBatchName("")).not.toBeNull();
    expect(validateBatchName("   ")).not.toBeNull();
  });

  it("accepts names with surrounding spaces (they are trimmed)", () => {
    expect(validateBatchName("  caja 12  ")).toBeNull();
  });

  it("accepts a 100-char name and rejects a 101-char one", () => {
    expect(validateBatchName("x".repeat(100))).toBeNull();
    expect(validateBatchName("x".repeat(101))).not.toBeNull();
  });
});

describe("formatSpace", () => {
  it("formats bytes under 1 GiB as MB", () => {
    expect(formatSpace(0)).toBe("0.0 MB");
    expect(formatSpace(12_582_912)).toBe("12.0 MB");
  });

  it("formats 1 GiB and above as GB", () => {
    expect(formatSpace(1_073_741_824)).toBe("1.0 GB");
    expect(formatSpace(4_831_838_208)).toBe("4.5 GB");
  });
});

describe("otherBatches", () => {
  const batches: BatchSummary[] = [
    { id: "b-1", name: "caja 12", createdAt: "t", renamedAt: null, itemCount: 1, spaceBytes: 0 },
    { id: "b-2", name: "prensa", createdAt: "t", renamedAt: null, itemCount: 0, spaceBytes: 0 },
    { id: "b-3", name: "sur", createdAt: "t", renamedAt: null, itemCount: 0, spaceBytes: 0 },
  ];

  it("excludes the current batch from the move sheet", () => {
    expect(otherBatches(batches, "b-1").map((b) => b.id)).toEqual(["b-2", "b-3"]);
  });

  it("returns every batch when the current id is unknown", () => {
    expect(otherBatches(batches, "missing").map((b) => b.id)).toEqual(["b-1", "b-2", "b-3"]);
  });

  it("is empty when there is no other batch", () => {
    expect(otherBatches([batches[0]], "b-1")).toEqual([]);
    expect(otherBatches([], "b-1")).toEqual([]);
  });
});
