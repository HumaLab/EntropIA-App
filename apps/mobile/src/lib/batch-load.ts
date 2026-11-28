/**
 * Pure batch-list loading helpers (T15 P2): one `getItem` per row,
 * reused for the document page count and the row thumbnail, with
 * per-row failure contained and bounded concurrency.
 *
 * Before, `loadBatch` fanned out one `getItem` per document for the
 * counts (`Promise.all`, all-or-nothing) and `loadBatchThumbs` fanned
 * out again per row — 2N bridge calls, and a single failing row failed
 * the whole batch. Now both derive from one shared fetch that settles
 * per row (a failure keeps the row placeholder) with at most
 * `BATCH_DETAIL_CONCURRENCY` calls in flight.
 */

import {
  documentCoverRelPath,
  isPreviewableType,
  photoThumbRelPath,
} from "./item-thumbs";

/** Bounded bridge fan-out: light on the store bridge. */
export const BATCH_DETAIL_CONCURRENCY = 4;

/** Batch rows as the list hands them over. */
export interface BatchRowLike {
  id: string;
  itemType: string;
}

/** Stored file as the detail hands it over. */
export interface BatchDetailFileLike {
  role: string;
  relPath: string;
}

/** Document page as the detail hands it over. */
export interface BatchDetailPageLike {
  pageId: string;
  files: BatchDetailFileLike[];
}

/** Minimal detail shape this module reads. */
export interface BatchDetailLike {
  id: string;
  pages: BatchDetailPageLike[];
  files: BatchDetailFileLike[];
}

/** Per-item outcome of {@link mapSettledWithConcurrency}. */
export type SettledResult<T> =
  | { status: "fulfilled"; value: T }
  | { status: "rejected"; reason: unknown };

/**
 * Run `fn` over `items` with at most `limit` calls in flight, settling
 * per item and preserving input order. Never rejects for per-item
 * failures (they land as `{ status: "rejected" }` in place).
 */
export async function mapSettledWithConcurrency<T, R>(
  items: readonly T[],
  limit: number,
  fn: (item: T, index: number) => Promise<R>,
): Promise<SettledResult<R>[]> {
  const size = Math.max(1, Math.floor(limit));
  const out: SettledResult<R>[] = new Array(items.length);
  let next = 0;
  async function worker(): Promise<void> {
    while (next < items.length) {
      const index = next;
      next += 1;
      try {
        out[index] = { status: "fulfilled", value: await fn(items[index], index) };
      } catch (reason) {
        out[index] = { status: "rejected", reason };
      }
    }
  }
  const workers: Promise<void>[] = [];
  for (let i = 0; i < Math.min(size, items.length); i += 1) {
    workers.push(worker());
  }
  await Promise.all(workers);
  return out;
}

/**
 * Fetch one detail per row with bounded concurrency. A failing row
 * maps to `null` (the caller keeps its placeholder) and the whole
 * fetch never throws.
 */
export async function fetchBatchDetails<Detail extends { id: string }>(
  rows: readonly BatchRowLike[],
  fetchDetail: (id: string) => Promise<Detail>,
  limit: number = BATCH_DETAIL_CONCURRENCY,
): Promise<Map<string, Detail | null>> {
  const settled = await mapSettledWithConcurrency(rows, limit, (row) =>
    fetchDetail(row.id),
  );
  const out = new Map<string, Detail | null>();
  rows.forEach((row, index) => {
    const entry = settled[index];
    out.set(row.id, entry?.status === "fulfilled" ? entry.value : null);
  });
  return out;
}

/**
 * Document page counts from the shared details: `pages.length` for a
 * fetched document, the previous count (or 0) when its fetch failed.
 * Non-document rows never enter the map.
 */
export function buildPageCounts(
  rows: readonly BatchRowLike[],
  details: ReadonlyMap<string, BatchDetailLike | null>,
  fallback: Readonly<Record<string, number>> = {},
): Record<string, number> {
  const out: Record<string, number> = {};
  for (const row of rows) {
    if (row.itemType !== "document") continue;
    const detail = details.get(row.id);
    out[row.id] = detail ? detail.pages.length : (fallback[row.id] ?? 0);
  }
  return out;
}

/**
 * Which stored file feeds a batch row thumbnail, read from the SAME
 * fetched detail the counts use (no second `getItem`). Photos prefer
 * the edited file, documents use the first page with files, anything
 * else (interviews, failed fetches, file-less rows) yields `null` and
 * keeps the type-icon placeholder.
 */
export function selectBatchThumbRelPath(
  row: BatchRowLike,
  detail: BatchDetailLike | null,
): string | null {
  if (!detail) return null;
  if (!isPreviewableType(row.itemType)) return null;
  if (row.itemType === "photo") return photoThumbRelPath(detail.files);
  return documentCoverRelPath(detail.pages);
}
