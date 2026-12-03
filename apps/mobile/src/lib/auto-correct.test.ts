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
  autoCorrectRefreshAction,
  autoCorrectStatuses,
  autoCorrectResultToEditParams,
  AUTO_CORRECT_REPAIR_DONE_KEY,
  cancelAutoCorrectFor,
  clearAutoCorrectFor,
  enqueueAutoCorrect,
  hasAutoCorrection,
  isRepairableBogusAutoTrim,
  isTrimOnlyEdit,
  needsReplaceConfirm,
  onAutoCorrectDone,
  repairBogusAutoTrims,
  withCornerProvenance,
  withOrientationProvenance,
  withStraightenProvenance,
  STRAIGHTEN_METHOD_PROJECTION_FINE,
  CORNER_MODEL_VERSION,
  CORNER_POLICY_HULL_AGREEMENT,
  CORNER_POLICY_THRESHOLDS,
  CORNER_POLICY_RESCUE,
  CORNER_RESCUE_THRESHOLDS,
  type AutoCorrectDeps,
  type AutoCorrectDoneEvent,
  type AutoCorrectTarget,
  type CornerProvenance,
  type NativeAutoCorrect,
  type StraightenProvenance,
  type OrientationProvenance,
  type RepairDeps,
} from "./auto-correct";
import { emptyEditParams, serializeEditParams } from "./edit-params";
import type { EditOptions, EditedPhoto, MlOrientationRequest } from "./capture";
import type { AutoCorrectSettings, MlSettings } from "./settings";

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
    rotationDegrees: 0,
    orientationConfidence: 0,
  };
}

function emptyNative() {
  return {
    quad: null,
    straightenDegrees: 0,
    crop: null,
    confidence: 0,
    rotationDegrees: 0,
    orientationConfidence: 0,
  };
}

