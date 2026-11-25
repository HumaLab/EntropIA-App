/**
 * Pure batch helpers (T2, S2a). Validation mirrors the store rule
 * (`check_batch_name` in Rust) with the tighter client cap of 100 chars;
 * the server still enforces its own limit.
 */

import type { BatchSummary } from "./store";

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
