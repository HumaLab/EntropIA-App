/**
 * Pure viewer/source decisions for the document item screen.
 *
 * Mirrors `photo-viewer-nav.ts`: the old document viewer kept the
 * previous page on screen while the target page preview was missing
 * (`viewerTarget()` returned `null` and `goViewerSibling()` silently
 * returned), so arrows/swipe looked dead on uncached pages. These
 * helpers are scoped by page id instead: a missing target preview
 * resolves to a loading state (`null`), never to the previous page's
 * URL. The only allowed fallback is the SAME page's original preview
 * while its edited preview loads (the auto-correct reload gap).
 *
 * Also hosts the tiny pure state transitions the document screen
 * wires into Svelte: closing the per-page menu after a retake and
 * dropping a deleted page's cached edit params.
 */

import { preferredRelPath, type ThumbFileLike } from "./item-thumbs";

/** Previously shown preview, owned by the page it was resolved for. */
export interface OwnedDocSrc {
  pageId: string;
  src: string | null;
}

/**
 * Best cached preview for one page: edited when ready, else the
 * original, else any cached file. `null` when the page has no cached
 * preview yet (loading) — never a cross-page URL.
 */
export function targetPagePreviewUrl(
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

export interface DocViewerSrc {
  src: string | null;
  /** True when the target page has no cached preview yet. */
  loading: boolean;
}

/**
 * Viewer source for the open document page. A ready target preview
 * wins; a missing target keeps the SAME page's shown image
 * (auto-correct reload gap); anything else is a loading state for the
 * target page — the previous page's URL is never returned, so the
 * viewer navigates and shows loading instead of looking dead.
 */
export function resolveDocViewerSrc(
  pageId: string,
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  current: OwnedDocSrc | null,
): DocViewerSrc {
  if (files.length === 0) return { src: null, loading: true };
  const target = targetPagePreviewUrl(files, thumbs);
  if (target) return { src: target, loading: false };
  if (current && current.pageId === pageId && current.src) {
    return { src: current.src, loading: false };
  }
  return { src: null, loading: true };
}

/**
 * Retake creates a NEW page from the camera: whatever per-page «Más»
 * menu opened it must close. Pure so the rule is unit-tested; the
 * screen assigns the result to `openMenuPageId`.
 */
export function closedPageMenuAfterRetake(
  _openMenuPageId: string | null,
): null {
  return null;
}

/**
 * Deleting a page must also drop its cached edit params (`undefined`
 * = not fetched yet). Returns a new record without `pageId`; the
 * input is never mutated so a stale `getEditState` cannot repopulate
 * the editor for a gone page.
 */
export function dropPageParams<T>(
  params: Record<string, T | undefined>,
  pageId: string,
): Record<string, T | undefined> {
  if (!(pageId in params)) return params;
  const { [pageId]: _removed, ...rest } = params;
  return rest;
}
