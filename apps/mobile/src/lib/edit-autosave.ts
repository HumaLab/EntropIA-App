/**
 * Autosave queue (R7a S7+S5). The editor commits every finished gesture
 * (pointerup / tap / ruler release) automatically: debounced (~500 ms),
 * serialized (never two native `edit_photo` calls at once) and coalesced
 * (changes made while a save runs collapse into one follow-up save with
 * the latest value). Every save runs from the ORIGINAL file, so quality
 * never degrades by re-editing an edited file.
 *
 * Pure scheduling logic: the caller supplies `run` (native edit + store
 * persist). Status fans out through `onStatus` for the small
 * «Guardando… / Guardado» line and the error banner with retry.
 *
 * R7c R3-004: there is exactly ONE pending slot and it is latest-wins. A
 * gesture that lands while a save runs (or after it failed) replaces the
 * slot; the failed value only survives for retry when nothing newer
 * arrived. Retry therefore re-runs only the latest value, exactly once —
 * a stale value can never replay behind (or after) a newer gesture.
 */

export type AutosaveStatus = "idle" | "pending" | "saving" | "saved" | "error";

export interface AutosaveHandlers<T> {
  /** One committed save (native edit + store persist). */
  run: (value: T) => Promise<void>;
  onStatus?: (status: AutosaveStatus, error?: string | null) => void;
}

export interface AutosaveOptions {
  /** Debounce between the last gesture and the save (default 500 ms). */
  debounceMs?: number;
}

/** Minimal visibility source for {@link bindDrainOnHide} (`document`). */
export interface VisibilitySource {
  readonly visibilityState?: string;
  addEventListener(type: string, listener: () => void): void;
  removeEventListener(type: string, listener: () => void): void;
}

/**
 * T15 S6: drain the pending debounced save when the app is paused
 * (`visibilitychange` → hidden), so a backgrounded app never loses
 * the last gestures. Fire-and-forget: the overlay stays open and a
 * failed save keeps the error banner with its retry button.
 * Returns an unbind function for the overlay cleanup.
 */
export function bindDrainOnHide(
  source: VisibilitySource,
  saver: { drain(): Promise<unknown> },
): () => void {
  const onChange = (): void => {
    if ((source.visibilityState ?? "visible") !== "hidden") return;
    void saver.drain();
  };
  source.addEventListener("visibilitychange", onChange);
  return () => source.removeEventListener("visibilitychange", onChange);
}

/** Default debounce between the last gesture and the committed save. */
export const AUTOSAVE_DEBOUNCE_MS = 500;

function errorMessage(failure: unknown): string {
  if (failure instanceof Error && failure.message) return failure.message;
  if (typeof failure === "string" && failure) return failure;
  return "error";
}

export class EditAutosaver<T> {
  private readonly debounceMs: number;
  private timer: ReturnType<typeof setTimeout> | null = null;
  private running = false;
  /** The single latest-wins pending slot (R7c R3-004). */
  private pending: T | null = null;
  private hasPending = false;
  private current: AutosaveStatus = "idle";
  private failure: string | null = null;
  /** Waiters for the pipeline to settle (used by `drain`). */
  private settled: Array<() => void> = [];

  constructor(
    private readonly handlers: AutosaveHandlers<T>,
    options?: AutosaveOptions,
  ) {
    const debounce = options?.debounceMs;
    this.debounceMs =
      Number.isFinite(debounce) && (debounce as number) >= 0
        ? (debounce as number)
        : AUTOSAVE_DEBOUNCE_MS;
  }

  get status(): AutosaveStatus {
    return this.current;
  }

  get lastError(): string | null {
    return this.failure;
  }

  /** Latest finished gesture: debounce, then save (coalesced, serial). */
  request(value: T): void {
    // Latest wins: a newer gesture always replaces the pending slot,
    // including a value left behind by a failed save.
    this.pending = value;
    this.hasPending = true;
    this.failure = null;
    if (this.running) {
      // A save is in flight: it collapses into one follow-up save with
      // this latest value once the loop below reaches it.
      return;
    }
    this.setStatus("pending");
    this.restartTimer();
  }

  /** Retry the latest value now (error banner button). */
  retry(): void {
    if (this.current !== "error" || !this.hasPending || this.running) return;
    this.clearTimer();
    void this.flush();
  }

  /**
   * R7c R3-002 («Listo»): run whatever is waiting now and wait until the
   * pipeline settles. Resolves `true` when everything is saved, `false`
   * when the save failed — the caller keeps the editor open with the
   * error and the retry button instead of dropping the gesture.
   */
  async drain(): Promise<boolean> {
    this.clearTimer();
    for (;;) {
      // A no-op when another loop is running or nothing is pending; the
      // wait below then covers the in-flight work.
      await this.flush();
      if (!this.running) break;
      await this.whenSettled();
    }
    return this.current !== "error";
  }

  /** Drop a pending debounced save (unmount / reset). */
  cancel(): void {
    this.clearTimer();
    this.pending = null;
    this.hasPending = false;
    // An in-flight save still finishes and reports itself; a mere
    // pending request goes back to idle.
    if (!this.running) this.setStatus("idle");
  }

  private restartTimer(): void {
    this.clearTimer();
    this.timer = setTimeout(() => {
      this.timer = null;
      void this.flush();
    }, this.debounceMs);
  }

  private clearTimer(): void {
    if (this.timer !== null) {
      clearTimeout(this.timer);
      this.timer = null;
    }
  }

  private async flush(): Promise<void> {
    if (this.running) return;
    // Nothing pending: a no-op, never a «Guardado» for a save that never ran.
    if (!this.hasPending) return;
    while (this.hasPending) {
      const value = this.pending as T;
      this.pending = null;
      this.hasPending = false;
      this.running = true;
      this.setStatus("saving");
      try {
        await this.handlers.run(value);
      } catch (failure) {
        this.running = false;
        // Keep the failed value for retry only when nothing newer
        // arrived mid-save: a newer gesture already replaced the slot
        // and supersedes the failure (every save runs from the original
        // with the full snapshot, so the newest value alone is enough).
        if (!this.hasPending) {
          this.pending = value;
          this.hasPending = true;
        }
        this.failure = errorMessage(failure);
        this.setStatus("error");
        this.notifySettled();
        return;
      }
      this.running = false;
      // A gesture that landed mid-save left the slot full: loop around
      // for one follow-up save, immediately (already debounced while the
      // first ran) and still serialized.
    }
    this.setStatus("saved");
    this.notifySettled();
  }

  private whenSettled(): Promise<void> {
    return new Promise<void>((resolve) => {
      this.settled.push(resolve);
    });
  }

  private notifySettled(): void {
    const waiters = this.settled;
    this.settled = [];
    for (const waiter of waiters) waiter();
  }

  private setStatus(status: AutosaveStatus): void {
    this.current = status;
    try {
      this.handlers.onStatus?.(status, status === "error" ? this.failure : null);
    } catch {
      // Status display must never break the save pipeline.
    }
  }
}
