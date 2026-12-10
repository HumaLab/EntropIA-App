/**
 * T6 S7 phase-1c model management (facade over the capture plugin model
 * commands + pure formatting helpers). Downloads only happen on explicit
 * user action, never automatically; without models the app behaves like
 * today (classic mode).
 */

import { invoke } from "@tauri-apps/api/core";
import { stringsFor, type Lang } from "./i18n";

/** Catalog id of the page-orientation model (mirrors NeuralSettings). */
export const ORIENTATION_MODEL_ID = "pp-lcnet-doc-ori";

/** Catalog id of the page-corner model (mirrors NeuralSettings). */
export const CORNER_MODEL_ID = "docquadnet-256";

/** T12 B: catalog id of the page-dewarp model (mirrors NeuralSettings). */
export const DEWARP_MODEL_ID = "uvdoc";

/** T42 S7: catalog id of the text-recognition model (mirrors NeuralSettings). */
export const OCR_MODEL_ID = "ocr";

/**
 * T51 S6/S7: catalog id of the fast text-recognition model (same tiny
 * detector, tiny recognizer; mirrors `NeuralSettings.OCR_FAST_MODEL_ID`).
 * Only the automatic background path uses it; the manual panel always
 * runs the full model.
 */
export const OCR_FAST_MODEL_ID = "ocr-fast";

/** Integrity state of one catalog model on disk (mirrors ModelStatus). */
export type ModelStatus = "installed" | "partial" | "notInstalled" | "corrupt";

export interface ModelFileInfo {
  name: string;
  bytes: number;
  sha256: string;
}

export type ModelTier = "intelligent" | "advanced";

/** One catalog entry with its on-disk state (from `list_models`). */
export interface ModelInfo {
  id: string;
  version: string;
  task: string;
  displayName: string;
  tier: ModelTier;
  format: string;
  license: string;
  licenseUrl: string;
  sourceUrl: string;
  files: ModelFileInfo[];
  status: ModelStatus;
  bytesDone: number;
  totalBytes: number;
  /**
   * T18 S4/S6 true when verified legacy weights back inference while
   * the current revision is missing (absent on old natives: no update).
   */
  updateAvailable?: boolean | null;
  /**
   * T18 S4/S6 installed weights version backing inference (current or
   * legacy; absent on old natives and when nothing is installed).
   */
  installedVersion?: string | null;
}

/** Outcome of `download_model` / `install_model_from_file`. */
export type DownloadStatus = "installed" | "cancelled" | "failed" | "checksumMismatch";

export interface DownloadOutcome {
  status: DownloadStatus;
  reason?: string | null;
  bytesDone?: number | null;
}

export interface DeleteOutcome {
  deleted: boolean;
}

export interface ModelsUsage {
  bytes: number;
}

/**
 * T42 S7 friendly catalog task names in the app language. Every entry
 * renders through the same path (no per-model special case); unknown
 * task ids fall back to the raw string so future catalog additions
 * keep showing.
 */
export function modelTaskLabel(task: string, lang: Lang): string {
  const s = stringsFor(lang);
  switch (task) {
    case "doc-orientation":
      return s.modelTaskDocOrientation;
    case "page-corners":
      return s.modelTaskPageCorners;
    case "page-dewarp":
      return s.modelTaskPageDewarp;
    case "text-recognition":
      return s.modelTaskTextRecognition;
    case "text-recognition-fast":
      return s.modelTaskTextRecognitionFast;
    default:
      return task;
  }
}

/** Human size: `512 B`, `2.0 KB`, `6.5 MB`. Never negative or NaN. */
export function formatModelBytes(bytes: number): string {
  const safe = typeof bytes === "number" && Number.isFinite(bytes) ? Math.max(0, bytes) : 0;
  if (safe < 1024) return `${Math.floor(safe)} B`;
  if (safe < 1024 * 1024) return `${(safe / 1024).toFixed(1)} KB`;
  return `${(safe / (1024 * 1024)).toFixed(1)} MB`;
}

/**
 * Download progress 0..1 from a `list_models` entry: installed reads 1,
 * a partial download reads done/total, anything else reads 0.
 */
export function downloadFraction(info: ModelInfo): number {
  if (info.status === "installed") return 1;
  if (info.status !== "partial") return 0;
  if (!(info.totalBytes > 0)) return 0;
  const fraction = info.bytesDone / info.totalBytes;
  if (!Number.isFinite(fraction)) return 0;
  return Math.min(1, Math.max(0, fraction));
}

/** Only an installed (verified) model may feed inference. */
export function isModelUsable(info: ModelInfo): boolean {
  return info.status === "installed";
}

/**
 * I6 S12 true when the entry still needs downloading: not installed
 * and not corrupt-checked-out — anything neither usable nor already
 * arriving (`partial` owns its progress + Cancel instead, whether the
 * job started here or from the Settings hint). Drives the compact
 * row action and the «Descargar lo que falta» selection.
 */
export function isDownloadMissing(info: ModelInfo): boolean {
  return !isModelUsable(info) && info.status !== "partial";
}

/**
 * I6 S12 the entries «Descargar lo que falta» downloads, in catalog
 * order: every missing entry, never an installed model or an active
 * (`partial`) download.
 */
