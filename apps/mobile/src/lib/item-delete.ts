/**
 * T15 S6 ItemDelete arming (S6 preservation): the delete travel warning
 * must read the item revision live inside `arm()`, never trust the
 * revision prop taken at mount — silent refreshes bump it while the
 * screen stays mounted.
 */

import { needsTravelWarning, type ExportPackage } from "./export";
import type { PendingKind, PendingRecord } from "./pending-deletes";

export interface DeleteWarningDeps {
  /** Fresh revision read (store `getItem`), rejects when unreadable. */
  getRevision: (itemId: string) => Promise<number>;
  /** Confirmed-package lookup (store `listExports` for the batch). */
  listPackages: (batchId: string) => Promise<ExportPackage[]>;
}

/**
 * True when deleting needs its travel warning: no confirmed package
 * carries the item at its current revision. Falls back to the mounted
 * prop revision when the live read fails, and warns when the package
 * list itself cannot be read (deleting may lose data).
 */
export async function resolveDeleteWarning(
  itemId: string,
  fallbackRevision: number,
  batchId: string,
  deps: DeleteWarningDeps,
): Promise<boolean> {
  let revision = fallbackRevision;
  try {
    const fresh = await deps.getRevision(itemId);
    if (Number.isFinite(fresh)) revision = fresh;
  } catch {
    revision = fallbackRevision;
  }
  let packages: ExportPackage[];
  try {
    packages = await deps.listPackages(batchId);
  } catch {
    return true;
  }
  return needsTravelWarning(itemId, revision, packages);
}

/**
 * I4 S14: true while `kind`+`id` hides behind a pending deferred
 * delete. Screens filter these records out of their lists until expiry,
 * undo or recovery settles them; the settings-backed list comes from
 * `subscribePending` (this module never imports the store).
 */
export function isRecordPending(
  records: readonly PendingRecord[],
  kind: PendingKind,
  id: string,
): boolean {
  return records.some((record) => record.kind === kind && record.id === id);
}