interface FlowSpies {
  correctFn: (path: string, jobKey: string, ml?: MlOrientationRequest) => Promise<NativeAutoCorrect>;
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
    ml: MlSettings;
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
  const ml = overrides.ml ?? { mode: "classic", docOrientation: true, pageCorners: true, cropLevel: 3, flattenAuto: true };
  return {
    deps: {
      loadSettings: async () => settings,
      loadMlSettings: async () => ml,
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
  it("is true for a quad, a significant trim crop, or a sharp straightening", () => {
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

  it("R9d: a quarter-turn rotation alone is a correction", () => {
    expect(
      hasAutoCorrection({ quad: null, straightenDegrees: 0, crop: null, confidence: 0, rotationDegrees: 90 }),
    ).toBe(true);
    expect(
      hasAutoCorrection({ quad: null, straightenDegrees: 0, crop: null, confidence: 0, rotationDegrees: 270 }),
    ).toBe(true);
  });

  it("R9b: a sub-percent trim sliver is noise, not a correction", () => {
    // Removes ~1 % of the frame: below the significance floor.
    expect(
      hasAutoCorrection({
        quad: null,
        straightenDegrees: 0,
        crop: { x: 0.01, y: 0, width: 0.99, height: 1 },
        confidence: 0,
      }),
    ).toBe(false);
    // A full-frame crop removes nothing at all.
    expect(
      hasAutoCorrection({
        quad: null,
        straightenDegrees: 0,
        crop: { x: 0, y: 0, width: 1, height: 1 },
        confidence: 0,
      }),
    ).toBe(false);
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

  it("never picks a filter", () => {
    const params = autoCorrectResultToEditParams(nativeQuad());
    expect(params.filter).toBe("original");
  });

  it("R9d: maps a quarter-turn rotation to quarterTurns", () => {
    expect(autoCorrectResultToEditParams({ ...nativeQuad(), rotationDegrees: 90 }).quarterTurns).toBe(
      1,
    );
    expect(autoCorrectResultToEditParams({ ...nativeQuad(), rotationDegrees: 180 }).quarterTurns).toBe(
      2,
    );
    expect(autoCorrectResultToEditParams({ ...nativeQuad(), rotationDegrees: 270 }).quarterTurns).toBe(
      3,
    );
    expect(autoCorrectResultToEditParams({ ...nativeQuad(), rotationDegrees: 0 }).quarterTurns).toBe(0);
  });

  it("R9b: marks every auto result so the repair can tell it from a manual crop", () => {
    expect(autoCorrectResultToEditParams(nativeQuad()).auto).toBe(true);
    expect(
      autoCorrectResultToEditParams({
        quad: null,
        straightenDegrees: 0,
        crop: { x: 0.02, y: 0, width: 0.96, height: 1 },
        confidence: 0,
      }).auto,
    ).toBe(true);
    expect(autoCorrectResultToEditParams(emptyNative()).auto).toBe(true);
  });
});

describe("enqueueAutoCorrect apply flow (S9d)", () => {
  it("applies auto params once from the ORIGINAL through the editor path", async () => {
    const { deps, spies } = flowDeps();
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    // Native compute runs on the original with the page as job key.
    expect(spies.correctFn).toHaveBeenCalledTimes(1);
    expect(spies.correctFn).toHaveBeenCalledWith("/data/p.jpg", "page-1", {
      mode: "classic",
      docOrientation: true,
      pageCorners: true,
      cropLevel: 3,
      flattenAuto: true,
    });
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

  it("T34 S7: a settings load failure stays OFF (never corrects on a fresh install)", async () => {
    const { deps, spies } = flowDeps({});
    const failing = {
      ...deps,
      loadSettings: async (): Promise<AutoCorrectSettings> => {
        throw new Error("no bridge");
      },
    };
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, failing);
    expect(spies.correctFn).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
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

describe("R9e manual re-run (Corregir automáticamente)", () => {
  it("needsReplaceConfirm stays silent without an edited file", () => {
    expect(needsReplaceConfirm(null, false)).toBe(false);
    expect(needsReplaceConfirm(serializeEditParams(emptyEditParams()), false)).toBe(false);
  });

  it("needsReplaceConfirm stays silent over an auto edit", () => {
    const auto = serializeEditParams({ ...emptyEditParams(), auto: true });
    expect(needsReplaceConfirm(auto, true)).toBe(false);
  });

  it("needsReplaceConfirm asks over a manual edit", () => {
    const manual = serializeEditParams({ ...emptyEditParams(), auto: false });
    expect(needsReplaceConfirm(manual, true)).toBe(true);
  });

  it("needsReplaceConfirm asks over a legacy edit without stored params", () => {
    expect(needsReplaceConfirm(null, true)).toBe(true);
  });

  it("manual re-run bypasses the Documents toggle", async () => {
    const { deps, spies } = flowDeps({ settings: { documents: false, photos: false } });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, { ...deps, manual: true });
    expect(spies.correctFn).toHaveBeenCalledTimes(1);
    expect(spies.editFn).toHaveBeenCalledTimes(1);
    expect(autoCorrectStatuses.get("page-1")).toBe("done");
  });

  it("manual re-run bypasses the Photos toggle", async () => {
    const { deps, spies } = flowDeps({ settings: { documents: true, photos: false } });
    const photoTarget: AutoCorrectTarget = { kind: "photo", itemId: "item-9" };
    await enqueueAutoCorrect("/data/f.jpg", photoTarget, { ...deps, manual: true });
    expect(spies.correctFn).toHaveBeenCalledTimes(1);
    expect(spies.persistEdited).toHaveBeenCalledWith(photoTarget, "/data/f.jpg.edited.jpg");
    expect(autoCorrectStatuses.get("item-9")).toBe("done");
  });

  it("without the manual flag the toggle still applies", async () => {
    const { deps, spies } = flowDeps({ settings: { documents: false, photos: false } });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.correctFn).not.toHaveBeenCalled();
    expect(autoCorrectStatuses.has("page-1")).toBe(false);
  });
});

describe("orientation provenance (T6 S7/D8 phase-1c)", () => {
  it("merges the neural provenance under processing.orientation", () => {
    const paramsJson = serializeEditParams({
      ...emptyEditParams(),
      quarterTurns: 1,
      straighten: -3.5,
      auto: true,
    });
    const merged = withOrientationProvenance(paramsJson, {
      ...nativeQuad(),
      orientationSource: "neural",
      orientationModelId: "pp-lcnet-doc-ori",
      orientationModelVersion: "7330ab7",
      orientationModelSha256: "af9a0a4f",
      orientationProbability: 0.91,
    });
    const stored = JSON.parse(merged) as {
      quarterTurns: number;
      processing: {
        orientation: {
          source: string;
          model: string;
          version: string;
          sha256: string;
          probability: number;
        };
      };
    };
    // The edit params survive untouched next to the provenance.
    expect(stored.quarterTurns).toBe(1);
    expect(stored.processing.orientation).toEqual({
      source: "neural",
      model: "pp-lcnet-doc-ori",
      version: "7330ab7",
      sha256: "af9a0a4f",
      probability: 0.91,
    });
  });

  it("stores the classic source without model fields", () => {
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "classic",
      orientationProbability: 0.28,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: Record<string, unknown> };
    };
    expect(stored.processing.orientation.source).toBe("classic");
    expect(stored.processing.orientation).not.toHaveProperty("model");
    expect(stored.processing.orientation.probability).toBe(0.28);
  });

  it("passes the effective ml settings to the native job and stores provenance", async () => {
    const { deps, spies } = flowDeps({
      correctFn: vi.fn(async () => ({
        ...nativeQuad(),
        orientationSource: "neural",
        orientationModelId: "pp-lcnet-doc-ori",
        orientationModelVersion: "7330ab7",
        orientationModelSha256: "af9a0a4f",
        orientationProbability: 0.91,
      })),
      ml: { mode: "smart", docOrientation: true, pageCorners: true, cropLevel: 3, flattenAuto: true },
    });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.correctFn).toHaveBeenCalledWith("/data/p.jpg", "page-1", {
      mode: "smart",
      docOrientation: true,
      pageCorners: true,
      cropLevel: 3,
      flattenAuto: true,
    });
    const [, json] = spies.saveParams.mock.calls[0] as [string, string];
    const stored = JSON.parse(json) as {
      processing: { orientation: { source: string; model: string } };
    };
    expect(stored.processing.orientation.source).toBe("neural");
    expect(stored.processing.orientation.model).toBe("pp-lcnet-doc-ori");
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

describe("isTrimOnlyEdit / isRepairableBogusAutoTrim (R9b repair)", () => {
  // The field-report shape: an 8 % trim on every side, rectangle mode.
  function bogusTrim(auto: boolean) {
    return serializeEditParams({
      ...emptyEditParams(),
      useCrop: true,
      crop: { x: 0.08, y: 0.08, width: 0.84, height: 0.84 },
      auto,
    });
  }

  it("recognizes a trim-only edit with or without the auto mark", async () => {
    const { parseEditParams } = await import("./edit-params");
    expect(isTrimOnlyEdit(parseEditParams(bogusTrim(true)))).toBe(true);
    expect(isTrimOnlyEdit(parseEditParams(bogusTrim(false)))).toBe(true);
    // A perspective auto edit is not trim-only.
    expect(isTrimOnlyEdit(autoCorrectResultToEditParams(nativeQuad()))).toBe(false);
    // The identity edit trims nothing.
    expect(isTrimOnlyEdit(emptyEditParams())).toBe(false);
  });

  it("repairs only auto-marked trim-only edits, never manual crops", async () => {
    const { parseEditParams } = await import("./edit-params");
    expect(isRepairableBogusAutoTrim(parseEditParams(bogusTrim(true)))).toBe(true);
    // Same shape without the mark (a manual crop, or a pre-R9b row):
    // not repairable.
    expect(isRepairableBogusAutoTrim(parseEditParams(bogusTrim(false)))).toBe(false);
    expect(isRepairableBogusAutoTrim(autoCorrectResultToEditParams(nativeQuad()))).toBe(false);
  });
});

describe("repairBogusAutoTrims (R9b one-time repair)", () => {
  function repairDeps(overrides: Partial<RepairDeps> = {}): {
    deps: RepairDeps;
    spies: {
      getEditState: ReturnType<typeof vi.fn>;
      removePageEdited: ReturnType<typeof vi.fn>;
      removePhotoEdited: ReturnType<typeof vi.fn>;
      reenqueue: ReturnType<typeof vi.fn>;
      getSetting: ReturnType<typeof vi.fn>;
      setSetting: ReturnType<typeof vi.fn>;
      log: ReturnType<typeof vi.fn>;
    };
  } {
    const getEditState = vi.fn(overrides.getEditState ?? (async () => null));
    const removePageEdited = vi.fn(overrides.removePageEdited ?? (async () => true));
    const removePhotoEdited = vi.fn(overrides.removePhotoEdited ?? (async () => true));
    const reenqueue = vi.fn(overrides.reenqueue ?? (() => {}));
    const settings = new Map<string, string>();
    const getSetting = vi.fn(
      overrides.getSetting ??
        (async (key: string) => settings.get(key) ?? null),
    );
    const setSetting = vi.fn(
      overrides.setSetting ??
        (async (key: string, value: string) => {
          settings.set(key, value);
        }),
    );
    const log = vi.fn(overrides.log ?? ((_message: string) => {}));
    const listBatches = vi.fn(overrides.listBatches ?? (async () => [{ id: "b1" }]));
    const listItems = vi.fn(
      overrides.listItems ?? (async () => [{ id: "doc1", itemType: "document" }]),
    );
    const getItem = vi.fn(
      overrides.getItem ??
        (async () => ({
          id: "doc1",
          pages: [
            {
              pageId: "page-1",
              files: [{ role: "original", relPath: "/data/p.jpg" }],
            },
          ],
          files: [],
        })),
    );
    return {
      deps: {
        listBatches,
        listItems,
        getItem,
        getEditState,
        removePageEdited,
        removePhotoEdited,
        reenqueue,
        getSetting,
        setSetting,
        log,
      } as RepairDeps,
      spies: {
        getEditState,
        removePageEdited,
        removePhotoEdited,
        reenqueue,
        getSetting,
        setSetting,
        log,
      },
    };
  }

  function autoTrimJson(): string {
    return serializeEditParams({
      ...emptyEditParams(),
      useCrop: true,
      crop: { x: 0.08, y: 0.08, width: 0.84, height: 0.84 },
      auto: true,
    });
  }

  function manualTrimJson(): string {
    return serializeEditParams({
      ...emptyEditParams(),
      useCrop: true,
      crop: { x: 0.08, y: 0.08, width: 0.84, height: 0.84 },
      auto: false,
    });
  }

  it("resets and re-enqueues an auto trim-only edit, then marks itself done", async () => {
    const { deps, spies } = repairDeps({ getEditState: async () => autoTrimJson() });
    const report = await repairBogusAutoTrims(deps);
    expect(report.scanned).toBe(1);
    expect(report.repaired).toEqual(["page-1"]);
    expect(report.skippedUnmarked).toBe(false);
    expect(spies.removePageEdited).toHaveBeenCalledWith("page-1");
    expect(spies.reenqueue).toHaveBeenCalledWith("/data/p.jpg", {
      kind: "document",
      pageId: "page-1",
    });
    expect(spies.setSetting).toHaveBeenCalledWith(AUTO_CORRECT_REPAIR_DONE_KEY, "true");
    // Second run is a no-op (guard set).
    const again = await repairBogusAutoTrims(deps);
    expect(again.scanned).toBe(0);
    expect(spies.removePageEdited).toHaveBeenCalledTimes(1);
  });

  it("leaves an unmarked trim-only edit alone and reports the skip", async () => {
    const { deps, spies } = repairDeps({ getEditState: async () => manualTrimJson() });
    const report = await repairBogusAutoTrims(deps);
    expect(report.scanned).toBe(1);
    expect(report.repaired).toEqual([]);
    // Pre-R9b rows look exactly like manual crops: never touch them.
    expect(spies.removePageEdited).not.toHaveBeenCalled();
    expect(spies.reenqueue).not.toHaveBeenCalled();
    expect(report.skippedUnmarked).toBe(true);
    const lines = spies.log.mock.calls.map((call) => String(call[0]));
    expect(lines.some((line) => line.includes("without the auto mark"))).toBe(true);
  });

  it("leaves perspective auto edits and clean pages alone", async () => {
    const quadJson = serializeEditParams(autoCorrectResultToEditParams(nativeQuad()));
    const { deps, spies } = repairDeps({ getEditState: async () => quadJson });
    const report = await repairBogusAutoTrims(deps);
    expect(report.repaired).toEqual([]);
    expect(report.skippedUnmarked).toBe(false);
    expect(spies.removePageEdited).not.toHaveBeenCalled();
  });
});

describe("onAutoCorrectDone subscription (S9d live refresh)", () => {
  it("fires once per completed job with the right target", async () => {
    const seen: AutoCorrectDoneEvent[] = [];
    const unsubscribe = onAutoCorrectDone((event) => {
      seen.push(event);
    });
    try {
      const { deps } = flowDeps();
      await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
      expect(seen).toHaveLength(1);
      expect(seen[0]?.targetId).toBe("page-1");
      expect(seen[0]?.target).toEqual(pageTarget);
    } finally {
      unsubscribe();
    }
  });

  it("does not fire for a photo job when listening for another target", async () => {
    const seen: AutoCorrectDoneEvent[] = [];
    const unsubscribe = onAutoCorrectDone((event) => {
      seen.push(event);
    });
    try {
      const { deps } = flowDeps({ settings: { documents: true, photos: true } });
      const photoTarget: AutoCorrectTarget = { kind: "photo", itemId: "item-9" };
      await enqueueAutoCorrect("/data/f.jpg", photoTarget, deps);
      expect(seen).toHaveLength(1);
      expect(seen[0]?.targetId).toBe("item-9");
      expect(seen[0]?.target).toEqual(photoTarget);
    } finally {
      unsubscribe();
    }
  });

  it("does not fire when the setting is off, the native finds nothing, or the job fails", async () => {
    const seen: AutoCorrectDoneEvent[] = [];
    const unsubscribe = onAutoCorrectDone((event) => {
      seen.push(event);
    });
    try {
      const off = flowDeps({ settings: { documents: false, photos: false } });
      await enqueueAutoCorrect("/data/p.jpg", pageTarget, off.deps);
      const none = flowDeps({ correctFn: vi.fn(async () => emptyNative()) });
      await enqueueAutoCorrect("/data/p.jpg", pageTarget, none.deps);
      const failed = flowDeps({
        correctFn: vi.fn(async () => {
          throw new Error("No se pudo leer la foto");
        }),
      });
      await enqueueAutoCorrect("/data/p.jpg", pageTarget, failed.deps);
      expect(seen).toHaveLength(0);
    } finally {
      unsubscribe();
    }
  });

  it("does not fire for a stale (cancelled or superseded) job", async () => {
    const seen: AutoCorrectDoneEvent[] = [];
    const unsubscribe = onAutoCorrectDone((event) => {
      seen.push(event);
    });
    try {
      let release!: (value: ReturnType<typeof nativeQuad>) => void;
      const gate = new Promise<ReturnType<typeof nativeQuad>>((resolve) => {
        release = resolve;
      });
      const { deps } = flowDeps({ correctFn: vi.fn(() => gate) });
      const pending = enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
      cancelAutoCorrectFor("page-1", { cancelFn: deps.cancelFn });
      release(nativeQuad());
      await pending;
      expect(seen).toHaveLength(0);
    } finally {
      unsubscribe();
    }
  });

  it("unsubscribe stops further notifications", async () => {
    const seen: AutoCorrectDoneEvent[] = [];
    const unsubscribe = onAutoCorrectDone((event) => {
      seen.push(event);
    });
    unsubscribe();
    const { deps } = flowDeps();
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(seen).toHaveLength(0);
  });
});

describe("autoCorrectRefreshAction (S9d screen decision)", () => {
  it("reloads the open document page, defers while its editor is open", async () => {
    const { autoCorrectRefreshAction: action } = await import("./auto-correct");
    const event: AutoCorrectDoneEvent = { target: pageTarget, targetId: "page-1" };
    expect(
      action(event, { kind: "document", pageIds: ["page-1", "page-2"], editingPageId: null }),
    ).toBe("reload");
    expect(
      action(event, { kind: "document", pageIds: ["page-1"], editingPageId: "page-1" }),
    ).toBe("defer");
    // Editing another page does not block the reload.
    expect(
      action(event, { kind: "document", pageIds: ["page-1"], editingPageId: "page-2" }),
    ).toBe("reload");
  });

  it("ignores pages that are not on screen and kind mismatches", async () => {
    const { autoCorrectRefreshAction: action } = await import("./auto-correct");
    const event: AutoCorrectDoneEvent = { target: pageTarget, targetId: "page-1" };
    expect(action(event, { kind: "document", pageIds: ["page-2"], editingPageId: null })).toBe(
      "ignore",
    );
    expect(action(event, { kind: "photo", itemId: "page-1", editing: false })).toBe("ignore");
  });

  it("reloads the open photo, defers while its editor is open", async () => {
    const { autoCorrectRefreshAction: action } = await import("./auto-correct");
    const photoTarget: AutoCorrectTarget = { kind: "photo", itemId: "item-9" };
    const event: AutoCorrectDoneEvent = { target: photoTarget, targetId: "item-9" };
    expect(action(event, { kind: "photo", itemId: "item-9", editing: false })).toBe("reload");
    expect(action(event, { kind: "photo", itemId: "item-9", editing: true })).toBe("defer");
    expect(action(event, { kind: "photo", itemId: "other", editing: false })).toBe("ignore");
    expect(
      action(event, { kind: "document", pageIds: ["item-9"], editingPageId: null }),
    ).toBe("ignore");
  });
});

describe("withOrientationProvenance merge (R2-001/R2-005)", () => {
  function neuralNative(): NativeAutoCorrect {
    return {
      ...nativeQuad(),
      orientationSource: "neural",
      orientationModelId: "pp-lcnet-doc-ori",
      orientationModelVersion: "7330ab7",
      orientationModelSha256: "af9a0a4f",
      orientationProbability: 0.91,
    };
  }

  it("merges into an existing processing object without dropping sibling keys", () => {
    const base = JSON.parse(serializeEditParams(emptyEditParams())) as Record<
      string,
      unknown
    >;
    base.processing = { ocr: { engine: "tesseract" }, note: "keep" };
    const merged = withOrientationProvenance(JSON.stringify(base), neuralNative());
    const stored = JSON.parse(merged) as {
      processing: {
        ocr: { engine: string };
        note: string;
        orientation: OrientationProvenance;
      };
    };
    // Sibling keys survive next to the orientation provenance.
    expect(stored.processing.ocr).toEqual({ engine: "tesseract" });
    expect(stored.processing.note).toBe("keep");
    expect(stored.processing.orientation).toEqual({
      source: "neural",
      model: "pp-lcnet-doc-ori",
      version: "7330ab7",
      sha256: "af9a0a4f",
      probability: 0.91,
    });
    // The typed provenance shape travels with the stored params.
    const provenance: OrientationProvenance = stored.processing.orientation;
    expect(provenance.source).toBe("neural");
    expect(provenance.probability).toBe(0.91);
  });

  it("normalizes an unknown source to none instead of storing it raw", () => {
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "weird-engine",
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: OrientationProvenance };
    };
    expect(stored.processing.orientation.source).toBe("none");
  });
});

describe("withOrientationProvenance consulted vote (D8/B)", () => {
  it("records consulted vote + policy when the model lost (disagreement veto)", () => {
    // S6: the losing vote applies nothing (rotation stays 0, source
    // "none"), yet the consultation is still recorded with its vote.
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "none",
      orientationProbability: 0,
      orientationNeuralConsulted: true,
      orientationNeuralRotation: 90,
      orientationNeuralProbability: 0.42,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: OrientationProvenance };
    };
    expect(stored.processing.orientation).toEqual({
      source: "none",
      probability: 0,
      consulted: true,
      vote: { rotation: 90, probability: 0.42 },
      policy: "agreement",
      threshold: 0.9,
    });
  });

  it("records consulted vote when the neural model won", () => {
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "neural",
      orientationModelId: "pp-lcnet-doc-ori",
      orientationModelVersion: "7330ab7",
      orientationModelSha256: "af9a0a4f",
      orientationProbability: 0.91,
      orientationNeuralConsulted: true,
      orientationNeuralRotation: 90,
      orientationNeuralProbability: 0.91,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: OrientationProvenance };
    };
    expect(stored.processing.orientation).toEqual({
      source: "neural",
      model: "pp-lcnet-doc-ori",
      version: "7330ab7",
      sha256: "af9a0a4f",
      probability: 0.91,
      consulted: true,
      vote: { rotation: 90, probability: 0.91 },
      policy: "agreement",
      threshold: 0.9,
    });
  });

  it("records consulted without a vote when inference failed", () => {
    // Model present but no warp/vote: consulted with no vote key.
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "classic",
      orientationProbability: 0.28,
      orientationNeuralConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: OrientationProvenance };
    };
    expect(stored.processing.orientation.consulted).toBe(true);
    expect(stored.processing.orientation).not.toHaveProperty("vote");
    expect(stored.processing.orientation.policy).toBe("agreement");
    expect(stored.processing.orientation.threshold).toBe(0.9);
  });

  it("classic mode (unconsulted) keeps exactly the orientation shape of today", () => {
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "classic",
      orientationProbability: 0.28,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: OrientationProvenance };
    };
    // No consulted/vote/policy/threshold keys: byte-identical to the
    // pre-D8/B merge (source + probability only, model fields absent).
    expect(stored.processing.orientation).toEqual({
      source: "classic",
      probability: 0.28,
    });
  });
});

