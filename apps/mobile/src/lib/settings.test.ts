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

describe("automatic correction settings (S9e)", () => {
  it("documents default ON, photos default OFF", () => {
    expect(parseAutoCorrectDocuments(null)).toBe(true);
    expect(parseAutoCorrectDocuments(undefined)).toBe(true);
    expect(parseAutoCorrectDocuments("true")).toBe(true);
    expect(parseAutoCorrectDocuments("false")).toBe(false);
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
      documents: true,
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

describe("neural processing settings (T6 S7 phase-1c)", () => {
  it("normalizes a stored legacy advanced mode to smart", async () => {
    const { parseMlMode } = await import("./settings");
    expect(parseMlMode("advanced")).toBe("smart");
  });

  it("loads a stored legacy advanced mode as smart", async () => {
    const { loadMlSettings } = await import("./settings");
    invokeMock.mockImplementation((command: string, args: { key: string }) => {
      if (command !== "store_get_setting") return Promise.reject(new Error("unexpected"));
      if (args.key === "ml.mode") return Promise.resolve("advanced");
      return Promise.resolve(null);
    });
    await expect(loadMlSettings()).resolves.toEqual({
      mode: "smart",
      docOrientation: true,
      pageCorners: true,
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
