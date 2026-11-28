/**
 * Pure thumbnail-source decisions for the batch list. The native
 * `thumbnail_photo` cache (`cache/thumbs`, 512 px list size) stays the
 * only image pipeline; this module only decides WHICH stored file feeds
 * it: photos show the edited image when present (else the original),
 * documents show the first page with files (same preference), and
 * interviews keep the type icon (never previewable).
 */

export interface ThumbFileLike {
  role: string;
  relPath: string;
}

export interface ThumbPageLike {
  pageId: string;
  files: ThumbFileLike[];
}

/**
 * Preferred preview file of a photo (or a single document page):
 * the edited file when one exists, else the original, else `null`.
 */
export function preferredRelPath(files: readonly ThumbFileLike[]): string | null {
  const edited = files.find((file) => file.role === "edited");
  if (edited) return edited.relPath;
  const original = files.find((file) => file.role === "original");
  return original ? original.relPath : null;
}

/** Which stored file feeds a photo row thumbnail. */
export function photoThumbRelPath(
  files: readonly ThumbFileLike[],
): string | null {
  return preferredRelPath(files);
}

/**
 * Which stored file feeds a document row thumbnail: the preferred file
 * of the first page (in list order) that has one.
 */
export function documentCoverRelPath(
  pages: readonly ThumbPageLike[],
): string | null {
  for (const page of pages) {
    const relPath = preferredRelPath(page.files);
    if (relPath) return relPath;
  }
  return null;
}

/** Whether an item type shows a thumbnail in the batch list. */
export function isPreviewableType(itemType: string): boolean {
  return itemType === "photo" || itemType === "document";
}

export interface SiblingRowLike {
  id: string;
  itemType: string;
}

/**
 * Batch-order photo ids for viewer/editor swipe: the `listItems` order
 * filtered to photos, with the open photo appended when the list misses
 * it (self fallback so the ends still resolve). Pure so the order rule
 * is unit-tested; the screens only feed it `listItems` rows.
 */
export function photoSiblingIds(
  rows: readonly SiblingRowLike[],
  selfId: string,
): string[] {
  const ids = rows
    .filter((row) => row.itemType === "photo")
    .map((row) => row.id);
  return ids.includes(selfId) ? ids : [...ids, selfId];
}

/**
 * Resolve the photo viewer image URL so the viewer stays mounted across
 * hash navigation (photo A -> photo B). `thumbs` only holds the current
 * item's previews: right after the hash changes, B's `previewPhoto`
 * has not landed yet and the naive `thumbs[preferred]` is undefined,
 * which unmounts `PhotoViewer` (and its history entry) — the Play bug
 * where a swipe closes the viewer instead of showing the next photo.
 * Documents never hit this: all page previews load up front and the
 * viewer swaps synchronously. Keep the previous URL as fallback until
 * the target preview arrives; only `null` when nothing is showable.
 */
export function resolvePhotoViewerUrl(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  fallback: string | null,
): string | null {
  const rel = preferredRelPath(files);
  if (!rel) return fallback;
  return thumbs[rel] ?? fallback;
}

/**
 * Resolve the hero preview URL for the photo/document item screens.
 * After an auto-correct the edited file has a new relPath whose
 * `previewPhoto` has not landed yet; the naive `thumbs[preferred]` is
 * then undefined and the hero box goes empty. Prefer the edited preview
 * when ready, else keep the original preview on screen, else keep the
 * previously shown URL so the box never empties during the reload gap
 * or when the edited preview fails (rotated image, missing file).
 * Only `null` when nothing showable exists yet (initial load).
 */
export function resolveHeroPreviewUrl(
  files: readonly ThumbFileLike[],
  thumbs: Record<string, string>,
  fallback: string | null,
  failed: ReadonlySet<string> = new Set(),
): string | null {
  // Only the last processing layer is shown: while the edited preview
  // loads, keep what is already on screen (never flash the unprocessed
  // original); the original stands in only when the edited load failed
  // or the item has no edited file.
  const edited = files.find((file) => file.role === "edited");
  if (edited && thumbs[edited.relPath]) return thumbs[edited.relPath];
  if (edited && !failed.has(edited.relPath)) return fallback;
  const original = files.find((file) => file.role === "original");
  if (original && thumbs[original.relPath]) return thumbs[original.relPath];
  return fallback;
}
