import { describe, expect, it, vi } from "vitest";

// R11 S11: photo burst — the camera stays open and each shutter press
// saves one photo; on return ONE photo item per shot is created.
// RED: `photo-burst` and the burst entry points do not exist yet.
import { burstReturnRoute, burstShotsFromSession, createPhotoBurstItems } from "./photo-burst";
import { captureFirstPhotos } from "./first-capture";
import { sessionCoordsList } from "./gps";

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
    });
    expect(shots[1]).toEqual({ path: "/b.jpg", location: "none", coords: null });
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
