import { describe, expect, it } from "vitest";

import {
  downloadFraction,
  formatModelBytes,
  installFilesCounts,
  isDeleteVisible,
  isDownloadMissing,
  isModelUsable,
  isUpdateAvailable,
  missingModelsBytes,
  selectMissingModels,
  type InstallFilesOutcome,
  type ModelInfo,
} from "./models";

function model(overrides: Partial<ModelInfo> = {}): ModelInfo {
  return {
    id: "pp-lcnet-doc-ori",
    version: "7330ab7",
    task: "doc-orientation",
    displayName: "Orientación de páginas",
    tier: "intelligent",
    format: "onnx",
    license: "Apache-2.0",
    licenseUrl: "https://example.invalid/license",
    sourceUrl: "https://example.invalid/model",
    files: [{ name: "inference.onnx", bytes: 6788069, sha256: "x" }],
    status: "notInstalled",
    bytesDone: 0,
    totalBytes: 6788069,
    ...overrides,
  };
}

describe("formatModelBytes", () => {
  it("formats bytes, kilobytes and megabytes with one decimal", () => {
    expect(formatModelBytes(0)).toBe("0 B");
    expect(formatModelBytes(512)).toBe("512 B");
    expect(formatModelBytes(2048)).toBe("2.0 KB");
    expect(formatModelBytes(6788069)).toBe("6.5 MB");
    expect(formatModelBytes(2313101)).toBe("2.2 MB");
  });

  it("never shows a negative or NaN size", () => {
    expect(formatModelBytes(-10)).toBe("0 B");
    expect(formatModelBytes(Number.NaN)).toBe("0 B");
  });
});

describe("downloadFraction", () => {
  it("is 1 for an installed model and 0 when nothing arrived", () => {
    expect(downloadFraction(model({ status: "installed" }))).toBe(1);
    expect(downloadFraction(model({ status: "notInstalled" }))).toBe(0);
  });

  it("reports done over total for a partial download", () => {
    expect(
      downloadFraction(model({ status: "partial", bytesDone: 3394034, totalBytes: 6788069 })),
    ).toBeCloseTo(0.5, 2);
  });

  it("clamps outside 0..1 and guards a zero total", () => {
    expect(downloadFraction(model({ status: "partial", bytesDone: -5, totalBytes: 100 }))).toBe(0);
    expect(downloadFraction(model({ status: "partial", bytesDone: 200, totalBytes: 100 }))).toBe(1);
    expect(downloadFraction(model({ status: "partial", bytesDone: 10, totalBytes: 0 }))).toBe(0);
  });
});

describe("isModelUsable", () => {
  it("only an installed model is usable for inference", () => {
    expect(isModelUsable(model({ status: "installed" }))).toBe(true);
    expect(isModelUsable(model({ status: "partial" }))).toBe(false);
    expect(isModelUsable(model({ status: "notInstalled" }))).toBe(false);
    expect(isModelUsable(model({ status: "corrupt" }))).toBe(false);
  });
});

describe("isDeleteVisible (R3-001 beside the update offer)", () => {
  it("shows Delete for installed, partial and corrupt entries", () => {
    expect(isDeleteVisible(model({ status: "installed" }))).toBe(true);
    expect(isDeleteVisible(model({ status: "partial" }))).toBe(true);
    expect(isDeleteVisible(model({ status: "corrupt" }))).toBe(true);
    expect(isDeleteVisible(model({ status: "notInstalled" }))).toBe(false);
  });

  it("keeps Delete visible on an update-available entry", () => {
    expect(
      isDeleteVisible(model({ status: "installed", updateAvailable: true })),
    ).toBe(true);
  });
});

describe("isUpdateAvailable (T18 legacy weights installed)", () => {
  it("is true only when the backend flags a verified legacy install", () => {
    expect(isUpdateAvailable(model({ status: "installed", updateAvailable: true }))).toBe(true);
    expect(isUpdateAvailable(model({ status: "installed" }))).toBe(false);
    expect(isUpdateAvailable(model({ status: "installed", updateAvailable: false }))).toBe(false);
    expect(isUpdateAvailable(model({ status: "partial", updateAvailable: true }))).toBe(true);
  });

  it("reads 12.7 MB for the v3 corner weights", () => {
    expect(formatModelBytes(13317188)).toBe("12.7 MB");
  });
});

describe("installFilesCounts (T53 multi-file picker receipt)", () => {
  function outcome(overrides: Partial<InstallFilesOutcome> = {}): InstallFilesOutcome {
    return {
      status: "partial",
      installed: ["pp-ocrv6-tiny-det.onnx"],
      missing: ["pp-ocrv6-small-rec.onnx", "pp-ocrv6-small-rec-inference.yml"],
      unknown: [],
      ...overrides,
    };
  }

  it("counts installed over installed plus missing", () => {
    expect(installFilesCounts(outcome())).toEqual({ done: 1, total: 3 });
    expect(installFilesCounts(outcome({ installed: ["a", "b"], missing: [] }))).toEqual({
      done: 2,
      total: 2,
    });
  });

  it("reads zero over the missing count when nothing landed yet", () => {
    expect(installFilesCounts(outcome({ installed: [] }))).toEqual({ done: 0, total: 2 });
  });

  it("tolerates missing lists from older natives", () => {
    expect(
      installFilesCounts({ status: "failed", reason: "No se pudo leer el archivo elegido" }),
    ).toEqual({ done: 0, total: 0 });
  });
});

/** I6 S12 «Descargar lo que falta»: only what still needs downloading. */
describe("missing models selection (I6 S12)", () => {
  const catalog = () => [
    model({ id: "a", status: "installed", totalBytes: 10 }),
    model({ id: "b", status: "partial", bytesDone: 5, totalBytes: 10 }),
    model({ id: "c", status: "notInstalled", totalBytes: 20 }),
    model({ id: "d", status: "corrupt", totalBytes: 30 }),
  ];

  it("flags not-installed and corrupt entries, never installed or active downloads", () => {
    const [installed, partial, missing, corrupt] = catalog();
    expect(isDownloadMissing(installed)).toBe(false);
    expect(isDownloadMissing(partial)).toBe(false);
    expect(isDownloadMissing(missing)).toBe(true);
    expect(isDownloadMissing(corrupt)).toBe(true);
  });

  it("selects the missing entries in catalog order", () => {
    expect(selectMissingModels(catalog()).map((entry) => entry.id)).toEqual(["c", "d"]);
  });

  it("sums the missing bytes for the download-all label", () => {
    expect(missingModelsBytes(catalog())).toBe(50);
    expect(missingModelsBytes([])).toBe(0);
  });
});
