/**
 * T15 P2: `autoCorrectPhoto` must thread every provenance field the
 * native side sends — Kotlin puts both `orientationScope` and
 * `cornerOutsetPct`, Rust carries both, but the TS mapper used to
 * drop them, so `edit_state` provenance lost them.
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import { autoCorrectPhoto, captureDocumentSession, capturePhotos, editPhoto, openAppSettings, requestLocationPermission } from "./capture";
import { withCornerProvenance, withOrientationProvenance } from "./auto-correct";
import { emptyEditParams, serializeEditParams } from "./edit-params";

beforeEach(() => {
  invokeMock.mockReset();
});

function nativeResult() {
  return {
    quad: null,
    straightenDegrees: 0,
    crop: null,
    confidence: 0.85,
    rotationDegrees: 180,
    orientationConfidence: 0.28,
    orientationSource: "neural",
    orientationModelId: "pp-lcnet-doc-ori",
    orientationModelVersion: "7330ab7",
    orientationModelSha256: "af9a",
    orientationProbability: 0.93,
    orientationNeuralConsulted: true,
    orientationNeuralRotation: 180,
    orientationNeuralProbability: 0.93,
    // T15 P2: the two fields the mapper dropped.
    orientationScope: "full-frame",
    cornerSource: "model-rescue",
    cornerModelId: "docquadnet-256",
    cornerModelVersion: "a72a7cf",
    cornerModelSha256: "f0f2",
    cornerModelConfidence: 0.85,
    cornerAgreementIoU: null,
    cornerConsulted: true,
    cornerOutsetPct: 1,
    cornerPolicyLevel: 3,
    cornerPolicyTable: "v3-v1",
    cornerPolicyAgreementIou: 0.8,
    cornerPolicyModelConfidence: 0.5,
    cornerPolicyHighAgreementIou: null,
    cornerPolicyRescueConfidence: 0.8,
    cornerPolicyRescueOutsetPct: 1,
    cornerPolicyHullOutsetPct: 2.4,
    cornerCandidateQuad: null,
    cornerCandidateSource: null,
    cornerCandidateConfidence: null,
  };
}

describe("autoCorrectPhoto provenance threading (T15 P2)", () => {
  it("preserves orientationScope and cornerOutsetPct from the native result", async () => {
    invokeMock.mockResolvedValue(nativeResult());
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "smart" });
    expect(result.orientationScope).toBe("full-frame");
    expect(result.cornerOutsetPct).toBe(1);
  });

  it("defaults both to null on older natives that omit them", async () => {
    const legacy = nativeResult();
    delete (legacy as Record<string, unknown>).orientationScope;
    delete (legacy as Record<string, unknown>).cornerOutsetPct;
    invokeMock.mockResolvedValue(legacy);
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "smart" });
    expect(result.orientationScope).toBeNull();
    expect(result.cornerOutsetPct).toBeNull();
  });

  it("feeds both into the edit_state processing provenance end to end", async () => {
    invokeMock.mockResolvedValue(nativeResult());
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "smart" });
    const paramsJson = serializeEditParams(emptyEditParams());
    const stored = JSON.parse(
      withCornerProvenance(withOrientationProvenance(paramsJson, result), result),
    ) as {
      processing: {
        orientation: { scope?: string };
        corners: { outset?: number };
      };
    };
    expect(stored.processing.orientation.scope).toBe("full-frame");
    expect(stored.processing.corners.outset).toBe(1);
  });

  it("threads the preset-table identity into processing.corners.table", async () => {
    invokeMock.mockResolvedValue(nativeResult());
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "smart" });
    expect(result.cornerPolicyTable).toBe("v3-v1");
    const paramsJson = serializeEditParams(emptyEditParams());
    const stored = JSON.parse(
      withCornerProvenance(withOrientationProvenance(paramsJson, result), result),
    ) as {
      processing: {
        corners: { table?: string; level?: number };
      };
    };
    expect(stored.processing.corners.table).toBe("v3-v1");
    expect(stored.processing.corners.level).toBe(3);
  });

  it("omits the table on older natives that lack it", async () => {
    const legacy = nativeResult();
    delete (legacy as Record<string, unknown>).cornerPolicyTable;
    invokeMock.mockResolvedValue(legacy);
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "smart" });
    expect(result.cornerPolicyTable).toBeNull();
    const paramsJson = serializeEditParams(emptyEditParams());
    const stored = JSON.parse(
      withCornerProvenance(withOrientationProvenance(paramsJson, result), result),
    ) as {
      processing: {
        corners: { table?: string };
      };
    };
    expect(stored.processing.corners.table).toBeUndefined();
  });

  it("keeps mapping every other provenance field (no regressions)", async () => {
    invokeMock.mockResolvedValue(nativeResult());
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "smart" });
    expect(result.orientationSource).toBe("neural");
    expect(result.orientationModelId).toBe("pp-lcnet-doc-ori");
    expect(result.orientationProbability).toBe(0.93);
    expect(result.orientationNeuralConsulted).toBe(true);
    expect(result.cornerSource).toBe("model-rescue");
    expect(result.cornerModelConfidence).toBe(0.85);
    expect(result.cornerConsulted).toBe(true);
    expect(result.cornerPolicyLevel).toBe(3);
    expect(result.rotationDegrees).toBe(180);
  });
});

describe("I8 native close-out", () => {
  it("passes the app language through request_location_permission only when known", async () => {
    // I8 (a): the GPS dialog follows the app language; absent keeps
    // the legacy wire exactly so the native side uses the device locale.
    invokeMock.mockResolvedValueOnce({ granted: true, precise: true });
    await requestLocationPermission(true, "es");
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|request_location_permission",
      { enable: true, lang: "es" },
    );

    invokeMock.mockResolvedValueOnce({ granted: true, precise: true });
    await requestLocationPermission();
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|request_location_permission",
      {},
    );
  });

  it("opens the app system settings page through the native command", async () => {
    // I8 (b): PermissionScreen invokes exactly this command string.
    invokeMock.mockResolvedValueOnce(undefined);
    await openAppSettings();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|open_app_settings", {});
  });

  it("passes the destination batch to the camera only when named", async () => {
    // I8 (c): the native top bar shows «va a {lote}»; absent/blank
    // keeps the legacy wire exactly (mode pill only).
    invokeMock.mockResolvedValueOnce({ paths: [], locations: [] });
    await captureDocumentSession(true, "es", "AGN 1912");
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|capture_document_session",
      { gpsEnabled: true, lang: "es", batchName: "AGN 1912" },
    );

    invokeMock.mockResolvedValueOnce({ paths: [], locations: [] });
    await captureDocumentSession(true, "es");
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|capture_document_session",
      { gpsEnabled: true, lang: "es" },
    );

    invokeMock.mockResolvedValueOnce({ paths: [], locations: [] });
    await capturePhotos(false, "en", "   ");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|capture_photos", {
      gpsEnabled: false,
      lang: "en",
    });
  });
});

describe("T30-B auto-flatten wire contract (JD-A-001/002/003)", () => {
  it("sends the flatten switch, including an explicit OFF", async () => {
    invokeMock.mockResolvedValue(nativeResult());
    await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "advanced", flattenAuto: false });
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|auto_correct",
      expect.objectContaining({ mlFlattenAuto: false, mlMode: "advanced" }),
    );
  });

  it("maps the native flatten decision (bridged by Rust AutoCorrectResult)", async () => {
    invokeMock.mockResolvedValue({
      ...nativeResult(),
      dewarpAuto: true,
      dewarpModelId: "uvdoc",
      dewarpModelVersion: "8d5f0e6",
      dewarpModelSha256: "e09d",
      dewarpTau: 0.9,
      dewarpMargin: 0.1,
    });
    const result = await autoCorrectPhoto("/photos/a.jpg", "job-1", { mode: "advanced" });
    expect(result.dewarpAuto).toBe(true);
    expect(result.dewarpModelVersion).toBe("8d5f0e6");
    expect(result.dewarpModelSha256).toBe("e09d");
    expect(result.dewarpTau).toBe(0.9);
    expect(result.dewarpMargin).toBe(0.1);
  });

  it("sends dewarpBestEffort with the auto dewarp step", async () => {
    invokeMock.mockResolvedValue({ path: "/e.jpg", width: 1, height: 1, bytes: 1 });
    await editPhoto("/photos/a.jpg", { dewarp: true, mlMode: "advanced", dewarpBestEffort: true });
    expect(invokeMock).toHaveBeenCalledWith(
      "plugin:capture|edit_photo",
      expect.objectContaining({ dewarp: true, mlMode: "advanced", dewarpBestEffort: true }),
    );
  });
});