describe("withCornerProvenance merge (T5/T6 S5-S6/D8)", () => {
  it("merges the hull provenance under processing.corners", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "classic+model-hull",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "a72a7cf",
      cornerModelSha256: "f0f2f52d",
      cornerModelConfidence: 0.9,
      cornerAgreementIoU: 0.92,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners).toEqual({
      source: "classic+model-hull",
      model: "docquadnet-256",
      version: "a72a7cf",
      sha256: "f0f2f52d",
      confidence: 0.9,
      agreementIoU: 0.92,
      consulted: true,
      policy: "hull-agreement",
      thresholds: { modelConfidence: 0.5, agreementIoU: 0.8 },
    });
    expect(CORNER_POLICY_HULL_AGREEMENT).toBe("hull-agreement");
    expect(CORNER_POLICY_THRESHOLDS).toEqual({ modelConfidence: 0.5, agreementIoU: 0.8 });
  });

  it("merges the rescue provenance with outset and rescue policy", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "model-rescue",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "a72a7cf",
      cornerModelSha256: "f0f2f52d",
      cornerModelConfidence: 0.85,
      cornerOutsetPct: 1,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners).toEqual({
      source: "model-rescue",
      model: "docquadnet-256",
      version: "a72a7cf",
      sha256: "f0f2f52d",
      confidence: 0.85,
      outset: 1,
      consulted: true,
      policy: "model-rescue",
      thresholds: { modelConfidence: 0.8, outsetPct: 1 },
    });
    expect(CORNER_POLICY_RESCUE).toBe("model-rescue");
    expect(CORNER_RESCUE_THRESHOLDS).toEqual({ modelConfidence: 0.8, outsetPct: 1 });
  });

  it("rescue without outset omits the outset key but keeps the rescue policy", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "model-rescue",
      cornerModelConfidence: 0.85,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.source).toBe("model-rescue");
    expect(stored.processing.corners.policy).toBe("model-rescue");
    expect(stored.processing.corners).not.toHaveProperty("outset");
    expect(stored.processing.corners).not.toHaveProperty("agreementIoU");
  });

  it("records consulted abstain without model fields when inference failed", () => {
    // Disagreement abstain (S6): source "none", yet consulted + policy
    // recorded; a failed inference adds no model key.
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "none",
      cornerModelConfidence: 0,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.source).toBe("none");
    expect(stored.processing.corners.consulted).toBe(true);
    expect(stored.processing.corners.policy).toBe("hull-agreement");
    expect(stored.processing.corners).not.toHaveProperty("model");
    expect(stored.processing.corners).not.toHaveProperty("agreementIoU");
  });

  it("normalizes an unknown source to none instead of storing it raw", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "weird-engine",
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.source).toBe("none");
  });

  it("classic mode (unconsulted) adds only the none source", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "none",
      cornerModelConfidence: 0,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    // No consulted/policy/thresholds keys: byte-identical to the
    // pre-corner merge (source + confidence only).
    expect(stored.processing.corners).toEqual({
      source: "none",
      confidence: 0,
    });
  });

  it("R1 keeps the legacy corner version verbatim, never the fixed constant", () => {
    // A legacy install (a72a7cf) backing inference must be recorded
    // as a72a7cf even though CORNER_MODEL_VERSION names v4: the merge
    // stores what the native side reports, with no constant fallback.
    expect(CORNER_MODEL_VERSION).toBe("cb76c2f");
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "classic+model-hull",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "a72a7cf",
      cornerModelSha256: "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a",
      cornerModelConfidence: 0.9,
      cornerAgreementIoU: 0.92,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.version).toBe("a72a7cf");
    expect(stored.processing.corners.sha256).toBe(
      "f0f2f52d7d79ff02d346c8f9d0c9e903407366aeea1747cdcff160c401e3e72a",
    );
  });

  it("R1 keeps the v4 corner version verbatim", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "classic+model-hull",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "cb76c2f",
      cornerModelSha256: "700b533eb6069342c4ab661ac308c5cd38fefcf483443883d8375d3905ef9021",
      cornerModelConfidence: 0.91,
      cornerAgreementIoU: 0.95,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.model).toBe("docquadnet-256");
    expect(stored.processing.corners.version).toBe(CORNER_MODEL_VERSION);
    expect(stored.processing.corners.sha256).toBe(
      "700b533eb6069342c4ab661ac308c5cd38fefcf483443883d8375d3905ef9021",
    );
  });

  it("R1 keeps the superseded v3 corner version verbatim", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "classic+model-hull",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "3af429a",
      cornerModelSha256: "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7",
      cornerModelConfidence: 0.91,
      cornerAgreementIoU: 0.95,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.version).toBe("3af429a");
    expect(stored.processing.corners.sha256).toBe(
      "ec003f57e1e39866041e08e97dbacc9e8104a43f897e135022b01829ab6bf4c7",
    );
  });

  it("R1 stores no version when the native side reports none", () => {
    // Inference failure (consulted, no model keys): the merge must not
    // invent the fixed constant as a fallback.
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "none",
      cornerModelConfidence: 0,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners).not.toHaveProperty("version");
    expect(stored.processing.corners).not.toHaveProperty("sha256");
  });

  it("keeps the orientation provenance beside the corners", () => {
    const base = JSON.parse(serializeEditParams(emptyEditParams())) as Record<
      string,
      unknown
    >;
    base.processing = { orientation: { source: "classic", probability: 0.28 } };
    const merged = withCornerProvenance(JSON.stringify(base), {
      ...nativeQuad(),
      cornerSource: "none",
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: OrientationProvenance; corners: CornerProvenance };
    };
    expect(stored.processing.orientation).toEqual({ source: "classic", probability: 0.28 });
    expect(stored.processing.corners.source).toBe("none");
    expect(stored.processing.corners.consulted).toBe(true);
  });

  it("stores both provenances through the enqueue flow", async () => {
    const { deps, spies } = flowDeps({
      correctFn: vi.fn(async () => ({
        ...nativeQuad(),
        cornerSource: "classic+model-hull",
        cornerModelId: "docquadnet-256",
        cornerModelVersion: "a72a7cf",
        cornerModelSha256: "f0f2f52d",
        cornerModelConfidence: 0.9,
        cornerAgreementIoU: 0.92,
        cornerConsulted: true,
      })),
      ml: { mode: "smart", docOrientation: true, pageCorners: true, cropLevel: 3, flattenAuto: true },
    });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    const [, json] = spies.saveParams.mock.calls[0] as [string, string];
    const stored = JSON.parse(json) as {
      processing: { corners: { source: string; model: string; policy: string } };
    };
    expect(stored.processing.corners.source).toBe("classic+model-hull");
    expect(stored.processing.corners.model).toBe("docquadnet-256");
    expect(stored.processing.corners.policy).toBe("hull-agreement");
  });

  it("sends the crop level to the native job", async () => {
    const { deps, spies } = flowDeps({
      ml: { mode: "smart", docOrientation: true, pageCorners: true, cropLevel: 5, flattenAuto: true },
    });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    expect(spies.correctFn).toHaveBeenCalledWith("/data/p.jpg", "page-1", {
      mode: "smart",
      docOrientation: true,
      pageCorners: true,
      cropLevel: 5,
      flattenAuto: true,
    });
  });

  it("merges the crop level and policy params under processing.corners", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "classic+model-hull",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "a72a7cf",
      cornerModelSha256: "f0f2f52d",
      cornerModelConfidence: 0.9,
      cornerAgreementIoU: 0.92,
      cornerConsulted: true,
      cornerPolicyLevel: 5,
      cornerPolicyAgreementIou: 0.8,
      cornerPolicyModelConfidence: 0.5,
      cornerPolicyHighAgreementIou: 0.88,
      cornerPolicyRescueConfidence: 0.7,
      cornerPolicyRescueOutsetPct: 1,
      cornerPolicyHullOutsetPct: 2.4,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.level).toBe(5);
    expect(stored.processing.corners.table).toBeUndefined();
    expect(stored.processing.corners.policyParams).toEqual({
      agreementIoU: 0.8,
      modelConfidence: 0.5,
      highAgreementIoU: 0.88,
      rescueConfidence: 0.7,
      outsetPct: 1,
      hullOutsetPct: 2.4,
    });
  });

  it("records the preset-table identity beside the level", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "model-rescue",
      cornerModelId: "docquadnet-256",
      cornerModelVersion: "3af429a",
      cornerModelSha256: "ec003f57",
      cornerModelConfidence: 0.5,
      cornerConsulted: true,
      cornerPolicyLevel: 5,
      cornerPolicyTable: "v3-v1",
      cornerPolicyAgreementIou: 0.8,
      cornerPolicyModelConfidence: 0.4,
      cornerPolicyHighAgreementIou: 0.88,
      cornerPolicyRescueConfidence: 0.45,
      cornerPolicyRescueOutsetPct: 1.25,
      cornerPolicyHullOutsetPct: 0.5,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.table).toBe("v3-v1");
    expect(stored.processing.corners.policyParams).toEqual({
      agreementIoU: 0.8,
      modelConfidence: 0.4,
      highAgreementIoU: 0.88,
      rescueConfidence: 0.45,
      outsetPct: 1.25,
      hullOutsetPct: 0.5,
    });
  });

  it("records null gates for a P4-only level and omits level on old natives", async () => {
    const off = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "none",
      cornerModelConfidence: 0,
      cornerConsulted: true,
      cornerPolicyLevel: 1,
      cornerPolicyAgreementIou: 0.8,
      cornerPolicyModelConfidence: 0.5,
      cornerPolicyHighAgreementIou: null,
      cornerPolicyRescueConfidence: null,
      cornerPolicyRescueOutsetPct: 1,
      cornerPolicyHullOutsetPct: 2.4,
    });
    const storedOff = JSON.parse(off) as {
      processing: { corners: CornerProvenance };
    };
    expect(storedOff.processing.corners.level).toBe(1);
    expect(storedOff.processing.corners.policyParams).toEqual({
      agreementIoU: 0.8,
      modelConfidence: 0.5,
      highAgreementIoU: null,
      rescueConfidence: null,
      outsetPct: 1,
      hullOutsetPct: 2.4,
    });
    // Old natives carry no policy keys: the merge stays byte-identical
    // to the pre-level shape (no level, no policyParams).
    const legacy = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "none",
      cornerModelConfidence: 0,
      cornerConsulted: true,
    });
    const storedLegacy = JSON.parse(legacy) as {
      processing: { corners: CornerProvenance };
    };
    expect(storedLegacy.processing.corners).not.toHaveProperty("level");
    expect(storedLegacy.processing.corners).not.toHaveProperty("policyParams");
  });
});

