/**
 * Pure page-ordering helpers for the Documento screen (T3, S2c).
 *
 * The store owns the order (`store_reorder_pages` requires every page
 * exactly once); everything decidable from the id list lives here so it
 * can be unit-tested without a phone. Reordering uses up/down buttons.
 * Labels take the UI language (`es` default keeps callers working).
 */

import type { Lang } from "./i18n";

/** Move `pageId` one slot in `direction` (-1 up, +1 down). Never mutates. */
export function movePage(ids: string[], pageId: string, direction: -1 | 1): string[] {
  const next = [...ids];
  const from = next.indexOf(pageId);
  if (from < 0) return next;
  const to = from + direction;
  if (to < 0 || to >= next.length) return next;
  [next[from], next[to]] = [next[to], next[from]];
  return next;
}

/** True when the page is not already first. */
export function canMoveUp(ids: string[], pageId: string): boolean {
  const at = ids.indexOf(pageId);
  return at > 0;
}

/** True when the page is not already last. */
export function canMoveDown(ids: string[], pageId: string): boolean {
  const at = ids.indexOf(pageId);
  return at >= 0 && at < ids.length - 1;
}

/**
 * I4 S12 (07 `ov-page-menu`): the last remaining page is protected —
 * its «Borrar página» stays disabled with the guard note.
 */
export function canDeletePage(total: number): boolean {
  return Number.isFinite(total) && total > 1;
}

export type ReorderError = "incomplete" | "unknown" | "duplicate";

/**
 * Mirror of the store rule: a reorder must list every page exactly once.
 * Returns the error key, or `null` when `ordered` is a permutation of
 * `current`.
 */
export function validateReorder(current: string[], ordered: string[]): ReorderError | null {
  if (ordered.length !== new Set(ordered).size) return "duplicate";
  if (ordered.length !== current.length) {
    return ordered.length < current.length ? "incomplete" : "unknown";
  }
  const known = new Set(current);
  for (const id of ordered) {
    if (!known.has(id)) return "unknown";
  }
  return null;
}

/** Page counter, e.g. `Página 1 de 3` (`Page 1 of 3`). */
export function pageLabel(index: number, total: number, lang: Lang = "es"): string {
  if (lang === "en") return `Page ${index + 1} of ${total}`;
  return `Página ${index + 1} de ${total}`;
}
