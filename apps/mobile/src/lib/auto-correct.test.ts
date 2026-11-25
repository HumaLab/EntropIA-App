/**
 * S9d automatic correction after capture (background job + apply flow).
 *
 * After each capture is registered, the UI enqueues a background job
 * that computes the params natively (`auto_correct`) and applies them
 * through the SAME path as the editor autosave: `edit_photo` from the
 * ORIGINAL file, then `addEdited`/`registerFile` plus `setEditState`,
 * so the editor opens with those params and «Restablecer» undoes them.
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
  convertFileSrc: (path: string) => `asset://${path}`,
}));

import {
  autoCorrectStatuses,
  autoCorrectResultToEditParams,
  cancelAutoCorrectFor,
  clearAutoCorrectFor,
  enqueueAutoCorrect,
  hasAutoCorrection,
  type AutoCorrectDeps,
  type AutoCorrectTarget,
  type NativeAutoCorrect,
} from "./auto-correct";
import type { EditOptions, EditedPhoto } from "./capture";
import type { AutoCorrectSettings } from "./settings";

const pageTarget: AutoCorrectTarget = { kind: "document", pageId: "page-1" };

function nativeQuad() {
  return {
    quad: {
      topLeft: { x: 0.2, y: 0.15 },
      topRight: { x: 0.82, y: 0.22 },
      bottomRight: { x: 0.75, y: 0.88 },
      bottomLeft: { x: 0.12, y: 0.8 },
    },
    straightenDegrees: -3.5,
    crop: null,
    confidence: 0.87,
  };
}

function emptyNative() {
  return { quad: null, straightenDegrees: 0, crop: null, confidence: 0 };
}

interface FlowSpies {
  correctFn: (path: string, jobKey: string) => Promise<NativeAutoCorrect>;
  editFn: (src: string, options: EditOptions, gps: boolean) => Promise<EditedPhoto>;
  persistEdited: (target: AutoCorrectTarget, editedPath: string) => Promise<void>;
  saveParams: (targetId: string, json: string) => Promise<void>;
  cancelFn: (jobKey: string) => Promise<void>;
  log: (message: string) => void;
}

function flowDeps(
  overrides: Partial<{
    correctFn: FlowSpies["correctFn"];
    editFn: FlowSpies["editFn"];
    persistEdited: FlowSpies["persistEdited"];
    saveParams: FlowSpies["saveParams"];
    cancelFn: FlowSpies["cancelFn"];
    log: FlowSpies["log"];
    settings: AutoCorrectSettings;
  }> = {},
): { deps: AutoCorrectDeps; spies: Record<keyof FlowSpies, ReturnType<typeof vi.fn>> } {
  const correctFn = vi.fn(overrides.correctFn ?? (async () => nativeQuad()));
  const editFn = vi.fn(
    overrides.editFn ??
      (async (src: string, _options: EditOptions, _gps: boolean): Promise<EditedPhoto> => ({
        path: `${src}.edited.jpg`,
        width: 100,
        height: 100,
        bytes: 10,
      })),
  );
  const persistEdited = vi.fn(overrides.persistEdited ?? (async () => {}));
  const saveParams = vi.fn(overrides.saveParams ?? (async () => {}));
  const cancelFn = vi.fn(overrides.cancelFn ?? (async () => {}));
  const log = vi.fn(overrides.log ?? ((_message: string) => {}));
  const settings = overrides.settings ?? { documents: true, photos: false };
  return {
    deps: {
      loadSettings: async () => settings,
      correctFn,
      editFn,
      loadGps: async () => false,
      persistEdited,
      saveParams,
      cancelFn,
      log,
    },
    spies: { correctFn, editFn, persistEdited, saveParams, cancelFn, log },
  };
}

beforeEach(() => {
  invokeMock.mockReset();
  autoCorrectStatuses.clear();
});

describe("hasAutoCorrection (S9d)", () => {
  it("is true for a quad, a trim crop, or a sharp straightening", () => {
    expect(hasAutoCorrection(nativeQuad())).toBe(true);
    expect(
      hasAutoCorrection({
        quad: null,
        straightenDegrees: 0,
        crop: { x: 0.02, y: 0, width: 0.96, height: 1 },
        confidence: 0,
      }),
    ).toBe(true);
    expect(hasAutoCorrection({ quad: null, straightenDegrees: 1, crop: null, confidence: 0 })).toBe(
      true,
    );
  });

  it("is false for an empty native result", () => {
    expect(hasAutoCorrection(emptyNative())).toBe(false);
    // Below half a degree the correction would be noise.
    expect(hasAutoCorrection({ quad: null, straightenDegrees: 0.2, crop: null, confidence: 0 })).toBe(
      false,
    );
  });
});

describe("autoCorrectResultToEditParams (S9d)", () => {
  it("maps a quad to perspective params with the straightening", () => {
    const params = autoCorrectResultToEditParams(nativeQuad());
    expect(params.mode).toBe("perspective");
    expect(params.straighten).toBe(-3.5);
    expect(params.quarterTurns).toBe(0);
    expect(params.filter).toBe("original");
    expect(params.quad[0]).toEqual({ x: 0.2, y: 0.15 });
    expect(params.quad[2]).toEqual({ x: 0.75, y: 0.88 });
  });

  it("maps a trim-only result to a rectangle crop", () => {
    const params = autoCorrectResultToEditParams({
      quad: null,
      straightenDegrees: 0,
      crop: { x: 0.02, y: 0, width: 0.96, height: 1 },
      confidence: 0,
    });
    expect(params.mode).toBe("rectangle");
    expect(params.useCrop).toBe(true);
    expect(params.crop.x).toBeCloseTo(0.02, 6);
    expect(params.crop.width).toBeCloseTo(0.96, 6);
  });

  it("never rotates a quarter turn and never picks a filter", () => {
    const params = autoCorrectResultToEditParams(nativeQuad());
    expect(params.quarterTurns).toBe(0);
    expect(params.filter).toBe("original");
  });
});

describe("enqueueAutoCorrect apply flow (S9d)", () => {
  it("applies auto params once from the ORIGINAL through the editor path", async () => {
    const { deps, spies } = flowDeps();
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    // Native compute runs on the original with the page as job key.
    expect(spies.correctFn).toHaveBeenCalledTimes(1);
    expect(spies.correctFn).toHaveBeenCalledWith("/data/p.jpg", "page-1");
    // The edit runs ONCE, from the ORIGINAL file (never re-edits).
    expect(spies.editFn).toHaveBeenCalledTimes(1);
    const [src, options] = spies.editFn.mock.calls[0] as [string, EditOptions];
    expect(src).toBe("/data/p.jpg");
    expect(options.rotationDegrees).toBe(0);
    expect(options.straightenDegrees).toBe(-3.5);
    expect(options.quad?.topLeft).toEqual({ x: 0.2, y: 0.15 });
    // Same path as the editor autosave: edited row + stored params.
    expect(spies.persistEdited).toHaveBeenCalledTimes(1);
    expect(spies.persistEdited).toHaveBeenCalledWith(pageTarget, "/data/p.jpg.edited.jpg");
    expect(spies.saveParams).toHaveBeenCalledTimes(1);
    const [targetId, json] = spies.saveParams.mock.calls[0] as [string, string];
    expect(targetId).toBe("page-1");
    const stored = JSON.parse(json) as { mode: string; straighten: number };
    expect(stored.mode).toBe("perspective");
    expect(stored.straighten).toBe(-3.5);
    // UI chip: the correction landed.
    expect(autoCorrectStatuses.get("page-1")).toBe("done");
  });

  it("shows the working chip while the native job runs", async () => {
    let release!: (value: ReturnType<typeof nativeQuad>) => void;
    const gate = new Promise<ReturnType<typeof nativeQuad>>((resolve) => {
      release = resolve;
    });
    const { deps } = flowDeps({ correctFn: vi.fn(() => gate) });
    const pending = enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    await Promise.resolve();
    expect(autoCorrectStatuses.get("page-1")).toBe("working");
    release(nativeQuad());
    await pending;
    expect(autoCorrectStatuses.get("page-1")).toBe("done");
  });

  it("does nothing when the setting is off for the kind", async () => {
    const { deps, spies } = flowDeps({ settings: { documents: false, photos: false } });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.correctFn).not.toHaveBeenCalled();
    expect(spies.editFn).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
  });

  it("photos stay off by default while documents stay on", async () => {
    const { deps, spies } = flowDeps();
    const photoTarget: AutoCorrectTarget = { kind: "photo", itemId: "item-9" };
    await enqueueAutoCorrect("/data/f.jpg", photoTarget, deps);
    expect(spies.correctFn).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("item-9")).toBe(false);
  });

  it("leaves the original quietly when the native job fails", async () => {
    const { deps, spies } = flowDeps({
      correctFn: vi.fn(async () => {
        throw new Error("No se pudo leer la foto");
      }),
    });
    await expect(enqueueAutoCorrect("/data/p.jpg", pageTarget, deps)).resolves.toBeUndefined();
    expect(spies.editFn).not.toHaveBeenCalled();
    expect(spies.persistEdited).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
  });

  it("applies nothing when the native result carries no correction", async () => {
    const { deps, spies } = flowDeps({ correctFn: vi.fn(async () => emptyNative()) });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.editFn).not.toHaveBeenCalled();
    expect(spies.saveParams).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
  });

  it("deleting the page cancels a pending job: the late result never applies", async () => {
    let release!: (value: ReturnType<typeof nativeQuad>) => void;
    const gate = new Promise<ReturnType<typeof nativeQuad>>((resolve) => {
      release = resolve;
    });
    const { deps, spies } = flowDeps({ correctFn: vi.fn(() => gate) });
    const pending = enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    await Promise.resolve();
    expect(autoCorrectStatuses.get("page-1")).toBe("working");
    cancelAutoCorrectFor("page-1", { cancelFn: deps.cancelFn });
    expect(spies.cancelFn).toHaveBeenCalledWith("page-1");
    release(nativeQuad());
    await pending;
    // The cancelled page never gets an edited file or stored params.
    expect(spies.editFn).not.toHaveBeenCalled();
    expect(spies.persistEdited).not.toHaveBeenCalled();
    expect(spies.saveParams).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
  });

  it("a newer job for the same target wins over a stale one", async () => {
    const releases: Array<(value: ReturnType<typeof nativeQuad>) => void> = [];
    const gate = () =>
      new Promise<ReturnType<typeof nativeQuad>>((resolve) => {
        releases.push(resolve);
      });
    const { deps, spies } = flowDeps({ correctFn: vi.fn(gate) });
    const first = enqueueAutoCorrect("/data/a.jpg", pageTarget, deps);
    const second = enqueueAutoCorrect("/data/b.jpg", pageTarget, deps);
    for (let i = 0; i < 50 && releases.length < 2; i++) {
      await Promise.resolve();
    }
    expect(releases).toHaveLength(2);
    releases[0](nativeQuad());
    releases[1](nativeQuad());
    await Promise.all([first, second]);
    // Only the latest job applies; the stale one is dropped silently.
    expect(spies.editFn).toHaveBeenCalledTimes(1);
    expect(spies.editFn.mock.calls[0][0]).toBe("/data/b.jpg");
  });
});

describe("clearAutoCorrectFor (S9d)", () => {
  it("drops the chip when the editor opens", async () => {
    const { deps } = flowDeps();
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(autoCorrectStatuses.get("page-1")).toBe("done");
    clearAutoCorrectFor("page-1");
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
  });
});

describe("enqueueAutoCorrect diagnostics (R9 field log)", () => {
  it("logs the enqueue, the native result and the applied edit", async () => {
    const { deps, spies } = flowDeps();
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    const lines = spies.log.mock.calls.map((call) => String(call[0]));
    expect(lines.some((line) => line.includes("enqueue") && line.includes("page-1"))).toBe(true);
    expect(lines.some((line) => line.includes("applied") && line.includes("/data/p.jpg.edited.jpg"))).toBe(true);
  });

  it("logs the skipped setting without calling the native job", async () => {
    const { deps, spies } = flowDeps({ settings: { documents: false, photos: false } });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.correctFn).not.toHaveBeenCalled();
    const lines = spies.log.mock.calls.map((call) => String(call[0]));
    expect(lines.some((line) => line.includes("skipped-setting") && line.includes("document"))).toBe(true);
  });

  it("logs a none decision when the native result carries no correction", async () => {
    const { deps, spies } = flowDeps({ correctFn: vi.fn(async () => emptyNative()) });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.editFn).not.toHaveBeenCalled();
    const lines = spies.log.mock.calls.map((call) => String(call[0]));
    expect(lines.some((line) => line.includes("none"))).toBe(true);
  });

  it("logs a none decision when the native job fails", async () => {
    const { deps, spies } = flowDeps({
      correctFn: vi.fn(async () => {
        throw new Error("No se pudo leer la foto");
      }),
    });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    const lines = spies.log.mock.calls.map((call) => String(call[0]));
    expect(lines.some((line) => line.includes("none") && line.includes("failed"))).toBe(true);
  });
});