describe("full-frame rotation-only fallback (T5c/T9 A)", () => {
  it("a rotation without quad or crop is a correction that maps to quarterTurns with no crop", () => {
    const native = {
      quad: null,
      straightenDegrees: 0,
      crop: null,
      confidence: 0,
      rotationDegrees: 180,
      orientationConfidence: 0.2,
    };
    expect(hasAutoCorrection(native)).toBe(true);
    const params = autoCorrectResultToEditParams(native);
    expect(params.quarterTurns).toBe(2);
    expect(params.mode).toBe("rectangle");
    expect(params.useCrop).toBe(false);
    expect(params.straighten).toBe(0);
    expect(params.auto).toBe(true);
  });

  it("records the full-frame scope beside a consulted vote", () => {
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      quad: null,
      rotationDegrees: 180,
      orientationSource: "neural",
      orientationModelId: "pp-lcnet-doc-ori",
      orientationModelVersion: "7330ab7",
      orientationModelSha256: "af9a",
      orientationProbability: 0.93,
      orientationNeuralConsulted: true,
      orientationNeuralRotation: 180,
      orientationNeuralProbability: 0.93,
      orientationScope: "full-frame",
      cornerSource: "none",
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: Record<string, unknown> };
    };
    expect(stored.processing.orientation).toEqual({
      source: "neural",
      model: "pp-lcnet-doc-ori",
      version: "7330ab7",
      sha256: "af9a",
      probability: 0.93,
      consulted: true,
      vote: { rotation: 180, probability: 0.93 },
      policy: "agreement",
      threshold: 0.9,
      scope: "full-frame",
    });
  });

  it("omits the scope on the page path and on old natives (byte-identical)", () => {
    const merged = withOrientationProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      orientationSource: "classic",
      orientationProbability: 0.28,
    });
    const stored = JSON.parse(merged) as {
      processing: { orientation: Record<string, unknown> };
    };
    expect(stored.processing.orientation).toEqual({
      source: "classic",
      probability: 0.28,
    });
    expect(stored.processing.orientation).not.toHaveProperty("scope");
  });
});

