/**
 * R10 S10 quick capture («Capturas rápidas») resolution.
 *
 * The quick batch is identified by the stored setting
 * `quick.batchId` — never by name, so renaming it never breaks the
 * shortcuts. The name is only chosen once, at creation time, from the
 * app language. If the user deleted the batch (an empty batch is
 * deletable), the stored id dangles and the batch is created again.
 */

import type { Lang } from "./i18n";

/** Settings key holding the quick-batch id. */
export const QUICK_BATCH_SETTING_KEY = "quick.batchId";

/** Name for a fresh quick batch, in the app language at creation time. */
export function quickBatchName(lang: Lang): string {
  return lang === "en" ? "Quick captures" : "Capturas rápidas";
}

/** Minimal shape needed to resolve the stored id. */
export interface BatchRef {
  id: string;
}

/**
 * Resolve the stored quick-batch id against the current batch list.
 * Returns the id only when that batch still exists, else `null` so the
 * caller creates the batch again.
 */
export function resolveQuickBatchId(
  stored: string | null | undefined,
  batches: BatchRef[],
): string | null {
  if (!stored) return null;
  return batches.some((batch) => batch.id === stored) ? stored : null;
}
