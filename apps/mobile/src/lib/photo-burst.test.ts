import { describe, expect, it, vi } from "vitest";

// R11 S11: photo burst — the camera stays open and each shutter press
// saves one photo; on return ONE photo item per shot is created.
// RED: `photo-burst` and the burst entry points do not exist yet.
import { burstReturnRoute, burstShotsFromSession, createPhotoBurstItems } from "./photo-burst";
import { friendlyBackendError } from "./errors";
import { captureFirstPhotos } from "./first-capture";
import { sessionCoordsList } from "./gps";
import { formatLocalDateTime } from "./defaults";
import type { DocumentSession } from "./capture";

/** Newer natives report `approximate` + accuracies; `capture.ts` types are
 * frozen, so tests cast the wire shape (extra keys survive at runtime). */
function wireSession(raw: unknown): DocumentSession {
  return raw as unknown as DocumentSession;
}

describe("R11 photo burst session shape", () => {
  it("builds one shot per path with per-shot location and coords", () => {
    const shots = burstShotsFromSession(
      {
        paths: ["/a.jpg", "/b.jpg"],
        locations: ["written", "none"],
        latitudes: [-34.90569, null],
        longitudes: [-56.16447, null],
      },
      true,
    );
    expect(shots).toHaveLength(2);
    expect(shots[0]).toEqual({
      path: "/a.jpg",
      location: "written",
      coords: { latitude: -34.90569, longitude: -56.16447 },
      accuracyM: null,
      takenAtMs: null,
    });
    expect(shots[1]).toEqual({ path: "/b.jpg", location: "none", coords: null, accuracyM: null, takenAtMs: null });
  });

  it("never yields coordinates with GPS off", () => {
    const shots = burstShotsFromSession(
      {
        paths: ["/a.jpg"],
        locations: ["written"],
        latitudes: [-34.90569],
        longitudes: [-56.16447],
      },
      false,
    );
    expect(shots[0].coords).toBeNull();
  });

  it("lists per-shot coords parallel to paths", () => {
    expect(
      sessionCoordsList(
        { latitudes: [-34.90569, null], longitudes: [-56.16447, null] },
        true,
      ),
    ).toEqual([{ latitude: -34.90569, longitude: -56.16447 }, null]);
    expect(sessionCoordsList({ latitudes: [-34.9], longitudes: [-56.1] }, false)).toEqual([
      null,
    ]);
    expect(sessionCoordsList({}, true)).toEqual([]);
  });
});

describe("R11 first photo burst (GPS plumbing)", () => {
  it("forwards GPS to the burst capture and reports no-fix per shot", async () => {
    const captureBurst = vi.fn(async (_gps: boolean) => ({
      paths: ["/a.jpg", "/b.jpg"],
      locations: ["written", "none"] as ("written" | "none")[],
      latitudes: [-34.9, null],
      longitudes: [-56.1, null],
    }));
    const result = await captureFirstPhotos({ loadGps: async () => true, captureBurst });
    expect(captureBurst).toHaveBeenCalledWith(true);
    expect(result.paths).toEqual(["/a.jpg", "/b.jpg"]);
    expect(result.noFix).toBe(true);
    expect(result.coordsList).toEqual([{ latitude: -34.9, longitude: -56.1 }, null]);
  });

  it("treats a GPS loader failure as GPS off", async () => {
    const captureBurst = vi.fn(async (_gps: boolean) => ({ paths: ["/a.jpg"] }));
    const result = await captureFirstPhotos({
      loadGps: async () => {
        throw new Error("no store");
      },
      captureBurst,
    });
    expect(captureBurst).toHaveBeenCalledWith(false);
    expect(result.noFix).toBe(false);
  });
});

