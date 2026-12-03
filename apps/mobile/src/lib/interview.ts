/**
 * Pure interview helpers (T5, S2e+S4): consent formula filling, marker
 * clock, audio level normalization, marked-later gating, interrupted
 * recovery matching, participant defaults/validation. Screens own the
 * Tauri commands and timers; everything here is unit-tested without a
 * phone. User-facing labels take the UI language (`es` default keeps
 * every existing caller working). Backend errors are mapped by
 * `errors.friendlyBackendError`, never here.
 */

import type { Lang } from "./i18n";
import { stringsFor } from "./i18n";

/** How often the screen polls `MediaRecorder.getMaxAmplitude()` (~4×/s). */
export const LEVEL_POLL_MS = 250;

/** Full scale of `MediaRecorder.getMaxAmplitude()`. */
export const MAX_AMPLITUDE = 32767;

/**
 * Setting key holding the in-progress recording path of one interview.
 * Written when the recorder starts, cleared when the audio registers, so
 * reopening the interview can match the plugin's interrupted report.
 */
export function interviewRecordingKey(itemId: string): string {
  return `interview.recording.${itemId}`;
}

/** Backwards-compatible alias used by the first screen draft. */
export const INTERVIEW_RECORDING_KEY = interviewRecordingKey;

/** T34 S7 standard consent formula (verbatim, {curly} filled by the app). */
export const DEFAULT_CONSENT_FORMULA =
  "Hoy es {fecha}. Mi nombre es [tu nombre] y trabajo en [institución], en el proyecto {proyecto}. {entrevistado}, te pido permiso para grabar esta conversación. La grabación se usará solo con fines de investigación y podrá conservarse en un archivo para consulta académica. Tu participación es voluntaria: podés no responder alguna pregunta, pedir que detengamos la grabación en cualquier momento o retirar tu consentimiento más adelante. Si preferís, podemos usar un seudónimo. ¿Aceptás que grabe esta entrevista?";

/** Default consent text in the UI language (`es` default keeps callers working). */
export function defaultConsentFormula(lang: Lang = "es"): string {
  return stringsFor(lang).consentDefaultFormula;
}

export interface FormulaVars {
  interviewee?: string | null;
  project?: string | null;
  date?: string | null;
}

/** Generic label used when the interviewee has no name (pseudonym allowed). */
export const GENERIC_INTERVIEWEE = "la persona entrevistada";

/**
 * Fill the consent formula placeholders. `{entrevistado}` falls back to a
 * generic label when no name was given; `{proyecto}` and `{fecha}` fall
 * back to short generics. Unknown placeholders are left untouched so a
 * future template key never breaks the text.
 */
export function fillConsentFormula(template: string, vars: FormulaVars, lang: Lang = "es"): string {
  const s = stringsFor(lang);
  const interviewee = (vars.interviewee ?? "").trim() || s.consentGenericInterviewee;
  const project = (vars.project ?? "").trim() || s.consentGenericProject;
  const date = (vars.date ?? "").trim() || s.consentGenericToday;
  return template
    .replaceAll("{entrevistado}", interviewee)
    .replaceAll("{proyecto}", project)
    .replaceAll("{fecha}", date);
}

/**
 * T34 S7: true when the formula still holds an unreplaced [bracketed]
 * placeholder (`[tu nombre]`, `[institution]`) the user must complete.
 * `{curly}` placeholders are filled by the app and never match.
 */
export function hasUnreplacedBrackets(template: string): boolean {
  return /\[[^\[\]]+\]/.test(template);
}

/**
 * T34 S7: text the Ajustes field edits — the saved formula when one was
 * saved, otherwise the standard formula in the UI language (prefilled so
 * users complete the [brackets] or replace the whole text). Never writes:
 * saving follows the existing save/version rules, so a saved formula is
 * never overwritten here.
 */
export function displayConsentFormula(
  saved: string | null | undefined,
  lang: Lang = "es",
): string {
  if (saved != null && saved.trim().length > 0) return saved;
  return defaultConsentFormula(lang);
}

