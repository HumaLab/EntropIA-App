/**
 * T42 S7 OCR interface: typed wrappers over the `recognize_text` plugin
 * command and the `store_*_ocr_text` commands, plus the pure helpers
 * behind the «Reconocer texto» panel. The Kotlin (`plugins/**`) and
 * Rust (`apps/mobile/src-tauri/**`) sides land in parallel workers, so
 * `invoke` is mocked here exactly like `capture.test.ts` does.
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { recognizeText } from "./capture";
import { clearOcrText, getOcrText, setOcrText } from "./store";
import { modelTaskLabel, OCR_MODEL_ID } from "./models";
import { isOcrInstalled } from "./models-download";
import { resolveOcrSourcePath, shouldAutoRunOnOpen } from "./ocr";
import { en, es } from "./i18n";
import type { ModelInfo } from "./models";

beforeEach(() => {
  invokeMock.mockReset();
});

function nativeOcrResult() {
  return {
    text: "hola mundo",
    lines: [{ text: "hola mundo", score: 0.9, box: [0, 1, 2, 3, 4, 5, 6, 7] }],
    width: 100,
    height: 200,
    modelId: "ocr",
    modelVersion: "rev1",
    modelSha256: "abc123",
    ms: 1500,
  };
}

describe("recognizeText (T42 S7 contract)", () => {
  it("calls plugin:capture|recognize_text with the camelCase path arg", async () => {
    invokeMock.mockResolvedValue(nativeOcrResult());
    await recognizeText("/photos/page.jpg");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|recognize_text", {
      path: "/photos/page.jpg",
    });
  });

  it("maps lines, box, size and model provenance", async () => {
    invokeMock.mockResolvedValue(nativeOcrResult());
    const result = await recognizeText("/photos/page.jpg");
    expect(result.text).toBe("hola mundo");
    expect(result.lines).toHaveLength(1);
    expect(result.lines[0]?.text).toBe("hola mundo");
    expect(result.lines[0]?.score).toBe(0.9);
    expect(result.lines[0]?.box).toEqual([0, 1, 2, 3, 4, 5, 6, 7]);
    expect(result.width).toBe(100);
    expect(result.height).toBe(200);
    expect(result.modelId).toBe("ocr");
    expect(result.modelVersion).toBe("rev1");
    expect(result.modelSha256).toBe("abc123");
    expect(result.ms).toBe(1500);
  });

  it("propagates the native rejection", async () => {
    invokeMock.mockRejectedValueOnce(new Error("No se pudo reconocer el texto"));
    await expect(recognizeText("/photos/page.jpg")).rejects.toThrow(
      "No se pudo reconocer el texto",
    );
  });
});

describe("ocr store wrappers (T42 S7 contract, snake_case like store.ts)", () => {
  it("setOcrText calls store_set_ocr_text with snake_case args", async () => {
    invokeMock.mockResolvedValueOnce(true);
    await setOcrText("page-1", "hola", "ocr", "rev1", "abc123");
    expect(invokeMock).toHaveBeenCalledWith("store_set_ocr_text", {
      target_id: "page-1",
      text: "hola",
      model_id: "ocr",
      model_version: "rev1",
      model_sha256: "abc123",
      keep_model_id: null,
    });
  });

  it("setOcrText forwards keepModelId for conditional auto writes", async () => {
    invokeMock.mockResolvedValueOnce(false);
    await expect(
      setOcrText("page-1", "hola", "ocr-fast", "rev1", "abc123", { keepModelId: "ocr" }),
    ).resolves.toBe(false);
    expect(invokeMock).toHaveBeenLastCalledWith("store_set_ocr_text", {
      target_id: "page-1",
      text: "hola",
      model_id: "ocr-fast",
      model_version: "rev1",
      model_sha256: "abc123",
      keep_model_id: "ocr",
    });
  });

  it("getOcrText calls store_get_ocr_text and maps the saved row", async () => {
    invokeMock.mockResolvedValueOnce({
      targetId: "page-1",
      text: "hola",
      modelId: "ocr",
      modelVersion: "rev1",
      modelSha256: "abc123",
      updatedAt: "2026-12-07T00:00:00Z",
    });
    const row = await getOcrText("page-1");
    expect(invokeMock).toHaveBeenCalledWith("store_get_ocr_text", {
      target_id: "page-1",
    });
    expect(row?.text).toBe("hola");
    expect(row?.modelId).toBe("ocr");
    expect(row?.updatedAt).toBe("2026-12-07T00:00:00Z");
  });

  it("getOcrText passes null through when nothing was saved", async () => {
    invokeMock.mockResolvedValueOnce(null);
    await expect(getOcrText("page-9")).resolves.toBeNull();
  });

  it("clearOcrText calls store_clear_ocr_text with snake_case args", async () => {
    invokeMock.mockResolvedValueOnce(undefined);
    await clearOcrText("page-1");
    expect(invokeMock).toHaveBeenCalledWith("store_clear_ocr_text", {
      target_id: "page-1",
    });
  });
});

describe("OCR_MODEL_ID + isOcrInstalled (T42 S7, like isDewarpInstalled)", () => {
  function entry(overrides: Partial<ModelInfo> = {}): ModelInfo {
    return {
      id: "ocr",
      version: "rev1",
      task: "text-recognition",
      displayName: "Reconocimiento de texto",
      tier: "intelligent",
      format: "onnx",
      license: "Apache-2.0",
      licenseUrl: "https://example.invalid/license",
      sourceUrl: "https://example.invalid/model",
      files: [{ name: "det.onnx", bytes: 10, sha256: "x" }],
      status: "notInstalled",
      bytesDone: 0,
      totalBytes: 10,
      ...overrides,
    };
  }

  it("pins the catalog id to ocr", () => {
    expect(OCR_MODEL_ID).toBe("ocr");
  });

  it("is true only for a usable (installed) ocr entry", () => {
    expect(isOcrInstalled([entry({ status: "installed" })])).toBe(true);
    expect(isOcrInstalled([entry({ status: "partial" })])).toBe(false);
    expect(isOcrInstalled([entry({ status: "corrupt" })])).toBe(false);
    expect(isOcrInstalled([entry({ status: "notInstalled" })])).toBe(false);
  });

  it("is false without entries or without an ocr entry", () => {
    expect(isOcrInstalled([])).toBe(false);
    expect(isOcrInstalled([entry({ id: "uvdoc", status: "installed" })])).toBe(false);
  });
});

describe("modelTaskLabel (T42 S7 generic task names, no per-model special case)", () => {
  it("names text-recognition in both languages", () => {
    expect(modelTaskLabel("text-recognition", "es")).toBe("Reconocimiento de texto");
    expect(modelTaskLabel("text-recognition", "en")).toBe("Text recognition");
  });

  it("names the existing tasks through the same path", () => {
    expect(modelTaskLabel("doc-orientation", "es")).toBe("Orientación de páginas");
    expect(modelTaskLabel("page-corners", "es")).toBe("Bordes de la página");
    expect(modelTaskLabel("page-dewarp", "es")).toBe("Aplanado de páginas");
    expect(modelTaskLabel("doc-orientation", "en")).toBe("Page orientation");
  });

  it("falls back to the raw task for unknown ids", () => {
    expect(modelTaskLabel("future-task", "es")).toBe("future-task");
    expect(modelTaskLabel("future-task", "en")).toBe("future-task");
  });
});

describe("shouldAutoRunOnOpen (one-tap OCR: the menu tap starts the run)", () => {
  it("runs when the model is installed and no text was saved yet", () => {
    expect(
      shouldAutoRunOnOpen({ installed: true, hasSavedText: false, busy: false }),
    ).toBe(true);
  });

  it("never runs without the model: the panel shows the Modelos hint instead", () => {
    expect(
      shouldAutoRunOnOpen({ installed: false, hasSavedText: false, busy: false }),
    ).toBe(false);
  });

  it("never re-runs over saved text (D2/D3 unchanged)", () => {
    expect(
      shouldAutoRunOnOpen({ installed: true, hasSavedText: true, busy: false }),
    ).toBe(false);
    expect(
      shouldAutoRunOnOpen({ installed: false, hasSavedText: true, busy: false }),
    ).toBe(false);
  });

  it("never runs while busy", () => {
    expect(
      shouldAutoRunOnOpen({ installed: true, hasSavedText: false, busy: true }),
    ).toBe(false);
  });
});

describe("resolveOcrSourcePath (T42 S7 current image: edited wins)", () => {
  it("prefers the edited file over the original", () => {
    expect(
      resolveOcrSourcePath([
        { role: "original", relPath: "pages/o.jpg" },
        { role: "edited", relPath: "pages/e.jpg" },
      ]),
    ).toBe("pages/e.jpg");
  });

  it("falls back to the original without an edited file", () => {
    expect(resolveOcrSourcePath([{ role: "original", relPath: "pages/o.jpg" }])).toBe(
      "pages/o.jpg",
    );
  });

  it("is null without files", () => {
    expect(resolveOcrSourcePath([])).toBeNull();
    expect(resolveOcrSourcePath([{ role: "audio", relPath: "a.aac" }])).toBeNull();
  });
});

describe("OCR i18n strings (T42 S7 es/en)", () => {
  it("labels the action, copy flow and panel in both languages", () => {
    expect(es.recognizeText).toBe("Reconocer texto");
    expect(en.recognizeText).toBe("Recognize text");
    expect(es.ocrCopy).toBe("Copiar");
    expect(en.ocrCopy).toBe("Copy");
    expect(es.ocrCopied).toBe("Copiado");
    expect(en.ocrCopied).toBe("Copied");
    expect(es.ocrRecognizeAgain).toBe("Volver a reconocer");
    expect(en.ocrRecognizeAgain).toBe("Recognize again");
  });

  it("points the missing-model hint at Modelos in both languages", () => {
    expect(es.ocrModelMissing).toContain("Modelos");
    expect(en.ocrModelMissing).toContain("Models");
  });
});
