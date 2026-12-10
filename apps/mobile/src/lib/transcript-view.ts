/**
 * T6 S2/S6 pure transcript view helpers for `TranscriptPanel.svelte`.
 *
 * Everything in here is decidable from (segments, state, language) so
 * it unit-tests without a phone: the viewer time labels, the PC-export
 * plain-text lines (`transcripción.txt` parity with the Rust
 * `transcript_txt`), the active segment, the stable-code error strings
 * and the panel mode derivation (idle / running / error / done).
 */

import { stringsFor, type Lang } from "./i18n";
import type { TranscriptionErrorCode, TranscriptionPhase } from "./transcription";
import type { StoredTranscript } from "./store";

export interface TranscriptViewSegment {
  startMs: number;
  endMs: number;
  text: string;
  speaker: string | null;
}

export interface TranscriptViewerRow {
  /** Viewer label: `mm:ss`, or `h:mm:ss` past the hour. */
  time: string;
  /** `Hablante N` / `Speaker N`, null without diarization. */
  speaker: string | null;
  text: string;
}

/** Viewer segment label: `mm:ss` below the hour, `h:mm:ss` past it. */
export function formatTranscriptTime(ms: number): string {
  const safe = Math.max(0, Math.floor(ms));
  const totalSeconds = Math.floor(safe / 1000);
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  const pad = (value: number): string => String(value).padStart(2, "0");
  if (hours > 0) return `${hours}:${pad(minutes)}:${pad(seconds)}`;
  return `${pad(minutes)}:${pad(seconds)}`;
}

/**
 * Export timestamp: always `hh:mm:ss`, byte-parity with the Rust
 * `transcript_time` behind `transcripción.txt`.
 */
export function formatTranscriptTimestamp(ms: number): string {
  const safe = Math.max(0, Math.floor(ms));
  const totalSeconds = Math.floor(safe / 1000);
  const hours = Math.floor(totalSeconds / 3600);
  const minutes = Math.floor((totalSeconds % 3600) / 60);
  const seconds = totalSeconds % 60;
  const pad = (value: number): string => String(value).padStart(2, "0");
  return `${pad(hours)}:${pad(minutes)}:${pad(seconds)}`;
}

/**
 * Export text cleaner: mirrors the Rust `clean_transcript_text`
 * (newlines/tabs collapse to one space) so «Copiar texto» matches
 * `transcripción.txt` exactly.
 */
export function cleanTranscriptText(text: string): string {
  let out = "";
  let pendingSpace = false;
  for (const ch of text) {
    if (ch === "\r" || ch === "\n" || ch === "\t") {
      pendingSpace = true;
    } else {
      if (pendingSpace) {
        if (!out.endsWith(" ")) out += " ";
        pendingSpace = false;
      }
      out += ch;
    }
  }
  if (pendingSpace && !out.endsWith(" ")) out += " ";
  return out;
}

/** `Hablante N` / `Speaker N` for one diarized segment. */
export function speakerLabel(speaker: string, lang: Lang = "es"): string {
  return stringsFor(lang).speakerName.replace("{n}", speaker);
}

/**
 * One plain-text export line, same format as the PC export:
 * `[hh:mm:ss] Hablante N: texto` (speaker part only when diarized
 * AND the segment carries one), else `[hh:mm:ss] texto`.
 */
export function transcriptExportLine(
  segment: TranscriptViewSegment,
  diarized: boolean,
  lang: Lang = "es",
): string {
  const time = formatTranscriptTimestamp(segment.startMs);
  const text = cleanTranscriptText(segment.text);
  if (diarized && segment.speaker != null) {
    return `[${time}] ${speakerLabel(segment.speaker, lang)}: ${text}`;
  }
  return `[${time}] ${text}`;
}

/** «Copiar texto» payload: one export line per segment, in order. */
export function transcriptPlainText(
  segments: TranscriptViewSegment[],
  diarized: boolean,
  lang: Lang = "es",
): string {
  return segments.map((segment) => transcriptExportLine(segment, diarized, lang)).join("\n");
}

/** Viewer rows for the transcript list, segments kept in order. */
export function transcriptViewerRows(
  segments: TranscriptViewSegment[],
  diarized: boolean,
  lang: Lang = "es",
): TranscriptViewerRow[] {
  return segments.map((segment) => ({
    time: formatTranscriptTime(segment.startMs),
    speaker: diarized && segment.speaker != null ? speakerLabel(segment.speaker, lang) : null,
    text: segment.text,
  }));
}

/**
 * Index of the segment holding `ms` (`startMs <= ms < endMs`), -1 when
 * no segment holds it. Used to highlight the segment under the player.
 */
