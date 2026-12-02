/**
 * Pure viewer/hero source decisions for the photo item screen.
 *
 * The batch swaps `item` under a mounted `PhotoScreen` on sibling
 * navigation (photo A -> photo B), while the new item's `previewPhoto`
 * has not landed yet. The old resolver fell back to the previously
 * shown URL, so the viewer kept showing photo A while the ficha had
 * already advanced to B (the reported «botones no hacen nada» bug:
 * the image never changed). These helpers are scoped by item id: a
 * missing target preview resolves to a loading state (`null`), never
 * to the previous item's URL. The only allowed fallback is the SAME
 * item's original preview while its edited preview loads (the
 * auto-correct reload gap).
 */

import { preferredRelPath, type ThumbFileLike } from "./item-thumbs";

/** Previously shown image, owned by the item it was resolved for. */
export interface OwnedSrc {
  itemId: string;
  src: string | null;
}

/**
 * Best cached preview for these files, SAME item only: edited when
 * ready, else the original, else any cached file. `null` when the
 * target has no cached preview yet (loading) — never a cross-item URL.
 */
const NO_FAILURES: ReadonlySet<string> = new Set();

/**
 * Preview URL of the photo's LAST processing layer (the edited file when
 * one exists). The unprocessed original never stands in while the final
 * version is still loading — showing both versions one after the other
 * confused users (binarized vs not). The original is shown only when the
 * final preview failed to load, or when the photo has no edited file.
 */
export function targetPreviewUrl(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  failed: ReadonlySet<string> = NO_FAILURES,
): string | null {
  const rel = preferredRelPath(files);
  if (!rel) return null;
  if (thumbs[rel]) return thumbs[rel];
  if (!failed.has(rel)) return null;
  const original = files.find((file) => file.role === "original");
  if (original && original.relPath !== rel && thumbs[original.relPath]) {
    return thumbs[original.relPath];
  }
  return null;
}

export interface ViewerSrc {
  src: string | null;
  /** True when the target photo has no cached preview yet. */
  loading: boolean;
}

/**
 * Viewer source for the open photo item. A ready target preview wins;
 * a missing target keeps the SAME item's shown image (auto-correct
 * reload gap); anything else is a loading state for the target item —
 * the previous item's URL is never returned.
 */
export function resolveViewerSrc(
  itemId: string,
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  current: OwnedSrc | null,
  failed: ReadonlySet<string> = NO_FAILURES,
): ViewerSrc {
  // An item with zero files shows loading (placeholder), never the
  // previous item's image: the SAME-item fallback below must not
  // survive the files going away.
  if (files.length === 0) return { src: null, loading: true };
  const target = targetPreviewUrl(files, thumbs, failed);
  if (target) return { src: target, loading: false };
  if (current && current.itemId === itemId && current.src) {
    return { src: current.src, loading: false };
  }
  return { src: null, loading: true };
}

/**
 * Hero source for the open photo item, scoped like the viewer: the
 * ready target preview wins, the SAME item's shown image survives the
 * reload gap, and navigation to an item without a cached preview
 * resolves to `null` (placeholder/loading) instead of the previous
 * item's image.
 */
export function resolveHeroSrc(
  itemId: string,
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  current: OwnedSrc | null,
  failed: ReadonlySet<string> = NO_FAILURES,
): string | null {
  // Zero files clear the hero to the placeholder instead of keeping
  // the SAME item's previous image on screen.
  if (files.length === 0) return null;
  const target = targetPreviewUrl(files, thumbs, failed);
  if (target) return target;
  if (current && current.itemId === itemId && current.src) return current.src;
  return null;
}

/**
 * Neighbor photo ids to preload so sibling navigation is instant:
 * at most the previous and the next id in batch order. Empty for
 * unknown ids and singletons.
 */
export function neighborPreloadIds(
  ids: readonly string[],
  currentId: string,
): string[] {
  const index = ids.indexOf(currentId);
  if (index < 0) return [];
  const out: string[] = [];
  if (index > 0) out.push(ids[index - 1]);
  if (index + 1 < ids.length) out.push(ids[index + 1]);
  return out;
}

