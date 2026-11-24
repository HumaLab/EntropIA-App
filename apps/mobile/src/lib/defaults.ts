/**
 * R6 S6 ficha defaults at item creation (pure, unit-tested): capture
 * date/time and place plus the Ajustes defaults the phone already has.
 * Never invents description or subjects; the title stays empty so the
 * Rust store assigns the numbered title (`Documento 00001`, …).
 */

import { formatCoordinates, type Coordinates } from "./gps";
import type { Lang } from "./i18n";

/** Capture-sourced ficha fields pending review (R6 S6c). */
export type ProvisionalField = "date" | "coverage";

/** Ajustes `ficha.defaults` form (see `settings.ts`). */
export interface FichaSettings {
  name: string;
  coverage: string;
  language: string;
  source: string;
  rights: string;
}

export interface NewItemDefaultsInput {
  itemType: "document" | "photo" | "interview";
  /** Capture (or recording) instant; also stamps the date default. */
  now: Date;
  /** GPS fix, or null when GPS is off or nothing qualified. */
  coords: Coordinates | null;
  settings: FichaSettings;
  appLang: Lang;
}

export interface ParticipantDefault {
  name: string;
  role: "interviewer" | "interviewee";
}

export interface NewItemDefaults {
  /** No title: the Rust store numbers it at creation. */
  metadata: Record<string, string | string[]>;
  participants: ParticipantDefault[];
  provisional: ProvisionalField[];
}

/**
 * Local wall time as `YYYY-MM-DD HH:MM` (`2026-11-24 17:05`): the same
 * shape the ficha date field already accepts (free text, see
 * `validateFicha`) and `formatItemDate` shows.
 */
export function formatLocalDateTime(now: Date): string {
  const pad = (value: number): string => String(value).padStart(2, "0");
  const year = now.getFullYear();
  const month = pad(now.getMonth() + 1);
  const day = pad(now.getDate());
  const hour = pad(now.getHours());
  const minute = pad(now.getMinutes());
  return `${year}-${month}-${day} ${hour}:${minute}`;
}

function blank(value: string): boolean {
  return value.trim().length === 0;
}

/**
 * S6b: when the first recording of an interview actually starts, the
 * ficha date refreshes to the recording start — but only if the user
 * has not edited it (the date still equals the creation default derived
 * from `capturedAt`). Returns the new date, or null to keep the current
 * one (edited, same minute, or unparseable stamps).
 */
export function recordingStartDateUpdate(
  currentDate: string,
  capturedAtIso: string,
  recordingStart: Date,
): string | null {
  const created = new Date(capturedAtIso);
  if (Number.isNaN(created.getTime()) || Number.isNaN(recordingStart.getTime())) return null;
  if (currentDate.trim() !== formatLocalDateTime(created)) return null;
  const next = formatLocalDateTime(recordingStart);
  if (next === currentDate.trim()) return null;
  return next;
}

/**
 * Defaults for a new item. Documents and photos mark their capture date
 * (always) and capture place (only when a GPS fix backs it) as
 * provisional; interviews trust the recording time and place. Blanks
 * are omitted, never stored.
 */
export function buildNewItemDefaults(input: NewItemDefaultsInput): NewItemDefaults {
  const { itemType, now, coords, settings, appLang } = input;
  const metadata: Record<string, string | string[]> = {};
  const participants: ParticipantDefault[] = [];
  const provisional: ProvisionalField[] = [];

  metadata.date = formatLocalDateTime(now);

  const place = formatCoordinates(coords?.latitude, coords?.longitude);
  if (place !== null) {
    metadata.coverage = place;
  } else if (!blank(settings.coverage)) {
    metadata.coverage = settings.coverage.trim();
  }

  if (itemType === "document" || itemType === "photo") {
    // Capture-sourced, pending review until edited or confirmed.
    provisional.push("date");
    if (place !== null) provisional.push("coverage");
    if (!blank(settings.name)) metadata.creator = settings.name.trim();
    // Photos carry no language (PLAN «Ficha de datos»); documents fall
    // back to the app language like interviews (S6d).
    if (itemType === "document") {
      metadata.language = blank(settings.language) ? appLang : settings.language.trim();
    }
    if (!blank(settings.source)) metadata.source = settings.source.trim();
  } else {
    if (!blank(settings.name)) {
      participants.push({ name: settings.name.trim(), role: "interviewer" });
    }
    metadata.language = blank(settings.language) ? appLang : settings.language.trim();
  }

  if (!blank(settings.rights)) metadata.rights = settings.rights.trim();

  provisional.sort();
  return { metadata, participants, provisional };
}
