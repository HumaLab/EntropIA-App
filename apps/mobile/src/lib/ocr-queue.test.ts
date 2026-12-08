/**
 * T49 S7 OCR batch queue: order, single concurrency, skip rules,
 * cancel, per-item failure, dedupe, progress, wrapper model arg.
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { recognizeText, type OcrResult } from "./capture";
import { en, es } from "./i18n";
import {
  dedupeOcrTargets,
  OcrQueue,
  runOcrQueue,
  shouldSkipSavedText,
  type OcrQueueTarget,
} from "./ocr-queue";
import type { OcrText } from "./store";

beforeEach(() => {
  invokeMock.mockReset();
});

function ocrResult(overrides: Partial<OcrResult> = {}): OcrResult {
  return {
    text: "hola",
    lines: [],
    width: 10,
    height: 10,
    modelId: "ocr",
    modelVersion: "v1",
    modelSha256: "abc",
    ms: 5,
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

function target(overrides: Partial<OcrQueueTarget> = {}): OcrQueueTarget {
  return {
    targetId: "t1",
    imagePath: "/p1.jpg",
    kind: "page",
    model: "ocr",
    source: "batch",
    ...overrides,
  };
}

describe("recognizeText optional model (T49, parallel Kotlin)", () => {  it("passes model only when given (keeps the old shape when absent)", async () => {
    invokeMock.mockResolvedValueOnce(ocrResult());
    await recognizeText("/photos/page.jpg", { model: "ocr-fast" });
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|recognize_text", {
      path: "/photos/page.jpg",
      model: "ocr-fast",
    });

    invokeMock.mockResolvedValueOnce(ocrResult());
    await recognizeText("/photos/page.jpg");
    expect(invokeMock).toHaveBeenLastCalledWith("plugin:capture|recognize_text", {
      path: "/photos/page.jpg",
    });
  });
});

describe("dedupeOcrTargets (T49 same target once)", () => {
  it("keeps the latest occurrence per targetId", () => {
    const out = dedupeOcrTargets([
      target({ targetId: "a", imagePath: "/a.jpg" }),
      target({ targetId: "b", imagePath: "/b.jpg" }),
      target({ targetId: "a", imagePath: "/a2.jpg" }),
    ]);
    expect(out.map((t) => t.targetId)).toEqual(["a", "b"]);
    expect(out[0]?.imagePath).toBe("/a2.jpg");
  });
});

describe("shouldSkipSavedText (T49 batch + auto rules for T51)", () => {
  it("batch skips only good-model text (fast text upgrades)", () => {
    expect(shouldSkipSavedText(savedText({ modelId: "ocr" }), "batch")).toBe(true);
    expect(shouldSkipSavedText(savedText({ modelId: "ocr-fast" }), "batch")).toBe(false);
    expect(shouldSkipSavedText(null, "batch")).toBe(false);
  });

  it("auto never overwrites good-model text but replaces fast text", () => {
    expect(shouldSkipSavedText(savedText({ modelId: "ocr" }), "auto")).toBe(true);
    expect(shouldSkipSavedText(savedText({ modelId: "ocr-fast" }), "auto")).toBe(false);
    expect(shouldSkipSavedText(null, "auto")).toBe(false);
  });

  it("manual never skips (manual always replaces auto)", () => {
    expect(shouldSkipSavedText(savedText({ modelId: "ocr" }), "manual")).toBe(false);
    expect(shouldSkipSavedText(savedText({ modelId: "ocr-fast" }), "manual")).toBe(false);
    expect(shouldSkipSavedText(null, "manual")).toBe(false);
  });
});

describe("runOcrQueue order + single concurrency (T49 one at a time)", () => {
  it("recognizes in enqueue order", async () => {
    const order: string[] = [];
    const summary = await runOcrQueue(
      [
        target({ targetId: "a", imagePath: "/a.jpg" }),
        target({ targetId: "b", imagePath: "/b.jpg" }),
        target({ targetId: "c", imagePath: "/c.jpg" }),
      ],
      {
        getFn: async () => null,
        recognizeFn: async (path) => {
          order.push(path);
          return ocrResult({ text: `text ${path}` });
        },
        setFn: async () => {},
      },
    );
    expect(order).toEqual(["/a.jpg", "/b.jpg", "/c.jpg"]);
    expect(summary.recognized).toEqual(["a", "b", "c"]);
  });

  it("never runs two recognitions concurrently", async () => {
    let active = 0;
    let peak = 0;
    const summary = await runOcrQueue(
      [
        target({ targetId: "a", imagePath: "/a.jpg" }),
        target({ targetId: "b", imagePath: "/b.jpg" }),
        target({ targetId: "c", imagePath: "/c.jpg" }),
        target({ targetId: "d", imagePath: "/d.jpg" }),
      ],
      {
        getFn: async () => null,
        recognizeFn: async () => {
          active += 1;
          peak = Math.max(peak, active);
          await new Promise((resolve) => setTimeout(resolve, 5));
          active -= 1;
          return ocrResult();
        },
        setFn: async () => {},
      },
    );
    expect(peak).toBe(1);
    expect(summary.done).toBe(4);
  });
});

describe("runOcrQueue skips, failures, cancel, progress (T49)", () => {
  it("batch skips targets that already have text (resumable)", async () => {
    const recognized: string[] = [];
    const summary = await runOcrQueue([target({ targetId: "a" }), target({ targetId: "b" })], {
      getFn: async (id) => (id === "a" ? savedText({ targetId: "a" }) : null),
      recognizeFn: async (path) => {
        recognized.push(path);
        return ocrResult();
      },
      setFn: async () => {},
    });
    expect(summary.skipped).toEqual(["a"]);
    expect(summary.recognized).toEqual(["b"]);
    expect(recognized).toEqual(["/p1.jpg"]);
  });

  it("a per-item failure does not stop the queue", async () => {
    const summary = await runOcrQueue(
      [
        target({ targetId: "a", imagePath: "/a.jpg" }),
        target({ targetId: "b", imagePath: "/b.jpg" }),
      ],
      {
        getFn: async () => null,
        recognizeFn: async (path) => {
          if (path === "/a.jpg") throw new Error("boom");
          return ocrResult();
        },
        setFn: async () => {},
      },
    );
    expect(summary.failed).toHaveLength(1);
    expect(summary.failed[0]?.targetId).toBe("a");
    expect(summary.recognized).toEqual(["b"]);
    expect(summary.done).toBe(2);
  });

  it("dedupes the same target before running", async () => {
    let calls = 0;
    const summary = await runOcrQueue(
      [target({ targetId: "a" }), target({ targetId: "a", imagePath: "/other.jpg" })],
      {
        getFn: async () => null,
        recognizeFn: async () => {
          calls += 1;
          return ocrResult();
        },
        setFn: async () => {},
      },
    );
    expect(calls).toBe(1);
    expect(summary.total).toBe(1);
    expect(summary.recognized).toEqual(["a"]);
  });

  it("cancel stops after the current item", async () => {
    const queue = new OcrQueue({
      getFn: async () => null,
      recognizeFn: async () => {
        await new Promise((resolve) => setTimeout(resolve, 5));
        return ocrResult();
      },
      setFn: async () => {},
    });
    queue.enqueue(target({ targetId: "a" }));
    queue.enqueue(target({ targetId: "b" }));
    queue.enqueue(target({ targetId: "c" }));
    const running = queue.run();
    queue.cancel();
    const summary = await running;
    expect(summary.cancelled).toBe(true);
    // The in-flight first item finishes; the rest never start.
    expect(summary.done).toBe(1);
    expect(summary.total).toBe(3);
  });

  it("reports done/total/current/failed progress", async () => {
    const seen: { done: number; total: number; failed: number; current: string | null }[] = [];
    const summary = await runOcrQueue(
      [target({ targetId: "a" }), target({ targetId: "b" })],
      {
        getFn: async () => null,
        recognizeFn: async () => ocrResult(),
        setFn: async () => {},
        onProgress: (p) =>
          seen.push({
            done: p.done,
            total: p.total,
            failed: p.failed,
            current: p.current?.targetId ?? null,
          }),
      },
    );
    expect(summary.total).toBe(2);
    expect(seen.length).toBeGreaterThan(0);
    expect(seen[0]?.total).toBe(2);
    const last = seen[seen.length - 1];
    expect(last?.done).toBe(2);
    expect(last?.current).toBeNull();
    expect(last?.failed).toBe(0);
  });

  it("saves with the recognized provenance", async () => {
    const saved: { targetId: string; modelId: string }[] = [];
    await runOcrQueue([target({ targetId: "a" })], {
      getFn: async () => null,
      recognizeFn: async () => ocrResult({ modelId: "ocr", modelVersion: "v9" }),
      setFn: async (targetId, _text, modelId) => {
        saved.push({ targetId, modelId });
      },
    });
    expect(saved).toEqual([{ targetId: "a", modelId: "ocr" }]);
  });
});

describe("batch OCR strings (T49 S7 es/en)", () => {
  it("labels the batch action in both languages", () => {
    expect(es.batchOcrAction).toBe("Reconocer texto del lote");
    expect(en.batchOcrAction).toBe("Recognize text in batch");
  });

  it("joins progress as n de m / n of m", () => {
    expect(es.batchOcrOf).toBe("de");
    expect(en.batchOcrOf).toBe("of");
  });

  it("names the summary counts in both languages", () => {
    expect(es.batchOcrRecognized).toBe("Reconocidos");
    expect(en.batchOcrRecognized).toBe("Recognized");
    expect(es.batchOcrSkipped).toBe("Omitidos");
    expect(en.batchOcrSkipped).toBe("Skipped");
    expect(es.batchOcrFailed).toBe("Fallidos");
    expect(en.batchOcrFailed).toBe("Failed");
  });

  it("explains an empty batch in both languages", () => {
    expect(es.batchOcrEmpty).toContain("No hay");
    expect(en.batchOcrEmpty).toContain("No pages");
  });
});

describe("W2 S6/S7 batch upgrades fast text (RED: batch skips only ocr)", () => {
  it("batch skips good-model text but re-runs fast text", () => {
    expect(shouldSkipSavedText(savedText({ modelId: "ocr" }), "batch")).toBe(true);
    expect(shouldSkipSavedText(savedText({ modelId: "ocr-fast" }), "batch")).toBe(false);
    expect(shouldSkipSavedText(null, "batch")).toBe(false);
  });
});

describe("dedupe keeps latest image (RED: edit after capture wins)", () => {
  it("dedupeOcrTargets keeps the latest imagePath for a repeated target", () => {
    const out = dedupeOcrTargets([
      target({ targetId: "a", imagePath: "/old.jpg" }),
      target({ targetId: "a", imagePath: "/new.jpg" }),
    ]);
    expect(out).toHaveLength(1);
    expect(out[0]?.imagePath).toBe("/new.jpg");
  });

  it("enqueueing the same target updates the pending imagePath", async () => {
    const queue = new OcrQueue({
      getFn: async () => null,
      recognizeFn: async (path) => ocrResult({ text: path }),
      setFn: async () => {},
    });
    queue.enqueue(target({ targetId: "a", imagePath: "/old.jpg" }));
    queue.enqueue(target({ targetId: "a", imagePath: "/new.jpg" }));
    expect(queue.size).toBe(1);
    expect(queue.queued[0]?.imagePath).toBe("/new.jpg");
  });
});

describe("B1 S6 auto never overwrites a manual save mid-flight (RED)", () => {
  it("manual ocr text landing during auto recognizeFn is not overwritten", async () => {
    const box: { stored: OcrText | null } = { stored: null };
    const summary = await runOcrQueue(
      [target({ targetId: "a", imagePath: "/a.jpg", model: "ocr-fast", source: "auto" })],
      {
        getFn: async () => box.stored,
        recognizeFn: async () => {
          box.stored = savedText({ targetId: "a", modelId: "ocr", text: "manual" });
          return ocrResult({ text: "auto", modelId: "ocr-fast" });
        },
        setFn: async (targetId, text, modelId, modelVersion, modelSha256, opts) => {
          const keep = (opts as { keepModelId?: string } | undefined)?.keepModelId;
          if (keep != null && box.stored?.modelId === keep) return false;
          box.stored = savedText({ targetId, text, modelId });
          return true;
        },
      },
    );
    expect(box.stored?.text).toBe("manual");
    expect(box.stored?.modelId).toBe("ocr");
    expect(summary.skipped).toEqual(["a"]);
    expect(summary.recognized).toEqual([]);
  });
});

describe("W1 S7 queue emits per-item results (RED: subscriber for batch)", () => {
  it("notifies subscribers for each finished target", async () => {
    const queue = new OcrQueue({
      getFn: async () => null,
      recognizeFn: async () => ocrResult(),
      setFn: async () => true as unknown as void,
    });
    const seen: string[] = [];
    const unsub = (queue as unknown as { subscribe: (fn: (e: { targetId: string }) => void) => () => void }).subscribe((e) => {
      seen.push(e.targetId);
    });
    queue.enqueue(target({ targetId: "a" }));
    queue.enqueue(target({ targetId: "b" }));
    await queue.run();
    unsub();
    expect(seen.sort()).toEqual(["a", "b"]);
  });

  it("accumulates wanted ids across runs (batch progress survives a drain run)", async () => {
    const queue = new OcrQueue({
      getFn: async () => null,
      recognizeFn: async () => ocrResult(),
      setFn: async () => true as unknown as void,
    });
    const wanted = new Set(["a", "b"]);
    const seen = new Set<string>();
    queue.subscribe((e) => {
      if (wanted.has(e.targetId)) seen.add(e.targetId);
    });
    queue.enqueue(target({ targetId: "a" }));
    await queue.run();
    queue.enqueue(target({ targetId: "b" }));
    await queue.run();
    expect([...seen].sort()).toEqual(["a", "b"]);
  });
});

describe("queue written===false maps to skipped (verifier regression)", () => {
  it("auto with getFn null and setFn false (keepModelId ocr) skips without recognizing", async () => {
    const events: { targetId: string; kind: string }[] = [];
    const queue = new OcrQueue({
      getFn: async () => null,
      recognizeFn: async () => ocrResult({ modelId: "ocr-fast" }),
      setFn: async (_targetId, _text, _modelId, _modelVersion, _modelSha256, opts) => {
        expect((opts as { keepModelId?: string } | undefined)?.keepModelId).toBe("ocr");
        return false;
      },
    });
    queue.subscribe((e) => {
      events.push(e as { targetId: string; kind: string });
    });
    queue.enqueue(target({ targetId: "a", imagePath: "/a.jpg", model: "ocr-fast", source: "auto" }));
    const summary = await queue.run();
    expect(summary.skipped).toEqual(["a"]);
    expect(summary.recognized).toEqual([]);
    expect(events).toEqual([{ targetId: "a", kind: "skipped" }]);
  });
});

describe("W-a S6/S7 targeted batch cancel (RED: only its own work)", () => {
  it("cancelling the batch while waiting on a drain run drops only batch work", async () => {
    const recognizedPaths: string[] = [];
    const setCalls: string[] = [];
    let releaseAuto!: (v: OcrResult) => void;
    const autoGate = new Promise<OcrResult>((resolve) => {
      releaseAuto = resolve;
    });
    const queue = new OcrQueue({
      getFn: async () => null,
      recognizeFn: async (path) => {
        recognizedPaths.push(path);
        if (path === "/auto.jpg") return autoGate;
        await new Promise((r) => setTimeout(r, 5));
        return ocrResult({ text: `text ${path}` });
      },
      setFn: async (targetId) => {
        setCalls.push(targetId);
      },
    });
    const events: { targetId: string; kind: string }[] = [];
    queue.subscribe((e) => {
      events.push(e as { targetId: string; kind: string });
    });
    // A drain run holds an auto target (deferred). The batch arrives
    // while the drain owns the queue, then Cancel targets only batch ids.
    queue.enqueue(
      target({ targetId: "auto", imagePath: "/auto.jpg", model: "ocr-fast", source: "auto" }),
    );
    const drain = queue.run();
    await new Promise((r) => setTimeout(r, 5));
    expect(recognizedPaths).toEqual(["/auto.jpg"]);
    queue.enqueue(target({ targetId: "b1", imagePath: "/b1.jpg" }));
    queue.enqueue(target({ targetId: "b2", imagePath: "/b2.jpg" }));
    (queue as unknown as { cancel: (ids?: string[]) => void }).cancel(["b1", "b2"]);
    // The batch pending targets are gone; the auto target is untouched.
    expect(queue.queued.map((t) => t.targetId)).not.toContain("b1");
    expect(queue.queued.map((t) => t.targetId)).not.toContain("b2");
    releaseAuto(ocrResult({ text: "auto", modelId: "ocr-fast" }));
    const drainSummary = await drain;
    expect(drainSummary.recognized).toEqual(["auto"]);
    expect(recognizedPaths).not.toContain("/b1.jpg");
    expect(recognizedPaths).not.toContain("/b2.jpg");
    expect(setCalls).not.toContain("b1");
    expect(setCalls).not.toContain("b2");
    // The batch exits with its ids counted as cancelled.
    const cancelledIds = events
      .filter((e) => e.kind === "cancelled")
      .map((e) => e.targetId)
      .sort();
    expect(cancelledIds).toEqual(["b1", "b2"]);
    const drainCancelled = (
      drainSummary as unknown as { cancelledIds?: string[] }
    ).cancelledIds?.slice().sort() ?? [];
    expect(drainCancelled).toEqual(["b1", "b2"]);
    // A later batch run sees nothing left for it and stays silent.
    const batchSummary = await queue.run();
    expect(recognizedPaths).not.toContain("/b1.jpg");
    expect(recognizedPaths).not.toContain("/b2.jpg");
    expect(batchSummary.recognized).toEqual([]);
  });
});

describe("partial results (T52 S4/S7 truncated pass-through)", () => {
  it("saves partial text as usual and lists the target as truncated", async () => {
    const saved: { targetId: string; text: string }[] = [];
    const summary = await runOcrQueue([target({ targetId: "a" })], {
      getFn: async () => null,
      recognizeFn: async () => ocrResult({ text: "parcial", truncated: true }),
      setFn: async (targetId, text) => {
        saved.push({ targetId, text });
      },
    });
    // No behavior change: the partial text saves exactly like a whole page.
    expect(saved).toEqual([{ targetId: "a", text: "parcial" }]);
    expect(summary.recognized).toEqual(["a"]);
    expect(summary.truncated).toEqual(["a"]);
  });

  it("leaves whole pages out of the truncated list", async () => {
    const summary = await runOcrQueue(
      [target({ targetId: "a" }), target({ targetId: "b", imagePath: "/p2.jpg" })],
      {
        getFn: async () => null,
        recognizeFn: async (path) =>
          path === "/p1.jpg" ? ocrResult({ truncated: true }) : ocrResult(),
        setFn: async () => {},
      },
    );
    expect(summary.recognized).toEqual(["a", "b"]);
    expect(summary.truncated).toEqual(["a"]);
  });
});

describe("empty truncated results never overwrite saved text (verifier: budget exhausted)", () => {
  it("does not save an empty truncated result and counts it as failed", async () => {
    let setCalls = 0;
    const summary = await runOcrQueue([target({ targetId: "a" })], {
      // Fast saved text: the batch re-runs (upgrades) instead of skipping,
      // so the empty truncated result reaches the save guard.
      getFn: async () => savedText({ targetId: "a", text: "viejo", modelId: "ocr-fast" }),
      recognizeFn: async () => ocrResult({ text: "", lines: [], truncated: true }),
      setFn: async () => {
        setCalls += 1;
      },
    });
    expect(setCalls).toBe(0);
    expect(summary.recognized).toEqual([]);
    expect(summary.failed.map((f) => f.targetId)).toEqual(["a"]);
    expect(String(summary.failed[0]?.error)).toMatch(/truncat|parcial|vacio|empty|kept|conserv/i);
  });

  it("fails an empty truncated result even with no saved text", async () => {
    let setCalls = 0;
    const summary = await runOcrQueue([target({ targetId: "a" })], {
      getFn: async () => null,
      recognizeFn: async () => ocrResult({ text: "   ", lines: [], truncated: true }),
      setFn: async () => {
        setCalls += 1;
      },
    });
    expect(setCalls).toBe(0);
    expect(summary.recognized).toEqual([]);
    expect(summary.failed).toHaveLength(1);
  });

  it("still saves a non-empty truncated result", async () => {
    const saved: { targetId: string; text: string }[] = [];
    const summary = await runOcrQueue([target({ targetId: "a" })], {
      getFn: async () => savedText({ targetId: "a", text: "viejo", modelId: "ocr-fast" }),
      recognizeFn: async () => ocrResult({ text: "parcial", truncated: true }),
      setFn: async (targetId, text) => {
        saved.push({ targetId, text });
      },
    });
    expect(saved).toEqual([{ targetId: "a", text: "parcial" }]);
    expect(summary.recognized).toEqual(["a"]);
    expect(summary.truncated).toEqual(["a"]);
    expect(summary.failed).toEqual([]);
  });
});