/**
 * T12 S5-S7 candidate quad + dewarp/trigger provenance (RED: the
 * symbols do not exist yet).
 */
import {
  withDewarpProvenance,
  withTriggerProvenance,
  type DewarpProvenanceInput,
} from "./auto-correct";

describe("T12 background job ignores the abstain candidate", () => {
  it("a candidate-only result is not a correction and never applies", async () => {
    const { hasAutoCorrection, enqueueAutoCorrect } = await import("./auto-correct");
    const candidate = {
      quad: null,
      straightenDegrees: 0,
      crop: null,
      confidence: 0.2,
      rotationDegrees: 0,
      orientationConfidence: 0,
      cornerCandidateQuad: {
        topLeft: { x: 0.25, y: 0.2 },
        topRight: { x: 0.8, y: 0.2 },
        bottomRight: { x: 0.8, y: 0.9 },
        bottomLeft: { x: 0.25, y: 0.9 },
      },
      cornerCandidateSource: "classic",
      cornerCandidateConfidence: 0.65,
    };
    expect(hasAutoCorrection(candidate)).toBe(false);
    const { deps, spies } = flowDeps({ correctFn: async () => candidate });
    await enqueueAutoCorrect("/orig.jpg", pageTarget, deps);
    expect(spies.editFn).not.toHaveBeenCalled();
    expect(spies.saveParams).not.toHaveBeenCalled();
  });
});

