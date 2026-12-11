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
  path?: string | null;
  elapsedMs: number;
  sizeBytes: number;
  error?: string | null;
  /** S5a sticky stop reason (`low_space`) kept until the next start. */
  stopReason?: string | null;
  /** S5a free bytes on the recordings volume. */
  freeBytes?: number | null;
  /** S5a estimated recording minutes left. */
  estimatedMinutesLeft?: number | null;
  /**
   * T6 S5b sticky pause reason (`interruption`) while a call holds the
   * recorder paused. A user pause carries no reason.
   */
  pauseReason?: string | null;
  /** T6 S5b audio-timeline ms (pauses excluded) frozen at the auto-pause. */
  interruptionAtMs?: number | null;
  /**
   * T6 S5b true while the call still holds the mic, false once it ended
   * and the paused recorder waits for the user to tap Resume.
   */
  interruptionActive?: boolean | null;
  /**
   * T6 S5b M1 durable session marks (segment-relative audio ms). The UI
   * adds any missing store markers from this list on mount, restart and
   * after the stop; the join offset still applies (M2).
   */
  interruptionMarks?: number[] | null;
}

export const START_TIMEOUT_MS = 10_000;

/**
 * Terminal deadline for a resolved start (R3-start-latch): when the start
 * command resolved but the service never leaves idle and never rejects,
 * `starting` must not latch forever. Past this deadline the latch clears,
 * an error shows, and «Grabar» is available again.
 */
export const START_TERMINAL_TIMEOUT_MS = 30_000;

import { stringsFor, type Lang } from "./i18n";

/**
 * T15 P2 i18n: the start-latch error lives in `i18n.ts`
 * (`startLatchError`). This alias keeps the previous export resolving to the
 * Spanish text; `startLatchErrorText(lang)` is the language-aware read.
 */
export const START_LATCH_ERROR: string = stringsFor("es").startLatchError;

/** Language-aware read of the start-latch error. */
export function startLatchErrorText(lang: Lang = "es"): string {
  return stringsFor(lang).startLatchError;
}

/** S5a stop reason reported when free space stops a recording. */
export const STOP_REASON_LOW_SPACE = "low_space";

/** S5a UI warning threshold (mirrors `StorageGuard.LOW_SPACE_WARNING_MINUTES`). */
export const LOW_SPACE_WARNING_MINUTES = 30;

/**
 * T15 P2 i18n: the slow-start note lives in `i18n.ts` (`slowStartNote`).
 * This alias keeps the previous export resolving to the Spanish text; use
 * `slowStartNoteText(lang)` for the language-aware read.
 */
export const SLOW_START_NOTE: string = stringsFor("es").slowStartNote;

/** Language-aware read of the slow-start note. */
export function slowStartNoteText(lang: Lang = "es"): string {
  return stringsFor(lang).slowStartNote;
}

/** State labels in Spanish; kept for callers, sourced from `i18n.ts`. */
export const STATE_LABEL: Record<RecordingState, string> = {
  idle: stringsFor("es").stateIdle,
  recording: stringsFor("es").stateRecording,
  paused: stringsFor("es").statePaused,
  error: stringsFor("es").stateError,
};

