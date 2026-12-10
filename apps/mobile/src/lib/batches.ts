/**
 * Pure batch helpers (T2, S2a). Validation mirrors the store rule
 * (`check_batch_name` in Rust) with the tighter client cap of 100 chars;
 * the server still enforces its own limit.
 */

import type { BatchSummary } from "./store";
import type { Lang } from "./i18n";

/** Client-side cap for batch names: 1–100 chars after trimming. */
export const BATCH_NAME_MAX = 100;

export type BatchNameError = "empty" | "tooLong";

/**
 * Validate a raw batch name. Returns the error key or `null` when valid.
 * Counts Unicode code points, not UTF-16 units, so emoji count as one.
 */
export function validateBatchName(raw: string): BatchNameError | null {
  const name = raw.trim();
  if (name.length === 0) return "empty";
  if (Array.from(name).length > BATCH_NAME_MAX) return "tooLong";
  return null;
}

/** Space used: MB with one decimal under 1 GiB, GB from there on. */
export function formatSpace(bytes: number): string {
  const safe = Math.max(0, bytes);
  if (safe >= 1_073_741_824) return `${(safe / 1_073_741_824).toFixed(1)} GB`;
  return `${(safe / 1_048_576).toFixed(1)} MB`;
}

/**
 * R10 S10 move sheet: every batch except the one the item already sits
 * in. The store refuses a same-batch move, so the sheet never offers it.
 */
export function otherBatches(batches: BatchSummary[], currentId: string): BatchSummary[] {
  return batches.filter((batch) => batch.id !== currentId);
}

/**
 * I3 S12: «1 ítem» / «N ítems» for batch rows, headers and banners.
 * Zero takes the plural, like the artboard (`plural(n, 'ítem', 'ítems')`).
 */
export function formatItemCount(count: number, lang: Lang): string {
  const safe = Math.max(0, Math.floor(count));
  if (lang === "en") return safe === 1 ? "1 item" : `${safe} items`;
  return safe === 1 ? "1 ítem" : `${safe} ítems`;
}

/** I3 S12: «1 lote» / «N lotes» for the Lotes header. */
export function formatBatchCount(count: number, lang: Lang): string {
  const safe = Math.max(0, Math.floor(count));
  if (lang === "en") return safe === 1 ? "1 batch" : `${safe} batches`;
  return safe === 1 ? "1 lote" : `${safe} lotes`;
}

const ES_MONTHS = [
  "ene", "feb", "mar", "abr", "may", "jun",
  "jul", "ago", "sep", "oct", "nov", "dic",
];
const EN_MONTHS = [
  "Jan", "Feb", "Mar", "Apr", "May", "Jun",
  "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

/**
 * I3 S12: full batch dates («26 nov 2026 18:26») instead of the raw
 * `YYYY-MM-DD HH:MM` stamp. Falls back to the raw value when it does
 * not look like a stored timestamp.
 */
export function formatBatchDate(raw: string, lang: Lang): string {
  const match = /^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}):(\d{2}))?/.exec(raw);
  if (!match) return raw;
  const year = Number(match[1]);
  const month = Number(match[2]);
  const day = Number(match[3]);
  if (month < 1 || month > 12 || day < 1 || day > 31) return raw;
  const months = lang === "en" ? EN_MONTHS : ES_MONTHS;
  const date = `${day} ${months[month - 1]} ${year}`;
  return match[4] !== undefined ? `${date} ${match[4]}:${match[5]}` : date;
}

/**
 * I3 S12: initials for the 56 px batch-row thumb (batches carry no
 * photo): the first letter-or-digit of up to three words, uppercased
 * («Fondo Ferrocarril Sud» → «FFS»). Never blank so the thumb box
 * always has content.
 */
export function batchInitials(name: string): string {
  const initials = name
    .split(/\s+/)
    .map((word) => /[\p{L}\p{N}]/u.exec(word)?.[0])
    .filter((char): char is string => char !== undefined)
    .join("")
    .toUpperCase()
    .slice(0, 3);
  return initials.length > 0 ? initials : "•";
}

/** I3 S12: «12 / 100 caracteres» counter under the create input. */
export function formatNameCounter(length: number, lang: Lang): string {
  const safe = Math.max(0, Math.floor(length));
  return lang === "en"
    ? `${safe} / ${BATCH_NAME_MAX} characters`
    : `${safe} / ${BATCH_NAME_MAX} caracteres`;
}
