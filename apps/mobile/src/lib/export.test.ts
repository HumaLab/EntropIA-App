import { describe, expect, it } from "vitest";
import {
  canBuildPackage,
  exportFileName,
  exportSummaryLine,
  formatFingerprint,
  progressPercent,
  type ExportPlan,
} from "./export";

function planWith(toExport: number, excluded: number): ExportPlan {
  return {
    batchId: "b1",
    batchName: "caja 12",
    toExport: Array.from({ length: toExport }, (_, i) => ({
      id: `id-${i}`,
      title: `t${i}`,
      itemType: "document",
      revision: 1,
      bytes: 10,
    })),
    excluded: Array.from({ length: excluded }, (_, i) => ({
      id: `x-${i}`,
      title: `x${i}`,
      itemType: "interview",
      reason: "consentimiento pendiente",
    })),
    totalBytes: toExport * 10,
    freeBytes: 1_000_000,
  };
}

describe("progressPercent", () => {
  it("maps current/total to 0–100", () => {
    expect(progressPercent(0, 4)).toBe(0);
    expect(progressPercent(1, 4)).toBe(25);
    expect(progressPercent(2, 4)).toBe(50);
    expect(progressPercent(4, 4)).toBe(100);
  });

  it("clamps out-of-range values and guards empty totals", () => {
    expect(progressPercent(5, 4)).toBe(100);
    expect(progressPercent(-1, 4)).toBe(0);
    expect(progressPercent(1, 0)).toBe(0);
  });
});

describe("exportFileName", () => {
  it("takes the last segment of the cache-relative path", () => {
    expect(exportFileName("export/caja 12.entropia.zip")).toBe("caja 12.entropia.zip");
  });
});

describe("exportSummaryLine", () => {
  it("summarizes included and excluded counts", () => {
    expect(exportSummaryLine(planWith(3, 1))).toBe("3 para exportar · 1 excluido");
    expect(exportSummaryLine(planWith(1, 0))).toBe("1 para exportar");
  });
});

describe("canBuildPackage", () => {
  it("needs at least one exportable item", () => {
    expect(canBuildPackage(planWith(0, 2))).toBe(false);
    expect(canBuildPackage(planWith(1, 0))).toBe(true);
  });
});

describe("formatFingerprint", () => {
  it("keeps valid 8-hex prints and placeholders otherwise", () => {
    expect(formatFingerprint("a52dc5eb")).toBe("a52dc5eb");
    expect(formatFingerprint("A52DC5EB")).toBe("a52dc5eb");
    expect(formatFingerprint("xyz")).toBe("…");
    expect(formatFingerprint(null)).toBe("…");
  });
});
