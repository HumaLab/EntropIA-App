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
export function targetPreviewUrl(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
): string | null {
  const rel = preferredRelPath(files);
  if (rel && thumbs[rel]) return thumbs[rel];
  const original = files.find((file) => file.role === "original");
  if (original && thumbs[original.relPath]) return thumbs[original.relPath];
  for (const file of files) {
    if (thumbs[file.relPath]) return thumbs[file.relPath];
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
): ViewerSrc {
  const target = targetPreviewUrl(files, thumbs);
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
): string | null {
  const target = targetPreviewUrl(files, thumbs);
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

/** RelPaths of `files` with no cached preview yet (what to fetch). */
export function missingPreviewRelPaths(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
): string[] {
  return files
    .map((file) => file.relPath)
    .filter((relPath) => !thumbs[relPath]);
}
