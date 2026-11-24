/**
 * Pure item helpers (T2, S2b): type labels, fallback titles, state lines
 * and capture dates. Everything here derives from store rows so it can be
 * unit-tested without a phone. Labels take the UI language (`es` default
 * keeps every existing caller working).
 */

import type { Lang } from "./i18n";

export type ItemType = "document" | "photo" | "interview";

export interface ItemStateInput {
  itemType: string;
  consentStatus?: string | null;
  recording?: "recording" | "interrupted" | null;
  pageCount?: number;
}

/** Label for the item type. */
export function itemTypeLabel(itemType: string, lang: Lang = "es"): string {
  if (lang === "en") {
    switch (itemType) {
      case "document":
        return "Document";
      case "photo":
        return "Photo";
      case "interview":
        return "Interview";
      default:
        return "Other";
    }
  }
  switch (itemType) {
    case "document":
      return "Documento";
    case "photo":
      return "Foto";
    case "interview":
      return "Entrevista";
    default:
      return "Otro";
  }
}

/** Small icon per item type (text-safe, no assets needed). */
export function itemTypeIcon(itemType: string): string {
  switch (itemType) {
    case "document":
      return "📄";
    case "photo":
      return "📷";
    case "interview":
      return "🎙️";
    default:
      return "•";
  }
}

/** Title string stored in the ficha metadata (`""` when absent or not a string).
 * Screens read the real title through this helper so the header and the
 * meta line never fall back to «sin título» while a title exists. */
export function metadataTitle(metadata: unknown): string {
  if (typeof metadata !== "object" || metadata === null) return "";
  if (!("title" in metadata)) return "";
  const title = (metadata as { title: unknown }).title;
  return typeof title === "string" ? title : "";
}

/** Fallback title when the ficha has no title yet. */
export function defaultItemTitle(itemType: string, lang: Lang = "es"): string {
  if (lang === "en") return `${itemTypeLabel(itemType, lang)} without title`;
  return `${itemTypeLabel(itemType, lang)} sin título`;
}

/** Ficha title when present, trimmed; otherwise the type default. */
export function resolveItemTitle(
  itemType: string,
  title: string | null | undefined,
  lang: Lang = "es",
): string {
  const clean = (title ?? "").trim();
  return clean.length > 0 ? clean : defaultItemTitle(itemType, lang);
}

/**
 * State line for the item row. Interviews show the recording state first
 * («Grabando», «Interrumpida») and then the consent state; documents show
 * their page count; photos carry no state (`null`).
 */
export function itemStateLabel(state: ItemStateInput, lang: Lang = "es"): string | null {
  const en = lang === "en";
  if (state.itemType === "interview") {
    if (state.recording === "recording") return en ? "Recording" : "Grabando";
    if (state.recording === "interrupted") return en ? "Interrupted" : "Interrumpida";
    switch (state.consentStatus) {
      case "granted":
        return en ? "Granted consent" : "Consentimiento otorgado";
      case "denied":
        return en ? "Denied consent" : "Consentimiento denegado";
      default:
        return en ? "Pending consent" : "Consentimiento pendiente";
    }
  }
  if (state.itemType === "document") {
    const count = Math.max(0, state.pageCount ?? 0);
    if (en) return count === 1 ? "1 page" : `${count} pages`;
    return count === 1 ? "1 página" : `${count} páginas`;
  }
  return null;
}

/**
 * Capture date as `YYYY-MM-DD HH:MM` taken straight from the stored
 * RFC-3339 timestamp. No timezone conversion: the stored wall time is what
 * the user saw when capturing.
 */
export function formatItemDate(capturedAt: string): string {
  const [date, time] = capturedAt.split("T");
  if (!date || !time) return capturedAt;
  return `${date} ${time.slice(0, 5)}`;
}

/** True when a capture was cancelled by the user (native rejection text). */
export function isCancelled(error: unknown): boolean {
  const text = error instanceof Error ? error.message : String(error ?? "");
  return /cancelad/i.test(text);
}
