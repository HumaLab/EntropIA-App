/**
 * I2 S14 deferred deletion («Deshacer» real, 07 artboard `.snack`).
 *
 * Deleting an item, page or model never deletes immediately: it
 * records the pending delete persistently (settings store, like
 * `i18n`/`theme`), hides the record (`isPending`, so screens filter
 * it out) and shows the snackbar for 10 s. Expiry runs the real
 * delete; «Deshacer» drops the record without deleting. A kill
 * mid-window leaves the record behind, and `recoverPendingDeletes`
 * completes it at the next startup through caller-provided executors
 * (this module never imports `store.ts` deletes or Rust: the screens
 * pass their existing delete functions in I4/I6).
 */

import { writable, get } from "svelte/store";
import { getSetting, setSetting } from "./store";
import { currentStrings } from "./i18n";
import { showSnack, dismissSnack } from "./snackbar";

/** Deletable kinds with deferred deletion (S14: ítems, páginas, modelos). */
export type PendingKind = "item" | "page" | "model";

export interface PendingRecord {
  kind: PendingKind;
  id: string;
  label: string;
  createdAt: string;
  /** T37: owning batch for item deletes, so counts filter them live.
   * Absent on legacy rows and on kinds without a batch (page, model). */
  batchId?: string;
}

/** kind → real delete, provided by the caller (screens in I4/I6). */
export type PendingExecutors = Record<PendingKind, (id: string) => Promise<void>>;

export interface RecoverResult {
  completed: number;
  failed: number;
}

/** Settings-store key holding the JSON array of pending records. */
export const PENDING_DELETES_KEY = "pending.deletes";

/** S14: the «Deshacer» window lasts 10 seconds. */
export const PENDING_DELETE_DURATION_MS = 10000;

const KINDS: readonly PendingKind[] = ["item", "page", "model"];

const pendingRecords = writable<PendingRecord[]>([]);

function isRecordValue(value: unknown): value is PendingRecord {
  if (typeof value !== "object" || value === null) return false;
  const record = value as Record<string, unknown>;
  return (
    typeof record.kind === "string" &&
    (KINDS as readonly string[]).includes(record.kind) &&
    typeof record.id === "string" &&
    record.id.length > 0 &&
    // T37: the label may be empty on rows persisted before the
    // schedule fallback below — an empty label must recover, not drop.
    typeof record.label === "string" &&
    typeof record.createdAt === "string" &&
    record.createdAt.length > 0 &&
    (record.batchId === undefined || typeof record.batchId === "string")
  );
}

/** Parse the persisted JSON array; garbage (or nothing) reads empty. */
export function parsePendingList(raw: string | null | undefined): PendingRecord[] {
  if (typeof raw !== "string" || raw.length === 0) return [];
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter(isRecordValue).map((record) => ({
      kind: record.kind,
      id: record.id,
      label: record.label,
      createdAt: record.createdAt,
      ...(typeof record.batchId === "string" && record.batchId.length > 0
        ? { batchId: record.batchId }
        : {}),
    }));
  } catch {
    return [];
  }
}

/** Serialize records for the settings store. */
export function serializePendingList(records: readonly PendingRecord[]): string {
  return JSON.stringify(
    records.map((record) => ({
      kind: record.kind,
      id: record.id,
      label: record.label,
      createdAt: record.createdAt,
      ...(typeof record.batchId === "string" && record.batchId.length > 0
        ? { batchId: record.batchId }
        : {}),
    })),
  );
}

/**
 * T37: visible item count for one batch — the backend count minus
 * that batch's pending item deletes. Records scheduled without a
 * batch id (legacy rows) cannot be attributed and only shrink the
 * global totals, never a single batch.
 */
export function visibleCountForBatch(
  itemCount: number,
  records: readonly PendingRecord[],
  batchId: string,
): number {
  let pending = 0;
  for (const record of records) {
    if (record.kind === "item" && record.batchId === batchId) pending += 1;
  }
  const total = Number.isFinite(itemCount) ? Math.floor(itemCount) : 0;
  return Math.max(0, total - pending);
}

/**
 * True while the record hides behind a pending delete: screens filter
 * these out of lists until expiry, undo or recovery settles them.
 */
export function isPending(kind: PendingKind, id: string): boolean {
  return get(pendingRecords).some((record) => record.kind === kind && record.id === id);
}

/** Live list of pending records for screens (filtering, badges). */
export function listPending(): PendingRecord[] {
  return get(pendingRecords);
}

