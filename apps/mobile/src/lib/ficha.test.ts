import { describe, expect, it } from "vitest";
import {
  FICHA_FIELDS,
  applyFichaDefaults,
  editedProvisionalFields,
  normalizeFicha,
  parseProvisionalFields,
  parseSubjects,
  validateFicha,
} from "./ficha";

describe("FICHA_FIELDS", () => {
  it("follows the PLAN table: documents carry all nine fields", () => {
    expect(FICHA_FIELDS.document).toEqual([
      "title",
      "description",
      "date",
      "creator",
      "coverage",
      "language",
      "source",
      "subject",
      "rights",
    ]);
  });

  it("photos skip language but keep source", () => {
    expect(FICHA_FIELDS.photo).toContain("source");
    expect(FICHA_FIELDS.photo).not.toContain("language");
    expect(FICHA_FIELDS.photo[0]).toBe("title");
  });
});

describe("parseSubjects", () => {
  it("splits on semicolons and drops empties", () => {
    expect(parseSubjects("puerto; comercio;  ")).toEqual(["puerto", "comercio"]);
    expect(parseSubjects("")).toEqual([]);
  });
});

describe("normalizeFicha", () => {
  it("trims text, drops empties and builds the subject list", () => {
    const out = normalizeFicha(
      { title: "  Carta  ", description: "", subject: "puerto;comercio", language: "es" },
      "document",
    );
    expect(out.metadata.title).toBe("Carta");
    expect(out.metadata).not.toHaveProperty("description");
    expect(out.metadata.subject).toEqual(["puerto", "comercio"]);
  });

  it("drops fields that do not apply to the item type", () => {
    const out = normalizeFicha({ title: "Mesa", language: "es", source: "caja 3" }, "photo");
    expect(out.metadata).not.toHaveProperty("language");
    expect(out.metadata.source).toBe("caja 3");
  });
});

describe("provisional fields (R6 S6c)", () => {
  it("parses the stored marks, dropping anything outside date/coverage", () => {
    expect(parseProvisionalFields(["date", "coverage"])).toEqual(["date", "coverage"]);
    expect(parseProvisionalFields(["coverage", "date", "date", "title"])).toEqual([
      "coverage",
      "date",
    ]);
    expect(parseProvisionalFields([])).toEqual([]);
    expect(parseProvisionalFields(null)).toEqual([]);
    expect(parseProvisionalFields("date")).toEqual([]);
  });

  it("editing a marked field clears its mark", () => {
    const initial = { title: "Carta", date: "2026-11-24 17:05", coverage: "AGN" };
    expect(
      editedProvisionalFields(initial, { ...initial, date: "1923?" }, ["date", "coverage"]),
    ).toEqual(["date"]);
    expect(editedProvisionalFields(initial, { ...initial }, ["date", "coverage"])).toEqual([]);
  });

  it("ignores whitespace-only edits and unmarked fields", () => {
    const initial = { title: "Carta", date: "2026-11-24 17:05" };
    expect(
      editedProvisionalFields(initial, { ...initial, date: "  2026-11-24 17:05  " }, ["date"]),
    ).toEqual([]);
    expect(
      editedProvisionalFields(initial, { ...initial, title: "Otra" }, ["date"]),
    ).toEqual([]);
  });
});

describe("validateFicha", () => {
  it("requires a title of 1–500 chars", () => {
    expect(validateFicha({ title: "" }, "document")).toContain("titleMissing");
    expect(validateFicha({ title: "x".repeat(501) }, "document")).toContain("titleTooLong");
    expect(validateFicha({ title: "Carta" }, "document")).toEqual([]);
  });

  it("rejects overlong fields and subjects", () => {
    expect(validateFicha({ title: "F", description: "x".repeat(5001) }, "photo")).toContain(
      "descriptionTooLong",
    );
    expect(
      validateFicha({ title: "F", subject: Array.from({ length: 101 }, () => "t") }, "photo"),
    ).toContain("tooManySubjects");
    expect(validateFicha({ title: "F", subject: ["x".repeat(201)] }, "photo")).toContain(
      "subjectTooLong",
    );
  });

  it("rejects a photo language even when valid elsewhere", () => {
    expect(validateFicha({ title: "F", language: "es" }, "photo")).toContain(
      "fieldNotForType",
    );
    expect(validateFicha({ title: "D", language: "es" }, "document")).toEqual([]);
  });
});

describe("applyFichaDefaults", () => {
  it("fills empty fields from settings without overwriting", () => {
    const out = applyFichaDefaults(
      { title: "Carta" },
      { creator: "Ana", coverage: "Montevideo", language: "es" },
      "document",
    );
    expect(out.creator).toBe("Ana");
    expect(out.title).toBe("Carta");
  });

  it("never applies a default for a field outside the item type", () => {
    const out = applyFichaDefaults({ title: "F" }, { language: "es" }, "photo");
    expect(out).not.toHaveProperty("language");
  });
});
