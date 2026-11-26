import { describe, expect, it } from "vitest";
import { en, es } from "./i18n";

function sortedKeys(table: Record<string, string>): string[] {
  return Object.keys(table).sort();
}

const esTable = es as unknown as Record<string, string>;
const enTable = en as unknown as Record<string, string>;

describe("i18n key parity", () => {
  it("es and en expose exactly the same keys", () => {
    expect(sortedKeys(enTable)).toEqual(sortedKeys(esTable));
  });

  it("every key has a non-empty translation in both tables", () => {
    for (const key of sortedKeys(esTable)) {
      expect(esTable[key].trim().length, `es.${key}`).toBeGreaterThan(0);
      expect(enTable[key].trim().length, `en.${key}`).toBeGreaterThan(0);
    }
  });

  it("covers the receipt flow and settings screens", () => {
    for (const key of [
      "confirmReceipt",
      "receiptMismatch",
      "bulkDelete",
      "deletePackage",
      "consentFormulaLabel",
      "gpsLabel",
      "languageLabel",
      "travelWarning",
    ]) {
      expect(es, key).toHaveProperty(key);
    }
  });

  it("labels previous/next photo and page navigation", () => {
    expect(es.prevPhoto).toBe("Foto anterior");
    expect(es.nextPhoto).toBe("Foto siguiente");
    expect(es.prevPage).toBe("Página anterior");
    expect(es.nextPage).toBe("Página siguiente");
    expect(en.prevPhoto).toBe("Previous photo");
    expect(en.nextPhoto).toBe("Next photo");
    expect(en.prevPage).toBe("Previous page");
    expect(en.nextPage).toBe("Next page");
  });
});