/** Svelte store contract for the pending list. */
export function subscribePending(
  run: (records: PendingRecord[]) => void,
): () => void {
  return pendingRecords.subscribe(run);
}

/**
 * Best-effort persistence (mirrors the codebase storage style):
 * the in-memory mark always applies so the UI never shows a record
 * that is actually gone, and a failed write retries on the next
 * schedule/undo/recover pass.
 */
async function persist(records: PendingRecord[]): Promise<void> {
  pendingRecords.set(records);
  try {
    await setSetting(PENDING_DELETES_KEY, serializePendingList(records));
  } catch {
    // Private storage or a missing bridge: the next pass re-reads
    // the store and converges; the UI mark already holds.
  }
}

function dropFrom(records: PendingRecord[], kind: PendingKind, id: string): PendingRecord[] {
  return records.filter((record) => !(record.kind === kind && record.id === id));
}

/**
 * Schedule the deferred delete: record it persistently, hide it, and
 * offer «Deshacer» for 10 s. Expiry runs `run` and clears the record;
 * a failing `run` still clears the mark so the item reappears and the
 * user can retry by hand. Scheduling the same kind+id twice is a
 * no-op (one record, one delete).
 */
export async function schedulePendingDelete(
  kind: PendingKind,
  id: string,
  label: string,
  run: () => Promise<void>,
  batchId?: string | null,
): Promise<void> {
  if (isPending(kind, id)) return;
  // T37: an empty label (e.g. an untitled item) must never produce a
  // record `parse` drops on recovery — fall back to the id so the
  // delete still completes after an app kill.
  const safeLabel = typeof label === "string" && label.trim().length > 0 ? label : id;
  const record: PendingRecord = {
    kind,
    id,
    label: safeLabel,
    createdAt: new Date().toISOString(),
    ...(typeof batchId === "string" && batchId.length > 0 ? { batchId } : {}),
  };
  await persist([...listPending(), record]);
  const strings = currentStrings();
  showSnack({
    message: strings.deletedUndo.replace("{name}", label),
    undo: () => undoPendingDelete(kind, id),
    onExpire: async () => {
      try {
        await run();
      } catch {
        // The mark below still clears so the item reappears instead
        // of staying hidden forever on a transient failure.
      }
      await persist(dropFrom(listPending(), kind, id));
    },
    durationMs: PENDING_DELETE_DURATION_MS,
  });
}

/**
 * Cancel a pending delete without deleting. Resolves `true` when a
 * record was dropped (confirming «Se deshizo»), `false` when there
 * was nothing pending.
 */
export async function undoPendingDelete(
  kind: PendingKind,
  id: string,
): Promise<boolean> {
  if (!isPending(kind, id)) return false;
  // Cancel the expiry timer first: the «Se deshizo» notice below
  // replaces the delete snackbar, and replacing runs `onExpire`.
  dismissSnack();
  await persist(dropFrom(listPending(), kind, id));
  showSnack({ message: currentStrings().undone });
  return true;
}

/**
 * Startup recovery: complete every persisted pending delete left by
 * an app kill, in stored order, through the caller executors. A
 * failing executor never stops the rest; every record clears either
 * way so recovery converges. The pending marks apply first, so
 * screens mounting during a slow recovery already hide the records.
 */
export async function recoverPendingDeletes(
  executors: PendingExecutors,
): Promise<RecoverResult> {
  let stored: string | null = null;
  try {
    stored = await getSetting(PENDING_DELETES_KEY);
  } catch {
    stored = null;
  }
  const records = parsePendingList(stored);
  // T37: merge with the live session marks instead of overwriting
  // them — a delete scheduled while recovery runs must survive it.
  const seen = new Set(listPending().map((entry) => `${entry.kind}:${entry.id}`));
  const merged = [...listPending()];
  for (const record of records) {
    const key = `${record.kind}:${record.id}`;
    if (!seen.has(key)) {
      seen.add(key);
      merged.push(record);
    }
  }
  pendingRecords.set(merged);
  let completed = 0;
  let failed = 0;
  for (const record of records) {
    try {
      await executors[record.kind](record.id);
      completed += 1;
    } catch {
      failed += 1;
    }
    await persist(dropFrom(listPending(), record.kind, record.id));
  }
  return { completed, failed };
}

/** Test-only reset of the in-memory marks; never called from production. */
export function resetPendingForTests(): void {
  pendingRecords.set([]);
}
