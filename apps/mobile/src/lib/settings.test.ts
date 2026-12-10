import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import {
  buildFichaDefaultsJson,
  loadAutoCorrectSettings,
  nextFormulaVersion,
  parseAutoCorrectDocuments,
  parseAutoCorrectPhotos,
  parseFichaDefaults,
  parseGpsEnabled,
  parseLanguage,
  saveAutoCorrectDocuments,
  saveAutoCorrectPhotos,
} from "./settings";

beforeEach(() => {
  invokeMock.mockReset();
});

describe("nextFormulaVersion", () => {
  it("bumps the version only when the text changes", () => {
    expect(nextFormulaVersion("Hola", 2, "Hola")).toBe(2);
    expect(nextFormulaVersion("Hola", 2, "Otra")).toBe(3);
    expect(nextFormulaVersion("", 1, "Nueva")).toBe(2);
  });

  it("rejects formulas over 2000 chars", () => {
    expect(() => nextFormulaVersion("a", 1, "x".repeat(2001))).toThrow();
  });
});

describe("ficha defaults alignment", () => {
  it("parses the stored JSON into the form fields", () => {
    const form = parseFichaDefaults(
      '{"creator":"Ana","coverage":"Montevideo","language":"es","source":"AGN","rights":"CC"}',
    );
    expect(form).toEqual({
      name: "Ana",
      coverage: "Montevideo",
      language: "es",
      source: "AGN",
      rights: "CC",
    });
  });

  it("reads the interviewer key as the name for backwards compatibility", () => {
    expect(parseFichaDefaults('{"interviewer":"Beto"}').name).toBe("Beto");
    expect(parseFichaDefaults("no-json").name).toBe("");
  });

  it("writes creator and interviewer together so both screens read it", () => {
    const json = buildFichaDefaultsJson({
      name: "Ana",
      coverage: "",
      language: "es",
      source: "",
      rights: "",
    });
    const parsed = JSON.parse(json) as Record<string, string>;
    expect(parsed.creator).toBe("Ana");
    expect(parsed.interviewer).toBe("Ana");
    expect(parsed.language).toBe("es");
    expect(parsed).not.toHaveProperty("coverage");
  });
});

describe("gps and language parsing", () => {
  it("parses the gps flag strictly", () => {
    expect(parseGpsEnabled("true")).toBe(true);
    expect(parseGpsEnabled("false")).toBe(false);
    expect(parseGpsEnabled(null)).toBe(false);
    expect(parseGpsEnabled("sí")).toBe(false);
  });

  it("parses the language with Spanish as fallback", () => {
    expect(parseLanguage("en")).toBe("en");
    expect(parseLanguage("es")).toBe("es");
    expect(parseLanguage(null)).toBe("es");
    expect(parseLanguage("fr")).toBe("es");
  });
});

describe("automatic correction settings (T34 S7: documents default OFF)", () => {
  it("documents default OFF, photos default OFF (strict: only \"true\" corrects)", () => {
    expect(parseAutoCorrectDocuments(null)).toBe(false);
    expect(parseAutoCorrectDocuments(undefined)).toBe(false);
    expect(parseAutoCorrectDocuments("true")).toBe(true);
    expect(parseAutoCorrectDocuments("false")).toBe(false);
    expect(parseAutoCorrectDocuments("sí")).toBe(false);
    expect(parseAutoCorrectDocuments("")).toBe(false);
    expect(parseAutoCorrectPhotos(null)).toBe(false);
    expect(parseAutoCorrectPhotos(undefined)).toBe(false);
    expect(parseAutoCorrectPhotos("false")).toBe(false);
    expect(parseAutoCorrectPhotos("true")).toBe(true);
  });

  it("loads the stored switches with the documented defaults", async () => {
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve(null);
      return Promise.reject(new Error(`unexpected ${command}`));
    });
    await expect(loadAutoCorrectSettings()).resolves.toEqual({
      documents: false,
      photos: false,
    });
  });

  it("loads stored false/true over the defaults", async () => {
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "autocorrect.documents") return Promise.resolve("false");
      if (args.key === "autocorrect.photos") return Promise.resolve("true");
      return Promise.resolve(null);
    });
    await expect(loadAutoCorrectSettings()).resolves.toEqual({
      documents: false,
      photos: true,
    });
  });

  it("saves each switch under its own key, like the GPS switch", async () => {
    invokeMock.mockResolvedValue(undefined);
    await saveAutoCorrectDocuments(false);
    await saveAutoCorrectPhotos(true);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "autocorrect.documents",
      value: "false",
    });
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "autocorrect.photos",
      value: "true",
    });
  });
});