describe("withDewarpProvenance + withTriggerProvenance (T12 S6)", () => {
  it("merges processing.dewarp beside orientation/corners, confirmed true", async () => {
    const { serializeEditParams, emptyEditParams } = await import("./edit-params");
    const base = serializeEditParams(emptyEditParams());
    const info: DewarpProvenanceInput = {
      model: "uvdoc",
      version: "3bcf535",
      sha256: "54cab30dc2cf347b4f3d6971c833b1c3d84f5ef17280f1f6d15796bff20e63d6",
      gateScore: 1,
    };
    const merged = JSON.parse(withDewarpProvenance(base, info));
    expect(merged.processing.dewarp).toEqual({ ...info, confirmed: true });
  });

  it("stamps the manual/auto trigger without touching siblings", async () => {
    const { serializeEditParams, emptyEditParams } = await import("./edit-params");
    const base = serializeEditParams(emptyEditParams());
    const manual = JSON.parse(withTriggerProvenance(base, "manual"));
    expect(manual.processing.trigger).toBe("manual");
    const auto = JSON.parse(withTriggerProvenance(base, "auto"));
    expect(auto.processing.trigger).toBe("auto");
    // Siblings survive: orientation stays when the trigger is stamped.
    const { withOrientationProvenance } = await import("./auto-correct");
    const withOri = withOrientationProvenance(base, {
      quad: null,
      straightenDegrees: 0,
      confidence: 0,
      rotationDegrees: 0,
      orientationSource: "classic",
      orientationProbability: 0.5,
    });
    const both = JSON.parse(withTriggerProvenance(withOri, "manual"));
    expect(both.processing.orientation.source).toBe("classic");
    expect(both.processing.trigger).toBe("manual");
  });
});

