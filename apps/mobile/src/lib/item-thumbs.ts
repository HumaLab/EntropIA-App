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