describe("T34 S7 one-time documents migration (fresh OFF, existing keep ON)", () => {
  async function ensure() {
    const { ensureAutoCorrectDocumentsDefault } = await import("./settings");
    return ensureAutoCorrectDocumentsDefault();
  }

  function mockStore(docs: string | null, batches: unknown) {
    invokeMock.mockImplementation((command: string, args?: { key: string }) => {
      if (command === "store_get_setting") {
        if (args?.key === "autocorrect.documents") return Promise.resolve(docs);
        return Promise.resolve(null);
      }
      if (command === "store_list_batches") {
        if (batches instanceof Error) return Promise.reject(batches);
        return Promise.resolve(batches);
      }
      if (command === "store_set_setting") return Promise.resolve(undefined);
      return Promise.reject(new Error(`unexpected ${command}`));
    });
  }

  it("fresh install (unset, no batches) migrates to OFF", async () => {
    mockStore(null, []);
    await expect(ensure()).resolves.toBe(false);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "autocorrect.documents",
      value: "false",
    });
  });

  it("existing install (unset, batches present) migrates to ON", async () => {
    mockStore(null, [{ id: "b1" }]);
    await expect(ensure()).resolves.toBe(true);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "autocorrect.documents",
      value: "true",
    });
  });

  it("leaves an already-set switch untouched", async () => {
    mockStore("false", [{ id: "b1" }]);
    await expect(ensure()).resolves.toBe(false);
    expect(invokeMock).not.toHaveBeenCalledWith(
      "store_set_setting",
      expect.objectContaining({ key: "autocorrect.documents" }),
    );
    mockStore("true", []);
    await expect(ensure()).resolves.toBe(true);
    expect(invokeMock).not.toHaveBeenCalledWith(
      "store_set_setting",
      expect.objectContaining({ key: "autocorrect.documents" }),
    );
  });

  it("a failed user-data probe stays OFF without throwing", async () => {
    mockStore(null, new Error("no bridge"));
    await expect(ensure()).resolves.toBe(false);
  });

  it("loadAutoCorrectSettings migrates an unset switch from stored batches", async () => {
    mockStore(null, [{ id: "b1" }]);
    await expect(loadAutoCorrectSettings()).resolves.toEqual({
      documents: true,
      photos: false,
    });
  });
});

