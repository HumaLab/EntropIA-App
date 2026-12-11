/**
 * T8 Ajustes (S2h) helpers: consent formula + version, ficha defaults,
 * GPS and language. Pure and unit-tested; screens own the store calls.
 */

import { getSetting, listBatches, setSetting, storeSetConsentFormula } from "./store";
import { setLang, type Lang } from "./i18n";
import { requestLocationPermission } from "./capture";
import type { LocationPermissionResult } from "./capture";

/** Max chars of the consent formula (mirrors the Rust rule + contract). */
export const FORMULA_MAX_CHARS = 2000;

/** Thrown by `nextFormulaVersion` when the text is too long. */
export class FormulaTooLongError extends Error {
  constructor() {
    super("formulaTooLong");
    this.name = "FormulaTooLongError";
  }
}

/**
 * Version after saving `newText`: unchanged text keeps the version, new
 * text bumps it once. Mirrors `Store::set_consent_formula`.
 */
export function nextFormulaVersion(
  currentText: string,
  currentVersion: number,
  newText: string,
): number {
  if (Array.from(newText).length > FORMULA_MAX_CHARS) throw new FormulaTooLongError();
  const safe = Number.isFinite(currentVersion) && currentVersion >= 1 ? Math.floor(currentVersion) : 1;
  if (currentText === newText) return safe;
  return safe + 1;
}

export interface FichaDefaultsForm {
  name: string;
  coverage: string;
  language: string;
  source: string;
  rights: string;
}

export const EMPTY_FICHA_DEFAULTS: FichaDefaultsForm = {
  name: "",
  coverage: "",
  language: "",
  source: "",
  rights: "",
};

function text(value: unknown): string {
  return typeof value === "string" ? value.trim() : "";
}

/**
 * Parse the `ficha.defaults` JSON into the form. `name` reads
 * `creator` first (what FichaForm applies) with `interviewer` /
 * `investigator` as aliases (what InterviewScreen reads).
 */
export function parseFichaDefaults(json: string | null | undefined): FichaDefaultsForm {
  if (!json) return { ...EMPTY_FICHA_DEFAULTS };
  try {
    const parsed: unknown = JSON.parse(json);
    if (typeof parsed !== "object" || parsed === null) return { ...EMPTY_FICHA_DEFAULTS };
    const record = parsed as Record<string, unknown>;
    const name = text(record.creator) || text(record.interviewer) || text(record.investigator);
    return {
      name,
      coverage: text(record.coverage),
      language: text(record.language),
      source: text(record.source),
      rights: text(record.rights),
    };
  } catch {
    return { ...EMPTY_FICHA_DEFAULTS };
  }
}

/**
 * Build the `ficha.defaults` JSON from the form. The name is written as
 * both `creator` (FichaForm defaults) and `interviewer` (the participant
 * default InterviewScreen reads); blanks are dropped.
 */
export function buildFichaDefaultsJson(form: FichaDefaultsForm): string {
  const out: Record<string, string> = {};
  const name = form.name.trim();
  if (name) {
    out.creator = name;
    out.interviewer = name;
  }
  for (const key of ["coverage", "language", "source", "rights"] as const) {
    const value = form[key].trim();
    if (value) out[key] = value;
  }
  return JSON.stringify(out);
}

/** Strict GPS flag: anything but `"true"` is off. */
export function parseGpsEnabled(raw: string | null | undefined): boolean {
  return raw === "true";
}

/** S9e automatic correction after capture, stored like the GPS switch. */
export interface AutoCorrectSettings {
  documents: boolean;
  photos: boolean;
}
/**
 * T34 S7 strict Documents flag: only `"true"` corrects. Unset (a fresh
 * install before the one-time migration) reads OFF, so a fresh install
 * can never auto-correct before the migration below runs.
 */
export function parseAutoCorrectDocuments(raw: string | null | undefined): boolean {
  return raw === "true";
}

/** Photos default OFF: only `"true"` corrects. */
export function parseAutoCorrectPhotos(raw: string | null | undefined): boolean {
  return raw === "true";
}

/** Language with Spanish fallback. */
export function parseLanguage(raw: string | null | undefined): Lang {
  return raw === "en" ? "en" : "es";
}

export async function loadConsentFormula(): Promise<{ formula: string; version: number }> {
  const [formula, version] = await Promise.all([
    getSetting("consent.formula").catch(() => null),
    getSetting("consent.formula_version").catch(() => null),
  ]);
  const parsed = Number.parseInt(version ?? "1", 10);
  return {
    formula: formula ?? "",
    version: Number.isFinite(parsed) && parsed >= 1 ? parsed : 1,
  };
}

