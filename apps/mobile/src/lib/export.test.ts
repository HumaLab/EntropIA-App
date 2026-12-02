import { describe, expect, it } from "vitest";
import {
  buildBulkNotice,
  bulkNoticeKey,
  canBuildPackage,
  exportFileName,
  exportSummaryLine,
  formatBulkConfirm,
  formatBulkDeletedNotice,
  formatFingerprint,
  formatShortDateTime,
  formatUnreviewedNotice,
  isDoneStale,
  isExportShareName,
  isPackageItemsGone,
  isReceiptCodeValid,
  needsTravelWarning,
  normalizeReceiptCode,
  parseBulkNotice,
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
    unreviewedCount: 0,
  };
}

describe("formatUnreviewedNotice", () => {
  it("warns how many items skip unconfirmed fields", () => {
    expect(formatUnreviewedNotice(3, "es")).toBe(
      "3 ítems con fecha o lugar sin revisar: no se exportan esos campos",
    );
    expect(formatUnreviewedNotice(1, "es")).toBe(
      "1 ítem con fecha o lugar sin revisar: no se exporta ese campo",
    );
    expect(formatUnreviewedNotice(0, "es")).toBe("");
  });

  it("warns in English when asked", () => {
    expect(formatUnreviewedNotice(2, "en")).toBe(
      "2 items with unreviewed date or place: those fields are not exported",
    );
    expect(formatUnreviewedNotice(1, "en")).toBe(
      "1 item with unreviewed date or place: that field is not exported",
    );
  });
});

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

  it("summarizes in English when asked", () => {
    expect(exportSummaryLine(planWith(3, 1), "en")).toBe("3 to export · 1 excluded");
    expect(exportSummaryLine(planWith(1, 0), "en")).toBe("1 to export");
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

describe("normalizeReceiptCode", () => {
  it("trims and lowercases the typed code", () => {
    expect(normalizeReceiptCode("  A52DC5EB  ")).toBe("a52dc5eb");
    expect(normalizeReceiptCode("6408fdc5")).toBe("6408fdc5");
  });

  it("validates 8 hex chars", () => {
    expect(isReceiptCodeValid("6408fdc5")).toBe(true);
    expect(isReceiptCodeValid("  6408FDC5 ")).toBe(true);
    expect(isReceiptCodeValid("xyz")).toBe(false);
    expect(isReceiptCodeValid("6408fdc55")).toBe(false);
    expect(isReceiptCodeValid("6408fdcg")).toBe(false);
  });
});

describe("needsTravelWarning", () => {
  const confirmedExport = {
    id: "e1",
    createdAt: "2026-11-24T03:00:00-03:00",
    zipRelPath: "export/a.zip",
    fingerprint: "a52dc5eb",
    expectedReceipt: "6408fdc5",
    confirmedAt: "2026-11-24T04:00:00-03:00",
    sizeBytes: 10,
    itemCount: 1,
    items: [{ itemId: "item-1", revision: 3 }],
  };
  const unconfirmed = { ...confirmedExport, id: "e2", confirmedAt: null };

  it("warns unless a confirmed package carries the current revision", () => {
    expect(needsTravelWarning("item-1", 3, [confirmedExport])).toBe(false);
    expect(needsTravelWarning("item-1", 4, [confirmedExport])).toBe(true);
    expect(needsTravelWarning("item-1", 3, [unconfirmed])).toBe(true);
    expect(needsTravelWarning("item-1", 3, [])).toBe(true);
  });
});

describe("formatBulkConfirm (T28: delete-from-phone + Lite/Pro gate)", () => {
  it("states the count and the batch in Spanish", () => {
    expect(formatBulkConfirm(6, "Prueba 1")).toBe(
      'Se van a borrar 6 ítems de "Prueba 1" del teléfono, con sus archivos y el paquete. Solo tiene sentido si el paquete se importó en EntropIA Lite o Pro. Esto no se puede deshacer.',
    );
  });

  it("uses the singular in Spanish", () => {
    expect(formatBulkConfirm(1, "Prueba 1")).toBe(
      'Se va a borrar 1 ítem de "Prueba 1" del teléfono, con sus archivos y el paquete. Solo tiene sentido si el paquete se importó en EntropIA Lite o Pro. Esto no se puede deshacer.',
    );
  });

  it("states the count and the batch in English", () => {
    expect(formatBulkConfirm(6, "Prueba 1", "en")).toBe(
      '6 items from "Prueba 1" will be deleted from the phone, with their files and the package. Only do this if the package was imported in EntropIA Lite or Pro. This cannot be undone.',
    );
    expect(formatBulkConfirm(1, "Prueba 1", "en")).toBe(
      '1 item from "Prueba 1" will be deleted from the phone, with its files and the package. Only do this if the package was imported in EntropIA Lite or Pro. This cannot be undone.',
    );
  });
});

describe("bulk notice storage and text", () => {
  it("keys the notice by batch", () => {
    expect(bulkNoticeKey("abc")).toBe("bulk.notice.abc");
  });

  it("round-trips the stored count and package date", () => {
    const raw = buildBulkNotice(6, "2026-11-24T04:02:00-03:00");
    expect(parseBulkNotice(raw)).toEqual({
      count: 6,
      packageCreatedAt: "2026-11-24T04:02:00-03:00",
    });
  });

  it("rejects missing or corrupt values", () => {
    expect(parseBulkNotice(null)).toBeNull();
    expect(parseBulkNotice("")).toBeNull();
    expect(parseBulkNotice("no-json")).toBeNull();
    expect(parseBulkNotice("{}")).toBeNull();
  });

  it("formats the short package date", () => {
    expect(formatShortDateTime("2026-11-24T04:02:00-03:00")).toBe("24/11 04:02");
    expect(formatShortDateTime("no-date")).toBe("no-date");
  });

  it("formats the persistent notice in both languages", () => {
    expect(formatBulkDeletedNotice(6, "2026-11-24T04:02:00-03:00")).toBe(
      "6 ítems borrados tras confirmar el acuse del paquete del 24/11 04:02.",
    );
    expect(formatBulkDeletedNotice(1, "2026-11-24T04:02:00-03:00")).toBe(
      "1 ítem borrado tras confirmar el acuse del paquete del 24/11 04:02.",
    );
    expect(formatBulkDeletedNotice(6, "2026-11-24T04:02:00-03:00", "en")).toBe(
      "6 items deleted after confirming the package receipt of 24/11 04:02.",
    );
  });
});

describe("isExportShareName", () => {
  it("accepts both export suffixes", () => {
    expect(isExportShareName("Lote prueba-20261124-0315.entropia.zip")).toBe(true);
    expect(isExportShareName("Lote prueba-20261124-0315.pc.zip")).toBe(true);
  });

  it("rejects traversal and other names", () => {
    expect(isExportShareName("../export/x.pc.zip")).toBe(false);
    expect(isExportShareName("sub/dir.pc.zip")).toBe(false);
    expect(isExportShareName("lote.zip")).toBe(false);
    expect(isExportShareName("lote.entropia.zip.bak")).toBe(false);
    expect(isExportShareName("")).toBe(false);
    expect(isExportShareName(null)).toBe(false);
  });
});

describe("package staleness", () => {
  it("flags packages whose items are all gone", () => {
    expect(
      isPackageItemsGone(0, [{ reason: "deleted" }, { reason: "deleted" }]),
    ).toBe(true);
    expect(isPackageItemsGone(1, [{ reason: "deleted" }])).toBe(false);
    expect(isPackageItemsGone(0, [{ reason: "deleted" }, { reason: "changed" }])).toBe(
      false,
    );
    expect(isPackageItemsGone(0, [])).toBe(false);
  });

  it("hides the last-package card once its zip is gone", () => {
    const packages = [{ id: "e1", sizeBytes: 128 }];
    expect(isDoneStale("e1", packages)).toBe(false);
    expect(isDoneStale("missing", packages)).toBe(true);
    expect(isDoneStale("e1", [{ id: "e1", sizeBytes: 0 }])).toBe(true);
    expect(isDoneStale(null, packages)).toBe(false);
  });
});
