/**
 * Overlay history/close state machine (T15 S6-S7).
 *
 * The page editor is a fullscreen overlay like the photo viewer, so the
 * Android system back must close the overlay instead of popping the
 * underlying route, and the debounced autosave must drain before the
 * overlay unmounts (never lose the edit, never alter the originals:
 * every save re-encodes from the ORIGINAL file).
 *
 * Both overlays share one entry discipline through this DOM-free state
 * machine, driven with a thin adapter over `window.history`:
 *
 * - `mount()` pushes a marker entry, adopts it when a remount lands
 *   on an entry we already own, or replaces a different overlay entry
 *   when `replaceWhen` matches (viewer→editor handoff), so the stack
 *   never holds a stale entry with no visible effect.
 * - `siblingNavigate(url)` replaces the URL in place for in-overlay
 *   sibling navigation (photo swipe), so the overlay keeps exactly one
 *   entry across swipes instead of stacking one per photo.
 * - `handlePopstate()` runs on the browser back: it drains the
 *   autosave first. On success the overlay closes; on failure the
 *   popped entry is restored so the editor stays open with its error
 *   and the next back retries instead of losing the edit.
 * - `requestClose()` («Listo» / viewer close) drains first, then pops
 *   our own entry with `history.back()` and closes exactly once: the
 *   `popstate` that `back()` produces is consumed, never a double close.
 *
 * Back contract: one Android back is always one visible step
 * (editor → item/batch → home, viewer → item/batch → home), never a
 * dead press on a stale entry. The viewer→editor handoff replaces the
 * viewer entry, and swipes replace the URL in place.
 */

/** Shared markers so the viewer, the editor and the photo screen agree
 * on which entry is which without duplicating shape checks. */
export const EDITOR_MARKER = { editor: true } as const;
export const VIEWER_MARKER = { viewer: true } as const;

/** True for `{ editor: true }` states (the page editor owns the entry). */
export function isEditorState(state: unknown): boolean {
  return (
    typeof state === "object" &&
    state !== null &&
    (state as { editor?: unknown }).editor === true
  );
}

/** True for `{ viewer: true }` states (the photo viewer owns the entry). */
export function isViewerState(state: unknown): boolean {
  return (
    typeof state === "object" &&
    state !== null &&
    (state as { viewer?: unknown }).viewer === true
  );
}

export interface OverlayHistoryAdapter {
  pushState(state: unknown, title: string, url?: string): void;
  replaceState(state: unknown, title: string, url?: string): void;
  back(): void;
  /** Current entry state (`history.state`); absent in minimal fakes. */
  peekState?: () => unknown;
}

export interface OverlayControllerOptions {
  /** Marker pushed as the entry state (e.g. `{ editor: true }`). */
  marker: unknown;
  /**
   * Matches entries this controller owns (same overlay reopened over
   * its own entry). When `mount()` lands on one, no entry is pushed.
   */
  isOwnState?: (state: unknown) => boolean;
  /**
   * Matches a different overlay entry this controller takes over.
   * When `mount()` lands on one (viewer→editor handoff), the top
   * entry is replaced instead of stacking a stale entry underneath.
   */
  replaceWhen?: (state: unknown) => boolean;
  /** Deliver the close (unmount the overlay). Called at most once. */
  onClose: () => void;
  /**
   * Flush pending work before closing. Resolves `true` when everything
   * is saved; on `false` the overlay stays open with its error.
   */
  drain: () => Promise<boolean>;
}

/**
 * In-overlay sibling navigation (photo swipe): replace the top entry's
 * URL in place so the overlay keeps exactly one entry. Returns `false`
 * when the overlay is not active and nothing was replaced.
 */
export function replaceSiblingUrl(
  history: OverlayHistoryAdapter,
  marker: unknown,
  url: string,
): boolean {
  try {
    history.replaceState(marker, "", url);
    return true;
  } catch {
    return false;
  }
}

export class OverlayController {
  private pushed = false;
  private dismissed = false;
  private closing = false;
  private suppressNextPop = false;

  constructor(
    private readonly history: OverlayHistoryAdapter,
    private readonly options: OverlayControllerOptions,
  ) {}

  /** Whether our entry is on the stack and the overlay is still open. */
  get isActive(): boolean {
    return this.pushed && !this.dismissed;
  }

  /**
   * Push our entry; adopt it when a remount already sits on it, or
   * replace a different overlay entry on handoff (viewer→editor) so
   * no stale entry stays underneath waiting for a dead back press.
   */
  mount(): void {
    if (this.pushed || this.dismissed) return;
    const peek = this.history.peekState;
    if (peek !== undefined) {
      try {
        const top = peek();
        if (this.options.isOwnState?.(top) === true) {
          this.pushed = true;
          return;
        }
        if (this.options.replaceWhen?.(top) === true) {
          this.history.replaceState(this.options.marker, "");
          this.pushed = true;
          return;
        }
      } catch {
        // An unreadable state never blocks the push below.
      }
    }
    this.history.pushState(this.options.marker, "");
    this.pushed = true;
  }

  /**
   * Sibling navigation while open (photo swipe): replace the URL in
   * place so swipes never stack entries. The keyed editor remount
   * adopts the replaced entry; the viewer never remounts at all.
   */
  siblingNavigate(url: string): boolean {
    if (!this.pushed || this.dismissed) return false;
    try {
      this.history.replaceState(this.options.marker, "", url);
      return true;
    } catch {
      return false;
    }
  }

  /**
   * The browser popped (system back). Drain first: close on success,
   * restore our entry and stay open on failure so the edit is never
   * lost. Our own `requestClose()` back is consumed, not re-closed.
   */
  async handlePopstate(): Promise<void> {
    if (this.dismissed) return;
    if (this.suppressNextPop) {
      this.suppressNextPop = false;
      return;
    }
    if (this.closing) return;
    this.closing = true;
    try {
      const saved = await this.options.drain();
      if (!saved) {
        // The entry is already popped: push it back so the editor
        // stays open with its error and the next back retries.
        this.history.pushState(this.options.marker, "");
        this.pushed = true;
        return;
      }
      this.dismissed = true;
      this.options.onClose();
    } finally {
      this.closing = false;
    }
  }

  /**
   * «Listo»: drain first, then pop our entry and close exactly once.
   * Resolves `false` when the drain failed — the overlay stays open
   * with its error and no entry is popped.
   */
  async requestClose(): Promise<boolean> {
    if (this.dismissed || this.closing) return false;
    this.closing = true;
    try {
      const saved = await this.options.drain();
      if (!saved) return false;
      this.dismissed = true;
      if (this.pushed) {
        this.suppressNextPop = true;
        this.history.back();
      }
      this.options.onClose();
      return true;
    } finally {
      this.closing = false;
    }
  }
}
