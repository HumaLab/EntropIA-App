/**
 * Pure ficha (Dublin Core) helpers for Documento and Foto (T3/T4, S2c/S2d).
 *
 * Field sets follow `PLAN.md` «Ficha de datos»: documents carry all nine
 * fields, photos skip `language`. Limits follow `spec/package-v1.md`
 * (`metadata`). The store only requires a title; length rules here keep
 * bad data from ever reaching it. Saving still bumps the revision in the
 * store.
 */

export type ItemType = "document" | "photo" | "interview";

export type FichaField =
  | "title"
  | "description"
  | "date"
  | "creator"
  | "coverage"
  | "language"
  | "source"
  | "subject"
  | "rights";

/** PLAN «Ficha de datos» table: which fields each item type carries. */
export const FICHA_FIELDS: Record<ItemType, FichaField[]> = {
  document: [
    "title",
    "description",
    "date",
    "creator",
    "coverage",
    "language",
    "source",
    "subject",
    "rights",
  ],
  photo: ["title", "description", "date", "creator", "coverage", "source", "subject", "rights"],
  interview: [
    "title",
    "description",
    "date",
    "coverage",
    "language",
    "subject",
    "rights",
  ],
};

/**
 * I4 S12 (07 `s-doc`/`s-foto` ficha tab): the «Esencial» group — title,
 * date and coverage — always visible; everything else folds into
 * «Más detalles». Subset of every item type's field list.
 */
export const FICHA_ESSENTIAL: readonly FichaField[] = ["title", "date", "coverage"];

/**
 * The «Más detalles» group for an item type: every field outside
 * «Esencial», in `FICHA_FIELDS` order (so photos keep skipping
 * `language` exactly like the flat form).
 */
export function fichaExtraFields(itemType: ItemType): FichaField[] {
  const essential = new Set<string>(FICHA_ESSENTIAL);
  return FICHA_FIELDS[itemType].filter((field) => !essential.has(field));
}

/** Max chars per field from `spec/package-v1.md` (`metadata`). */
export const FIELD_LIMITS: Record<FichaField, number> = {
  title: 500,
  description: 5000,
  date: 200,
  creator: 500,
  coverage: 500,
  language: 64,
  source: 500,
  subject: 200,
  rights: 2000,
};

export const SUBJECT_LIMIT = 100;

export type FichaInput = Record<string, unknown>;

export interface NormalizedFicha {
  /** Ready to `JSON.stringify` into `store_update_ficha`. */
  metadata: Record<string, string | string[]>;
}

/** Split a `;`-separated subject line into clean tags. */
export function parseSubjects(raw: unknown): string[] {
  if (typeof raw !== "string") return [];
  return raw
    .split(";")
    .map((part) => part.trim())
    .filter((part) => part.length > 0);
}

/**
 * Trim text, drop empties, build the subject list, and drop fields that
 * do not apply to `itemType`. `subject` accepts either a `;`-separated
 * string or a string array.
 */
export function normalizeFicha(input: FichaInput, itemType: ItemType): NormalizedFicha {
  const metadata: Record<string, string | string[]> = {};
  for (const field of FICHA_FIELDS[itemType]) {
    const raw = input[field];
    if (field === "subject") {
      const list = Array.isArray(raw) ? raw : parseSubjects(raw);
      const clean = (list as unknown[])
        .filter((entry): entry is string => typeof entry === "string")
        .map((entry) => entry.trim())
        .filter((entry) => entry.length > 0);
      if (clean.length > 0) metadata.subject = clean;
      continue;
    }
    if (typeof raw !== "string") continue;
    const clean = raw.trim();
    if (clean.length === 0) continue;
    metadata[field] = clean;
  }
  return { metadata };
}

/** Capture-sourced ficha fields pending review (R6 S6c). */
export type ProvisionalField = "date" | "coverage";

export const PROVISIONAL_FIELDS: readonly ProvisionalField[] = ["date", "coverage"];

/**
 * Parse the stored provisional marks (`ItemDetail.provisionalFields`).
 * Anything outside `date`/`coverage` is dropped; duplicates collapse.
 */
export function parseProvisionalFields(raw: unknown): ProvisionalField[] {
  if (!Array.isArray(raw)) return [];
  const out: ProvisionalField[] = [];
  for (const entry of raw) {
    if ((entry === "date" || entry === "coverage") && !out.includes(entry)) {
      out.push(entry);
    }
  }
  return out;
}

