import { describe, expect, it } from "vitest";
import {
  buildNewItemDefaults,
  formatLocalDateTime,
  recordingStartDateUpdate,
} from "./defaults";

function settings(over: Record<string, string> = {}) {
  return {
    name: "",
    coverage: "",
    language: "",
    source: "",
    rights: "",
    ...over,
  };
}

describe("formatLocalDateTime", () => {
  it("formats the local wall time as YYYY-MM-DD HH:MM", () => {
    expect(formatLocalDateTime(new Date(2026, 10, 24, 17, 5))).toBe("2026-11-24 17:05");
    expect(formatLocalDateTime(new Date(2026, 0, 2, 3, 4))).toBe("2026-01-02 03:04");
  });
});

describe("buildNewItemDefaults (R6 S6b-S6d)", () => {
  const now = new Date(2026, 10, 24, 17, 5);
  const coords = { latitude: -34.90569, longitude: -56.16447 };

  it("interview: recording date and GPS place, never marked", () => {
    const out = buildNewItemDefaults({
      itemType: "interview",
      now,
      coords,
      settings: settings({ name: "Ana Pérez" }),
      appLang: "es",
    });
    expect(out.metadata.date).toBe("2026-11-24 17:05");
    expect(out.metadata.coverage).toBe("-34.90569, -56.16447");
    expect(out.provisional).toEqual([]);
    expect(out.participants).toEqual([{ name: "Ana Pérez", role: "interviewer" }]);
    // Language falls back to the app language; interviews carry no creator.
    expect(out.metadata.language).toBe("es");
    expect(out.metadata).not.toHaveProperty("creator");
    expect(out.metadata).not.toHaveProperty("title");
  });

  it("interview without a fix falls back to the Ajustes place", () => {
    const out = buildNewItemDefaults({
      itemType: "interview",
      now,
      coords: null,
      settings: settings({ name: "Ana Pérez", coverage: "Montevideo" }),
      appLang: "es",
    });
    expect(out.metadata.coverage).toBe("Montevideo");
    expect(out.provisional).toEqual([]);
    expect(out.metadata.date).toBe("2026-11-24 17:05");
  });

  it("interview takes the language default when Ajustes has one", () => {
    const out = buildNewItemDefaults({
      itemType: "interview",
      now,
      coords: null,
      settings: settings({ language: "es-UY" }),
      appLang: "en",
    });
    expect(out.metadata.language).toBe("es-UY");
  });

  it("document: capture date and place, both marked provisional", () => {
    const out = buildNewItemDefaults({
      itemType: "document",
      now,
      coords,
      settings: settings({
        name: "Ana",
        coverage: "AGN",
        language: "es",
        source: "caja 3",
        rights: "CC",
      }),
      appLang: "es",
    });
    expect(out.metadata.date).toBe("2026-11-24 17:05");
    expect(out.metadata.coverage).toBe("-34.90569, -56.16447");
    expect(out.provisional).toEqual(["coverage", "date"]);
    expect(out.metadata.creator).toBe("Ana");
    expect(out.metadata.language).toBe("es");
    expect(out.metadata.source).toBe("caja 3");
    expect(out.metadata.rights).toBe("CC");
    expect(out.participants).toEqual([]);
  });

  it("document without a fix: only the date is marked, place comes from Ajustes", () => {
    const out = buildNewItemDefaults({
      itemType: "document",
      now,
      coords: null,
      settings: settings({ coverage: "AGN" }),
      appLang: "es",
    });
    expect(out.metadata.date).toBe("2026-11-24 17:05");
    expect(out.metadata.coverage).toBe("AGN");
    expect(out.provisional).toEqual(["date"]);
  });

  it("photo: capture defaults like a document but never a language", () => {
    const out = buildNewItemDefaults({
      itemType: "photo",
      now,
      coords,
      settings: settings({ name: "Ana", language: "es" }),
      appLang: "es",
    });
    expect(out.metadata.coverage).toBe("-34.90569, -56.16447");
    expect(out.provisional).toEqual(["coverage", "date"]);
    expect(out.metadata.creator).toBe("Ana");
    expect(out.metadata).not.toHaveProperty("language");
  });

  it("never invents description or subjects", () => {
    for (const itemType of ["document", "photo", "interview"] as const) {
      const out = buildNewItemDefaults({ itemType, now, coords, settings: settings(), appLang: "es" });
      expect(out.metadata).not.toHaveProperty("description");
      expect(out.metadata).not.toHaveProperty("subject");
    }
  });

  it("ignores a non-finite fix as if GPS had no signal", () => {
    const out = buildNewItemDefaults({
      itemType: "document",
      now,
      coords: { latitude: Number.NaN, longitude: -56.16447 },
      settings: settings({ coverage: "AGN" }),
      appLang: "es",
    });
    expect(out.metadata.coverage).toBe("AGN");
    expect(out.provisional).toEqual(["date"]);
  });

  it("refreshes the interview date to the recording start unless edited", () => {
    // Created 17:05, recording starts 17:09: the untouched default moves.
    expect(
      recordingStartDateUpdate(
        "2026-11-24 17:05",
        "2026-11-24T17:05:00-03:00",
        new Date(2026, 10, 24, 17, 9),
      ),
    ).toBe("2026-11-24 17:09");
    // The user edited the date: keep it.
    expect(
      recordingStartDateUpdate("1923?", "2026-11-24T17:05:00-03:00", new Date(2026, 10, 24, 17, 9)),
    ).toBeNull();
    // Same minute: nothing to change (no pointless revision bump).
    expect(
      recordingStartDateUpdate(
        "2026-11-24 17:05",
        "2026-11-24T17:05:00-03:00",
        new Date(2026, 10, 24, 17, 5, 30),
      ),
    ).toBeNull();
    // Unparseable stamps: never touch.
    expect(recordingStartDateUpdate("2026-11-24 17:05", "not-a-date", new Date())).toBeNull();
    expect(
      recordingStartDateUpdate("", "2026-11-24T17:05:00-03:00", new Date(2026, 10, 24, 17, 9)),
    ).toBeNull();
  });

  it("omits empty optionals instead of writing blanks", () => {
    const out = buildNewItemDefaults({ itemType: "photo", now, coords: null, settings: settings(), appLang: "en" });
    expect(out.metadata).not.toHaveProperty("coverage");
    expect(out.metadata).not.toHaveProperty("language");
    expect(out.participants).toEqual([]);
  });
});
