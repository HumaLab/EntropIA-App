/**
 * Pure recording-UI decisions for the phase-0 interview recorder.
 *
 * `App.svelte` owns the timers and the Tauri commands; everything that can
 * be decided from (state, busy, starting, timestamps) lives here so it can
 * be unit-tested without a phone. No `Date.now()` in here: callers pass
 * `now` explicitly.
 */

export type RecordingState = "idle" | "recording" | "paused" | "error";

export interface RecordingStatus {
  state: RecordingState;
  path?: string;
  elapsedMs: number;
  sizeBytes: number;
  error?: string;
}

export const START_TIMEOUT_MS = 10_000;

/** Non-blocking note shown while a resolved start is still idle past the timeout. */
export const SLOW_START_NOTE = "El servicio está tardando en iniciar…";

export const STATE_LABEL: Record<RecordingState, string> = {
  idle: "Detenida",
  recording: "Grabando",
  paused: "En pausa",
  error: "Error",
};

/** Start-lifecycle snapshot owned by `App.svelte`. */
export interface StartLifecycle {
  starting: boolean;
  /** Set when the start command resolves; the timeout counts from here, not from the tap. */
  startResolvedAt: number | null;
}

/** The user tapped «Grabar»: show «Iniciando…» and keep polling. */
export function beginStart(): StartLifecycle {
  return { starting: true, startResolvedAt: null };
}

/** The start command resolved: the service should report back from now on. */
export function resolveStart(now: number): StartLifecycle {
  return { starting: true, startResolvedAt: now };
}

/** The start command was rejected (e.g. microphone permission denied):
 * clear `starting` at once and keep the real error message. */
export function handleStartRejection(error: unknown): StartLifecycle & { message: string } {
  return { starting: false, startResolvedAt: null, message: errorText(error) };
}

export interface StartPoll {
  starting: boolean;
  showSlowNote: boolean;
}

/**
 * Evolve the start lifecycle on each status poll. Once the command has
 * resolved, `starting` stays true until the service reports `recording`,
 * `paused` or `error`, so polling never stops mid-start; past the timeout
 * only the non-blocking note shows.
 */
export function handleStartPoll(
  state: RecordingState,
  startResolvedAt: number | null,
  now: number,
): StartPoll {
  if (state !== "idle") {
    return { starting: false, showSlowNote: false };
  }
  if (startResolvedAt !== null && now - startResolvedAt > START_TIMEOUT_MS) {
    return { starting: true, showSlowNote: true };
  }
  return { starting: true, showSlowNote: false };
}

/** Spanish label for the state line. Never labels an active state as «Detenida». */
export function stateLabel(state: RecordingState, starting: boolean): string {
  if (starting && state === "idle") return "Iniciando…";
  return STATE_LABEL[state];
}

/** Keep polling while a recording is active, failed, or being started. */
export function shouldPoll(state: RecordingState, starting: boolean): boolean {
  return starting || state !== "idle";
}

/** «Grabar» is available from idle, and again after a failed start (error). */
export function canRecord(state: RecordingState, busy: boolean, starting: boolean): boolean {
  return !busy && !starting && (state === "idle" || state === "error");
}

export function canPause(state: RecordingState, busy: boolean): boolean {
  return !busy && state === "recording";
}

export function canResume(state: RecordingState, busy: boolean): boolean {
  return !busy && state === "paused";
}

export function canStop(state: RecordingState, busy: boolean): boolean {
  return !busy && (state === "recording" || state === "paused");
}

/** Service-side error message, shown only in the error state. */
export function statusErrorText(status: RecordingStatus): string | null {
  if (status.state !== "error") return null;
  return status.error ?? null;
}

export function errorText(error: unknown): string {
  if (typeof error === "string") return error;
  if (error !== null && typeof error === "object" && "message" in error) {
    return String((error as { message: unknown }).message);
  }
  return String(error);
}