describe("neural processing settings (T6 S7 phase-1c)", () => {
  it("keeps a stored advanced mode as advanced (T12: real Advanced mode)", async () => {
    const { parseMlMode } = await import("./settings");
    expect(parseMlMode("advanced")).toBe("advanced");
  });

  it("loads a stored advanced mode as advanced (T12)", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "ml.mode") return Promise.resolve("advanced");
      return Promise.resolve(null);
    });
    await expect(loadMlSettings()).resolves.toEqual({
      mode: "advanced",
      docOrientation: true,
      pageCorners: true,
      cropLevel: 3,
      flattenAuto: true,
    });
  });

  it("parses the ml mode with classic as fallback", async () => {
    const { parseMlMode } = await import("./settings");
    expect(parseMlMode(null)).toBe("classic");
    expect(parseMlMode(undefined)).toBe("classic");
    expect(parseMlMode("classic")).toBe("classic");
    expect(parseMlMode("smart")).toBe("smart");
    expect(parseMlMode("turbo")).toBe("classic");
    expect(parseMlMode("")).toBe("classic");
  });

  it("parses the orientation toggle defaulting ON", async () => {
    const { parseMlDocOrientation } = await import("./settings");
    expect(parseMlDocOrientation(null)).toBe(true);
    expect(parseMlDocOrientation(undefined)).toBe(true);
    expect(parseMlDocOrientation("true")).toBe(true);
    expect(parseMlDocOrientation("false")).toBe(false);
  });

  it("parses the page-corners toggle defaulting ON", async () => {
    const { parseMlPageCorners } = await import("./settings");
    expect(parseMlPageCorners(null)).toBe(true);
    expect(parseMlPageCorners(undefined)).toBe(true);
    expect(parseMlPageCorners("true")).toBe(true);
    expect(parseMlPageCorners("false")).toBe(false);
  });

  it("loads the stored mode and toggle with the documented defaults", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve(null);
      return Promise.reject(new Error(`unexpected ${command}`));
    });
    await expect(loadMlSettings()).resolves.toEqual({
      mode: "classic",
      docOrientation: true,
      pageCorners: true,
      cropLevel: 3,
      flattenAuto: true,
    });
  });

  it("loads stored smart/off over the defaults", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "ml.mode") return Promise.resolve("smart");
      if (args.key === "ml.docOrientation") return Promise.resolve("false");
      if (args.key === "ml.pageCorners") return Promise.resolve("false");
      return Promise.resolve(null);
    });
    await expect(loadMlSettings()).resolves.toEqual({
      mode: "smart",
      docOrientation: false,
      pageCorners: false,
      cropLevel: 3,
      flattenAuto: true,
    });
  });

  it("parses the crop level clamping 1..5 with default 3", async () => {
    const { parseMlCropLevel } = await import("./settings");
    expect(parseMlCropLevel(null)).toBe(3);
    expect(parseMlCropLevel(undefined)).toBe(3);
    expect(parseMlCropLevel("")).toBe(3);
    expect(parseMlCropLevel("abc")).toBe(3);
    expect(parseMlCropLevel("3")).toBe(3);
    expect(parseMlCropLevel("1")).toBe(1);
    expect(parseMlCropLevel("5")).toBe(5);
    expect(parseMlCropLevel("0")).toBe(1);
    expect(parseMlCropLevel("-4")).toBe(1);
    expect(parseMlCropLevel("6")).toBe(5);
    expect(parseMlCropLevel("99")).toBe(5);
    expect(parseMlCropLevel("2.9")).toBe(2);
  });

  it("loads the stored crop level with default 3", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "ml.cropLevel") return Promise.resolve("4");
      return Promise.resolve(null);
    });
    await expect(loadMlSettings()).resolves.toEqual({
      mode: "classic",
      docOrientation: true,
      pageCorners: true,
      cropLevel: 4,
      flattenAuto: true,
    });
  });

  it("parses the flatten-auto switch defaulting ON", async () => {
    const { parseMlFlattenAuto } = await import("./settings");
    expect(parseMlFlattenAuto(null)).toBe(true);
    expect(parseMlFlattenAuto(undefined)).toBe(true);
    expect(parseMlFlattenAuto("true")).toBe(true);
    expect(parseMlFlattenAuto("false")).toBe(false);
  });

  it("loads a stored flatten-auto off over the default", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "ml.flattenAuto") return Promise.resolve("false");
      return Promise.resolve(null);
    });
    await expect(loadMlSettings()).resolves.toMatchObject({ flattenAuto: false });
  });

  it("saves the flatten-auto switch under its own key", async () => {
    const { saveMlFlattenAuto } = await import("./settings");
    invokeMock.mockResolvedValue(undefined);
    await saveMlFlattenAuto(false);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.flattenAuto",
      value: "false",
    });
  });

  it("clamps a corrupt stored crop level into 1..5", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "ml.cropLevel") return Promise.resolve("99");
      return Promise.resolve(null);
    });
    await expect(loadMlSettings()).resolves.toMatchObject({ cropLevel: 5 });
  });

  it("saves the crop level under its own key", async () => {
    const { saveMlCropLevel } = await import("./settings");
    invokeMock.mockResolvedValue(undefined);
    await saveMlCropLevel(2);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.cropLevel",
      value: "2",
    });
  });

  it("clamps out-of-range saves through the shared helper", async () => {
    const { saveMlCropLevel } = await import("./settings");
    invokeMock.mockResolvedValue(undefined);
    await saveMlCropLevel(99);
    await saveMlCropLevel(Number.NaN);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.cropLevel",
      value: "5",
    });
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.cropLevel",
      value: "3",
    });
  });

  it("saves the mode and toggle under their own keys", async () => {
    const { saveMlMode, saveMlDocOrientation, saveMlPageCorners } = await import("./settings");
    invokeMock.mockResolvedValue(undefined);
    await saveMlMode("advanced");
    await saveMlDocOrientation(false);
    await saveMlPageCorners(false);
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.mode",
      value: "advanced",
    });
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.docOrientation",
      value: "false",
    });
    expect(invokeMock).toHaveBeenCalledWith("store_set_setting", {
      key: "ml.pageCorners",
      value: "false",
    });
  });
});

