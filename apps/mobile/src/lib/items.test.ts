import { describe, expect, it } from "vitest";
import {
  defaultItemTitle,
  formatItemDate,
  itemStateLabel,
  itemTypeLabel,
  metadataTitle,
  resolveItemTitle,
} from "./items";

describe("itemTypeLabel", () => {
  it("labels the three item types in Spanish", () => {
    expect(itemTypeLabel("document")).toBe("Documento");
    expect(itemTypeLabel("photo")).toBe("Foto");
    expect(itemTypeLabel("interview")).toBe("Entrevista");
  });

  it("labels the three item types in English when asked", () => {
    expect(itemTypeLabel("document", "en")).toBe("Document");
    expect(itemTypeLabel("photo", "en")).toBe("Photo");
    expect(itemTypeLabel("interview", "en")).toBe("Interview");
  });
});

describe("defaultItemTitle and resolveItemTitle", () => {
  it("has a Spanish default per type", () => {
    expect(defaultItemTitle("document")).toBe("Documento sin título");
    expect(defaultItemTitle("photo")).toBe("Foto sin título");
    expect(defaultItemTitle("interview")).toBe("Entrevista sin título");
  });

  it("has an English default per type when asked", () => {
    expect(defaultItemTitle("document", "en")).toBe("Document without title");
    expect(defaultItemTitle("photo", "en")).toBe("Photo without title");
    expect(defaultItemTitle("interview", "en")).toBe("Interview without title");
  });

  it("prefers the ficha title and falls back to the default", () => {
    expect(resolveItemTitle("document", "Carta de 1923")).toBe("Carta de 1923");
    expect(resolveItemTitle("document", "  ")).toBe("Documento sin título");
    expect(resolveItemTitle("photo", null)).toBe("Foto sin título");
    expect(resolveItemTitle("interview", undefined)).toBe("Entrevista sin título");
  });

  it("falls back to the English default when asked", () => {
    expect(resolveItemTitle("document", "  ", "en")).toBe("Document without title");
    expect(resolveItemTitle("photo", null, "en")).toBe("Photo without title");
  });
});

describe("itemStateLabel", () => {
  it("shows the consent state for interviews", () => {
    expect(itemStateLabel({ itemType: "interview", consentStatus: "pending" })).toBe(
      "Consentimiento pendiente",
    );
    expect(itemStateLabel({ itemType: "interview", consentStatus: "granted" })).toBe(
      "Consentimiento otorgado",
    );
    expect(itemStateLabel({ itemType: "interview", consentStatus: "denied" })).toBe(
      "Consentimiento denegado",
    );
  });

  it("shows the consent state in English when asked", () => {
    expect(itemStateLabel({ itemType: "interview", consentStatus: "pending" }, "en")).toBe(
      "Pending consent",
    );
    expect(itemStateLabel({ itemType: "document", pageCount: 3 }, "en")).toBe("3 pages");
  });

  it("prefers the recording state over consent for interviews", () => {
    expect(
      itemStateLabel({ itemType: "interview", consentStatus: "pending", recording: "recording" }),
    ).toBe("Grabando");
    expect(
      itemStateLabel({ itemType: "interview", consentStatus: "granted", recording: "interrupted" }),
    ).toBe("Interrumpida");
  });

  it("shows the page count for documents", () => {
    expect(itemStateLabel({ itemType: "document", pageCount: 1 })).toBe("1 página");
    expect(itemStateLabel({ itemType: "document", pageCount: 3 })).toBe("3 páginas");
  });

  it("shows nothing for photos", () => {
    expect(itemStateLabel({ itemType: "photo" })).toBeNull();
  });
});

describe("metadataTitle", () => {
  it("reads the ficha title straight from the stored metadata", () => {
    expect(metadataTitle({ title: "Entrevista 00001" })).toBe("Entrevista 00001");
  });

  it("returns an empty string when there is no usable title", () => {
    expect(metadataTitle(null)).toBe("");
    expect(metadataTitle("Entrevista 00001")).toBe("");
    expect(metadataTitle({})).toBe("");
    expect(metadataTitle({ title: 42 })).toBe("");
  });
});

describe("formatItemDate", () => {
  it("shows the captured date and time without timezone math", () => {
    expect(formatItemDate("2026-11-23T10:20:00-03:00")).toBe("2026-11-23 10:20");
  });
});

import { isCancelled } from "./items";
describe("isCancelled", () => {
  it("detects the native cancel rejections", () => {
    expect(isCancelled("Captura cancelada")).toBe(true);
    expect(isCancelled(new Error("Captura cancelada"))).toBe(true);
    expect(isCancelled("No se pudo abrir la cámara")).toBe(false);
  });
});
