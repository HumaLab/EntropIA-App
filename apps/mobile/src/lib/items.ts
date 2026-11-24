/**
 * Pure item helpers (T2, S2b): type labels, fallback titles, state lines
 * and capture dates. Everything here derives from store rows so it can be
 * unit-tested without a phone.
 */

export type ItemType = "document" | "photo" | "interview";

export interface ItemStateInput {
  itemType: string;
  consentStatus?: string | null;
  recording?: "recording" | "interrupted" | null;
  pageCount?: number;
}

/** Spanish label for the item type. */
export function itemTypeLabel(itemType: string): string {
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

/** Spanish fallback title when the ficha has no title yet. */
export function defaultItemTitle(itemType: string): string {
  return `${itemTypeLabel(itemType)} sin título`;
}

/** Ficha title when present, trimmed; otherwise the type default. */
export function resolveItemTitle(
  itemType: string,
  title: string | null | undefined,
): string {
  const clean = (title ?? "").trim();
  return clean.length > 0 ? clean : defaultItemTitle(itemType);
}

/**
 * State line for the item row. Interviews show the recording state first
 * («Grabando», «Interrumpida») and then the consent state; documents show
 * their page count; photos carry no state (`null`).
 */
export function itemStateLabel(state: ItemStateInput): string | null {
  if (state.itemType === "interview") {
    if (state.recording === "recording") return "Grabando";
    if (state.recording === "interrupted") return "Interrumpida";
    switch (state.consentStatus) {
      case "granted":
        return "Consentimiento otorgado";
      case "denied":
        return "Consentimiento denegado";
      default:
        return "Consentimiento pendiente";
    }
  }
  if (state.itemType === "document") {
    const count = Math.max(0, state.pageCount ?? 0);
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
