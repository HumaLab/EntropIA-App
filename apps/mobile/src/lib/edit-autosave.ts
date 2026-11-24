/**
 * Autosave queue (R7a S7+S5). The editor commits every finished gesture
 * (pointerup / tap / ruler release) automatically: debounced (~500 ms),
 * serialized (never two native `edit_photo` calls at once) and coalesced
 * (changes made while a save runs collapse into one follow-up save with
 * the latest value). Every save runs from the ORIGINAL file, so quality
 * never degrades by re-editing an edited file.
 *
 * Pure scheduling logic: the caller supplies `run` (native edit +
 * store persist). Status fans out through `onStatus` for the small
 * «Guardando… / Guardado» line and the error banner with retry.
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
  private queued: T | null = null;
  private hasQueued = false;
  private lastValue: T | null = null;
  private hasLast = false;
  private current: AutosaveStatus = "idle";
  private failure: string | null = null;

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
    this.lastValue = value;
    this.hasLast = true;
    this.failure = null;
    if (this.running) {
      // A save is in flight: collapse into one follow-up save.
      this.queued = value;
      this.hasQueued = true;
      return;
    }
    this.setStatus("pending");
    this.restartTimer();
  }

  /** Retry the last value now (error banner button). */
  retry(): void {
    if (this.current !== "error" || !this.hasLast || this.running) return;
    this.clearTimer();
    void this.flush();
  }

  /** Drop a pending debounced save (unmount / reset). */
  cancel(): void {
    this.clearTimer();
    this.queued = null;
    this.hasQueued = false;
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
    if (this.running || !this.hasLast) return;
    const value = this.lastValue as T;
    this.running = true;
    this.setStatus("saving");
    try {
      await this.handlers.run(value);
    } catch (failure) {
      this.running = false;
      this.failure = errorMessage(failure);
      this.setStatus("error");
      return;
    }
    this.running = false;
    if (this.hasQueued) {
      // Changes arrived mid-save: one follow-up save, immediately
      // (already debounced while the first ran), still serialized.
      const next = this.queued as T;
      this.queued = null;
      this.hasQueued = false;
      this.lastValue = next;
      void this.flush();
      return;
    }
    this.setStatus("saved");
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