describe("T30-B automatic flatten (frozen A7)", () => {
  const gridNative = () => ({
    ...nativeQuad(),
    dewarpAuto: true,
    dewarpModelId: "uvdoc",
    dewarpModelVersion: "8d5f0e6",
    dewarpModelSha256:
      "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
    dewarpTau: 0.9,
    dewarpMargin: 0.1,
  });

  it("maps a worker auto-flatten decision to the reversible dewarp step", async () => {
    const { autoCorrectResultToEditParams } = await import("./auto-correct");
    const params = autoCorrectResultToEditParams(gridNative());
    expect(params.dewarp).toEqual({
      model: "uvdoc",
      version: "8d5f0e6",
      sha256:
        "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
    });
    // Without the decision (old natives, classic/smart) no step travels.
    const plain = autoCorrectResultToEditParams(nativeQuad());
    expect(plain.dewarp).toBeUndefined();
  });

  it("records tau/margin beside the auto-flatten provenance", async () => {
    const { serializeEditParams, emptyEditParams } = await import("./edit-params");
    const base = serializeEditParams(emptyEditParams());
    const merged = JSON.parse(
      withDewarpProvenance(base, {
        model: "uvdoc",
        version: "8d5f0e6",
        sha256: "abc",
        gateScore: 1,
        tau: 0.9,
        margin: 0.1,
      }),
    );
    expect(merged.processing.dewarp.tau).toBe(0.9);
    expect(merged.processing.dewarp.margin).toBe(0.1);
    // Legacy manual flattens omit them (byte-identical to before).
    const legacy = JSON.parse(
      withDewarpProvenance(base, {
        model: "uvdoc",
        version: "3bcf535",
        sha256: "abc",
        gateScore: 1,
      }),
    );
    expect("tau" in legacy.processing.dewarp).toBe(false);
    expect("margin" in legacy.processing.dewarp).toBe(false);
  });

  const flattenedReceipt = (src: string, over: Partial<EditedPhoto> = {}): EditedPhoto => ({
    path: `${src}.edited.jpg`,
    width: 100,
    height: 100,
    bytes: 10,
    dewarpApplied: true,
    dewarpModelId: "uvdoc",
    dewarpModelVersion: "8d5f0e6",
    dewarpModelSha256:
      "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
    dewarpTau: 0.9,
    dewarpMargin: 0.1,
    ...over,
  });
  const advancedMl = {
    mode: "advanced",
    docOrientation: true,
    pageCorners: true,
    cropLevel: 3,
    flattenAuto: true,
  } as MlSettings;

  it("JD-A-004: a missing edit receipt is not stored as flattened", async () => {
    const { enqueueAutoCorrect } = await import("./auto-correct");
    const { deps, spies } = flowDeps({
      correctFn: async () => gridNative(),
      // Old/bridged native: no dewarpApplied at all.
      ml: advancedMl,
    });
    await enqueueAutoCorrect("/orig.jpg", pageTarget, deps);
    const stored = JSON.parse(spies.saveParams.mock.calls[0][1]);
    expect(stored.dewarp).toBeUndefined();
    expect(stored.processing.dewarp).toBeUndefined();
  });

  it("JD-A-004: an applied receipt without its weights is not stored as flattened", async () => {
    const { enqueueAutoCorrect } = await import("./auto-correct");
    const { deps, spies } = flowDeps({
      correctFn: async () => gridNative(),
      editFn: async (src: string) =>
        flattenedReceipt(src, { dewarpModelVersion: null, dewarpModelSha256: null }),
      ml: advancedMl,
    });
    await enqueueAutoCorrect("/orig.jpg", pageTarget, deps);
    const stored = JSON.parse(spies.saveParams.mock.calls[0][1]);
    expect(stored.dewarp).toBeUndefined();
    expect(stored.processing.dewarp).toBeUndefined();
  });

  it("JD-A-004: provenance comes from the edit receipt, not the decision", async () => {
    const { enqueueAutoCorrect } = await import("./auto-correct");
    const { deps, spies } = flowDeps({
      // The decision named other weights (swapped before the render).
      correctFn: async () => ({
        ...gridNative(),
        dewarpModelVersion: "old0000",
        dewarpModelSha256: "decision-sha",
        dewarpTau: 0.5,
        dewarpMargin: 0.5,
      }),
      editFn: async (src: string) => flattenedReceipt(src),
      ml: advancedMl,
    });
    await enqueueAutoCorrect("/orig.jpg", pageTarget, deps);
    const stored = JSON.parse(spies.saveParams.mock.calls[0][1]);
    expect(stored.dewarp).toEqual({
      model: "uvdoc",
      version: "8d5f0e6",
      sha256:
        "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
    });
    expect(stored.processing.dewarp.version).toBe("8d5f0e6");
    expect(stored.processing.dewarp.sha256).toBe(
      "e09d22debbb763de681e14cbcd1aa96897cbaefa0d029df45bfa8e52142c8872",
    );
    expect(stored.processing.dewarp.tau).toBe(0.9);
    expect(stored.processing.dewarp.margin).toBe(0.1);
  });

  it("the auto job flattens best-effort and stamps auto provenance", async () => {
    const { enqueueAutoCorrect } = await import("./auto-correct");
    const { deps, spies } = flowDeps({
      correctFn: async () => gridNative(),
      editFn: async (src: string) => flattenedReceipt(src),
      ml: {
        mode: "advanced",
        docOrientation: true,
        pageCorners: true,
        cropLevel: 3,
        flattenAuto: true,
      },
    });
    await enqueueAutoCorrect("/orig.jpg", pageTarget, deps);
    expect(spies.correctFn).toHaveBeenCalledWith(
      "/orig.jpg",
      "page-1",
      expect.objectContaining({ mode: "advanced", flattenAuto: true }),
    );
    expect(spies.editFn).toHaveBeenCalledWith(
      "/orig.jpg",
      expect.objectContaining({ dewarp: true, dewarpBestEffort: true, mlMode: "advanced" }),
      false,
    );
    expect(spies.saveParams).toHaveBeenCalled();
    const stored = JSON.parse(spies.saveParams.mock.calls[0][1]);
    expect(stored.dewarp.version).toBe("8d5f0e6");
    expect(stored.processing.dewarp.version).toBe("8d5f0e6");
    expect(stored.processing.dewarp.tau).toBe(0.9);
    expect(stored.processing.dewarp.margin).toBe(0.1);
    expect(stored.processing.trigger).toBe("auto");
  });

  it("a failed best-effort flatten keeps the geometric edit without dewarp", async () => {
    const { enqueueAutoCorrect } = await import("./auto-correct");
    const { deps, spies } = flowDeps({
      correctFn: async () => gridNative(),
      editFn: async (src: string) => ({
        path: `${src}.edited.jpg`,
        width: 100,
        height: 100,
        bytes: 10,
        dewarpApplied: false,
      }),
      ml: {
        mode: "advanced",
        docOrientation: true,
        pageCorners: true,
        cropLevel: 3,
        flattenAuto: true,
      },
    });
    await enqueueAutoCorrect("/orig.jpg", pageTarget, deps);
    expect(spies.saveParams).toHaveBeenCalled();
    const stored = JSON.parse(spies.saveParams.mock.calls[0][1]);
    expect(stored.dewarp).toBeUndefined();
    expect(stored.processing.dewarp).toBeUndefined();
    expect(stored.processing.trigger).toBe("auto");
  });
});