/** Save the formula; the version bumps only when the text changed. */
export async function saveConsentFormula(
  textValue: string,
): Promise<{ formula: string; version: number }> {
  const current = await loadConsentFormula();
  // Client-side length check with a mappable key; the backend enforces it too.
  nextFormulaVersion(current.formula, current.version, textValue);
  const saved = await storeSetConsentFormula(textValue);
  return { formula: saved.formula, version: saved.formulaVersion };
}

export async function loadFichaDefaultsForm(): Promise<FichaDefaultsForm> {
  const raw = await getSetting("ficha.defaults").catch(() => null);
  return parseFichaDefaults(raw);
}

export async function saveFichaDefaultsForm(form: FichaDefaultsForm): Promise<void> {
  await setSetting("ficha.defaults", buildFichaDefaultsJson(form));
}

export async function loadGpsEnabled(): Promise<boolean> {
  const raw = await getSetting("gps.enabled").catch(() => null);
  return parseGpsEnabled(raw);
}

export async function saveGpsEnabled(on: boolean): Promise<void> {
  await setSetting("gps.enabled", on ? "true" : "false");
}

/** Setting key for the Documents auto-correct switch. */
export const AUTOCORRECT_DOCUMENTS_KEY = "autocorrect.documents";

export interface AutoCorrectMigrationDeps {
  getSettingFn?: (key: string) => Promise<string | null>;
  setSettingFn?: (key: string, value: string) => Promise<void>;
  /** True when the store already holds user data. */
  hasUserDataFn?: () => Promise<boolean>;
}

/**
 * T34 S7 one-time startup migration for the Documents default (fresh
 * installs OFF, existing installs keep ON). When the switch was never
 * touched (key unset), it writes `"true"` if the store already holds
 * user data, else `"false"`; an already-set switch is never touched.
 *
 * User-data signal: any batch (lote) in the store. Batches are the
 * top-level container created before any capture, so a non-empty list
 * proves a used phone, while bare settings alone do not. Best-effort:
 * any failure resolves OFF (the strict parse reads unset as OFF too).
 */
export async function ensureAutoCorrectDocumentsDefault(
  deps: AutoCorrectMigrationDeps = {},
): Promise<boolean> {
  const getSettingFn = deps.getSettingFn ?? getSetting;
  const setSettingFn = deps.setSettingFn ?? setSetting;
  let raw: string | null;
  try {
    raw = await getSettingFn(AUTOCORRECT_DOCUMENTS_KEY);
  } catch {
    return false;
  }
  if (raw != null) return parseAutoCorrectDocuments(raw);
  let hasUserData = false;
  try {
    hasUserData =
      deps.hasUserDataFn != null
        ? await deps.hasUserDataFn()
        : (await listBatches()).length > 0;
  } catch {
    hasUserData = false;
  }
  try {
    await setSettingFn(AUTOCORRECT_DOCUMENTS_KEY, hasUserData ? "true" : "false");
  } catch {
    // Storage failure: the strict parse already reads unset as OFF.
  }
  return hasUserData;
}

export async function loadAutoCorrectSettings(): Promise<AutoCorrectSettings> {
  const [documents, photos] = await Promise.all([
    ensureAutoCorrectDocumentsDefault(),
    getSetting("autocorrect.photos").catch(() => null),
  ]);
  return {
    documents,
    photos: parseAutoCorrectPhotos(photos),
  };
}

export async function saveAutoCorrectDocuments(on: boolean): Promise<void> {
  await setSetting("autocorrect.documents", on ? "true" : "false");
}

export async function saveAutoCorrectPhotos(on: boolean): Promise<void> {
  await setSetting("autocorrect.photos", on ? "true" : "false");
}

/**
 * T51 S6/S7 setting key for «Recognize text automatically». Stored like
 * the GPS switch (`"true"`/`"false"`); OFF by default for fresh and
 * existing installs (no migration: unset already reads OFF, and the
 * loader never writes).
 */
export const OCR_AUTO_RECOGNIZE_KEY = "ocr.autoRecognize";

/** Strict auto-recognize flag: only `"true"` is on (default OFF). */
export function parseOcrAutoRecognize(raw: string | null | undefined): boolean {
  return raw === "true";
}

