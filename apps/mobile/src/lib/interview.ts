/**
 * Pure interview helpers (T5, S2e+S4): consent formula filling, marker
 * clock, audio level normalization, marked-later gating, interrupted
 * recovery matching, participant defaults/validation and Spanish error
 * mapping. Screens own the Tauri commands and timers; everything here is
 * unit-tested without a phone.
 */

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

/** Fallback consent text when Ajustes has no formula yet (T8 owns the setting). */
export const DEFAULT_CONSENT_FORMULA =
  "Del proyecto {proyecto}, hoy {fecha}: ¿vos, {entrevistado}, aceptás que grabe esta entrevista para investigación?";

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
export function fillConsentFormula(template: string, vars: FormulaVars): string {
  const interviewee = (vars.interviewee ?? "").trim() || GENERIC_INTERVIEWEE;
  const project = (vars.project ?? "").trim() || "el proyecto";
  const date = (vars.date ?? "").trim() || "hoy";
  return template
    .replaceAll("{entrevistado}", interviewee)
    .replaceAll("{proyecto}", project)
    .replaceAll("{fecha}", date);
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

function rawMessage(error: unknown): string {
  if (typeof error === "string") return error;
  if (error !== null && typeof error === "object" && "message" in error) {
    return String((error as { message: unknown }).message);
  }
  return String(error);
}

/** Known backend errors mapped to friendly Spanish text. */
const FRIENDLY: Record<string, string> = {
  "Permiso de micrófono denegado": "Permiso de micrófono denegado",
  "No se pudo iniciar la grabación": "No se pudo iniciar la grabación",
  "No se pudo pausar la grabación": "No se pudo pausar la grabación",
  "No se pudo reanudar la grabación": "No se pudo reanudar la grabación",
  "No se pudo mostrar la notificación de grabación":
    "No se pudo mostrar la notificación de grabación",
  "No hay grabación activa": "No hay grabación activa",
  "No hay grabación en pausa": "No hay grabación en pausa.",
  "Ya hay una grabación activa": "Ya hay una grabación activa",
  "No se encontró la grabación": "No se encontró la grabación. Quizá se borró el archivo.",
  "No se puede continuar esa grabación": "No se puede continuar esa grabación.",
  "No se pudo continuar la grabación": "No se pudo continuar la grabación",
  "El tramo nuevo no tiene audio válido; se conservó lo recuperado":
    "El tramo nuevo no tiene audio válido; se conservó lo recuperado",
  "No se pudo guardar la grabación: no quedó audio válido":
    "No se pudo guardar la grabación: no quedó audio válido",
  "Captura cancelada": "Captura cancelada",
  "an interview keeps its single audio file": "La entrevista ya tiene su audio registrado.",
  "audio needs duration_ms": "Falta la duración del audio.",
  "marker ms is past the audio": "El marcador quedó fuera del audio.",
  "marker text must be 1-500 chars": "El texto del marcador tiene que tener entre 1 y 500 caracteres.",
  "granted needs end_ms": "Falta el fin del tramo de consentimiento.",
  "granted needs formula text (1-2000 chars)": "Falta la fórmula de consentimiento.",
  "consent needs 0 <= start_ms < end_ms": "El tramo de consentimiento no es válido.",
  "consent end_ms is past the recovered audio":
    "El tramo marcado quedó fuera del audio recuperado.",
  "marked_later needs the whole segment listened":
    "Escuchá el tramo entero antes de marcarlo después.",
  "marked_later needs marked_by": "Falta quién marcó el consentimiento.",
  "denied is terminal: delete the recording":
    "El consentimiento denegado es final: borrá la grabación.",
  "item not found": "No se encontró el registro.",
  "file not found inside the app files dir": "No se encontró el archivo de audio.",
};

/**
 * Spanish error text for the screen. Known backend messages map to
 * friendly text (stop-recovery details stay verbatim); anything else is
 * prefixed with «Error:» so raw backend text never shows bare.
 */
export function friendlyError(error: unknown): string {
  const message = rawMessage(error);
  const known = FRIENDLY[message];
  if (known !== undefined) return known;
  if (message.startsWith("No se pudo cerrar la grabación")) return message;
  return `Error: ${message}`;
}
