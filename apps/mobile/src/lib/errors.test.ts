import { describe, expect, it } from "vitest";
import { friendlyBackendError } from "./errors";

describe("friendlyBackendError", () => {
  it("maps known store errors to friendly Spanish", () => {
    expect(friendlyBackendError("batch not found", "es")).toBe("No se encontró el lote.");
    expect(friendlyBackendError("receipt code does not match", "es")).toBe(
      "El código no coincide: la importación fue parcial, no se borró nada en bloque.",
    );
    expect(friendlyBackendError("export is not confirmed", "es")).toBe(
      "El paquete todavía no tiene el acuse confirmado.",
    );
  });

  it("maps the same errors to friendly English", () => {
    expect(friendlyBackendError("batch not found", "en")).toBe("Batch not found.");
    expect(friendlyBackendError("receipt code does not match", "en")).toBe(
      "The code does not match: the import was partial, nothing was bulk-deleted.",
    );
    expect(friendlyBackendError("export is not confirmed", "en")).toBe(
      "The package receipt is not confirmed yet.",
    );
  });

  it("maps export and plugin errors in both languages", () => {
    expect(
      friendlyBackendError("export zip is missing from the app files dir", "es"),
    ).toContain("paquete");
    expect(
      friendlyBackendError("export zip is missing from the app files dir", "en"),
    ).toContain("package");
    expect(friendlyBackendError("unsupported on this platform", "es")).toContain("plataforma");
    expect(friendlyBackendError("unsupported on this platform", "en")).toContain("platform");
  });

  it("maps model management errors in both languages (T6 S7)", () => {
    expect(friendlyBackendError("No se encontró el modelo", "es")).toContain("modelo");
    expect(friendlyBackendError("No se encontró el modelo", "en")).toContain("Model");
    expect(friendlyBackendError("No se pudo descargar el modelo", "es")).toContain("conexión");
    expect(friendlyBackendError("No se pudo descargar el modelo", "en")).toContain("connection");
    expect(
      friendlyBackendError("Ya hay una descarga en curso para este modelo", "es"),
    ).toContain("descarga");
    expect(friendlyBackendError("Instalación cancelada", "en")).toContain("cancelled");
  });

  it("maps low-space refusals to friendly es/en text", () => {
    expect(friendlyBackendError("No hay espacio suficiente para grabar", "es")).toContain(
      "espacio",
    );
    expect(friendlyBackendError("No hay espacio suficiente para grabar", "en")).toContain(
      "space",
    );
    expect(
      friendlyBackendError("No hay espacio suficiente para continuar la grabación", "es"),
    ).toContain("espacio");
    expect(
      friendlyBackendError("No hay espacio suficiente para continuar la grabación", "en"),
    ).toContain("space");
  });

  it("keeps Error objects and prefixes unknown text with Error:", () => {
    expect(friendlyBackendError(new Error("batch not found"), "es")).toBe(
      "No se encontró el lote.",
    );
    expect(friendlyBackendError("some new backend failure", "es")).toBe(
      "Error: some new backend failure",
    );
    expect(friendlyBackendError("some new backend failure", "en")).toBe(
      "Error: some new backend failure",
    );
  });

  it("maps the live-call resume refusal to friendly es/en text", () => {
    expect(
      friendlyBackendError("La llamada sigue en curso; esperá a que termine para reanudar", "es"),
    ).toContain("llamada");
    expect(
      friendlyBackendError("La llamada sigue en curso; esperá a que termine para reanudar", "en"),
    ).toContain("call");
  });

  it("maps the BT-connecting resume refusal to friendly es/en text", () => {
    const es = "Se está conectando el micrófono; esperá unos segundos y probá de nuevo";
    expect(friendlyBackendError(es, "es")).toContain("micrófono");
    expect(friendlyBackendError(es, "en")).toContain("microphone");
  });
});

describe("move errors", () => {
  it("maps a same-batch move in both languages", () => {
    expect(friendlyBackendError("item is already in that batch", "es")).toBe(
      "El registro ya está en ese lote.",
    );
    expect(friendlyBackendError("item is already in that batch", "en")).toBe(
      "The record is already in that batch.",
    );
  });
});
