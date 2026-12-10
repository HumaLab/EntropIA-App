/**
 * I2 S14 global snackbar («aviso con Deshacer», 07 artboard `.snack`).
 *
 * DOM-free store with the Svelte store contract (`subscribe`), so the
 * `<Snackbar/>` host renders it and unit tests drive it with fake
 * timers. One snackbar at a time: showing a new one expires the
 * previous immediately, running its `onExpire` (the deferred delete);
 * «Deshacer» runs `undo` instead and never runs `onExpire`.
 */

export interface SnackRequest {
  message: string;
  /** Shown as the «Deshacer» action; absent means no undo affordance. */
  undo?: () => void | Promise<unknown>;
  /** Runs when the snackbar expires (natural or replaced), never on undo. */
  onExpire?: () => void | Promise<unknown>;
  /** Visible time in ms; defaults to the 10 s S14 window. */
  durationMs?: number;
}

export interface SnackSnapshot {
  id: number;
  message: string;
  hasUndo: boolean;
  visible: true;
}

/** S14: the «Deshacer» window lasts 10 seconds. */
export const SNACK_DEFAULT_DURATION_MS = 10000;

type Listener = (snapshot: SnackSnapshot | null) => void;

let nextId = 1;
let current: {
  id: number;
  message: string;
  hasUndo: boolean;
  undo?: () => void | Promise<unknown>;
  onExpire?: () => void | Promise<unknown>;
} | null = null;
let timer: ReturnType<typeof setTimeout> | null = null;
const listeners = new Set<Listener>();

function snapshot(): SnackSnapshot | null {
  if (!current) return null;
  return {
    id: current.id,
    message: current.message,
    hasUndo: current.hasUndo,
    visible: true,
  };
}

function emit(): void {
  const snap = snapshot();
  for (const listener of [...listeners]) listener(snap);
}

function clearTimer(): void {
  if (timer !== null) {
    clearTimeout(timer);
    timer = null;
  }
}

/** Best-effort callback runner: expiry/undo must never reject. */
function runQuiet(callback: (() => void | Promise<unknown>) | undefined): void {
  if (!callback) return;
  try {
    const result = callback();
    if (result instanceof Promise) result.catch(() => {});
  } catch {
    // The snackbar already moved on; errors stay with the caller flow.
  }
}

function sanitizeDuration(durationMs: number | undefined): number {
  if (typeof durationMs !== "number" || !Number.isFinite(durationMs) || durationMs <= 0) {
    return SNACK_DEFAULT_DURATION_MS;
  }
  return durationMs;
}

/**
 * Show a snackbar, expiring the previous one immediately (its
 * `onExpire` runs right away). Returns the snackbar id.
 */
export function showSnack(request: SnackRequest): number {
  if (current) {
    const previous = current;
    current = null;
    clearTimer();
    emit();
    runQuiet(previous.onExpire);
  }
  const id = nextId;
  nextId += 1;
  current = {
    id,
    message: request.message,
    hasUndo: typeof request.undo === "function",
    undo: request.undo,
    onExpire: request.onExpire,
  };
  const duration = sanitizeDuration(request.durationMs);
  timer = setTimeout(() => {
    const expired = current;
    current = null;
    timer = null;
    emit();
    runQuiet(expired?.onExpire);
  }, duration);
  emit();
  return id;
}

/**
 * Run the current undo action (if any) and hide. Never runs
 * `onExpire`. Resolves `true` when an undo ran, `false` when there
 * was nothing to undo.
 */
export async function undoSnack(): Promise<boolean> {
  const target = current;
  if (!target || !target.undo) return false;
  current = null;
  clearTimer();
  emit();
  const undo = target.undo;
  try {
    await undo();
  } catch {
    // Best-effort like every storage write on this path; the pending
    // record was already dropped optimistically by the caller flow.
  }
  return true;
}

/**
 * Hide the current snackbar without running `undo` or `onExpire`.
 * Used when the owner settles the action through another path
 * (e.g. `undoPendingDelete` confirming «Se deshizo»).
 */
export function dismissSnack(): void {
  if (!current) return;
  current = null;
  clearTimer();
  emit();
}

/** Svelte store contract for the `<Snackbar/>` host. */
export function subscribeSnack(run: Listener): () => void {
  listeners.add(run);
  run(snapshot());
  return () => {
    listeners.delete(run);
  };
}

/** Current snackbar for tests and imperative readers. */
export function currentSnack(): SnackSnapshot | null {
  return snapshot();
}

/** Test-only reset (timers + state); never called from production. */
export function resetSnackForTests(): void {
  clearTimer();
  current = null;
}
