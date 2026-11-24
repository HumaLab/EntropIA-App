import { describe, expect, it } from "vitest";
import {
  buildFichaDefaultsJson,
  nextFormulaVersion,
  parseFichaDefaults,
  parseGpsEnabled,
  parseLanguage,
} from "./settings";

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
