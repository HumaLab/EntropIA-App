import { describe, expect, it } from "vitest";
import {
  FICHA_ESSENTIAL,
  FICHA_FIELDS,
  applyFichaDefaults,
  editedProvisionalFields,
  fichaExtraFields,
  normalizeFicha,
  parseProvisionalFields,
  parseSubjects,
  resolveClearProvisional,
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

describe("resolveClearProvisional (R6 S6c Confirmar wiring)", () => {
  const initial = {
    title: "Carta",
    date: "2026-11-24 17:05",
    coverage: "Montevideo",
  };

  it("sends a confirmed field even when its value never changed", () => {
    // «Confirmar» keeps the value: nothing is edited, yet the mark
    // must clear. Dropping `confirmed` from the union regresses this.
    expect(
      resolveClearProvisional(initial, { ...initial }, ["date", "coverage"], ["date"]),
    ).toEqual(["date"]);
  });

  it("unions edited and confirmed fields, edited first, without duplicates", () => {
    const current = { ...initial, date: "1923?", coverage: "Montevideo" };
    expect(
      resolveClearProvisional(initial, current, ["date", "coverage"], [
        "coverage",
        "date",
      ]),
    ).toEqual(["date", "coverage"]);
  });

  it("keeps a whitespace-only touch marked unless confirmed", () => {
    const touched = { ...initial, date: "  2026-11-24 17:05  " };
    expect(resolveClearProvisional(initial, touched, ["date", "coverage"], [])).toEqual([]);
    expect(
      resolveClearProvisional(initial, touched, ["date", "coverage"], ["coverage"]),
    ).toEqual(["coverage"]);
  });

  it("sends nothing when nothing changed and nothing was confirmed", () => {
    expect(resolveClearProvisional(initial, { ...initial }, ["date"], [])).toEqual([]);
    expect(resolveClearProvisional(initial, { ...initial }, [], [])).toEqual([]);
  });

  it("an edited field needs no explicit confirm", () => {
    const current = { ...initial, coverage: "Canelones" };
    expect(
      resolveClearProvisional(initial, current, ["date", "coverage"], []),
    ).toEqual(["coverage"]);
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

describe("ficha groups (07 s-doc/s-foto: Esencial + Más detalles)", () => {
  it("keeps title, date and coverage as the essential group", () => {
    expect(FICHA_ESSENTIAL).toEqual(["title", "date", "coverage"]);
  });

  it("lists every remaining document field as extra details", () => {
    expect(fichaExtraFields("document")).toEqual([
      "description",
      "creator",
      "language",
      "source",
      "subject",
      "rights",
    ]);
  });

  it("skips language for photos like the flat form does", () => {
    expect(fichaExtraFields("photo")).toEqual([
      "description",
      "creator",
      "source",
      "subject",
      "rights",
    ]);
  });

  it("essential + extra covers every field of each type", () => {
    for (const itemType of ["document", "photo", "interview"] as const) {
      expect([...FICHA_ESSENTIAL, ...fichaExtraFields(itemType)].sort()).toEqual(
        [...FICHA_FIELDS[itemType]].sort(),
      );
    }
  });
});
