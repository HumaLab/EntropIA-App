import { describe, expect, it } from "vitest";
import {
  batchInitials,
  formatBatchCount,
  formatBatchDate,
  formatItemCount,
  formatNameCounter,
  formatSpace,
  otherBatches,
  validateBatchName,
} from "./batches";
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

/** I3 S12: correct plurals on batch rows and headers. */
describe("formatItemCount", () => {
  it("uses the singular for exactly one item", () => {
    expect(formatItemCount(1, "es")).toBe("1 ítem");
    expect(formatItemCount(1, "en")).toBe("1 item");
  });

  it("uses the plural for zero and many", () => {
    expect(formatItemCount(0, "es")).toBe("0 ítems");
    expect(formatItemCount(5, "es")).toBe("5 ítems");
    expect(formatItemCount(0, "en")).toBe("0 items");
    expect(formatItemCount(132, "en")).toBe("132 items");
  });
});

/** I3 S12: «5 lotes» in the Lotes header. */
describe("formatBatchCount", () => {
  it("uses the singular for exactly one batch", () => {
    expect(formatBatchCount(1, "es")).toBe("1 lote");
    expect(formatBatchCount(1, "en")).toBe("1 batch");
  });

  it("uses the plural for zero and many", () => {
    expect(formatBatchCount(0, "es")).toBe("0 lotes");
    expect(formatBatchCount(5, "es")).toBe("5 lotes");
    expect(formatBatchCount(0, "en")).toBe("0 batches");
    expect(formatBatchCount(5, "en")).toBe("5 batches");
  });
});

/** I3 S12: full dates on batch rows («26 nov 2026 18:26»). */
describe("formatBatchDate", () => {
  it("formats a full timestamp in Spanish", () => {
    expect(formatBatchDate("2026-11-26T18:26:00", "es")).toBe("26 nov 2026 18:26");
    expect(formatBatchDate("2026-04-03T09:05:00", "es")).toBe("3 abr 2026 09:05");
  });

  it("formats a full timestamp in English", () => {
    expect(formatBatchDate("2026-11-26T18:26:00", "en")).toBe("26 Nov 2026 18:26");
  });

  it("formats a date without time", () => {
    expect(formatBatchDate("2026-02-28", "es")).toBe("28 feb 2026");
    expect(formatBatchDate("2026-02-28", "en")).toBe("28 Feb 2026");
  });

  it("returns the raw value when it cannot parse", () => {
    expect(formatBatchDate("not-a-date", "es")).toBe("not-a-date");
    expect(formatBatchDate("", "en")).toBe("");
  });
});

/** I3 S12: initials thumb for batch rows without a photo. */
describe("batchInitials", () => {
  it("takes the first letter of up to three words", () => {
    expect(batchInitials("Fondo Ferrocarril Sud")).toBe("FFS");
    expect(batchInitials("Capturas rápidas")).toBe("CR");
    expect(batchInitials("caja 12")).toBe("C1");
  });

  it("falls back to a placeholder when nothing is alphanumeric", () => {
    expect(batchInitials("¿…?") .trim().length).toBeGreaterThan(0);
    expect(batchInitials("").trim().length).toBeGreaterThan(0);
  });
});

/** I3 S12: «12 / 100 caracteres» counter under the create input. */
describe("formatNameCounter", () => {
  it("counts against the 100-char cap in Spanish", () => {
    expect(formatNameCounter(0, "es")).toBe("0 / 100 caracteres");
    expect(formatNameCounter(12, "es")).toBe("12 / 100 caracteres");
  });

  it("counts against the 100-char cap in English", () => {
    expect(formatNameCounter(0, "en")).toBe("0 / 100 characters");
    expect(formatNameCounter(100, "en")).toBe("100 / 100 characters");
  });
});