describe("R11 burst items flow (N shots -> N items)", () => {
  function depsWithFailures(failAt: number[]) {
    const created: string[] = [];
    let calls = 0;
    return {
      now: () => new Date("2026-11-24T17:05:00"),
      appLang: "es" as const,
      loadDefaultsForm: async () => ({
        name: "",
        coverage: "",
        language: "",
        source: "",
        rights: "",
      }),
      createItem: vi.fn(async () => {
        const index = calls++;
        if (failAt.includes(index)) throw new Error("db full");
        const id = `item-${index}`;
        created.push(id);
        return { id } as never;
      }),
      registerFile: vi.fn(async () => undefined as never),
      enqueueAutoCorrect: vi.fn(),
      created,
    };
  }

  it("creates one photo item per shot", async () => {
    const deps = depsWithFailures([]);
    const session = {
      paths: ["/a.jpg", "/b.jpg", "/c.jpg"],
      locations: ["none", "none", "none"] as ("written" | "none")[],
    };
    const result = await createPhotoBurstItems("batch-1", session, false, deps);
    expect(result.itemIds).toHaveLength(3);
    expect(result.failed).toBe(0);
    expect(deps.createItem).toHaveBeenCalledTimes(3);
    expect(deps.registerFile).toHaveBeenCalledTimes(3);
    expect(deps.enqueueAutoCorrect).toHaveBeenCalledTimes(3);
  });

  it("a failing shot does not block the others (partial failure)", async () => {
    const deps = depsWithFailures([1]);
    const session = {
      paths: ["/a.jpg", "/b.jpg", "/c.jpg"],
      locations: ["none", "none", "none"] as ("written" | "none")[],
    };
    const result = await createPhotoBurstItems("batch-1", session, false, deps);
    expect(result.itemIds).toHaveLength(2);
    expect(result.failed).toBe(1);
    expect(deps.registerFile).toHaveBeenCalledTimes(2);
  });

  it("opens the single photo when exactly one shot succeeded", () => {
    expect(burstReturnRoute("batch-1", ["only"])).toEqual({
      screen: "photo",
      itemId: "only",
    });
  });

  it("opens the batch when the burst produced several photos", () => {
    expect(burstReturnRoute("batch-1", ["a", "b"])).toEqual({
      screen: "batch",
      batchId: "batch-1",
    });
  });
});

/** Minimal burst pipeline: every shot registers, nothing auto-corrects. */
function burstDeps(nextId: () => string) {
  return {
    now: () => new Date("2026-11-24T17:05:00"),
    appLang: "es" as const,
    loadDefaultsForm: async () => ({
      name: "",
      coverage: "",
      language: "",
      source: "",
      rights: "",
    }),
    createItem: async () => ({ id: nextId() }),
    registerFile: async () => undefined,
    enqueueAutoCorrect: () => undefined,
  };
}

describe("approximate fixes (S6 coarse fallback)", () => {
  it("carries per-shot accuracy, nulling garbage and GPS-off values", () => {
    const shots = burstShotsFromSession(
      wireSession({
        paths: ["/a.jpg", "/b.jpg", "/c.jpg"],
        locations: ["approximate", "written", "none"],
        accuracies: [200, 30, null],
      }),
      true,
    );
    expect(shots.map((shot) => shot.accuracyM)).toEqual([200, 30, null]);

    const off = burstShotsFromSession(
      wireSession({
        paths: ["/a.jpg"],
        locations: ["approximate"],
        accuracies: [200],
      }),
      false,
    );
    expect(off[0].accuracyM).toBeNull();
  });

  it("reports the worst approximate accuracy without a no-fix", async () => {
    let created = 0;
    const session = wireSession({
      paths: ["/a.jpg", "/b.jpg"],
      locations: ["approximate", "written"],
      accuracies: [250.4, 20],
    });
    const result = await createPhotoBurstItems("batch-1", session, true, burstDeps(() => `item-${created++}`));
    expect(result.noFix).toBe(false);
    expect(result.approxAccuracyM).toBe(250);
  });

  it("keeps the no-fix banner when a shot has no fix at all", async () => {
    let created = 0;
    const session = wireSession({
      paths: ["/a.jpg", "/b.jpg"],
      locations: ["approximate", "none"],
      accuracies: [120, null],
    });
    const result = await createPhotoBurstItems("batch-1", session, true, burstDeps(() => `item-${created++}`));
    expect(result.noFix).toBe(true);
    expect(result.approxAccuracyM).toBe(120);
  });
});