export function segmentAtTime(segments: TranscriptViewSegment[], ms: number): number {
  for (let index = 0; index < segments.length; index++) {
    const segment = segments[index];
    if (ms >= segment.startMs && ms < segment.endMs) return index;
  }
  return -1;
}

/** One-line S22 cost hint under «Separar hablantes». */
export function transcribeHint(diarize: boolean, lang: Lang = "es"): string {
  const strings = stringsFor(lang);
  return diarize ? strings.transcribeCostDiarized : strings.transcribeCostPlain;
}

/** Localized label for one native pipeline phase. */
export function transcriptionPhaseLabel(phase: TranscriptionPhase, lang: Lang = "es"): string {
  const strings = stringsFor(lang);
  switch (phase) {
    case "decoding":
      return strings.transcriptionPhaseDecoding;
    case "transcribing":
      return strings.transcriptionPhaseTranscribing;
    case "diarizing":
      return strings.transcriptionPhaseDiarizing;
  }
}

/**
 * Localized message for one stable transcription error code. Key names
 * match `TRANSCRIPTION_ERROR_KEYS` so the mapping stays pinned in
 * `transcription.test.ts`; `models_missing` lists the missing installs.
 */
export function transcriptionErrorMessage(
  code: TranscriptionErrorCode,
  missingModelIds: string[],
  lang: Lang = "es",
): string {
  const strings = stringsFor(lang);
  switch (code) {
    case "busy":
      return strings.transcriptionErrorBusy;
    case "models_missing":
      return strings.transcriptionErrorModelsMissing.replace(
        "{models}",
        missingModelIds.join(", "),
      );
    case "audio_unreadable":
      return strings.transcriptionErrorAudioUnreadable;
    case "cancelled":
      return strings.transcriptionErrorCancelled;
    case "out_of_memory":
      return strings.transcriptionErrorOutOfMemory;
    case "time_limit":
      return strings.transcriptionErrorTimeLimit;
    case "internal":
      return strings.transcriptionErrorInternal;
  }
}

export type TranscriptPanelMode = "idle" | "running" | "error" | "done";

export interface TranscriptJobSnapshot {
  state: string;
  error?: string | null;
}

/**
 * Which branch the panel shows. A running job always wins (reattach
 * after leaving the screen); a terminal `error` surfaces next; a saved
 * row (or a `done` job whose result lands separately) shows the viewer;
 * otherwise the idle start form.
 */
export function resolveTranscriptMode(
  saved: StoredTranscript | null,
  job: TranscriptJobSnapshot | null,
): TranscriptPanelMode {
  if (job?.state === "running") return "running";
  if (job?.state === "error") return "error";
  if (saved != null || job?.state === "done") return "done";
  return "idle";
}

/** «Volver a transcribir» asks before replacing a saved transcript only. */
export function needsReplaceConfirm(saved: StoredTranscript | null): boolean {
  return saved != null;
}

/**
 * I5 speaker-rename sheet: unique non-null speaker ids in first-seen
 * order. Empty when the transcript carries no diarization.
 */
export function transcriptSpeakerIds(segments: TranscriptViewSegment[]): string[] {
  const ids: string[] = [];
  for (const segment of segments) {
    if (segment.speaker == null) continue;
    if (!ids.includes(segment.speaker)) ids.push(segment.speaker);
  }
  return ids;
}

/**
 * I5 speaker rename: every segment whose speaker equals `oldSpeaker`
 * takes the trimmed `newName`. Blank names and unknown speakers leave
 * the list unchanged (new array either way; times and texts untouched).
 */
export function renameTranscriptSpeaker(
  segments: TranscriptViewSegment[],
  oldSpeaker: string,
  newName: string,
): TranscriptViewSegment[] {
  const name = newName.trim();
  if (!name) return segments.map((segment) => ({ ...segment }));
  let touched = false;
  const next = segments.map((segment) => {
    if (segment.speaker === oldSpeaker) {
      touched = true;
      return { ...segment, speaker: name };
    }
    return { ...segment };
  });
  return touched ? next : segments.map((segment) => ({ ...segment }));
}

/**
 * I5 transcript editor: replace segment texts with the edited lines
 * (already split, one per line), keeping start/end times and speakers.
 * Blank lines never wipe a segment: an empty `texts` (or all-blank)
 * list returns the original texts untouched. Extra lines are ignored;
 * missing lines keep their previous text.
 */
export function applyTranscriptEdit(
  segments: TranscriptViewSegment[],
  texts: string[],
): TranscriptViewSegment[] {
  const cleaned = texts.map((text) => text.trim()).filter((text) => text.length > 0);
  if (cleaned.length === 0) return segments.map((segment) => ({ ...segment }));
  return segments.map((segment, index) => ({
    ...segment,
    text: index < cleaned.length ? cleaned[index] : segment.text,
  }));
}
