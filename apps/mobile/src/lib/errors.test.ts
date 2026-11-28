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

/**
 * R2-009/R2-010 coupling: exact user-facing literals from the
 * CapturePlugin model commands (companion `MODEL_ERR_*` constants in
 * `plugins/tauri-plugin-capture/android/src/main/java/app/tauri/capture/CapturePlugin.kt`).
 * If Kotlin renames one, update both sides; this test pins the TS side.
 */
const KOTLIN_MODEL_ERRORS = [
  "No se encontró el modelo",
  "Ya hay una descarga en curso para este modelo",
  "No se pudo descargar el modelo",
  "Instalación cancelada",
  "No se pudo instalar el modelo",
  "No se pudo borrar el modelo",
  "No se pudo listar los modelos",
  "No se pudo medir el espacio usado",
  "No hay selector de archivos disponible",
  "No se pudo leer el archivo elegido",
  "Este modelo necesita varios archivos",
];

describe("Kotlin model error coupling (R2-009/R2-010)", () => {
  it("pins every Kotlin model literal to a friendly message", () => {
    expect(KOTLIN_MODEL_ERRORS.length).toBeGreaterThan(0);
    for (const message of KOTLIN_MODEL_ERRORS) {
      expect(friendlyBackendError(message, "es")).not.toMatch(/^Error:/);
      expect(friendlyBackendError(message, "en")).not.toMatch(/^Error:/);
    }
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

/**
 * T12 R3-02 dewarp rejections: the native side distinguishes the two
 * gates (Advanced mode off vs the model missing), so both literals
 * need friendly es/en text. Mirrored by the `DEWARP_ERR_*` constants
 * in `CapturePlugin.kt` — rename on both sides, keep them exact.
 */
const KOTLIN_DEWARP_ERRORS = [
  "El modelo de aplanado no está instalado",
  "El aplanado necesita el modo Avanzada",
  "No se pudo aplanar la página",
];

describe("dewarp errors (T12 R3-02)", () => {
  it("pins every Kotlin dewarp literal to a friendly message", () => {
    for (const message of KOTLIN_DEWARP_ERRORS) {
      expect(friendlyBackendError(message, "es")).not.toMatch(/^Error:/);
      expect(friendlyBackendError(message, "en")).not.toMatch(/^Error:/);
    }
  });

  it("distinguishes model-not-installed from needs-advanced in both languages", () => {
    const missingEs = friendlyBackendError("El modelo de aplanado no está instalado", "es");
    const modeEs = friendlyBackendError("El aplanado necesita el modo Avanzada", "es");
    expect(missingEs).toContain("modelo");
    expect(modeEs).toContain("Avanzada");
    expect(missingEs).not.toBe(modeEs);
    const missingEn = friendlyBackendError("El modelo de aplanado no está instalado", "en");
    const modeEn = friendlyBackendError("El aplanado necesita el modo Avanzada", "en");
    expect(missingEn).toContain("model");
    expect(modeEn).toContain("Advanced");
    expect(missingEn).not.toBe(modeEn);
  });
});

/** T15 P2: the photo-burst total failure is a known backend-style message. */
describe("burst save failure (T15 P2)", () => {
  it("maps the burst failure in both languages with no raw Error: prefix", () => {
    expect(friendlyBackendError("No se pudo guardar la ráfaga", "es")).toBe(
      "No se pudo guardar la ráfaga",
    );
    expect(friendlyBackendError("No se pudo guardar la ráfaga", "en")).toBe(
      "Could not save the burst",
    );
    expect(friendlyBackendError("Could not save the burst", "es")).toBe(
      "No se pudo guardar la ráfaga",
    );
    expect(friendlyBackendError("Could not save the burst", "en")).toBe(
      "Could not save the burst",
    );
  });
});