/**
 * Marked fields the user edited since `initial` (trimmed compare, so
 * whitespace-only touches keep the mark). Editing a marked field
 * clears it; the caller confirms the rest explicitly.
 */
export function editedProvisionalFields(
  initial: FichaInput,
  current: FichaInput,
  marked: readonly string[],
): ProvisionalField[] {
  const out: ProvisionalField[] = [];
  for (const field of PROVISIONAL_FIELDS) {
    if (!marked.includes(field)) continue;
    const before = typeof initial[field] === "string" ? (initial[field] as string).trim() : "";
    const after = typeof current[field] === "string" ? (current[field] as string).trim() : "";
    if (before !== after) out.push(field);
  }
  return out;
}

/**
 * R6 S6c «Confirmar» wiring: the store clears exactly the edited marked
 * fields plus the explicitly confirmed ones. Confirming keeps the value,
 * so the edited set alone would miss it; the union (edited first, then
 * confirmed, duplicates collapsed) is what `updateFicha` receives as
 * `clearProvisional`. Kept beside `FichaForm.confirmField` so the tap
 * wiring is pinned by `ficha.test.ts` without component tooling.
 */
export function resolveClearProvisional(
  initial: FichaInput,
  current: FichaInput,
  marked: readonly string[],
  confirmed: readonly string[],
): string[] {
  return [...new Set([...editedProvisionalFields(initial, current, marked), ...confirmed])];
}

export type FichaError =
  | "titleMissing"
  | "titleTooLong"
  | `${FichaField}TooLong`
  | "tooManySubjects"
  | "subjectTooLong"
  | "fieldNotForType";

/**
 * Validate a ficha before saving. Returns error keys (empty = valid).
 * `metadata.subject` may be a string array; anything else is read as-is.
 */
export function validateFicha(metadata: FichaInput, itemType: ItemType): FichaError[] {
  const errors: FichaError[] = [];
  const allowed = new Set<string>(FICHA_FIELDS[itemType]);
  for (const key of Object.keys(metadata)) {
    if (!allowed.has(key) && key !== "title") {
      if (!FICHA_FIELDS[itemType].includes(key as FichaField)) {
        errors.push("fieldNotForType");
        break;
      }
    }
  }
  const title = metadata.title;
  if (typeof title !== "string" || title.trim().length === 0) {
    errors.push("titleMissing");
  } else if (Array.from(title.trim()).length > FIELD_LIMITS.title) {
    errors.push("titleTooLong");
  }
  for (const field of FICHA_FIELDS[itemType]) {
    if (field === "title" || field === "subject") continue;
    const value = metadata[field];
    if (value === undefined) continue;
    if (typeof value !== "string") continue;
    if (Array.from(value).length > FIELD_LIMITS[field]) {
      errors.push(`${field}TooLong` as FichaError);
    }
  }
  const subject = metadata.subject;
  if (subject !== undefined) {
    const list = Array.isArray(subject) ? subject : parseSubjects(subject);
    if (list.length > SUBJECT_LIMIT) errors.push("tooManySubjects");
    if (list.some((entry) => typeof entry !== "string" || Array.from(entry).length > 200)) {
      errors.push("subjectTooLong");
    }
  }
  return errors;
}

export interface FichaDefaults {
  creator?: string;
  /** Alias read by InterviewScreen for the default interviewer name. */
  interviewer?: string;
  /** Legacy alias, also read by InterviewScreen. */
  investigator?: string;
  coverage?: string;
  language?: string;
  source?: string;
  rights?: string;
}

/**
 * Fill empty ficha fields from Ajustes defaults (T8 owns the settings;
 * this only merges). Never overwrites a filled value, and never adds a
 * field outside the item type.
 */
export function applyFichaDefaults(
  metadata: FichaInput,
  defaults: FichaDefaults,
  itemType: ItemType,
): FichaInput {
  const allowed = new Set<string>(FICHA_FIELDS[itemType]);
  const out: FichaInput = { ...metadata };
  for (const [field, value] of Object.entries(defaults)) {
    if (!allowed.has(field)) continue;
    const current = out[field];
    if (typeof current === "string" && current.trim().length > 0) continue;
    if (typeof value === "string" && value.trim().length > 0) out[field] = value;
  }
  return out;
}
