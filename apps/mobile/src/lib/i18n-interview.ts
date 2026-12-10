/**
 * I5 interview-only strings (07 artboard `s-ent-previa/grab/pausa/det`
 * + `ov-speaker`). New wording lives here; every key already in
 * `i18n.ts` stays there and is reused from `currentStrings()`.
 *
 * Shape mirrors `i18n.ts`: `interviewEs` / `interviewEn` share keys,
 * `interviewStrings(lang)` reads the active language (defaulting to
 * `getLang()`), so Ajustes ES/EN flips these too. Parity is pinned in
 * `i18n-interview.test.ts`.
 */
import { getLang, type Lang } from "./i18n";

export const interviewEs = {
  permissionTitle: "Permiso para grabar.",
  permissionBody: "Empezá a grabar, leé la fórmula en voz alta y marcá el consentimiento cuando la persona acepte.",
  deniedTitle: "No consiente grabar.",
  deniedBody: "No se inició ninguna grabación.",
  backToBatch: "Volver al lote",
  audioBackupSection: "Entrada de audio y resguardo",
  intervieweeName: "Persona entrevistada",
  btActiveNotice: "Bluetooth activo. Revisá que el auricular tenga batería y señal cerca.",
  recOnlyLocal: "se guarda solo en este equipo",
  withdrawConsent: "Retirar consentimiento",
  callPausedTitle: "Grabación pausada por llamada entrante.",
  callPausedBody: "Todo lo grabado hasta acá está a salvo.",
  consentInAudio: "Consentimiento en audio",
  audioAndTextTab: "Audio y texto",
  fichaTab: "Ficha",
  transcriptTouchHint: "Transcripción · tocá un tramo para escucharlo",
  renameSpeaker: "Renombrar hablante",
  speakerField: "Hablante",
  newNameField: "Nuevo nombre",
  newNamePlaceholder: "p. ej. Marta Sánchez",
  editTranscript: "Editar transcripción",
  saveText: "Guardar texto",
  spaceLeft: "Quedan ~{minutes} min",
  tapToJump: "tocá para saltar a {time}",
};

export type InterviewStrings = typeof interviewEs;

export const interviewEn: InterviewStrings = {
  permissionTitle: "Permission to record.",
  permissionBody: "Start recording, read the formula aloud and mark consent when the person agrees.",
  deniedTitle: "Does not consent to record.",
  deniedBody: "No recording was started.",
  backToBatch: "Back to the batch",
  audioBackupSection: "Audio input and backup",
  intervieweeName: "Interviewee",
  btActiveNotice: "Bluetooth active. Check the headset battery and signal.",
  recOnlyLocal: "saved only on this device",
  withdrawConsent: "Withdraw consent",
  callPausedTitle: "Recording paused by an incoming call.",
  callPausedBody: "Everything recorded so far is safe.",
  consentInAudio: "Consent in audio",
  audioAndTextTab: "Audio and text",
  fichaTab: "Record",
  transcriptTouchHint: "Transcription · tap a segment to listen",
  renameSpeaker: "Rename speaker",
  speakerField: "Speaker",
  newNameField: "New name",
  newNamePlaceholder: "e.g. Marta Sánchez",
  editTranscript: "Edit transcription",
  saveText: "Save text",
  spaceLeft: "About {minutes} min left",
  tapToJump: "tap to jump to {time}",
};

/** Language-aware read; defaults to the app language from `i18n.ts`. */
export function interviewStrings(lang: Lang = getLang()): InterviewStrings {
  return lang === "en" ? interviewEn : interviewEs;
}

/** Current-language read for screens (`is` keeps call sites short). */
export function currentInterviewStrings(): InterviewStrings {
  return interviewStrings(getLang());
}
