import { describe, expect, it, vi } from "vitest";

// RED: `first-capture` module does not exist yet (BLOCKER finding 1:
// App.svelte first capture calls capture without the GPS setting).
import {
  captureFirstDocument,
  captureFirstPhoto,
  captureFirstPhotos,
  documentCapturedAt,
  isCameraDeniedFailure,
  shouldShowGpsNoFixNotice,
} from "./first-capture";
import type { CapturePhotoResult, DocumentSession } from "./capture";

/** Newer natives report `approximate` + accuracies; `capture.ts` types are
 * frozen, so tests cast the wire shape (extra keys survive at runtime). */
function wireSession(raw: unknown): DocumentSession {
  return raw as unknown as DocumentSession;
}

function wirePhoto(raw: unknown): CapturePhotoResult {
  return raw as unknown as CapturePhotoResult;
}

describe("first capture GPS plumbing (App.svelte regression)", () => {
  it("forwards the GPS setting to the document session capture", async () => {
    const captureSession = vi.fn(async (_gps: boolean) => ({
      paths: ["/a.jpg"],
      locations: ["written"] as ("written" | "none")[],
    }));
    const result = await captureFirstDocument({
      loadGps: async () => true,
      captureSession,
    });
    expect(captureSession).toHaveBeenCalledWith(true);
    expect(result.paths).toEqual(["/a.jpg"]);
    expect(result.gpsEnabled).toBe(true);
    expect(result.noFix).toBe(false);
  });

  it("reports a no-fix notice when GPS is on but the session has no location", async () => {
    const result = await captureFirstDocument({
      loadGps: async () => true,
      captureSession: async (_gps: boolean) => ({
        paths: ["/a.jpg", "/b.jpg"],
        locations: ["written", "none"] as ("written" | "none")[],
      }),
    });
    expect(result.noFix).toBe(true);
  });

  it("forwards the GPS setting to the single photo capture", async () => {
    const captureSingle = vi.fn(async (_gps: boolean) => ({
      path: "/p.jpg",
      location: "none" as const,
    }));
    const result = await captureFirstPhoto({
      loadGps: async () => true,
      captureSingle,
    });
    expect(captureSingle).toHaveBeenCalledWith(true);
    expect(result.noFix).toBe(true);
  });

  it("treats a GPS loader failure as GPS off (never blocks capture)", async () => {
    const captureSingle = vi.fn(async (_gps: boolean) => ({
      path: "/p.jpg",
    }));
    const result = await captureFirstPhoto({
      loadGps: async () => {
        throw new Error("no store");
      },
      captureSingle,
    });
    expect(captureSingle).toHaveBeenCalledWith(false);
    expect(result.noFix).toBe(false);
  });

  it("computes the no-fix notice purely from gps + location", () => {
    expect(shouldShowGpsNoFixNotice(true, "none")).toBe(true);
    expect(shouldShowGpsNoFixNotice(true, "written")).toBe(false);
    expect(shouldShowGpsNoFixNotice(false, "none")).toBe(false);
  });

  it("returns the first session fix as coords, null with GPS off", async () => {
    const withFix = await captureFirstDocument({
      loadGps: async () => true,
      captureSession: async (_gps: boolean) => ({
        paths: ["/a.jpg", "/b.jpg"],
        locations: ["none", "written"] as ("written" | "none")[],
        latitudes: [null, -34.90569],
        longitudes: [null, -56.16447],
      }),
    });
    expect(withFix.coords).toEqual({ latitude: -34.90569, longitude: -56.16447 });

    const gpsOff = await captureFirstDocument({
      loadGps: async () => false,
      captureSession: async (_gps: boolean) => ({
        paths: ["/a.jpg"],
        locations: ["written"] as ("written" | "none")[],
        latitudes: [-34.90569],
        longitudes: [-56.16447],
      }),
    });
    expect(gpsOff.coords).toBeNull();
  });

  it("returns the photo fix as coords, null without a fix", async () => {
    const withFix = await captureFirstPhoto({
      loadGps: async () => true,
      captureSingle: async (_gps: boolean) => ({
        path: "/p.jpg",
        location: "written" as const,
        latitude: -34.90569,
        longitude: -56.16447,
      }),
    });
    expect(withFix.coords).toEqual({ latitude: -34.90569, longitude: -56.16447 });

    const noFix = await captureFirstPhoto({
      loadGps: async () => true,
      captureSingle: async (_gps: boolean) => ({ path: "/p.jpg", location: "none" as const }),
    });
    expect(noFix.coords).toBeNull();
  });
});