describe("withStraightenProvenance merge (T22 S5/D8)", () => {
  it("records a known deskew stage beside sibling processing keys", () => {
    const base = JSON.parse(serializeEditParams(emptyEditParams())) as Record<
      string,
      unknown
    >;
    base.processing = { orientation: { source: "classic" } };
    const merged = withStraightenProvenance(JSON.stringify(base), {
      ...nativeQuad(),
      straightenDegrees: -2,
      straightenMethod: STRAIGHTEN_METHOD_PROJECTION_FINE,
    });
    const stored = JSON.parse(merged) as {
      processing: {
        orientation: { source: string };
        straighten: StraightenProvenance;
      };
    };
    expect(stored.processing.orientation).toEqual({ source: "classic" });
    expect(stored.processing.straighten).toEqual({
      method: "projection-fine",
    });
    const provenance: StraightenProvenance = stored.processing.straighten;
    expect(provenance.method).toBe("projection-fine");
  });

  it("omits absent or unknown wire methods (byte-identical pre-T22 merge)", () => {
    for (const native of [
      { ...nativeQuad(), straightenDegrees: -2 },
      { ...nativeQuad(), straightenDegrees: -2, straightenMethod: "weird-stage" },
    ]) {
      const merged = withStraightenProvenance(
        serializeEditParams(emptyEditParams()),
        native,
      );
      const stored = JSON.parse(merged) as {
        processing?: { straighten?: unknown };
      };
      expect(stored.processing?.straighten).toBeUndefined();
    }
  });
});

describe("withCornerProvenance aspect guard (T26 S5/S6)", () => {
  it("merges the aspect-guard provenance when the native reports it", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "model-rescue",
      cornerModelConfidence: 0.85,
      cornerConsulted: true,
      aspectDecision: "edge-disagreement",
      aspectProjective: 0.29,
      aspectEdge: 0.565,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners.aspect).toEqual({
      decision: "edge-disagreement",
      projective: 0.29,
      edge: 0.565,
    });
  });

  it("omits the aspect key on old natives (byte-identical pre-T26 merge)", () => {
    const merged = withCornerProvenance(serializeEditParams(emptyEditParams()), {
      ...nativeQuad(),
      cornerSource: "classic+model-hull",
      cornerModelConfidence: 0.9,
      cornerConsulted: true,
    });
    const stored = JSON.parse(merged) as {
      processing: { corners: CornerProvenance };
    };
    expect(stored.processing.corners).not.toHaveProperty("aspect");
  });
});

describe("enqueueAutoCorrect aspect guard flag (T26 S5/S6)", () => {
  it("passes aspectGuard for model-path quads only", async () => {
    const { deps, spies } = flowDeps({
      correctFn: vi.fn(async () => ({ ...nativeQuad(), cornerSource: "classic+model-hull" })),
    });
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    const [, options] = spies.editFn.mock.calls[0] as [string, EditOptions];
    expect(options.aspectGuard).toBe(true);
  });

  it("omits aspectGuard for classic quads (legacy sizing)", async () => {
    const { deps, spies } = flowDeps();
    await enqueueAutoCorrect("/data/p.jpg", pageTarget, deps);
    const [, options] = spies.editFn.mock.calls[0] as [string, EditOptions];
    expect(options).not.toHaveProperty("aspectGuard");
  });
});
