/**
 * T15 S6/S7 export card state (ExportScreen): per-card exclusive actions
 * plus PC-card staleness. The «para la PC» zip is never recorded in the
 * exports table, so its card cannot reuse the export-row check
 * (`isDoneStale`); it snapshots the batch content key at build time and
 * clears itself once the batch moves on.
 */

import type { ExportPlan, ExportPackage } from "./export";

/**
 * Stable key of what a freshly built zip would contain: every exportable
 * item id with its revision, plus every excluded id. Free-space readings
 * are left out on purpose — they never change the zip.
 */
export function exportContentKey(plan: ExportPlan): string {
  const toExport = plan.toExport
    .map((entry) => `${entry.id} ${entry.revision}`)
    .sort();
  const excluded = plan.excluded.map((entry) => entry.id).sort();
  return JSON.stringify({ toExport, excluded });
}

/**
 * T28 S6: the only package shape the Export screen renders. It carries
 * the fingerprint (meant to be compared with Lite/Pro) but never the
 * expected receipt: showing it let a user confirm an import that never
 * happened and then bulk-delete photos that exist nowhere else. The
 * store keeps computing and keeping the expected code for the
 * comparison inside `confirm_receipt`.
 */
export interface PackageCard {
  id: string;
  fileName: string;
  createdAt: string;
  fingerprint: string;
  sizeBytes: number;
  confirmed: boolean;
  itemCount: number;
}

/** Safe display projection of one export row: no expected receipt. */
export function packageCardView(pkg: ExportPackage): PackageCard {
  return {
    id: pkg.id,
    fileName: pkg.zipRelPath.split("/").pop() ?? pkg.zipRelPath,
    createdAt: pkg.createdAt,
    fingerprint: pkg.fingerprint,
    sizeBytes: pkg.sizeBytes,
    confirmed: pkg.confirmedAt !== null,
    itemCount: pkg.itemCount,
  };
}

/**
 * True when a stored PC-card key no longer matches the fresh plan (an
 * item was added, removed or bumped, or the excluded set changed): the
 * «para la PC» card must disappear instead of sharing a stale zip. A
 * `null` key means there is no PC card, never stale.
 */
export function isPcCardStale(storedKey: string | null, plan: ExportPlan): boolean {
  if (storedKey === null) return false;
  return storedKey !== exportContentKey(plan);
}

/**
 * Per-card exclusive runner for Compartir/Guardar (T15 S7): the first
 * caller runs `work` while concurrent callers on the same card are
 * skipped, and the flag is always released. Each card owns its flag, so
 * a running action on one card never blocks the other.
 *
 * @returns `"ran"` for the caller that ran, `"skipped"` for the rest.
 */
export async function runCardAction(
  isBusy: () => boolean,
  setBusy: (busy: boolean) => void,
  work: () => Promise<void>,
): Promise<"ran" | "skipped"> {
  if (isBusy()) return "skipped";
  setBusy(true);
  try {
    await work();
  } finally {
    setBusy(false);
  }
  return "ran";
}