describe("per-shot capture times (takenAt)", () => {
  it("carries each shot's own time, null when the native omits it", () => {
    const shots = burstShotsFromSession(
      { paths: ["/a.jpg", "/b.jpg"], takenAt: [1700000000000, null] },
      false,
    );
    expect(shots[0].takenAtMs).toBe(1700000000000);
    expect(shots[1].takenAtMs).toBeNull();
  });

  it("reads null without the extra (older natives)", () => {
    const shots = burstShotsFromSession({ paths: ["/a.jpg"] }, false);
    expect(shots[0].takenAtMs).toBeNull();
  });

  it("stamps each item with its own shot time, falling back to the return time", async () => {
    const seen: string[] = [];
    const metas: Record<string, string>[] = [];
    const deps = {
      now: () => new Date("2026-11-24T17:05:00.000Z"),
      appLang: "es" as const,
      loadDefaultsForm: async () => ({
        name: "",
        coverage: "",
        language: "",
        source: "",
        rights: "",
      }),
      createItem: vi.fn(
        async (
          _batchId: string,
          _itemType: string,
          capturedAt: string,
          metadataJson: string,
        ) => {
          seen.push(capturedAt);
          metas.push(JSON.parse(metadataJson));
          return { id: `item-${seen.length}` };
        },
      ),
      registerFile: vi.fn(async () => undefined),
      enqueueAutoCorrect: vi.fn(),
    };
    const session = {
      paths: ["/a.jpg", "/b.jpg", "/c.jpg"],
      takenAt: [1700000000000, null, 1700000060000],
    };
    const result = await createPhotoBurstItems("batch-1", session, false, deps);
    expect(result.itemIds).toHaveLength(3);
    expect(seen[0]).toBe(new Date(1700000000000).toISOString());
    expect(seen[1]).toBe(new Date("2026-11-24T17:05:00.000Z").toISOString());
    expect(seen[2]).toBe(new Date(1700000060000).toISOString());
    // The ficha default date (minute precision) uses each shot's own time.
    expect(metas[0].date).toBe(formatLocalDateTime(new Date(1700000000000)));
    expect(metas[2].date).toBe(formatLocalDateTime(new Date(1700000060000)));
    expect(metas[0].date).not.toBe(metas[2].date);
  });
});

/** T15 P2: the total-failure throw is i18n-routed (no literal Spanish). */
describe("burst total failure message (T15 P2 i18n)", () => {
  function failingDeps(appLang: "es" | "en") {
    return {
      now: () => new Date("2026-11-24T17:05:00"),
      appLang,
      loadDefaultsForm: async () => ({
        name: "",
        coverage: "",
        language: "",
        source: "",
        rights: "",
      }),
      createItem: async (): Promise<{ id: string }> => {
        throw new Error("db full");
      },
      registerFile: async () => undefined,
      enqueueAutoCorrect: () => undefined,
    };
  }

  it("rejects in Spanish when the app language is es", async () => {
    await expect(
      createPhotoBurstItems("batch-1", { paths: ["/a.jpg"] }, false, failingDeps("es")),
    ).rejects.toThrow("No se pudo guardar la ráfaga");
  });

  it("rejects in English when the app language is en", async () => {
    await expect(
      createPhotoBurstItems("batch-1", { paths: ["/a.jpg"] }, false, failingDeps("en")),
    ).rejects.toThrow("Could not save the burst");
  });

  it("both messages map through friendlyBackendError with no raw Error: prefix", async () => {
    for (const appLang of ["es", "en"] as const) {
      const failure = await createPhotoBurstItems(
        "batch-1",
        { paths: ["/a.jpg"] },
        false,
        failingDeps(appLang),
      ).catch((error: unknown) => error);
      expect(failure).toBeInstanceOf(Error);
      for (const lang of ["es", "en"] as const) {
        expect(friendlyBackendError(failure, lang)).not.toMatch(/^Error:/);
      }
    }
  });
});