describe("approximate fixes (S6 coarse fallback)", () => {
  it("reports the worst approximate accuracy without a no-fix", async () => {
    const result = await captureFirstDocument({
      loadGps: async () => true,
      captureSession: async (_gps: boolean) =>
        wireSession({
          paths: ["/a.jpg", "/b.jpg"],
          locations: ["written", "approximate"],
          latitudes: [-34.90569, -34.9057],
          longitudes: [-56.16447, -56.16448],
          accuracies: [30, 200],
        }),
    });
    expect(result.noFix).toBe(false);
    expect(result.approxAccuracyM).toBe(200);
  });

  it("keeps the no-fix banner when a shot has no fix at all", async () => {
    const result = await captureFirstDocument({
      loadGps: async () => true,
      captureSession: async (_gps: boolean) =>
        wireSession({
          paths: ["/a.jpg", "/b.jpg"],
          locations: ["approximate", "none"],
          accuracies: [120, null],
        }),
    });
    expect(result.noFix).toBe(true);
    expect(result.approxAccuracyM).toBe(120);
  });

  it("reports no approximate accuracy for precise shots", async () => {
    const result = await captureFirstDocument({
      loadGps: async () => true,
      captureSession: async (_gps: boolean) =>
        wireSession({
          paths: ["/a.jpg"],
          locations: ["written"],
          accuracies: [30],
        }),
    });
    expect(result.noFix).toBe(false);
    expect(result.approxAccuracyM).toBeNull();
  });

  it("reports the single photo approximate accuracy", async () => {
    const approx = await captureFirstPhoto({
      loadGps: async () => true,
      captureSingle: async (_gps: boolean) =>
        wirePhoto({ path: "/p.jpg", location: "approximate", accuracy: 150 }),
    });
    expect(approx.noFix).toBe(false);
    expect(approx.approxAccuracyM).toBe(150);

    const precise = await captureFirstPhoto({
      loadGps: async () => true,
      captureSingle: async (_gps: boolean) =>
        wirePhoto({ path: "/p.jpg", location: "written", accuracy: 12 }),
    });
    expect(precise.noFix).toBe(false);
    expect(precise.approxAccuracyM).toBeNull();
  });

  it("burst reports per-shot approximate accuracy", async () => {
    const result = await captureFirstPhotos({
      loadGps: async () => true,
      captureBurst: async (_gps: boolean) =>
        wireSession({
          paths: ["/a.jpg", "/b.jpg"],
          locations: ["approximate", "written"],
          accuracies: [250.4, 20],
        }),
    });
    expect(result.noFix).toBe(false);
    expect(result.approxAccuracyM).toBe(250);
  });
});

describe("per-shot capture times (takenAt passthrough)", () => {
  it("passes the session takenAt through for documents", async () => {
    const result = await captureFirstDocument({
      loadGps: async () => false,
      captureSession: async (_gps: boolean) => ({
        paths: ["/a.jpg", "/b.jpg"],
        takenAt: [1000, 2000],
      }),
    });
    expect(result.takenAtList).toEqual([1000, 2000]);
  });

  it("passes the burst takenAt through for photos", async () => {
    const result = await captureFirstPhotos({
      loadGps: async () => false,
      captureBurst: async (_gps: boolean) => ({ paths: ["/a.jpg"], takenAt: [3000] }),
    });
    expect(result.takenAtList).toEqual([3000]);
  });

  it("reads an empty list without the extra (older natives)", async () => {
    const result = await captureFirstDocument({
      loadGps: async () => false,
      captureSession: async (_gps: boolean) => ({ paths: ["/a.jpg"] }),
    });
    expect(result.takenAtList).toEqual([]);
  });

  it("prefers the first page time for the document captured_at", () => {
    expect(
      documentCapturedAt({ paths: ["/a.jpg"], takenAt: [1000, 2000] }, new Date(9999)),
    ).toBe(new Date(1000).toISOString());
    expect(documentCapturedAt({ paths: ["/a.jpg"] }, new Date(9999))).toBe(
      new Date(9999).toISOString(),
    );
    expect(
      documentCapturedAt({ paths: ["/a.jpg"], takenAt: [null] }, new Date(9999)),
    ).toBe(new Date(9999).toISOString());
  });
});

describe("camera-denied detection (F1)", () => {
  it("recognizes the native and friendly camera-denied texts in both languages", () => {
    expect(isCameraDeniedFailure(new Error("Permiso de cámara denegado"))).toBe(true);
    expect(isCameraDeniedFailure("Permiso de cámara denegado.")).toBe(true);
    expect(isCameraDeniedFailure("Camera permission denied.")).toBe(true);
    expect(isCameraDeniedFailure("Camera permission denied")).toBe(true);
  });

  it("ignores other capture failures", () => {
    expect(isCameraDeniedFailure(new Error("No se pudo tomar la foto"))).toBe(false);
    expect(isCameraDeniedFailure("Permiso de micrófono denegado.")).toBe(false);
    expect(isCameraDeniedFailure(null)).toBe(false);
  });
});