export function selectMissingModels(models: readonly ModelInfo[]): ModelInfo[] {
  return models.filter(isDownloadMissing);
}

/**
 * I6 S12 total bytes behind the «Descargar lo que falta (X MB)»
 * label: the summed catalog size of the missing entries. Guards
 * garbage sizes the same way `formatModelBytes` does.
 */
export function missingModelsBytes(models: readonly ModelInfo[]): number {
  return selectMissingModels(models).reduce((total, entry) => {
    const bytes =
      typeof entry.totalBytes === "number" && Number.isFinite(entry.totalBytes)
        ? Math.max(0, entry.totalBytes)
        : 0;
    return total + bytes;
  }, 0);
}

/**
 * R3-001 true when the entry offers Delete: installed (usable), a
 * partial download, or a corrupt install. The update offer never
 * replaces it: an update-available entry is installed, so both the
 * Update and the Delete buttons show together.
 */
export function isDeleteVisible(info: ModelInfo): boolean {
  return isModelUsable(info) || info.status === "partial" || info.status === "corrupt";
}

/**
 * T18 S4/S6 true when verified legacy weights are installed while the
 * current revision is missing: the old model keeps working and the
 * Models screen offers the update. Absent on old natives (no update).
 */
export function isUpdateAvailable(info: ModelInfo): boolean {
  return info.updateAvailable === true;
}

/**
 * Raw catalog entries with status. The Rust shim (`mobile.rs`
 * `list_models`) returns the array directly, so no envelope shape is
 * accepted here (R2-004: match the contract exactly).
 */
export async function listModels(): Promise<ModelInfo[]> {
  return invoke<ModelInfo[]>("plugin:capture|list_models", {});
}

/**
 * Starts (or resumes) the download of one model on a background thread
 * and resolves when it settles (installed, cancelled or failed).
 * Progress is pollable through {@link listModels} while it runs
 * (a `partial` entry carries `bytesDone`/`totalBytes`).
 */
export function downloadModel(id: string): Promise<DownloadOutcome> {
  return invoke<DownloadOutcome>("plugin:capture|download_model", { id });
}

/** Cancels a running `download_model` job (best-effort). */
export function cancelModelDownload(id: string): Promise<void> {
  return invoke<void>("plugin:capture|cancel_model_download", { id });
}

/** Deletes every installed file of one model (`{deleted}`). */
export function deleteModel(id: string): Promise<DeleteOutcome> {
  return invoke<DeleteOutcome>("plugin:capture|delete_model", { id });
}

/**
 * Installs one model from a user-picked file through SAF
 * (`ACTION_OPEN_DOCUMENT`, mirroring save/export): the picker opens,
 * the chosen stream must match the catalog sha256 exactly, otherwise
 * the install reports `checksumMismatch`. No network involved (D11).
 */
export function installModelFromFile(id: string): Promise<DownloadOutcome> {
  return invoke<DownloadOutcome>("plugin:capture|install_model_from_file", { id });
}

/** Outcome status of `install_model_files_from_picker`. */
export type InstallFilesStatus = "installed" | "partial" | "failed" | "checksumMismatch";

/**
 * T53 S4/S7 receipt of `install_model_files_from_picker` (multi-file
 * models): `installed` names the catalog files now installed and
 * verified, `missing` the catalog files still missing (empty when the
 * model is usable), `unknown` the picked names with no catalog match
 * (skipped, never installed). `reason` travels only on `failed`.
 * Every list defaults to empty so older payloads never fabricate.
 */
export interface InstallFilesOutcome {
  status: InstallFilesStatus;
  installed?: string[] | null;
  missing?: string[] | null;
  unknown?: string[] | null;
  reason?: string | null;
}

/**
 * T53 S4/S7 installs a multi-file model from user-picked files
 * (`ACTION_OPEN_DOCUMENT` with multi selection): every picked file is
 * matched to the catalog by name (exact catalog name, else the
 * original HF file name) and each match installs hashed/atomic
 * (checksumMismatch on wrong bytes). Unknown names are skipped and
 * reported; verified siblings stay on disk (resumable).
 */
export function installModelFilesFromPicker(id: string): Promise<InstallFilesOutcome> {
  return invoke<InstallFilesOutcome>("plugin:capture|install_model_files_from_picker", { id });
}

/**
 * T53 S4/S7 installed/total counts from a picker receipt for the
 * «installed n of m files» line: done is the now-installed names,
 * total adds the still-missing names. Missing lists read empty.
 */
export function installFilesCounts(outcome: InstallFilesOutcome): {
  done: number;
  total: number;
} {
  const done = Array.isArray(outcome.installed) ? outcome.installed.length : 0;
  const missing = Array.isArray(outcome.missing) ? outcome.missing.length : 0;
  return { done, total: done + missing };
}

/**
 * Total bytes under the model store, including partial downloads. The
 * Rust shim (`mobile.rs` `models_usage`) returns `{bytes}`, so no bare
 * number shape is accepted here (R2-004: match the contract exactly).
 */
export async function modelsUsage(): Promise<ModelsUsage> {
  return invoke<ModelsUsage>("plugin:capture|models_usage", {});
}
