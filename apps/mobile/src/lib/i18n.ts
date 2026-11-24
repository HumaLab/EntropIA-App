/**
 * UI strings (T2, ready for T8). Keys are English, values are Spanish for
 * now; the `en` table keeps the same shape so Ajustes can switch languages
 * later by just flipping `Lang`.
 */

export type Lang = "es" | "en";

export const es = {
  appTitle: "EntropIA App",
  batches: "Lotes",
  batch: "Lote",
  noBatches: "Todavía no hay lotes.",
  createBatch: "Crear lote",
  batchNamePrompt: "Nombre del lote",
  batchNamePlaceholder: "Archivo General, caja 12",
  batchNameEmpty: "El nombre no puede estar vacío.",
  batchNameTooLong: "El nombre no puede pasar los 100 caracteres.",
  rename: "Renombrar",
  delete: "Borrar",
  deleteBatchDisabled: "Solo se puede borrar un lote vacío.",
  itemsCount: "ítems",
  spaceUsed: "Espacio usado",
  backToBatches: "Volver a Lotes",
  noItems: "Todavía no hay capturas en este lote.",
  newDocument: "Documento",
  newPhoto: "Foto",
  newInterview: "Entrevista",
  export: "Exportar",
  settings: "Ajustes",
  documentPlaceholder: "La captura de documentos llega en la T3.",
  photoPlaceholder: "La captura de fotos llega en la T4.",
  interviewPlaceholder: "La grabación de entrevistas llega en la T5.",
  exportPlaceholder: "La exportación del paquete llega en la T6.",
  settingsPlaceholder: "Los ajustes de idioma y valores por defecto llegan en la T8.",
  loading: "Cargando…",
  loadError: "No se pudo cargar. Reintentá.",
  retry: "Reintentar",
  cancel: "Cancelar",
  save: "Guardar",
};

export type Strings = typeof es;

export const en: Strings = {
  appTitle: "EntropIA App",
  batches: "Batches",
  batch: "Batch",
  noBatches: "No batches yet.",
  createBatch: "New batch",
  batchNamePrompt: "Batch name",
  batchNamePlaceholder: "General Archive, box 12",
  batchNameEmpty: "The name cannot be empty.",
  batchNameTooLong: "The name cannot exceed 100 characters.",
  rename: "Rename",
  delete: "Delete",
  deleteBatchDisabled: "Only an empty batch can be deleted.",
  itemsCount: "items",
  spaceUsed: "Space used",
  backToBatches: "Back to Batches",
  noItems: "No captures in this batch yet.",
  newDocument: "Document",
  newPhoto: "Photo",
  newInterview: "Interview",
  export: "Export",
  settings: "Settings",
  documentPlaceholder: "Document capture arrives in T3.",
  photoPlaceholder: "Photo capture arrives in T4.",
  interviewPlaceholder: "Interview recording arrives in T5.",
  exportPlaceholder: "Package export arrives in T6.",
  settingsPlaceholder: "Language and default settings arrive in T8.",
  loading: "Loading…",
  loadError: "Could not load. Try again.",
  retry: "Retry",
  cancel: "Cancel",
  save: "Save",
};

/** Active language; Spanish until T8 adds the switch. */
export let lang: Lang = "es";

export function setLang(next: Lang): void {
  lang = next;
}

export function stringsFor(language: Lang): Strings {
  return language === "en" ? en : es;
}

/** Current-language strings for `App.svelte` (`s` is short on purpose). */
export function currentStrings(): Strings {
  return stringsFor(lang);
}