describe("crop level save coherence (R3-002 advisory)", () => {
  it("clamps any number into 1..5, defaulting non-finite input to 3", async () => {
    const { clampMlCropLevel } = await import("./settings");
    expect(clampMlCropLevel(3)).toBe(3);
    expect(clampMlCropLevel(2.4)).toBe(2);
    expect(clampMlCropLevel(2.6)).toBe(3);
    expect(clampMlCropLevel(0)).toBe(1);
    expect(clampMlCropLevel(-4)).toBe(1);
    expect(clampMlCropLevel(6)).toBe(5);
    expect(clampMlCropLevel(Number.NaN)).toBe(3);
    expect(clampMlCropLevel(Number.POSITIVE_INFINITY)).toBe(3);
  });

  it("reloads the persisted crop level so a failed save can revert", async () => {
    const { loadMlCropLevel } = await import("./settings");
    invokeMock.mockImplementation((command: string) => {
      if (command === "store_get_setting") return Promise.resolve("4");
      return Promise.reject(new Error("unexpected"));
    });
    await expect(loadMlCropLevel()).resolves.toBe(4);
  });

  it("falls back to the default when the stored value is missing or corrupt", async () => {
    const { loadMlCropLevel } = await import("./settings");
    invokeMock.mockResolvedValue(null);
    await expect(loadMlCropLevel()).resolves.toBe(3);
    invokeMock.mockResolvedValue("no-nivel");
    await expect(loadMlCropLevel()).resolves.toBe(3);
  });

  it("a save followed by a reload round-trips the clamped level", async () => {
    const { loadMlCropLevel, saveMlCropLevel } = await import("./settings");
    const stored = new Map<string, string>();
    invokeMock.mockImplementation((command: string, args: { key: string; value: string }) => {
      if (command === "store_set_setting") {
        stored.set(args.key, args.value);
        return Promise.resolve(undefined);
      }
      if (command === "store_get_setting") {
        return Promise.resolve(stored.get(args.key) ?? null);
      }
      return Promise.reject(new Error("unexpected"));
    });
    // The slider tried 99: the store holds the clamped 5, so the
    // reload after a failure shows the level that is in effect.
    await saveMlCropLevel(99);
    await expect(loadMlCropLevel()).resolves.toBe(5);
  });
});

describe("advanced mode storage (T12 S7)", () => {
  it("stores advanced as advanced instead of normalizing to smart", async () => {
    const { parseMlMode } = await import("./settings");
    expect(parseMlMode("advanced")).toBe("advanced");
    expect(parseMlMode(" Advanced ")).toBe("advanced");
  });
});

describe("ensurePreciseLocation app language (T37: GPS rationale in app lang)", () => {
  it("forwards the explicit app language to request_location_permission", async () => {
    vi.stubGlobal("__TAURI_INTERNALS__", {});
    try {
      const { ensurePreciseLocation } = await import("./settings");
      invokeMock.mockResolvedValue({ granted: true, precise: true });
      await ensurePreciseLocation("en");
      expect(invokeMock).toHaveBeenCalledWith(
        "plugin:capture|request_location_permission",
        { lang: "en" },
      );
      invokeMock.mockClear();
      invokeMock.mockResolvedValue({ granted: true, precise: true });
      await ensurePreciseLocation("es");
      expect(invokeMock).toHaveBeenCalledWith(
        "plugin:capture|request_location_permission",
        { lang: "es" },
      );
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it("keeps the legacy wire (no lang) when no language is given", async () => {
    vi.stubGlobal("__TAURI_INTERNALS__", {});
    try {
      const { ensurePreciseLocation } = await import("./settings");
      invokeMock.mockResolvedValue({ granted: true, precise: true });
      await ensurePreciseLocation();
      expect(invokeMock).toHaveBeenCalledWith(
        "plugin:capture|request_location_permission",
        {},
      );
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