/**
 * One in-flight thumbnail load. The token orders overlapping loads
 * for the spinner: only the latest load for the CURRENT item may
 * settle `thumbsLoading`. A stale response (previous item, or an
 * earlier same-item load) never clears — or sticks — the spinner.
 */
export interface ThumbsLoad {
  token: number;
  itemId: string;
}

/** Start a load for `itemId`, ordering it after `latest`. */
export function nextThumbsLoad(
  latest: ThumbsLoad | null,
  itemId: string,
): ThumbsLoad {
  return { token: (latest?.token ?? 0) + 1, itemId };
}

/**
 * Whether a finishing load may settle the spinner for the live item:
 * only when it is still the latest started load AND it belongs to
 * the item on screen. Rapid navigation to a fully cached item clears
 * via its own (empty) load; two overlapping same-item loads settle
 * only when the second lands.
 */
export function shouldEndThumbsLoading(
  latest: ThumbsLoad,
  completing: ThumbsLoad,
  currentItemId: string,
): boolean {
  return (
    completing.token === latest.token && completing.itemId === currentItemId
  );
}

/**
 * Which neighbor ids still need a `getItem` + preview fetch. Ids with
 * already-known file lists (`knownRelPaths`) whose every relPath is
 * cached are skipped WITHOUT calling `getItem` — so a thumbs merge
 * never refetches neighbors. Unknown ids always stay pending (their
 * missing relPaths can only be computed after the fetch lands).
 */
export function pendingNeighborPreloads(
  neighborIds: readonly string[],
  knownRelPaths: Readonly<Record<string, readonly string[]>>,
  thumbs: Record<string, string>,
): string[] {
  return neighborIds.filter((id) => {
    const known = knownRelPaths[id];
    if (!known) return true;
    return known.some((relPath) => !thumbs[relPath]);
  });
}

/**
 * Zoom/pan gestures need a rendered frame. While `src` is `null`
 * (navigation/loading gap) wheel, double-click and pan handlers must
 * no-op instead of dereferencing the missing frame.
 */
export function viewerGesturesEnabled(src: string | null): boolean {
  return src !== null;
}

/** RelPaths of `files` with no cached preview yet (what to fetch). */
export function missingPreviewRelPaths(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  failed: ReadonlySet<string> = NO_FAILURES,
): string[] {
  // Only the last processing layer is ever displayed, so only it is
  // fetched; the original is fetched only as the fallback of a failed
  // final preview (lighter and faster than loading every version).
  const rel = preferredRelPath(files);
  if (!rel) return [];
  if (!failed.has(rel)) return thumbs[rel] ? [] : [rel];
  const original = files.find((file) => file.role === "original");
  if (!original || original.relPath === rel) return [];
  if (thumbs[original.relPath] || failed.has(original.relPath)) return [];
  return [original.relPath];
}

/**
 * Anchor for the next arrow tap. Rapid taps arrive before the routed
 * photo swaps in, so basing the neighbour on the open photo would repeat
 * the same target; base it on the still-pending target instead, as long
 * as that photo still belongs to the batch and the route has not caught up.
 */
export function siblingNavBase(
  pendingId: string | null,
  currentId: string,
  ids: readonly string[],
): string {
  return pendingId !== null && pendingId !== currentId && ids.includes(pendingId)
    ? pendingId
    : currentId;
}

/** True when a touch/click starts on a viewer control (arrows, close,
 * edit): those must behave as plain buttons, never as swipe, pan, pinch
 * or double-tap zoom gestures, or finger jitter cancels their click. */
export function isViewerControlTarget(target: EventTarget | null): boolean {
  const el = target as { closest?: (selector: string) => unknown } | null;
  return typeof el?.closest === "function" && el.closest("button") !== null;
}

/**
 * The page editor edits the UNPROCESSED original, so it needs the
 * original's preview even though viewers only fetch the final layer.
 * Returns the original relPath still missing from the cache, else null.
 */
export function editorPreviewToFetch(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
): string | null {
  const original = files.find((file) => file.role === "original");
  if (!original || thumbs[original.relPath]) return null;
  return original.relPath;
}
