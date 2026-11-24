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
  /** S5a sticky stop reason (`low_space`) kept until the next start. */
  stopReason?: string | null;
  /** S5a free bytes on the recordings volume. */
  freeBytes?: number | null;
  /** S5a estimated recording minutes left. */
  estimatedMinutesLeft?: number | null;
}

export const START_TIMEOUT_MS = 10_000;

/**
 * Terminal deadline for a resolved start (R3-start-latch): when the start
 * command resolved but the service never leaves idle and never rejects,
 * `starting` must not latch forever. Past this deadline the latch clears,
 * an error shows, and «Grabar» is available again.
 */
export const START_TERMINAL_TIMEOUT_MS = 30_000;

import type { Lang } from "./i18n";

/** Error shown when a resolved start never leaves idle past the deadline. */
export const START_LATCH_ERROR = "No se pudo iniciar la grabación; intentá de nuevo";

/** S5a stop reason reported when free space stops a recording. */
export const STOP_REASON_LOW_SPACE = "low_space";

/** S5a UI warning threshold (mirrors `StorageGuard.LOW_SPACE_WARNING_MINUTES`). */
export const LOW_SPACE_WARNING_MINUTES = 30;

/** Non-blocking note shown while a resolved start is still idle past the timeout. */
export const SLOW_START_NOTE = "El servicio está tardando en iniciar…";

/** State labels per language; Spanish keeps every existing caller working. */
export const STATE_LABEL: Record<RecordingState, string> = {
  idle: "Detenida",
  recording: "Grabando",
  paused: "En pausa",
  error: "Error",
};

const STATE_LABEL_EN: Record<RecordingState, string> = {
  idle: "Stopped",
  recording: "Recording",
  paused: "Paused",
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
  /** True once: a resolved start never left idle past the terminal deadline. */
  startTimedOut: boolean;
}

/**
 * Evolve the start lifecycle on each status poll. Once the command has
 * resolved, `starting` stays true until the service reports `recording`,
 * `paused` or `error`, so polling never stops mid-start; past the timeout
 * only the non-blocking note shows. Past the terminal deadline the latch
 * clears with `startTimedOut` so the UI can show an error and retry.
 */
export function handleStartPoll(
  state: RecordingState,
  startResolvedAt: number | null,
  now: number,
): StartPoll {
  if (state !== "idle") {
    return { starting: false, showSlowNote: false, startTimedOut: false };
  }
  if (startResolvedAt !== null && now - startResolvedAt > START_TERMINAL_TIMEOUT_MS) {
    return { starting: false, showSlowNote: false, startTimedOut: true };
  }
  if (startResolvedAt !== null && now - startResolvedAt > START_TIMEOUT_MS) {
    return { starting: true, showSlowNote: true, startTimedOut: false };
  }
  return { starting: true, showSlowNote: false, startTimedOut: false };
}

/** Clock in `hh:mm:ss` for status lines and recovery labels. */
export function formatClock(totalMs: number): string {
  const totalSeconds = Math.max(0, Math.floor(totalMs / 1000));
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  const pad = (value: number) => String(value).padStart(2, "0");
  return `${pad(hours)}:${pad(minutes)}:${pad(seconds)}`;
}

/** Label for an interrupted recording recovered up to `durationMs`. */
export function interruptedLabel(durationMs: number, lang: Lang = "es"): string {
  if (lang === "en") return `Interrupted · recovered up to ${formatClock(durationMs)}`;
  return `Interrumpida · recuperada hasta ${formatClock(durationMs)}`;
}

/** Label for the state line. Never labels an active state as stopped. */
export function stateLabel(
  state: RecordingState,
  starting: boolean,
  lang: Lang = "es",
): string {
  if (starting && state === "idle") return lang === "en" ? "Starting…" : "Iniciando…";
  const table = lang === "en" ? STATE_LABEL_EN : STATE_LABEL;
  return table[state];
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

/** S5a message for a sticky stop reason; null means a normal stop. */
export function stopReasonMessage(
  reason: string | null | undefined,
  lang: Lang = "es",
): string | null {
  if (reason !== STOP_REASON_LOW_SPACE) return null;
  if (lang === "en") return "Recording stopped: storage is almost full";
  return "Se detuvo la grabación por falta de espacio";
}

/**
 * S5a B1 registration guard: register the kept file only when the polled
 * status itself stopped (`idle` + `low_space`) after this screen saw the
 * recorder alive (`recording`/`paused`). A stale sticky reason with a
 * previous `idle` (e.g. a fresh start still pending) never registers, so a
 * new recording stays tracked instead of erroring on a non-recording.
 */
export function shouldRegisterLowSpaceStop(
  status: Pick<RecordingStatus, "state" | "stopReason">,
  previousState: RecordingState,
): boolean {
  return (
    status.state === "idle" &&
    status.stopReason === STOP_REASON_LOW_SPACE &&
    (previousState === "recording" || previousState === "paused")
  );
}

/** S5a M1 adoptable listing entry for init-time registration. */
export interface FinishedRecordingEntry {
  name: string;
  status?: string | null;
  durationMs?: number | null;
  stopReason?: string | null;
}

/**
 * S5a M1: file stopped while the screen was gone. Adopt when the saved
 * recording path names a finished (not interrupted) listing entry and the
 * live recorder is not writing it. Interrupted entries keep the
 * «Continuar» flow; live paths are never adopted.
 */
export function findAdoptableFinished(
  recPath: string | null | undefined,
  recordings: FinishedRecordingEntry[],
  livePath: string | null | undefined,
): FinishedRecordingEntry | null {
  if (!recPath) return null;
  const slash = recPath.lastIndexOf("/");
  const name = slash >= 0 ? recPath.slice(slash + 1) : recPath;
  if (!name) return null;
  if (livePath === recPath) return null;
  const found = recordings.find((entry) => entry.name === name) ?? null;
  if (!found || found.status === "interrupted") return null;
  return found;
}

/** S5a warning while under the threshold; never on unknown room. */
export function hasLowSpaceWarning(
  minutesLeft: number | null | undefined,
  threshold: number = LOW_SPACE_WARNING_MINUTES,
): boolean {
  return typeof minutesLeft === "number" && minutesLeft < threshold;
}

/** S5a remaining-time warning text in both languages. */
export function lowSpaceWarningText(minutesLeft: number, lang: Lang = "es"): string {
  const minutes = Math.max(0, Math.floor(minutesLeft));
  if (lang === "en") return `Low storage: about ${minutes} min of recording left`;
  return `Queda poco espacio: unos ${minutes} min de grabación`;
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
