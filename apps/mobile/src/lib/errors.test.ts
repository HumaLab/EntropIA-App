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
  "El nuevo modelo no se pudo cargar; se mantiene la versión anterior",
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

/**
 * T42 S7 OCR rejections: the native side distinguishes the missing
 * model from a failed recognition, so both literals need friendly
 * es/en text. Mirrored by the `OCR_ERR_*` constants in
 * `CapturePlugin.kt` — rename on both sides, keep them exact.
 */
const KOTLIN_OCR_ERRORS = [
  "El modelo de reconocimiento de texto no está instalado",
  "No se pudo reconocer el texto",
];

describe("ocr errors (T42 S7)", () => {
  it("pins every Kotlin OCR literal to a friendly message", () => {
    for (const message of KOTLIN_OCR_ERRORS) {
      expect(friendlyBackendError(message, "es")).not.toMatch(/^Error:/);
      expect(friendlyBackendError(message, "en")).not.toMatch(/^Error:/);
    }
  });

  it("distinguishes model-not-installed from recognition failure in both languages", () => {
    const missingEs = friendlyBackendError(
      "El modelo de reconocimiento de texto no está instalado",
      "es",
    );
    const failedEs = friendlyBackendError("No se pudo reconocer el texto", "es");
    expect(missingEs).toContain("Modelos");
    expect(failedEs).toContain("de nuevo");
    expect(missingEs).not.toBe(failedEs);
    const missingEn = friendlyBackendError(
      "El modelo de reconocimiento de texto no está instalado",
      "en",
    );
    const failedEn = friendlyBackendError("No se pudo reconocer el texto", "en");
    expect(missingEn).toContain("Models");
    expect(failedEn).toContain("again");
    expect(missingEn).not.toBe(failedEn);
  });
});

/**
 * T33 S7 open-url rejections: the native side only opens `https:` URLs
 * and rejects anything else, so both literals need friendly es/en
 * text. Mirrored by the `OPEN_URL_ERR_*` constants in `OpenUrl.kt` —
 * rename on both sides, keep them exact.
 */
const KOTLIN_OPEN_URL_ERRORS = ["Enlace no válido", "No se pudo abrir el enlace"];

describe("open-url errors (T33 S7)", () => {
  it("pins every Kotlin open-url literal to a friendly message", () => {
    for (const message of KOTLIN_OPEN_URL_ERRORS) {
      expect(friendlyBackendError(message, "es")).not.toMatch(/^Error:/);
      expect(friendlyBackendError(message, "en")).not.toMatch(/^Error:/);
    }
  });

  it("tells the user to copy the address when the browser cannot open", () => {
    expect(friendlyBackendError("No se pudo abrir el enlace", "es")).toContain("navegador");
    expect(friendlyBackendError("No se pudo abrir el enlace", "en")).toContain("browser");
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

/**
 * T15 P2: every native reject/error literal must map to friendly es/en
 * text, or the UI shows `Error: …`. This fixture extracts the literals
 * straight from the Kotlin sources (`invoke.reject`, `fail`,
 * `EditFailure`, `error =` assignments, the `MODEL_ERR_*`/`DEWARP_ERR_*`
 * constants and `emptyMessage` fallbacks) and fails on any unmapped
 * one — when a native adds a literal, add its es/en entry in
 * `./errors` beside it.
 */
const KOTLIN_LITERAL_PATTERNS = [
  /invoke\.reject\(\s*(?:[A-Za-z0-9_.]+\s*\?:\s*)?"([^"$]+)"/g,
  /\bfail\("([^"$]+)"/g,
  /EditFailure\("([^"]+)"/g,
  /error\s*=\s*"([^"]+)"/g,
  /const val (?:MODEL_ERR_\w+|DEWARP_ERR_\w+|OPEN_URL_ERR_\w+|RESUME_BT_CONNECTING_ES|STOPPING_ES)\s*=\s*"([^"]+)"/g,
  /emptyMessage\s*=\s*"([^"]+)"/g,
];

function extractKotlinLiterals(source: string): string[] {
  const found = new Set<string>();
  for (const pattern of KOTLIN_LITERAL_PATTERNS) {
    pattern.lastIndex = 0;
    for (const match of source.matchAll(pattern)) {
      let literal = match[1];
      // Interpolated templates (`"Filtro no válido: $value"`): the
      // static prefix is what `friendlyBackendError` maps (colon head).
      if (literal.includes("$")) {
        literal = literal.slice(0, literal.indexOf("$")).trim().replace(/:\s*$/, "");
      }
      // User-facing Spanish starts uppercase; technical constants
      // (`"error"`, `"idle"`, …) never reach the UI as rejects.
      if (/^[A-Z\u00C0-\u00D1\u00D3\u00D6\u00D9\u00DD\u00C1\u00C9\u00CD\u00D3\u00DA\u00D1]/.test(literal)) {
        found.add(literal);
      }
    }
  }
  return [...found];
}

describe("native literal extraction (T15 P2)", () => {
  it("maps every Kotlin reject/error literal in es+en", async () => {
    const { readdirSync, readFileSync } = await import("node:fs");
    const { join, dirname } = await import("node:path");
    const { fileURLToPath } = await import("node:url");
    const here = dirname(fileURLToPath(import.meta.url));
    const kotlinRoot = join(
      here,
      "../../../../plugins/tauri-plugin-capture/android/src/main/java",
    );
    const files: string[] = [];
    const walk = (dir: string): void => {
      for (const entry of readdirSync(dir, { withFileTypes: true })) {
        const full = join(dir, entry.name);
        if (entry.isDirectory()) walk(full);
        else if (entry.name.endsWith(".kt")) files.push(full);
      }
    };
    walk(kotlinRoot);
    expect(files.length).toBeGreaterThan(0);
    const literals = new Set<string>();
    for (const file of files) {
      for (const literal of extractKotlinLiterals(readFileSync(file, "utf8"))) {
        literals.add(literal);
      }
    }
    expect(literals.size).toBeGreaterThan(0);
    const unmapped: string[] = [];
    for (const literal of [...literals].sort()) {
      if (
        friendlyBackendError(literal, "es").startsWith("Error:") ||
        friendlyBackendError(literal, "en").startsWith("Error:")
      ) {
        unmapped.push(literal);
      }
    }
    expect(unmapped).toEqual([]);
  });
});

describe("recording start while a stop is finalizing", () => {
  const literal = "Se está cerrando la grabación; probá de nuevo en unos segundos";
  it("maps the native gate message in both languages without the Error prefix", () => {
    expect(friendlyBackendError(literal, "es")).toBe(
      "Se está cerrando la grabación; probá de nuevo en unos segundos.",
    );
    expect(friendlyBackendError(new Error(literal), "en")).toBe(
      "The recording is still closing; try again in a few seconds.",
    );
  });
});

describe("system settings open failure (F1)", () => {
  it("maps the open_app_settings rejection in both languages", () => {
    expect(friendlyBackendError("No se pudieron abrir los ajustes", "es")).toContain(
      "ajustes del sistema",
    );
    expect(friendlyBackendError(new Error("No se pudieron abrir los ajustes"), "en")).toContain(
      "system settings",
    );
  });
});