/** State labels in English; kept for callers, sourced from `i18n.ts`. */
export const STATE_LABEL_EN: Record<RecordingState, string> = {
  idle: stringsFor("en").stateIdle,
  recording: stringsFor("en").stateRecording,
  paused: stringsFor("en").statePaused,
  error: stringsFor("en").stateError,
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

/** Label for an interrupted recording recovered up to `durationMs` (T15 P2 i18n template). */
export function interruptedLabel(durationMs: number, lang: Lang = "es"): string {
  return stringsFor(lang).interruptedRecovered.replace("{time}", formatClock(durationMs));
}

/** Label for the state line. Never labels an active state as stopped (T15 P2 i18n). */
export function stateLabel(
  state: RecordingState,
  starting: boolean,
  lang: Lang = "es",
): string {
  const strings = stringsFor(lang);
  if (starting && state === "idle") return strings.stateStarting;
  switch (state) {
    case "recording":
      return strings.stateRecording;
    case "paused":
      return strings.statePaused;
    case "error":
      return strings.stateError;
    default:
      return strings.stateIdle;
  }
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

/** S5a message for a sticky stop reason; null means a normal stop (T15 P2 i18n). */
export function stopReasonMessage(
  reason: string | null | undefined,
  lang: Lang = "es",
): string | null {
  if (reason !== STOP_REASON_LOW_SPACE) return null;
  return stringsFor(lang).lowSpaceStopped;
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
  /** T6 S5b M1 joined-timeline marks on finished sessions. */
  interruptionMarks?: number[] | null;
}

/**
 * S5a M1: file stopped while the screen was gone. Adopt when the saved
 * recording path names a finished listing entry with a measured duration
 * and the live recorder is not writing it. T12: the status must be
 * positively `"finished"` (every other status keeps its own flow) and
 * the duration must be measured (>0, straight from the listing's ADTS
 * frame scan): a missing or 0 duration is never adopted and never
 * fabricated into 1 ms — it stays for recovery with nothing shown.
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
  if (!found || found.status !== "finished") return null;
  const duration = found.durationMs ?? 0;
  if (!Number.isFinite(duration) || Math.floor(duration) < 1) return null;
  return found;
}

export type LiveOwnership = "none" | "own" | "foreign";

/**
 * T32 S6 (JD-A-005): whose live recording is the native recorder holding?
 * The recorder is process-wide; a screen binds its controls and marker
 * sync only to a live recording whose path is exactly this interview's
 * claim. Anything else live (another interview, or a path the native side
 * did not report) is `foreign`: no pause, stop or marker from here.
 */
export function liveRecordingOwnership(
  status: (RecordingStatus & { resumeOriginalPath?: string | null }) | null | undefined,
  claimPath: string | null | undefined,
): LiveOwnership {
  if (!status || (status.state !== "recording" && status.state !== "paused")) return "none";
  if (!claimPath) return "foreign";
  // A resumed interrupted file records into a segment; the claim is the
  // original (what `resumeInterrupted` returned and the screen saved).
  if (status.path === claimPath || status.resumeOriginalPath === claimPath) return "own";
  return "foreign";
}

export interface ForeignLiveStep {
  /** Another interview's recording is live (Start stays disabled). */
  foreignLive: boolean;
  /** Bind recorder state, controls and marker sync to this status. */
  bind: boolean;
  /**
   * `status`: status-only poll (no level, no markers) to notice the end;
   * `stop`: the foreign recording ended, stop polling; `active`: this
   * interview's own live recording, full tracking; `unchanged`: normal.
   */
  poll: "status" | "stop" | "active" | "unchanged";
}

/**
 * T32 S6 (JD-A-005): one poll step for a screen that may be watching
 * another interview's live recording. While foreign, keep polling status
 * only so the screen notices when it ends; once it ends, release the
 * screen (Start re-enabled) WITHOUT binding the finished status, whose
 * interruption marks belong to the other interview.
 */
export function foreignLiveTransition(
  wasForeign: boolean,
  status: (RecordingStatus & { resumeOriginalPath?: string | null }) | null | undefined,
  claimPath: string | null | undefined,
): ForeignLiveStep {
  const ownership = liveRecordingOwnership(status, claimPath);
  if (ownership === "foreign") return { foreignLive: true, bind: false, poll: "status" };
  if (ownership === "own") return { foreignLive: false, bind: true, poll: "active" };
  if (wasForeign) return { foreignLive: false, bind: false, poll: "stop" };
  return { foreignLive: false, bind: true, poll: "unchanged" };
}

export interface RegistrationCheck {
  /** File about to be registered. */
  path: string;
  /** The owner item's persisted claim (`interview.recording.<owner>`). */
  ownerClaim: string | null;
  /** Whether the screen is still bound to the owner item after the awaits. */
  ownerIsCurrent: boolean;
  /** Path this screen started in memory (only meaningful for the owner). */
  screenRecPath: string | null;
}

/**
 * T32 S6 (JD-A-001): a finished file is registered only into the item
 * whose claim names it, or — while the screen is still bound to that
 * same item — the path this screen itself started. A screen that swapped
 * items during an await never authorizes the new item.
 */
export function mayRegisterRecording(check: RegistrationCheck): boolean {
  if (check.ownerClaim === check.path) return true;
  return check.ownerIsCurrent && check.screenRecPath === check.path;
}

/** Recovered stop file: the kept path plus its measured audio duration. */
export interface RecoveredStopFile {
  path: string;
  durationMs: number;
}

/**
 * T12: path of the stopped file when `stopRecording()` rejects, resolved
 * against the native listing. The duration is the listing's measured ADTS
 * frame scan only (the native side scans the file itself when the sidecar
 * lacks it) — there is deliberately no wall-clock `elapsedMs` fallback
 * and no `Math.max(1, …)` clamp. A missing entry or a missing/0 duration
 * returns null so `stopAndRegister` rethrows the stop failure and the file
 * stays for recovery instead of registering a fabricated value.
 */
export function resolveRecoveredStopFile(
  recPath: string | null | undefined,
  recordings: FinishedRecordingEntry[],
): RecoveredStopFile | null {
  if (!recPath) return null;
  const slash = recPath.lastIndexOf("/");
  const name = slash >= 0 ? recPath.slice(slash + 1) : recPath;
  if (!name) return null;
  const found = recordings.find((entry) => entry.name === name) ?? null;
  const duration = Math.floor(found?.durationMs ?? 0);
  if (!Number.isFinite(duration) || duration < 1) return null;
  return { path: recPath, durationMs: duration };
}

/** S5a warning while under the threshold; never on unknown room. */
export function hasLowSpaceWarning(
  minutesLeft: number | null | undefined,
  threshold: number = LOW_SPACE_WARNING_MINUTES,
): boolean {
  return typeof minutesLeft === "number" && minutesLeft < threshold;
}

/** S5a remaining-time warning text in both languages (T15 P2 i18n template). */
export function lowSpaceWarningText(minutesLeft: number, lang: Lang = "es"): string {
  const minutes = Math.max(0, Math.floor(minutesLeft));
  return stringsFor(lang).lowSpaceWarning.replace("{minutes}", String(minutes));
}

/** T6 S5b sticky pause reason for a call-driven auto-pause. */
export const PAUSE_REASON_INTERRUPTION = "interruption";

/**
 * T6 S5b M1 window: an existing interruption marker (either language)
 * within ±1500 ms of a candidate suppresses the re-add — a restart, a
 * language switch or a quick re-pause never duplicates.
 */
export const INTERRUPTION_DEDUPE_WINDOW_MS = 1500;

/**
 * T6 S5b M2 marker ms on the joined timeline: the segment clock plus the
 * join offset (`joiningMs`, the original duration when continuing after a
 * cut; 0 otherwise). Used for interruption and manual markers alike.
 */
export function resolveMarkerMs(
  elapsedMs: number,
  joiningMs: number | null | undefined,
): number {
  return Math.max(0, Math.floor(elapsedMs)) + Math.max(0, Math.floor(joiningMs ?? 0));
}

/** True when `ms` already has an interruption marker nearby (M1 dedupe). */
export function isNearInterruptionMarker(
  ms: number,
  existingMarkers: { ms: number; text: string }[],
  lang: Lang = "es",
): boolean {
  const text = interruptionMarkerText(lang);
  const other = interruptionMarkerText(lang === "en" ? "es" : "en");
  return existingMarkers.some(
    (marker) =>
      Math.abs(marker.ms - ms) <= INTERRUPTION_DEDUPE_WINDOW_MS &&
      (marker.text === text || marker.text === other),
  );
}

/** Previous poll, for the auto-pause transition. */
export interface PreviousRecordingState {
  state: RecordingState;
  pauseReason?: string | null;
}

/** Marker the UI adds once through the store when the auto-pause lands. */
export interface InterruptionMarker {
  ms: number;
  text: string;
}

/** Marker text at creation time, in the app language (i18n). */
export function interruptionMarkerText(lang: Lang = "es"): string {
  return stringsFor(lang).interruptionMarker;
}

/**
 * T6 S5b pure UI decision: when a poll sees the transition to paused with
 * `pauseReason: interruption`, add one marker at the reported audio ms
 * through the store marker API. Returns null for a user pause, for live
 * states, for repeated polls (the previous poll already shows the
 * interrupted pause) and when the store already holds an interruption
 * marker within ±1500 ms (either language: a restart, a language switch
 * or a quick re-pause never re-adds). `joinMs` shifts the
 * segment-relative report onto the joined timeline (M2). The Kotlin
 * sidecar is NOT the marker path: store markers are the ones the package
 * exports.
 */
export function shouldAddInterruptionMarker(
  status: RecordingStatus,
  previous: PreviousRecordingState,
  existingMarkers: { ms: number; text: string }[],
  lang: Lang = "es",
  joinMs: number | null | undefined = 0,
): InterruptionMarker | null {
  if (status.state !== "paused" || status.pauseReason !== PAUSE_REASON_INTERRUPTION) {
    return null;
  }
  if (
    previous.state === "paused" &&
    previous.pauseReason === PAUSE_REASON_INTERRUPTION
  ) {
    return null;
  }
  const ms = resolveMarkerMs(status.interruptionAtMs ?? status.elapsedMs, joinMs);
  if (isNearInterruptionMarker(ms, existingMarkers, lang)) return null;
  return { ms, text: interruptionMarkerText(lang) };
}

/**
 * T6 S5b M1 durable sync: one marker per session mark missing from the
 * store, each shifted onto the joined timeline (M2) and deduped within
 * ±1500 ms (covers mount, restart and after-stop syncs).
 */
export function missingInterruptionMarkers(
  marks: number[],
  joinMs: number | null | undefined,
  existingMarkers: { ms: number; text: string }[],
  lang: Lang = "es",
): InterruptionMarker[] {
  // Batch marks are distinct auto-pause events (a pause needs a resume
  // between marks), so each is checked against the stored markers only.
  const pending: InterruptionMarker[] = [];
  for (const mark of marks) {
    const ms = resolveMarkerMs(mark, joinMs);
    if (isNearInterruptionMarker(ms, existingMarkers, lang)) continue;
    pending.push({ ms, text: interruptionMarkerText(lang) });
  }
  return pending;
}

/**
 * T6 S5b B2: Resume stays hidden while the call still holds the mic
 * (`interruptionActive: true`); the banner explains and the resume command
 * itself refuses with the live-call message.
 */
export function isResumeBlockedByCall(status: RecordingStatus): boolean {
  return (
    status.state === "paused" &&
    status.pauseReason === PAUSE_REASON_INTERRUPTION &&
    status.interruptionActive === true
  );
}

/**
 * T6 S5b banner for an interrupted pause: the ongoing call while it still
 * holds the mic, «Tap Resume» once it ended (or when an old native omits
 * the flag). Null when the pause was not an interruption.
 */
export function interruptionBanner(
  status: RecordingStatus,
  lang: Lang = "es",
): string | null {
  if (status.state !== "paused" || status.pauseReason !== PAUSE_REASON_INTERRUPTION) {
    return null;
  }
  const strings = stringsFor(lang);
  if (status.interruptionActive === true) return strings.interruptionOngoing;
  return strings.interruptionEnded;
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

/**
 * F1 (settings button): true when a recording-start failure is a
 * mic-denied one — the raw native reject (`Permiso de micrófono
 * denegado`) or its friendly mapping in either language. The denied
 * banner (InterviewScreen) shows the system-settings button only
 * then; every other failure keeps the plain error banner.
 */
export function isMicDeniedFailure(failure: unknown): boolean {
  return /micr[oó]fono.*denegad|Microphone permission denied/i.test(errorText(failure));
}

/** T7 S5c setting key remembering the last mic choice (device id, "" = built-in). */
export const INPUT_DEVICE_SETTING_KEY = "interview.micDeviceId";

/** T7 S5c selectable input for the pre-recording selector. */
export interface InputDeviceOption {
  id: string;
  type: string;
  name: string;
}

/**
 * T7 S5c: show the mic selector only when an external input exists.
 * A single built-in entry (or an empty list on desktop/vite dev) keeps
 * the pre-recording step exactly as today.
 */
export function shouldShowInputSelector(devices: InputDeviceOption[]): boolean {
  return devices.length > 1;
}

/**
 * T7 S5c: which device id to use. The remembered setting wins when it
 * still exists; anything else (missing, gone, builtin list) falls back
 * to null, which is the built-in mic with no `setPreferredDevice` call.
 * The UI stores "" for the built-in choice.
 */
export function resolveSelectedInput(
  devices: InputDeviceOption[],
  savedId: string | null | undefined,
): string | null {
  const wanted = (savedId ?? "").trim();
  if (!wanted) return null;
  const found = devices.find((device) => device.id === wanted);
  if (!found) return null;
  return found.id;
}

/** T7 S5c fallback banner after the pick failed (status `inputFallback`). */
export function inputFallbackMessage(lang: Lang = "es"): string {
  return stringsFor(lang).micFallback;
}

/** T7 S5c disconnect banner while still recording (status `inputChanged`). */
export function inputChangedMessage(lang: Lang = "es"): string {
  return stringsFor(lang).micChanged;
}

/** R3 waveform bar count (artboard D shows 44 bars). */
export const WAVEFORM_BAR_COUNT = 44;

/** R3 waveform bar bounds (percent of the 64 px wave strip). */
export const WAVEFORM_BAR_MIN = 8;
export const WAVEFORM_BAR_MAX = 100;

/**
 * R3 display-only waveform heights (percent, 8–100) for the recording
 * view. A deterministic sine envelope (low edges, full center) scaled by
 * `level` (0–1 from `normalizeLevel`): the live motion comes from the
 * existing level polls re-rendering, smoothed by a CSS transition, so no
 * new data source or timer is introduced. Pure: same input → same output.
 */
export function waveformBars(
  level: number,
  count: number = WAVEFORM_BAR_COUNT,
): number[] {
  const clamped = Number.isFinite(level) ? Math.min(1, Math.max(0, level)) : 0;
  const safeCount = Math.max(0, Math.floor(count));
  const out: number[] = [];
  for (let index = 0; index < safeCount; index++) {
    const phase = safeCount <= 1 ? 0 : (index / (safeCount - 1)) * Math.PI;
    const envelope = 0.35 + 0.65 * Math.sin(phase);
    const height =
      WAVEFORM_BAR_MIN +
      (WAVEFORM_BAR_MAX - WAVEFORM_BAR_MIN) * clamped * envelope;
    out.push(Math.round(Math.min(WAVEFORM_BAR_MAX, Math.max(WAVEFORM_BAR_MIN, height))));
  }
  return out;
}
