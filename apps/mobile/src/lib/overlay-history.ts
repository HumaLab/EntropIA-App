/**
 * Overlay history/close state machine (T15 S6-S7).
 *
 * The page editor is a fullscreen overlay like the photo viewer, so the
 * Android system back must close the overlay instead of popping the
 * underlying route, and the debounced autosave must drain before the
 * overlay unmounts (never lose the edit, never alter the originals:
 * every save re-encodes from the ORIGINAL file).
 *
 * The viewer (`PhotoViewer.svelte`) already pushes a history entry and
 * closes on `popstate`; the editor never did, so a back while editing
 * exited/changed the route and dropped the pending debounced save.
 * This module extracts that push/close discipline into a DOM-free state
 * machine the editor drives with a thin adapter over `window.history`:
 *
 * - `mount()` pushes a marker entry (adopting it when a remount lands
 *   on an entry we already own, e.g. a swipe that kept the same
 *   history entry, so swipes do not stack entries).
 * - `handlePopstate()` runs on the browser back: it drains the
 *   autosave first. On success the editor closes; on failure the
 *   popped entry is restored so the editor stays open with its error
 *   and the next back retries instead of losing the edit.
 * - `requestClose()` («Listo») drains first, then pops our own entry
 *   with `history.back()` and closes exactly once: the `popstate`
 *   that `back()` produces is consumed, never a double close.
 *
 * Nesting discipline: overlays stack entries (viewer `{viewer:true}`
 * underneath, editor `{editor:true}` on top) and only the topmost
 * overlay handles a given back — the editor first, then the viewer.
 * Callers keep the previous overlay unmounted while a new one owns the
 * top entry (the current viewer→editor handoff), so at most one
 * controller is listening at a time.
 */

export interface OverlayHistoryAdapter {
  pushState(state: unknown, title: string): void;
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
  /** Deliver the close (unmount the overlay). Called at most once. */
  onClose: () => void;
  /**
   * Flush pending work before closing. Resolves `true` when everything
   * is saved; on `false` the overlay stays open with its error.
   */
  drain: () => Promise<boolean>;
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

  /** Push our entry; adopt it when a remount already sits on it. */
  mount(): void {
    if (this.pushed || this.dismissed) return;
    const peek = this.history.peekState;
    if (this.options.isOwnState !== undefined && peek !== undefined) {
      try {
        if (this.options.isOwnState(peek())) {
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
