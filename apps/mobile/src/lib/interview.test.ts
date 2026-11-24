import { describe, expect, it } from "vitest";
import {
  DEFAULT_CONSENT_FORMULA,
  INTERVIEW_RECORDING_KEY,
  LEVEL_POLL_MS,
  defaultInterviewerName,
  fillConsentFormula,
  formatMarkerMs,
  friendlyError,
  markLaterGate,
  matchInterruptedReport,
  normalizeLevel,
  validateParticipants,
} from "./interview";

describe("fillConsentFormula", () => {
  it("fills interviewee, project and date placeholders", () => {
    const out = fillConsentFormula("Hola {entrevistado}, del proyecto {proyecto}, hoy {fecha}.", {
      interviewee: "Juan Gómez",
      project: "Archivo General, caja 12",
      date: "24/11/2026",
    });
    expect(out).toBe("Hola Juan Gómez, del proyecto Archivo General, caja 12, hoy 24/11/2026.");
  });

  it("falls back to a generic interviewee when no name is given", () => {
    const out = fillConsentFormula("¿vos, {entrevistado}, aceptás?", {
      interviewee: null,
      project: "caja 12",
      date: "hoy",
    });
    expect(out).toBe("¿vos, la persona entrevistada, aceptás?");
  });

  it("trims the interviewee name and keeps unknown placeholders untouched", () => {
    const out = fillConsentFormula("{entrevistado} {desconocido} {entrevistado}", {
      interviewee: "  Ana  ",
      project: "p",
      date: "d",
    });
    expect(out).toBe("Ana {desconocido} Ana");
  });

  it("uses the default formula placeholders", () => {
    expect(DEFAULT_CONSENT_FORMULA).toContain("{entrevistado}");
    const out = fillConsentFormula(DEFAULT_CONSENT_FORMULA, {
      interviewee: "J. G.",
      project: "caja 12",
      date: "24/11/2026",
    });
    expect(out).not.toContain("{entrevistado}");
    expect(out).toContain("J. G.");
  });
});

describe("formatMarkerMs", () => {
  it("formats markers as m:ss", () => {
    expect(formatMarkerMs(0)).toBe("0:00");
    expect(formatMarkerMs(65_000)).toBe("1:05");
    expect(formatMarkerMs(612_000)).toBe("10:12");
  });

  it("adds hours past one hour", () => {
    expect(formatMarkerMs(3_723_000)).toBe("1:02:03");
  });

  it("clamps negative values to zero", () => {
    expect(formatMarkerMs(-500)).toBe("0:00");
  });
});

describe("normalizeLevel", () => {
  it("maps MediaRecorder amplitude (0-32767) to 0-1", () => {
    expect(normalizeLevel(0)).toBe(0);
    expect(normalizeLevel(32767)).toBe(1);
    expect(normalizeLevel(16383)).toBeCloseTo(0.5, 2);
  });

  it("clamps out-of-range and non-numeric input", () => {
    expect(normalizeLevel(-5)).toBe(0);
    expect(normalizeLevel(99_999)).toBe(1);
    expect(normalizeLevel(Number.NaN)).toBe(0);
  });
});

describe("markLaterGate", () => {
  it("enables marking once the candidate point was listened", () => {
    expect(
      markLaterGate({ status: "pending", hasAudio: true, listenedMs: 48_200, candidateMs: 48_200, startMs: 0 }),
    ).toEqual({ enabled: true, reason: "ready" });
  });

  it("stays disabled until playback reaches the candidate point", () => {
    expect(
      markLaterGate({ status: "pending", hasAudio: true, listenedMs: 10_000, candidateMs: 48_200, startMs: 0 }),
    ).toEqual({ enabled: false, reason: "listenFirst" });
  });

  it("stays disabled without audio, past consent, or before the start", () => {
    expect(
      markLaterGate({ status: "pending", hasAudio: false, listenedMs: 0, candidateMs: 0, startMs: 0 }),
    ).toEqual({ enabled: false, reason: "noAudio" });
    expect(
      markLaterGate({ status: "granted", hasAudio: true, listenedMs: 60_000, candidateMs: 48_200, startMs: 0 }),
    ).toEqual({ enabled: false, reason: "notPending" });
    expect(
      markLaterGate({ status: "pending", hasAudio: true, listenedMs: 5_000, candidateMs: 0, startMs: 0 }),
    ).toEqual({ enabled: false, reason: "beforeStart" });
  });
});

