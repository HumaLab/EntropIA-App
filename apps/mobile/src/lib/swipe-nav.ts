/**
 * Pure swipe-navigation decisions shared by the photo/page viewer and
 * the editor (batch photos, document pages). No DOM, no Svelte: the
 * callers own gesture tracking (touch targets, handle guards) and the
 * autosave flush, and only ask here whether a finished gesture counts
 * as a horizontal swipe and which neighbor it points to.
 */

/** Swipe direction: `-1` (swipe right, previous) or `+1` (swipe left, next). */
export type SwipeDirection = -1 | 1;

/**
 * Minimum horizontal travel as a fraction of the container width: a
 * swipe must cover more than a quarter of the screen width so slow
 * drags and taps never flip pages.
 */
export const SWIPE_WIDTH_FRACTION = 0.25;

/**
 * Horizontal dominance ratio: |dx| must exceed `3 * |dy|` so vertical
 * scrolling never triggers navigation.
 */
export const SWIPE_AXIS_RATIO = 3;

export interface SwipeGesture {
  dx: number;
  dy: number;
  /** Width of the swipe container (px); non-positive means "unknown". */
  width: number;
}

/**
 * Classify a finished touch gesture: a mostly-horizontal swipe longer
 * than a quarter of the container width resolves to a direction
 * (left = next, right = previous), anything else is `null` (ignore).
 */
export function classifySwipe(gesture: SwipeGesture): SwipeDirection | null {
  const { dx, dy, width } = gesture;
  if (!Number.isFinite(dx) || !Number.isFinite(dy)) return null;
  if (!Number.isFinite(width) || width <= 0) return null;
  if (Math.abs(dx) <= width * SWIPE_WIDTH_FRACTION) return null;
  if (Math.abs(dx) <= SWIPE_AXIS_RATIO * Math.abs(dy)) return null;
  return dx < 0 ? 1 : -1;
}

/**
 * Resolve the neighbor id in batch/page order for one direction.
 * Returns `null` at the ends (no wrap) and for unknown ids.
 */
export function neighborId(
  ids: readonly string[],
  currentId: string,
  direction: SwipeDirection,
): string | null {
  const index = ids.indexOf(currentId);
  if (index < 0) return null;
  const next = index + direction;
  if (next < 0 || next >= ids.length) return null;
  return ids[next];
}

export interface NeighborIds {
  prevId: string | null;
  nextId: string | null;
}

/** Both neighbors of the current entry in batch/page order. */
export function neighbors(
  ids: readonly string[],
  currentId: string,
): NeighborIds {
  return {
    prevId: neighborId(ids, currentId, -1),
    nextId: neighborId(ids, currentId, 1),
  };
}