/** Marker position as `m:ss` (`h:mm:ss` past one hour). */
export function formatMarkerMs(totalMs: number): string {
  const safe = Math.max(0, Math.floor(totalMs));
  const totalSeconds = Math.floor(safe / 1000);
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  const pad = (value: number): string => String(value).padStart(2, "0");
  if (hours > 0) return `${hours}:${pad(minutes)}:${pad(seconds)}`;
  return `${minutes}:${pad(seconds)}`;
}

/** Normalize a `getMaxAmplitude()` reading to `0-1` for the level meter. */
export function normalizeLevel(amplitude: number): number {
  if (!Number.isFinite(amplitude)) return 0;
  return Math.min(1, Math.max(0, amplitude / MAX_AMPLITUDE));
}

export interface MarkLaterGate {
  status: string;
  hasAudio: boolean;
  /** Furthest position ever played from the segment start (no seeking). */
  listenedMs: number;
  /** Position the user wants to mark as the consent end. */
  candidateMs: number;
  startMs: number;
}

export type MarkLaterReason = "ready" | "notPending" | "noAudio" | "beforeStart" | "listenFirst";

/**
 * Gate for «Marcar consentimiento aquí»: only a `pending` interview with
 * audio may mark later, the candidate must sit past the segment start, and
 * playback must have reached it (the player offers no seeking, so reaching
 * it proves the segment was listened to).
 */
export function markLaterGate(gate: MarkLaterGate): {
  enabled: boolean;
  reason: MarkLaterReason;
} {
  if (gate.status !== "pending") return { enabled: false, reason: "notPending" };
  if (!gate.hasAudio) return { enabled: false, reason: "noAudio" };
  if (gate.candidateMs <= gate.startMs) return { enabled: false, reason: "beforeStart" };
  if (gate.listenedMs < gate.candidateMs) return { enabled: false, reason: "listenFirst" };
  return { enabled: true, reason: "ready" };
}

export interface InterruptedReport {
  path: string;
  durationMs: number;
}

/**
 * Find this interview's interrupted recording in the plugin recovery
 * report by the path saved when the recorder started. Anything else —
 * no saved path, no match — is not ours to continue.
 */
export function matchInterruptedReport(
  reports: InterruptedReport[],
  recPath: string | null | undefined,
): InterruptedReport | null {
  if (!recPath) return null;
  return reports.find((report) => report.path === recPath) ?? null;
}

/**
 * Default interviewer name from Ajustes (T8 owns the keys): first
 * non-blank of `interviewer`, `investigator`, `creator` inside the
 * `ficha.defaults` JSON. Anything unparsable yields `null` and the
 * screen falls back to «Usuario».
 */
export function defaultInterviewerName(defaultsJson: string | null | undefined): string | null {
  if (!defaultsJson) return null;
  try {
    const parsed: unknown = JSON.parse(defaultsJson);
    if (typeof parsed !== "object" || parsed === null) return null;
    const record = parsed as Record<string, unknown>;
    for (const key of ["interviewer", "investigator", "creator"]) {
      const value = record[key];
      if (typeof value === "string" && value.trim().length > 0) return value.trim();
    }
    return null;
  } catch {
    return null;
  }
}

export interface ParticipantRow {
  name: string;
  role: string;
}

export type ParticipantError =
  | "participantNameMissing"
  | "participantNameTooLong"
  | "participantRoleInvalid";

/** Validate participant rows before saving (names allow pseudonyms). */
export function validateParticipants(rows: ParticipantRow[]): ParticipantError[] {
  const errors: ParticipantError[] = [];
  for (const row of rows) {
    if (row.role !== "interviewer" && row.role !== "interviewee") {
      errors.push("participantRoleInvalid");
      continue;
    }
    const length = Array.from(row.name.trim()).length;
    if (length === 0) errors.push("participantNameMissing");
    else if (length > 200) errors.push("participantNameTooLong");
  }
  return errors;
}