describe("matchInterruptedReport", () => {
  const reports = [
    { path: "/a/uno.aac", durationMs: 56_235 },
    { path: "/a/dos.aac", durationMs: 7_208_960 },
  ];

  it("matches the interview recording by its exact path", () => {
    expect(matchInterruptedReport(reports, "/a/dos.aac")).toEqual({
      path: "/a/dos.aac",
      durationMs: 7_208_960,
    });
  });

  it("returns null without a saved path or without a match", () => {
    expect(matchInterruptedReport(reports, null)).toBeNull();
    expect(matchInterruptedReport(reports, "")).toBeNull();
    expect(matchInterruptedReport(reports, "/a/otro.aac")).toBeNull();
    expect(matchInterruptedReport([], "/a/uno.aac")).toBeNull();
  });
});

describe("defaultInterviewerName", () => {
  it("prefers interviewer, then investigator, then creator", () => {
    expect(defaultInterviewerName('{"creator":"Ana"}')).toBe("Ana");
    expect(defaultInterviewerName('{"creator":"Ana","investigator":"Beto"}')).toBe("Beto");
    expect(defaultInterviewerName('{"interviewer":"Caro","investigator":"Beto"}')).toBe("Caro");
  });

  it("returns null for missing, blank or invalid defaults", () => {
    expect(defaultInterviewerName(null)).toBeNull();
    expect(defaultInterviewerName("{}")).toBeNull();
    expect(defaultInterviewerName('{"creator":"  "}')).toBeNull();
    expect(defaultInterviewerName("no-json")).toBeNull();
  });
});

describe("validateParticipants", () => {
  it("accepts interviewers, interviewees and pseudonyms", () => {
    expect(
      validateParticipants([
        { name: "Ana Pérez", role: "interviewer" },
        { name: "J. G.", role: "interviewee" },
      ]),
    ).toEqual([]);
  });

  it("flags empty names, overlong names and bad roles", () => {
    expect(validateParticipants([{ name: "  ", role: "interviewer" }])).toEqual([
      "participantNameMissing",
    ]);
    expect(validateParticipants([{ name: "x".repeat(201), role: "interviewee" }])).toEqual([
      "participantNameTooLong",
    ]);
    expect(validateParticipants([{ name: "Ana", role: "witness" }])).toEqual([
      "participantRoleInvalid",
    ]);
  });
});

describe("friendlyError", () => {
  it("maps known backend errors to friendly Spanish", () => {
    expect(friendlyError("an interview keeps its single audio file")).toBe(
      "La entrevista ya tiene su audio registrado.",
    );
    expect(friendlyError("marker ms is past the audio")).toBe("El marcador quedó fuera del audio.");
    expect(friendlyError("marked_later needs the whole segment listened")).toBe(
      "Escuchá el tramo entero antes de marcarlo después.",
    );
    expect(friendlyError("Permiso de micrófono denegado")).toBe("Permiso de micrófono denegado");
  });

  it("keeps stop-recovery details verbatim", () => {
    const message = "No se pudo cerrar la grabación; se recuperaron 00:00:21 de audio";
    expect(friendlyError(message)).toBe(message);
  });

  it("prefixes unknown errors with Error:", () => {
    expect(friendlyError("some new backend failure")).toBe("Error: some new backend failure");
    expect(friendlyError(new Error("boom"))).toBe("Error: boom");
  });
});

describe("interview constants", () => {
  it("polls the level about four times per second", () => {
    expect(LEVEL_POLL_MS).toBe(250);
  });

  it("namespaces the saved recording path per interview", () => {
    expect(INTERVIEW_RECORDING_KEY("abc")).toBe("interview.recording.abc");
  });
});
