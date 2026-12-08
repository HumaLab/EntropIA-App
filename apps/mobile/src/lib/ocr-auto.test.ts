/**
 * T51 S6/S7 automatic OCR with the fast model (RED: pins the contract
 * before the implementation exists).
 *
 * - Setting «Recognize text automatically» OFF by default (fresh + existing).
 * - Hook enqueues only when ON + `ocr-fast` installed, never when OFF.
 * - Auto never overwrites good-model (`"ocr"`) text; fast text re-runs.
 * - `text-recognition-fast` label mapping (es/en).
 * - Panel note for fast-model text (pure helper + strings).
 * - Shared singleton: one queue for manual/batch/auto.
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { en, es } from "./i18n";
import { modelTaskLabel, OCR_FAST_MODEL_ID, OCR_MODEL_ID } from "./models";
import { isFastOcrInstalled } from "./models-download";
import {
  loadOcrAutoRecognize,
  OCR_AUTO_RECOGNIZE_KEY,
  parseOcrAutoRecognize,
  saveOcrAutoRecognize,
} from "./settings";
import { isAutoRecognizedText } from "./ocr";
import {
  buildAutoOcrTarget,
  maybeEnqueueAutoOcr,
  shouldAutoOcr,
} from "./ocr-auto";
import {
  runSharedOcrQueue,
  sharedOcrQueue,
  shouldSkipSavedText,
} from "./ocr-queue";
import type { ModelInfo } from "./models";
import type { OcrText } from "./store";

beforeEach(() => {
  invokeMock.mockReset();
});

function modelEntry(overrides: Partial<ModelInfo> = {}): ModelInfo {
  return {
    id: "ocr-fast",
    version: "2ba1506+2612ab3",
    task: "text-recognition-fast",
    displayName: "Reconocimiento rápido de texto",
    tier: "intelligent",
    format: "onnx",
    license: "Apache-2.0",
    licenseUrl: "https://example.invalid/license",
    sourceUrl: "https://example.invalid/model",
    files: [{ name: "pp-ocrv6-tiny-rec.onnx", bytes: 10, sha256: "x" }],
    status: "notInstalled",
    bytesDone: 0,
    totalBytes: 10,
    ...overrides,
  };
}

function savedText(overrides: Partial<OcrText> = {}): OcrText {
  return {
    targetId: "t1",
    text: "viejo",
    modelId: "ocr",
    modelVersion: "v1",
    modelSha256: "abc",
    updatedAt: "2026-12-07T00:00:00Z",
    ...overrides,
  };
}

describe("T51 S7 auto-recognize setting defaults OFF", () => {
  it("parses strictly: only \"true\" is on", () => {
    expect(parseOcrAutoRecognize(null)).toBe(false);
    expect(parseOcrAutoRecognize(undefined)).toBe(false);
    expect(parseOcrAutoRecognize("false")).toBe(false);
    expect(parseOcrAutoRecognize("1")).toBe(false);
    expect(parseOcrAutoRecognize("")).toBe(false);
    expect(parseOcrAutoRecognize("sí")).toBe(false);
    expect(parseOcrAutoRecognize("true")).toBe(true);
  });

  it("loads OFF when the key was never stored (fresh + existing users)", async () => {
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve(null);
      return Promise.reject(new Error(`unexpected ${command}`));
    });
    await expect(loadOcrAutoRecognize()).resolves.toBe(false);
    expect(invokeMock).toHaveBeenCalledWith("store_get_setting", {
      key: OCR_AUTO_RECOGNIZE_KEY,
    });
  });

  it("loads a stored ON over the default", async () => {
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve("true");
      return Promise.reject(new Error(`unexpected ${command}`));
    });
    await expect(loadOcrAutoRecognize()).resolves.toBe(true);
  });

  it("persists under its own settings key, like the GPS switch", async () => {
    invokeMock.mockResolvedValue(undefined);
    await saveOcrAutoRecognize(true);
    await saveOcrAutoRecognize(false);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: OCR_AUTO_RECOGNIZE_KEY,
      value: "true",
    });
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: OCR_AUTO_RECOGNIZE_KEY,
      value: "false",
    });
  });
});

describe("T51 S7 shouldAutoOcr gate (setting ON + fast model installed)", () => {
  it("runs only when enabled and the fast model is installed", () => {
    expect(shouldAutoOcr({ enabled: true, fastInstalled: true })).toBe(true);
    expect(shouldAutoOcr({ enabled: true, fastInstalled: false })).toBe(false);
    expect(shouldAutoOcr({ enabled: false, fastInstalled: true })).toBe(false);
    expect(shouldAutoOcr({ enabled: false, fastInstalled: false })).toBe(false);
  });
});

describe("T51 S6 buildAutoOcrTarget (edited wins, else original)", () => {
  it("resolves the edited file over the original", () => {
    expect(
      buildAutoOcrTarget({
        targetId: "p1",
        kind: "page",
        files: [
          { role: "original", relPath: "pages/o.jpg" },
          { role: "edited", relPath: "pages/e.jpg" },
        ],
      }),
    ).toEqual({
      targetId: "p1",
      imagePath: "pages/e.jpg",
      kind: "page",
      model: "ocr-fast",
      source: "auto",
    });
  });

  it("falls back to the original without an edited file", () => {
    expect(
      buildAutoOcrTarget({
        targetId: "i9",
        kind: "photo",
        files: [{ role: "original", relPath: "photos/o.jpg" }],
      })?.imagePath,
    ).toBe("photos/o.jpg");
  });

  it("is null without any image (audio-only rows never enqueue)", () => {
    expect(
      buildAutoOcrTarget({ targetId: "a1", kind: "photo", files: [] }),
    ).toBeNull();
    expect(
      buildAutoOcrTarget({
        targetId: "a1",
        kind: "photo",
        files: [{ role: "audio", relPath: "a.aac" }],
      }),
    ).toBeNull();
  });
});

describe("T51 S6/S7 maybeEnqueueAutoOcr hook (fire and forget)", () => {
  function deps(overrides: Record<string, unknown> = {}) {
    return {
      loadEnabledFn: async () => true,
      listModelsFn: async () => [modelEntry({ status: "installed" })],
      enqueueFn: vi.fn(() => true),
      kickDrainFn: vi.fn(),
      ...overrides,
    };
  }

  it("enqueues {model ocr-fast, source auto} when ON and installed", async () => {
    const d = deps();
    const enqueued = await maybeEnqueueAutoOcr("p1", "pages/e.jpg", "page", d);
    expect(enqueued).toBe(true);
    expect(d.enqueueFn).toHaveBeenCalledWith({
      targetId: "p1",
      imagePath: "pages/e.jpg",
      kind: "page",
      model: "ocr-fast",
      source: "auto",
    });
    expect(d.kickDrainFn).toHaveBeenCalledTimes(1);
  });

  it("never enqueues when the setting is OFF (even with the model ready)", async () => {
    const d = deps({ loadEnabledFn: async () => false });
    await expect(maybeEnqueueAutoOcr("p1", "pages/e.jpg", "page", d)).resolves.toBe(
      false,
    );
    expect(d.enqueueFn).not.toHaveBeenCalled();
    expect(d.kickDrainFn).not.toHaveBeenCalled();
  });

  it("never enqueues when the fast model is missing", async () => {
    const d = deps({ listModelsFn: async () => [modelEntry({ status: "notInstalled" })] });
    await expect(maybeEnqueueAutoOcr("p1", "pages/e.jpg", "page", d)).resolves.toBe(
      false,
    );
    expect(d.enqueueFn).not.toHaveBeenCalled();
  });

  it("never throws: a failing bridge resolves false (capture never blocks)", async () => {
    const d = deps({ loadEnabledFn: async () => Promise.reject(new Error("no bridge")) });
    await expect(maybeEnqueueAutoOcr("p1", "pages/e.jpg", "page", d)).resolves.toBe(
      false,
    );
    const d2 = deps({ listModelsFn: async () => Promise.reject(new Error("down")) });
    await expect(maybeEnqueueAutoOcr("p1", "pages/e.jpg", "page", d2)).resolves.toBe(
      false,
    );
  });
});

describe("T51 S6 auto never overwrites good-model text", () => {
  it("skips saved text from the full model, re-runs fast or missing text", () => {
    expect(shouldSkipSavedText(savedText({ modelId: "ocr" }), "auto")).toBe(true);
    expect(shouldSkipSavedText(savedText({ modelId: OCR_FAST_MODEL_ID }), "auto")).toBe(
      false,
    );
    expect(shouldSkipSavedText(null, "auto")).toBe(false);
  });

  it("pins the fast catalog id to ocr-fast", () => {
    expect(OCR_FAST_MODEL_ID).toBe("ocr-fast");
    expect(OCR_MODEL_ID).toBe("ocr");
  });
});

describe("T51 S7 isFastOcrInstalled (like isOcrInstalled)", () => {
  it("is true only for a usable (installed) fast entry", () => {
    expect(isFastOcrInstalled([modelEntry({ status: "installed" })])).toBe(true);
    expect(isFastOcrInstalled([modelEntry({ status: "partial" })])).toBe(false);
    expect(isFastOcrInstalled([modelEntry({ status: "corrupt" })])).toBe(false);
    expect(isFastOcrInstalled([modelEntry({ status: "notInstalled" })])).toBe(false);
  });

  it("ignores the full model and an empty catalog", () => {
    expect(isFastOcrInstalled([])).toBe(false);
    expect(isFastOcrInstalled([modelEntry({ id: "ocr", status: "installed" })])).toBe(
      false,
    );
  });
});

describe("T51 S7 fast task label (modelTaskLabel)", () => {
  it("names text-recognition-fast in both languages", () => {
    expect(modelTaskLabel("text-recognition-fast", "es")).toBe(
      "Reconocimiento de texto rápido",
    );
    expect(modelTaskLabel("text-recognition-fast", "en")).toBe("Fast text recognition");
  });

  it("keeps the full-model label untouched", () => {
    expect(modelTaskLabel("text-recognition", "es")).toBe("Reconocimiento de texto");
    expect(modelTaskLabel("text-recognition", "en")).toBe("Text recognition");
  });
});

describe("T51 S7 fast-text note (OcrPanel shows either model)", () => {
  it("flags saved text from the fast model only", () => {
    expect(isAutoRecognizedText(savedText({ modelId: "ocr-fast" }))).toBe(true);
    expect(isAutoRecognizedText(savedText({ modelId: "ocr" }))).toBe(false);
    expect(isAutoRecognizedText(null)).toBe(false);
  });

  it("labels the setting and the fast note in both languages", () => {
    expect(es.ocrAutoLabel).toBe("Reconocer texto automáticamente");
    expect(en.ocrAutoLabel).toBe("Recognize text automatically");
    expect(es.ocrAutoHelp).not.toContain("ocr-fast");
    expect(en.ocrAutoHelp).not.toContain("ocr-fast");
    expect(es.ocrAutoHelp).toContain("Modelos");
    expect(en.ocrAutoHelp).toContain("Models");
    expect(es.ocrAutoFastNote).toBe("Reconocido automáticamente (modelo rápido)");
    expect(en.ocrAutoFastNote.trim().length).toBeGreaterThan(0);
    expect(en.ocrAutoFastNote).not.toBe(es.ocrAutoFastNote);
  });

  it("RED: user help never shows the internal id ocr-fast", () => {
    expect(es.ocrAutoHelp).not.toContain("ocr-fast");
    expect(en.ocrAutoHelp).not.toContain("ocr-fast");
    expect(es.ocrAutoHelp).toContain("modelo rápido");
    expect(en.ocrAutoHelp).toContain("fast model");
  });
});

describe("T51 S6/S7 shared singleton (manual/batch/auto never overlap)", () => {
  it("exposes one shared queue, idle by default", () => {
    expect(sharedOcrQueue).toBe(sharedOcrQueue);
    expect(sharedOcrQueue.isRunning).toBe(false);
  });

  it("drains an enqueued auto target through the fast model", async () => {
    invokeMock.mockImplementation((command: string, args?: Record<string, unknown>) => {
      if (command === "store_get_ocr_text") return Promise.resolve(null);
      if (command === "plugin:capture|recognize_text") {
        expect(args).toMatchObject({ model: "ocr-fast" });
        return Promise.resolve({
          text: "rápido",
          lines: [],
          width: 10,
          height: 10,
          modelId: "ocr-fast",
          modelVersion: "v1",
          modelSha256: "ff",
          ms: 3,
        });
      }
      if (command === "store_set_ocr_text") return Promise.resolve(undefined);
      return Promise.reject(new Error(`unexpected ${command}`));
    });
    sharedOcrQueue.enqueue({
      targetId: "auto-t1",
      imagePath: "pages/e.jpg",
      kind: "page",
      model: "ocr-fast",
      source: "auto",
    });
    const summary = await runSharedOcrQueue();
    expect(summary.recognized).toEqual(["auto-t1"]);
  });
});