/** Reads the switch; unset (never touched) is OFF. Never writes. */
export async function loadOcrAutoRecognize(): Promise<boolean> {
  const raw = await getSetting(OCR_AUTO_RECOGNIZE_KEY).catch(() => null);
  return parseOcrAutoRecognize(raw);
}

/** Persists the switch under its own key. */
export async function saveOcrAutoRecognize(on: boolean): Promise<void> {
  await setSetting(OCR_AUTO_RECOGNIZE_KEY, on ? "true" : "false");
}

/**
 * T6 S7 phase-1c neural processing mode (stored like the GPS switch):
 * - `"classic"` (default) behaves exactly like today: no model runs.
 * - `"smart"` ("Inteligente") uses installed INTELLIGENT-tier models.
 * - `"advanced"` ("Avanzada", T12) additionally uses ADVANCED-tier
 *   models (UVDoc page dewarp) when installed; without them it behaves
 *   like `"smart"`.
 */
export type MlMode = "classic" | "smart" | "advanced";

/**
 * Lenient mode parse: `"smart"` and `"advanced"` survive, anything
 * else (including garbage and missing values) is classic. Unknown
 * values must never enable the neural path.
 */
export function parseMlMode(raw: string | null | undefined): MlMode {
  const normalized = typeof raw === "string" ? raw.trim().toLowerCase() : "";
  if (normalized === "smart") return "smart";
  if (normalized === "advanced") return "advanced";
  return "classic";
}

/** Per-feature toggle for the neural orientation (default ON). */
export function parseMlDocOrientation(raw: string | null | undefined): boolean {
  return raw !== "false";
}

/**
 * T5/T6 S7 per-feature toggle for the neural page corners (default
 * ON): only meaningful in Smart/Advanced mode with docquadnet-256
 * installed (the P4 hull-agreement policy); Classic mode and a missing
 * model behave exactly like today.
 */
export function parseMlPageCorners(raw: string | null | undefined): boolean {
  return raw !== "false";
}

/**
 * T30-B S7 per-feature toggle for the automatic flatten (default
 * ON): only meaningful in Advanced mode with the grid weights
 * installed (the frozen A7 variant); Classic/Smart never flatten
 * automatically and the manual «Aplanar página» is unaffected.
 */
export function parseMlFlattenAuto(raw: string | null | undefined): boolean {
  return raw !== "false";
}

export interface MlSettings {
  mode: MlMode;
  docOrientation: boolean;
  pageCorners: boolean;
  /**
   * T30-B S7: automatic curved-page flattening in Advanced mode
   * (default true). Travels to the native `auto_correct` job like
   * `pageCorners`; the native side additionally requires the grid
   * weights (without them the job just skips the flatten).
   * Stored as `ml.flattenAuto`.
   */
  flattenAuto: boolean;
  /**
   * D6 step 3: the «Recorte automático» slider level (1..5, default 3).
   * Travels to the native `auto_correct` job like `pageCorners`; the
   * native side clamps it and maps it to the measured preset (middle
   * = recommended default). Stored as `ml.cropLevel`.
   */
  cropLevel: number;
}

/** Default slider level: the recommended middle (preset 3). */
export const ML_CROP_LEVEL_DEFAULT = 3;

/**
 * Clamp any numeric value into the 1..5 slider range (rounds to an
 * integer; non-finite input falls back to the default). Shared by the
 * Settings slider and the persistence helpers so the UI and the store
 * can never disagree on what a valid level is.
 */
export function clampMlCropLevel(level: number): number {
  if (!Number.isFinite(level)) return ML_CROP_LEVEL_DEFAULT;
  return Math.min(5, Math.max(1, Math.round(level)));
}

/**
 * Lenient crop-level parse: anything unparseable falls back to the
 * default, anything out of range clamps into 1..5 (a corrupt setting
 * can never crash the policy or silently disable the crop).
 */
export function parseMlCropLevel(raw: string | null | undefined): number {
  if (raw == null) return ML_CROP_LEVEL_DEFAULT;
  const parsed = Number.parseInt(String(raw).trim(), 10);
  if (!Number.isFinite(parsed)) return ML_CROP_LEVEL_DEFAULT;
  return Math.min(5, Math.max(1, parsed));
}

export async function loadMlSettings(): Promise<MlSettings> {
  const [mode, docOrientation, pageCorners, cropLevel, flattenAuto] =
    await Promise.all([
      getSetting("ml.mode").catch(() => null),
      getSetting("ml.docOrientation").catch(() => null),
      getSetting("ml.pageCorners").catch(() => null),
      getSetting("ml.cropLevel").catch(() => null),
      getSetting("ml.flattenAuto").catch(() => null),
    ]);
  return {
    mode: parseMlMode(mode),
    docOrientation: parseMlDocOrientation(docOrientation),
    pageCorners: parseMlPageCorners(pageCorners),
    cropLevel: parseMlCropLevel(cropLevel),
    flattenAuto: parseMlFlattenAuto(flattenAuto),
  };
}

export async function saveMlMode(mode: MlMode): Promise<void> {
  await setSetting("ml.mode", mode);
}

export async function saveMlDocOrientation(on: boolean): Promise<void> {
  await setSetting("ml.docOrientation", on ? "true" : "false");
}

export async function saveMlPageCorners(on: boolean): Promise<void> {
  await setSetting("ml.pageCorners", on ? "true" : "false");
}

/** Persist the automatic-flatten switch (default ON). */
export async function saveMlFlattenAuto(on: boolean): Promise<void> {
  await setSetting("ml.flattenAuto", on ? "true" : "false");
}

/** Persist the «Recorte automático» slider level (1..5, clamped). */
export async function saveMlCropLevel(level: number): Promise<void> {
  await setSetting("ml.cropLevel", String(clampMlCropLevel(level)));
}

/**
 * R3-002: reload just the persisted crop level (default 3, clamped
 * through the same parser as the full settings load). The Settings
 * slider calls this after a failed save so it never keeps showing a
 * level that is not in effect.
 */
export async function loadMlCropLevel(): Promise<number> {
  const raw = await getSetting("ml.cropLevel").catch(() => null);
  return parseMlCropLevel(raw);
}

/**
 * True when the Tauri IPC bridge is present (`window.__TAURI_INTERNALS__`
 * in Tauri v2, `__TAURI__` legacy). In plain `vite dev` / desktop without
 * the shell both markers are absent and every `invoke` throws.
 */
export function isTauriBridgePresent(): boolean {
  try {
    const scope = globalThis as unknown as Record<string, unknown>;
    if (scope.__TAURI_INTERNALS__ != null) return true;
    if (scope.__TAURI__ != null) return true;
    if (typeof window !== "undefined") {
      const view = window as unknown as Record<string, unknown>;
      if (view.__TAURI_INTERNALS__ != null) return true;
      if (view.__TAURI__ != null) return true;
    }
    return false;
  } catch {
    return false;
  }
}

/** T4 S2: enabling shows the native confirm dialog; only granting precise reports `precise: true`.
 * F1 (GPS): the app language travels on the real path so the native
 * rationale renders in the app language; omitted keeps the legacy wire
 * (the native side follows the device locale). */
export async function ensurePreciseLocation(lang?: Lang | null): Promise<LocationPermissionResult> {
  const normalized = lang === "es" || lang === "en" ? lang : undefined;
  try {
    return await requestLocationPermission(undefined, normalized);
  } catch (error) {
    if (!isTauriBridgePresent()) return { granted: true, precise: true };
    throw error;
  }
}

/** T4 S2 (R1-GPS-BACKEND-BYPASS): clear the native switch (`enable: false`). */
export async function disableNativeGps(): Promise<void> {
  try {
    await requestLocationPermission(false);
  } catch (error) {
    if (isTauriBridgePresent()) throw error;
  }
}

const LANG_STORAGE_KEY = "entropia.lang";

/** Persist the language (store + local cache) and switch at runtime. */
export async function applyLanguage(next: Lang): Promise<void> {
  setLang(next);
  try {
    window.localStorage.setItem(LANG_STORAGE_KEY, next);
  } catch {
    // Private storage may refuse; the store setting is the source of truth.
  }
  try {
    await setSetting("language", next);
  } catch {
    // Offline from the bridge (plain `vite dev`): the runtime already switched.
  }
}

/** Restore the persisted language at startup (store first, cache fallback). */
export async function loadLanguage(): Promise<Lang> {
  try {
    const stored = await getSetting("language").catch(() => null);
    const parsed = parseLanguage(stored);
    if (stored === "es" || stored === "en") {
      setLang(parsed);
      return parsed;
    }
  } catch {
    // Fall through to the local cache.
  }
  try {
    const cached = window.localStorage.getItem(LANG_STORAGE_KEY);
    const parsed = parseLanguage(cached);
    setLang(parsed);
    return parsed;
  } catch {
    setLang("es");
    return "es";
  }
}
