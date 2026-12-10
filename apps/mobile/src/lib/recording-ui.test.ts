import { describe, expect, it } from "vitest";
import {
  START_LATCH_ERROR,
  START_TERMINAL_TIMEOUT_MS,
  START_TIMEOUT_MS,
  beginStart,
  canPause,
  canRecord,
  canResume,
  canStop,
  errorText,
  formatClock,
  handleStartPoll,
  handleStartRejection,
  hasLowSpaceWarning,
  interruptedLabel,
  interruptionBanner,
  interruptionMarkerText,
  isResumeBlockedByCall,
  lowSpaceWarningText,
  missingInterruptionMarkers,
  resolveMarkerMs,
  resolveRecoveredStopFile,
  resolveStart,
  shouldAddInterruptionMarker,
  shouldPoll,
  stateLabel,
  findAdoptableFinished,
  liveRecordingOwnership,
  foreignLiveTransition,
  mayRegisterRecording,
  canStartInterview,
  shouldRegisterLowSpaceStop,
  statusErrorText,
  stopReasonMessage,
  WAVEFORM_BAR_COUNT,
  WAVEFORM_BAR_MAX,
  WAVEFORM_BAR_MIN,
  waveformBars,
  INTERRUPTION_DEDUPE_WINDOW_MS,
  LOW_SPACE_WARNING_MINUTES,
  PAUSE_REASON_INTERRUPTION,
  STOP_REASON_LOW_SPACE,
} from "./recording-ui";
import type { RecordingStatus } from "./recording-ui";
import { en, es } from "./i18n";

describe("rejected start (D2)", () => {
  it("clears starting at once, keeps the rejection message, Grabar stays enabled", () => {
    const rejected = handleStartRejection("Permiso de micrófono denegado");

    expect(rejected.starting).toBe(false);
    expect(rejected.startResolvedAt).toBeNull();
    expect(rejected.message).toBe("Permiso de micrófono denegado");
    // The user can retry immediately: Grabar is enabled while idle.
    expect(canRecord("idle", false, rejected.starting)).toBe(true);
  });

  it("keeps non-string rejection reasons as text", () => {
    const rejected = handleStartRejection(new Error("No se pudo iniciar"));

    expect(rejected.starting).toBe(false);
    expect(rejected.message).toContain("No se pudo iniciar");
  });
});

describe("slow start that recovers (D1)", () => {
  it("keeps polling past 10 s idle, shows the timeout note, then enables Detener", () => {
    const started = beginStart();
    expect(started.starting).toBe(true);
    expect(started.startResolvedAt).toBeNull();

    // The command resolves at t=1000; the service still reports idle.
    const resolved = resolveStart(1_000);
    expect(resolved.starting).toBe(true);
    expect(resolved.startResolvedAt).toBe(1_000);

    // More than 10 s after the resolve with the state still idle:
    // polling must not stop, and the non-blocking note shows.
    const slow = handleStartPoll("idle", resolved.startResolvedAt, 1_000 + START_TIMEOUT_MS + 1);
    expect(slow.starting).toBe(true);
    expect(slow.showSlowNote).toBe(true);
    expect(shouldPoll("idle", slow.starting)).toBe(true);

    // When the service finally reports recording, starting clears.
    const arrived = handleStartPoll("recording", resolved.startResolvedAt, 1_000 + START_TIMEOUT_MS + 2_000);
    expect(arrived.starting).toBe(false);
    expect(arrived.showSlowNote).toBe(false);
    expect(canStop("recording", false)).toBe(true);
  });

  it("starts the timeout at resolve time, not at the tap", () => {
    // A slow first-run permission dialog: nothing resolved yet, so no note
    // even after a long wait, and polling continues.
    const pending = handleStartPoll("idle", beginStart().startResolvedAt, 60_000);
    expect(pending.showSlowNote).toBe(false);
    expect(pending.starting).toBe(true);

    const resolved = resolveStart(60_000);
    const justResolved = handleStartPoll("idle", resolved.startResolvedAt, 60_000 + START_TIMEOUT_MS - 1);
    expect(justResolved.showSlowNote).toBe(false);
    expect(justResolved.starting).toBe(true);
  });
});

describe("error state (D3)", () => {
  it("enables Grabar, disables Detener, and surfaces the service message", () => {
    expect(canRecord("error", false, false)).toBe(true);
    expect(canStop("error", false)).toBe(false);
    expect(canPause("error", false)).toBe(false);
    expect(canResume("error", false)).toBe(false);
    expect(stateLabel("error", false)).toBe("Error");
    expect(
      statusErrorText({ state: "error", elapsedMs: 0, sizeBytes: 0, error: "Se interrumpió la grabación" }),
    ).toBe("Se interrumpió la grabación");
  });
});

describe("recording and paused states", () => {
  it.each(["recording", "paused"] as const)("enables Detener while %s", (state) => {
    expect(canStop(state, false)).toBe(true);
    expect(canStop(state, true)).toBe(false);
  });

  it.each(["recording", "paused"] as const)("never labels %s as Detenida", (state) => {
    expect(stateLabel(state, false)).not.toBe("Detenida");
    expect(stateLabel(state, true)).not.toBe("Detenida");
  });

  it("labels each state in Spanish", () => {
    expect(stateLabel("idle", false)).toBe("Detenida");
    expect(stateLabel("recording", false)).toBe("Grabando");
    expect(stateLabel("paused", false)).toBe("En pausa");
    expect(stateLabel("idle", true)).toBe("Iniciando…");
  });

  it("labels each state in English when asked", () => {
    expect(stateLabel("idle", false, "en")).toBe("Stopped");
    expect(stateLabel("recording", false, "en")).toBe("Recording");
    expect(stateLabel("idle", true, "en")).toBe("Starting…");
  });
});

describe("start latch terminal deadline (R3-start-latch)", () => {
  it("clears a resolved start stuck idle past 30 s so Grabar can retry", () => {
    const resolved = resolveStart(1_000);
    const timedOut = handleStartPoll(
      "idle",
      resolved.startResolvedAt,
      1_000 + START_TERMINAL_TIMEOUT_MS + 1,
    );
    expect(timedOut.starting).toBe(false);
    expect(timedOut.showSlowNote).toBe(false);
    expect(timedOut.startTimedOut).toBe(true);
    expect(START_LATCH_ERROR).toContain("intentá de nuevo");
    // Retry is available: Grabar is enabled while idle and not starting.
    expect(canRecord("idle", false, timedOut.starting)).toBe(true);
  });

  it("keeps the slow note (no timeout) between 10 s and 30 s", () => {
    const resolved = resolveStart(1_000);
    const slow = handleStartPoll("idle", resolved.startResolvedAt, 1_000 + START_TIMEOUT_MS + 1);
    expect(slow.starting).toBe(true);
    expect(slow.showSlowNote).toBe(true);
    expect(slow.startTimedOut).toBe(false);
  });

  it("never times out once the service reports back or nothing resolved", () => {
    const resolved = resolveStart(1_000);
    const arrived = handleStartPoll(
      "recording",
      resolved.startResolvedAt,
      1_000 + START_TERMINAL_TIMEOUT_MS + 60_000,
    );
    expect(arrived.startTimedOut).toBe(false);
    const pending = handleStartPoll("idle", null, 1_000 + START_TERMINAL_TIMEOUT_MS + 60_000);
    expect(pending.startTimedOut).toBe(false);
    expect(pending.starting).toBe(true);
  });
});

describe("interrupted listing (S8c)", () => {
  it("labels a recovered recording with its cutoff time", () => {
    expect(interruptedLabel(56_235)).toBe("Interrumpida · recuperada hasta 00:00:56");
    expect(interruptedLabel(7_208_960)).toBe("Interrumpida · recuperada hasta 02:00:08");
    expect(interruptedLabel(0)).toBe("Interrumpida · recuperada hasta 00:00:00");
  });

  it("formats the clock as hh:mm:ss", () => {
    expect(formatClock(0)).toBe("00:00:00");
    expect(formatClock(3_661_000)).toBe("01:01:01");
    expect(formatClock(-500)).toBe("00:00:00");
  });
});

describe("stop failure as error (R3-stop-failure-as-success)", () => {
  it("surfaces the stop rejection message verbatim", () => {
    const message = "No se pudo cerrar la grabación; se recuperaron 00:00:21 de audio";
    expect(errorText(message)).toBe(message);
    expect(errorText(new Error(message))).toContain("se recuperaron 00:00:21");
  });
});

describe("polling", () => {
  it("polls while active or starting, and rests while idle", () => {
    expect(shouldPoll("idle", false)).toBe(false);
    expect(shouldPoll("idle", true)).toBe(true);
    expect(shouldPoll("recording", false)).toBe(true);
    expect(shouldPoll("paused", false)).toBe(true);
    expect(shouldPoll("error", false)).toBe(true);
  });
});

describe("low-space stop (S5a)", () => {
  it("reports the low_space reason with the exact es/en message", () => {
    expect(STOP_REASON_LOW_SPACE).toBe("low_space");
    expect(stopReasonMessage("low_space", "es")).toBe(
      "Se detuvo la grabación por falta de espacio",
    );
    expect(stopReasonMessage("low_space", "en")).toBe(
      "Recording stopped: storage is almost full",
    );
  });

  it("a normal stop carries no reason message", () => {
    expect(stopReasonMessage(undefined, "es")).toBeNull();
    expect(stopReasonMessage(null, "en")).toBeNull();
    expect(stopReasonMessage("other", "es")).toBeNull();
  });

  it("warns while under 30 minutes remain, never on unknown", () => {
    expect(LOW_SPACE_WARNING_MINUTES).toBe(30);
    expect(hasLowSpaceWarning(29)).toBe(true);
    expect(hasLowSpaceWarning(0)).toBe(true);
    expect(hasLowSpaceWarning(30)).toBe(false);
    expect(hasLowSpaceWarning(120)).toBe(false);
    expect(hasLowSpaceWarning(null)).toBe(false);
    expect(hasLowSpaceWarning(undefined)).toBe(false);
  });

  it("builds the warning text in both languages", () => {
    expect(lowSpaceWarningText(12, "es")).toContain("12");
    expect(lowSpaceWarningText(12, "en")).toContain("12");
    expect(lowSpaceWarningText(12, "es")).not.toBe(lowSpaceWarningText(12, "en"));
  });
});

describe("low-space registration guard (B1)", () => {
  const stopped: RecordingStatus = {
    state: "idle",
    elapsedMs: 0,
    sizeBytes: 0,
    stopReason: "low_space",
  };

  it("registers when the previous poll saw recording or paused", () => {
    expect(shouldRegisterLowSpaceStop(stopped, "recording")).toBe(true);
    expect(shouldRegisterLowSpaceStop(stopped, "paused")).toBe(true);
  });

  it("ignores a stale sticky reason while a new start is pending", () => {
    // Fresh start, service still idle: the sticky reason belongs to the
    // previous session, so polling must not register a non-recording.
    expect(shouldRegisterLowSpaceStop(stopped, "idle")).toBe(false);
    expect(shouldRegisterLowSpaceStop(stopped, "error")).toBe(false);
  });

  it("ignores other reasons and live states", () => {
    expect(
      shouldRegisterLowSpaceStop({ ...stopped, stopReason: undefined }, "recording"),
    ).toBe(false);
    expect(
      shouldRegisterLowSpaceStop({ ...stopped, stopReason: null }, "recording"),
    ).toBe(false);
    expect(
      shouldRegisterLowSpaceStop({ ...stopped, stopReason: "other" }, "recording"),
    ).toBe(false);
    expect(
      shouldRegisterLowSpaceStop({ ...stopped, state: "recording" }, "recording"),
    ).toBe(false);
    expect(
      shouldRegisterLowSpaceStop({ ...stopped, state: "paused" }, "paused"),
    ).toBe(false);
    expect(
      shouldRegisterLowSpaceStop({ ...stopped, state: "error" }, "recording"),
    ).toBe(false);
  });
});

describe("adopt finished-but-unregistered recording (M1)", () => {
  const finished = {
    name: "20240101-120000-abcd.aac",
    status: "finished",
    durationMs: 56_235,
    stopReason: "low_space" as const,
  };
  const recPath = "/data/data/app/files/recordings/20240101-120000-abcd.aac";

  it("adopts the finished entry matching the saved path", () => {
    expect(findAdoptableFinished(recPath, [finished], null)).toEqual(finished);
  });

  it("ignores missing paths, other names and empty listings", () => {
    expect(findAdoptableFinished(null, [finished], null)).toBeNull();
    expect(findAdoptableFinished(undefined, [finished], null)).toBeNull();
    expect(findAdoptableFinished(recPath, [], null)).toBeNull();
    expect(
      findAdoptableFinished(recPath, [{ ...finished, name: "other.aac" }], null),
    ).toBeNull();
  });

  it("leaves interrupted entries to the Continuar flow", () => {
    expect(
      findAdoptableFinished(recPath, [{ ...finished, status: "interrupted" }], null),
    ).toBeNull();
  });

  it("never adopts the path the live recorder is writing", () => {
    expect(findAdoptableFinished(recPath, [finished], recPath)).toBeNull();
  });

  it("adopts a normal finished stop without a reason too", () => {
    const plain = { ...finished, stopReason: undefined };
    expect(findAdoptableFinished(recPath, [plain], null)).toEqual(plain);
  });
});

describe("adopt finished-but-unregistered recording (T12, measured duration only)", () => {
  const recPath = "/data/data/app/files/recordings/20240101-120000-abcd.aac";
  const finished = {
    name: "20240101-120000-abcd.aac",
    status: "finished",
    durationMs: 56_235,
  };

  it("adopts a finished entry with its exact measured duration (never 1 ms)", () => {
    const entry = { ...finished, durationMs: 56_235 };
    const adopted = findAdoptableFinished(recPath, [entry], null);
    expect(adopted).not.toBeNull();
    expect(adopted?.durationMs).toBe(56_235);
  });

  it("does not adopt when durationMs is missing", () => {
    const missing = { name: finished.name, status: "finished" };
    expect(findAdoptableFinished(recPath, [missing], null)).toBeNull();
    const nulled = { ...finished, durationMs: null as unknown as number };
    expect(findAdoptableFinished(recPath, [nulled], null)).toBeNull();
    const undef = { ...finished, durationMs: undefined as unknown as number };
    expect(findAdoptableFinished(recPath, [undef], null)).toBeNull();
  });

  it("does not adopt when durationMs is 0 or negative", () => {
    expect(
      findAdoptableFinished(recPath, [{ ...finished, durationMs: 0 }], null),
    ).toBeNull();
    expect(
      findAdoptableFinished(recPath, [{ ...finished, durationMs: -5 }], null),
    ).toBeNull();
  });

  it("positively requires status finished (rejects every other status)", () => {
    for (const status of [
      undefined,
      null,
      "",
      "interrupted",
      "recording",
      "paused",
      "error",
      "idle",
    ] as const) {
      const entry = { ...finished, status: status as unknown as string };
      expect(
        findAdoptableFinished(recPath, [entry], null),
        `status=${String(status)}`,
      ).toBeNull();
    }
  });
});

describe("interruption marker (S5b)", () => {
  const interrupted: RecordingStatus = {
    state: "paused",
    elapsedMs: 612_000,
    sizeBytes: 58_720,
    pauseReason: "interruption",
    interruptionAtMs: 612_000,
    interruptionActive: true,
  };
  const recording: RecordingStatus = {
    state: "recording",
    elapsedMs: 611_000,
    sizeBytes: 58_000,
  };

  it("pins the contract pause reason", () => {
    expect(PAUSE_REASON_INTERRUPTION).toBe("interruption");
  });

  it("labels the marker from i18n in the app language", () => {
    expect(interruptionMarkerText("es")).toBe("interrupción");
    expect(interruptionMarkerText("en")).toBe("interruption");
    expect(interruptionMarkerText("es")).toBe(es.interruptionMarker);
    expect(interruptionMarkerText("en")).toBe(en.interruptionMarker);
  });

  it("adds one marker at the reported audio ms on the auto-pause transition", () => {
    expect(shouldAddInterruptionMarker(interrupted, recording, [], "es")).toEqual({
      ms: 612_000,
      text: "interrupción",
    });
    expect(shouldAddInterruptionMarker(interrupted, recording, [], "en")).toEqual({
      ms: 612_000,
      text: "interruption",
    });
  });

  it("falls back to the polled elapsed when the native omits the ms", () => {
    const { interruptionAtMs: _omitted, ...withoutMs } = interrupted;
    expect(shouldAddInterruptionMarker(withoutMs, recording, [], "es")).toEqual({
      ms: 612_000,
      text: "interrupción",
    });
  });

  it("adds exactly once across repeated polls", () => {
    expect(shouldAddInterruptionMarker(interrupted, interrupted, [], "es")).toBeNull();
    expect(
      shouldAddInterruptionMarker(
        interrupted,
        { state: "paused", pauseReason: "interruption" },
        [],
        "es",
      ),
    ).toBeNull();
  });

  it("never marks a user pause", () => {
    const userPaused: RecordingStatus = {
      state: "paused",
      elapsedMs: 10_000,
      sizeBytes: 1000,
    };
    expect(shouldAddInterruptionMarker(userPaused, recording, [], "es")).toBeNull();
    expect(
      shouldAddInterruptionMarker(
        { ...userPaused, pauseReason: null },
        recording,
        [],
        "es",
      ),
    ).toBeNull();
  });

  it("ignores live and idle states", () => {
    expect(shouldAddInterruptionMarker(recording, recording, [], "es")).toBeNull();
    expect(
      shouldAddInterruptionMarker(
        { state: "idle", elapsedMs: 0, sizeBytes: 0 },
        recording,
        [],
        "es",
      ),
    ).toBeNull();
    expect(
      shouldAddInterruptionMarker(
        { state: "error", elapsedMs: 0, sizeBytes: 0 },
        recording,
        [],
        "es",
      ),
    ).toBeNull();
  });

  it("dedupes by ms+text so a restart never re-adds", () => {
    const existing = [{ ms: 612_000, text: "interrupción" }];
    expect(
      shouldAddInterruptionMarker(interrupted, recording, existing, "es"),
    ).toBeNull();
    // Another ms still marks: it is a different interruption.
    expect(
      shouldAddInterruptionMarker(interrupted, recording, [{ ms: 1000, text: "x" }], "es"),
    ).not.toBeNull();
  });

  it("dedupes across a language switch (same ms, other label)", () => {
    const existing = [{ ms: 612_000, text: "interruption" }];
    expect(
      shouldAddInterruptionMarker(interrupted, recording, existing, "es"),
    ).toBeNull();
  });
});

describe("interruption banner (S5b)", () => {
  const active: RecordingStatus = {
    state: "paused",
    elapsedMs: 612_000,
    sizeBytes: 58_720,
    pauseReason: "interruption",
    interruptionAtMs: 612_000,
    interruptionActive: true,
  };
  const ended: RecordingStatus = { ...active, interruptionActive: false };

  it("shows nothing without an interruption pause", () => {
    expect(
      interruptionBanner({ state: "recording", elapsedMs: 1, sizeBytes: 1 }, "es"),
    ).toBeNull();
    expect(
      interruptionBanner({ state: "paused", elapsedMs: 1, sizeBytes: 1 }, "es"),
    ).toBeNull();
    expect(
      interruptionBanner({ state: "idle", elapsedMs: 0, sizeBytes: 0 }, "es"),
    ).toBeNull();
  });

  it("names the ongoing call in both languages", () => {
    expect(interruptionBanner(active, "es")).toBe(es.interruptionOngoing);
    expect(interruptionBanner(active, "en")).toBe(en.interruptionOngoing);
    expect(interruptionBanner(active, "es")).toContain("Llamada");
  });

  it("invites Resume once the call ended, defaulting when unknown", () => {
    expect(interruptionBanner(ended, "es")).toBe(es.interruptionEnded);
    expect(interruptionBanner(ended, "en")).toBe(en.interruptionEnded);
    expect(interruptionBanner(ended, "es")).toContain("Reanudar");
    // An old native omits the flag: invite Resume rather than claim a call.
    const { interruptionActive: _omitted, ...unknown } = active;
    expect(interruptionBanner(unknown, "es")).toBe(es.interruptionEnded);
  });
});

describe("interruption marker on the joined timeline (M2)", () => {
  const recording: RecordingStatus = {
    state: "recording",
    elapsedMs: 1000,
    sizeBytes: 1000,
  };
  const pausedAt = (atMs: number): RecordingStatus => ({
    state: "paused",
    elapsedMs: atMs,
    sizeBytes: 1000,
    pauseReason: "interruption",
    interruptionAtMs: atMs,
    interruptionActive: true,
  });

  it("adds the join offset: ms = interruptionAtMs + joiningMs", () => {
    expect(shouldAddInterruptionMarker(pausedAt(1000), recording, [], "es", 5000)).toEqual({
      ms: 6000,
      text: "interrupción",
    });
    expect(shouldAddInterruptionMarker(pausedAt(1000), recording, [], "en", 5000)).toEqual({
      ms: 6000,
      text: "interruption",
    });
    // No join: the segment timeline is the joined timeline.
    expect(shouldAddInterruptionMarker(pausedAt(1000), recording, [], "es")).toEqual({
      ms: 1000,
      text: "interrupción",
    });
  });

  it("resolves manual marker ms on the joined timeline too", () => {
    expect(resolveMarkerMs(1000, 5000)).toBe(6000);
    expect(resolveMarkerMs(1000, null)).toBe(1000);
    expect(resolveMarkerMs(1500.7, 0)).toBe(1500);
    expect(resolveMarkerMs(-50, 5000)).toBe(5000);
  });

  it("no second marker for a re-pause within the window (rec→paused→rec→paused+700)", () => {
    // First auto-pause lands and marks ms 612000.
    const first = shouldAddInterruptionMarker(pausedAt(612_000), recording, [], "es");
    expect(first).toEqual({ ms: 612_000, text: "interrupción" });
    // User resumes after the call, a new call pauses again 700 audio-ms later.
    const existing = [{ ms: 612_000, text: "interrupción" }];
    expect(
      shouldAddInterruptionMarker(pausedAt(612_700), recording, existing, "es"),
    ).toBeNull();
    expect(INTERRUPTION_DEDUPE_WINDOW_MS).toBe(1500);
  });

  it("marks again outside the window: a genuinely separate interruption", () => {
    const existing = [{ ms: 612_000, text: "interrupción" }];
    expect(
      shouldAddInterruptionMarker(pausedAt(614_000), recording, existing, "es"),
    ).toEqual({ ms: 614_000, text: "interrupción" });
  });
});

describe("durable interruption sync (M1)", () => {
  it("returns one marker per missing mark with the join offset", () => {
    expect(missingInterruptionMarkers([1000, 2000], 5000, [], "es")).toEqual([
      { ms: 6000, text: "interrupción" },
      { ms: 7000, text: "interrupción" },
    ]);
  });

  it("skips marks already stored within ±1500 ms (either language)", () => {
    const existing = [
      { ms: 6050, text: "interrupción" },
      { ms: 7000, text: "interruption" },
    ];
    expect(missingInterruptionMarkers([1000, 2000], 5000, existing, "es")).toEqual([]);
    // Same ms but a user note is not an interruption marker: still adds.
    expect(
      missingInterruptionMarkers([1000], 5000, [{ ms: 6000, text: "ruido" }], "es"),
    ).toEqual([{ ms: 6000, text: "interrupción" }]);
  });

  it("keeps distinct batch marks: each is its own auto-pause", () => {
    expect(missingInterruptionMarkers([1000, 1100], 5000, [], "es")).toEqual([
      { ms: 6000, text: "interrupción" },
      { ms: 6100, text: "interrupción" },
    ]);
  });

  it("empty marks add nothing", () => {
    expect(missingInterruptionMarkers([], 5000, [], "es")).toEqual([]);
  });
});

describe("resume blocked by a live call (B2)", () => {
  const active: RecordingStatus = {
    state: "paused",
    elapsedMs: 1,
    sizeBytes: 1,
    pauseReason: "interruption",
    interruptionActive: true,
  };
  it("blocks Resume while the call holds the mic", () => {
    expect(isResumeBlockedByCall(active)).toBe(true);
  });
  it("frees Resume once the call ended, for user pauses and live states", () => {
    expect(isResumeBlockedByCall({ ...active, interruptionActive: false })).toBe(false);
    expect(isResumeBlockedByCall({ ...active, interruptionActive: null })).toBe(false);
    expect(
      isResumeBlockedByCall({ state: "paused", elapsedMs: 1, sizeBytes: 1 }),
    ).toBe(false);
    expect(
      isResumeBlockedByCall({ state: "recording", elapsedMs: 1, sizeBytes: 1 }),
    ).toBe(false);
  });
});

describe("recover stopped file after a rejected stop (T12, measured duration only)", () => {
  const recPath = "/data/data/app/files/recordings/20240101-120000-abcd.aac";
  const measured = {
    name: "20240101-120000-abcd.aac",
    status: "finished",
    durationMs: 56_235,
  };

  it("recovers with the exact measured listing duration (never 1 ms)", () => {
    expect(resolveRecoveredStopFile(recPath, [measured])).toEqual({
      path: recPath,
      durationMs: 56_235,
    });
  });

  it("matches by file name, not by full path", () => {
    expect(resolveRecoveredStopFile("20240101-120000-abcd.aac", [measured])).toEqual({
      path: "20240101-120000-abcd.aac",
      durationMs: 56_235,
    });
  });

  it("returns null when the listing has no entry for the path", () => {
    expect(resolveRecoveredStopFile(recPath, [])).toBeNull();
    expect(
      resolveRecoveredStopFile(recPath, [{ ...measured, name: "other.aac" }]),
    ).toBeNull();
  });

  it("returns null without a saved path", () => {
    expect(resolveRecoveredStopFile(null, [measured])).toBeNull();
    expect(resolveRecoveredStopFile(undefined, [measured])).toBeNull();
    expect(resolveRecoveredStopFile("", [measured])).toBeNull();
  });

  it("never fabricates: missing/0/negative/NaN duration stays for recovery", () => {
    // No wall-clock fallback is even accepted: without a measured
    // duration the file is left for recovery instead of registering a
    // bogus 1 ms entry.
    expect(
      resolveRecoveredStopFile(recPath, [{ name: measured.name, status: "finished" }]),
    ).toBeNull();
    for (const durationMs of [0, -5, NaN, null, undefined] as const) {
      expect(
        resolveRecoveredStopFile(
          recPath,
          [{ ...measured, durationMs: durationMs as unknown as number }],
        ),
        `durationMs=${String(durationMs)}`,
      ).toBeNull();
    }
  });
});

describe("recording waveform bars (R3 display-only)", () => {
  it("renders 44 bars by default", () => {
    expect(WAVEFORM_BAR_COUNT).toBe(44);
    expect(waveformBars(0.5)).toHaveLength(44);
  });

  it("is silent at level 0: every bar at the minimum", () => {
    expect(waveformBars(0)).toEqual(new Array(44).fill(WAVEFORM_BAR_MIN));
    expect(WAVEFORM_BAR_MIN).toBe(8);
  });

  it("peaks at full level: center hits the max, edges stay lower", () => {
    const bars = waveformBars(1);
    expect(Math.max(...bars)).toBe(WAVEFORM_BAR_MAX);
    expect(WAVEFORM_BAR_MAX).toBe(100);
    expect(bars[0]).toBeLessThan(bars[Math.floor(bars.length / 2)]);
    expect(bars[bars.length - 1]).toBeLessThan(bars[Math.floor(bars.length / 2)]);
  });

  it("grows monotonically with the level at every position", () => {
    const low = waveformBars(0.2);
    const high = waveformBars(0.8);
    for (let index = 0; index < low.length; index++) {
      expect(high[index]).toBeGreaterThanOrEqual(low[index]);
    }
  });

  it("is deterministic and clamps out-of-range input", () => {
    expect(waveformBars(0.6)).toEqual(waveformBars(0.6));
    expect(waveformBars(-2)).toEqual(waveformBars(0));
    expect(waveformBars(99)).toEqual(waveformBars(1));
    expect(waveformBars(NaN)).toEqual(waveformBars(0));
  });
});

/** T15 P2: former hard-coded Spanish routes through i18n. */
describe("i18n-routed recorder strings (T15 P2)", () => {
  it("reads the start-latch error from i18n in both languages", async () => {
    const { startLatchErrorText } = await import("./recording-ui");
    expect(startLatchErrorText("es")).toBe(es.startLatchError);
    expect(startLatchErrorText("en")).toBe(en.startLatchError);
  });

  it("reads the slow-start note from i18n in both languages", async () => {
    const { slowStartNoteText } = await import("./recording-ui");
    expect(slowStartNoteText("es")).toBe(es.slowStartNote);
    expect(slowStartNoteText("en")).toBe(en.slowStartNote);
  });

  it("labels every state from the i18n tables", async () => {
    const { stateLabel: label } = await import("./recording-ui");
    expect(label("idle", false, "es")).toBe(es.stateIdle);
    expect(label("recording", false, "es")).toBe(es.stateRecording);
    expect(label("paused", false, "es")).toBe(es.statePaused);
    expect(label("error", false, "es")).toBe(es.stateError);
    expect(label("idle", true, "es")).toBe(es.stateStarting);
    expect(label("idle", false, "en")).toBe(en.stateIdle);
    expect(label("recording", false, "en")).toBe(en.stateRecording);
    expect(label("paused", false, "en")).toBe(en.statePaused);
    expect(label("error", false, "en")).toBe(en.stateError);
    expect(label("idle", true, "en")).toBe(en.stateStarting);
  });

  it("builds the interrupted label from the i18n template", async () => {
    const { interruptedLabel: label } = await import("./recording-ui");
    expect(label(56_235, "es")).toBe(es.interruptedRecovered.replace("{time}", "00:00:56"));
    expect(label(56_235, "en")).toBe(en.interruptedRecovered.replace("{time}", "00:00:56"));
  });

  it("builds the low-space warning from the i18n template", async () => {
    const { lowSpaceWarningText: text } = await import("./recording-ui");
    expect(text(12, "es")).toBe(es.lowSpaceWarning.replace("{minutes}", "12"));
    expect(text(12, "en")).toBe(en.lowSpaceWarning.replace("{minutes}", "12"));
  });

  it("reports the low-space stop from the i18n table", async () => {
    const { stopReasonMessage: message } = await import("./recording-ui");
    expect(message("low_space", "es")).toBe(es.lowSpaceStopped);
    expect(message("low_space", "en")).toBe(en.lowSpaceStopped);
  });
});

describe("liveRecordingOwnership (T32 S6 JD-A-005)", () => {
  const live = (state: RecordingStatus["state"], path?: string | null): RecordingStatus => ({
    state,
    path,
    elapsedMs: 1000,
    sizeBytes: 10,
  });

  it("is own only when the live path is exactly this interview's claim", () => {
    expect(liveRecordingOwnership(live("recording", "/r/a.aac"), "/r/a.aac")).toBe("own");
    expect(liveRecordingOwnership(live("paused", "/r/a.aac"), "/r/a.aac")).toBe("own");
  });

  it("is own while resuming this interview's interrupted file (status.path is the segment)", () => {
    const resumed = { ...live("recording", "/r/a.segment.aac"), resumeOriginalPath: "/r/a.aac" };
    expect(liveRecordingOwnership(resumed, "/r/a.aac")).toBe("own");
    expect(liveRecordingOwnership(resumed, "/r/b.aac")).toBe("foreign");
  });

  it("is foreign when another interview's recording is live (empty B never binds A)", () => {
    expect(liveRecordingOwnership(live("recording", "/r/a.aac"), null)).toBe("foreign");
    expect(liveRecordingOwnership(live("recording", "/r/a.aac"), "")).toBe("foreign");
    expect(liveRecordingOwnership(live("paused", "/r/a.aac"), "/r/b.aac")).toBe("foreign");
    // A live recorder with no reported path cannot be proven ours.
    expect(liveRecordingOwnership(live("recording", null), "/r/b.aac")).toBe("foreign");
  });

  it("is none when nothing is live", () => {
    expect(liveRecordingOwnership(live("idle", "/r/a.aac"), "/r/a.aac")).toBe("none");
    expect(liveRecordingOwnership(live("error"), null)).toBe("none");
    expect(liveRecordingOwnership(null, "/r/a.aac")).toBe("none");
  });
});

describe("foreignLiveTransition (T32 S6 JD-A-005 round 2)", () => {
  const live = (state: RecordingStatus["state"], path?: string | null): RecordingStatus => ({
    state,
    path,
    elapsedMs: 1000,
    sizeBytes: 10,
    interruptionMarks: [400],
  });

  it("keeps a status-only poll while another interview records, never binding it", () => {
    for (const wasForeign of [false, true]) {
      expect(foreignLiveTransition(wasForeign, live("recording", "/r/a.aac"), null)).toEqual({
        foreignLive: true,
        bind: false,
        poll: "status",
      });
    }
  });

  it("releases B when A's recording ends: Start re-enabled, polling stops, A's marks never synced", () => {
    expect(foreignLiveTransition(true, live("idle", "/r/a.aac"), null)).toEqual({
      foreignLive: false,
      bind: false,
      poll: "stop",
    });
    expect(foreignLiveTransition(true, live("error"), null)).toEqual({
      foreignLive: false,
      bind: false,
      poll: "stop",
    });
  });

  it("binds normally once the live recording is this interview's own", () => {
    expect(foreignLiveTransition(true, live("recording", "/r/b.aac"), "/r/b.aac")).toEqual({
      foreignLive: false,
      bind: true,
      poll: "active",
    });
    expect(foreignLiveTransition(false, live("paused", "/r/b.aac"), "/r/b.aac")).toEqual({
      foreignLive: false,
      bind: true,
      poll: "active",
    });
  });

  it("leaves the normal idle path untouched when nothing foreign was live", () => {
    expect(foreignLiveTransition(false, live("idle"), "/r/b.aac")).toEqual({
      foreignLive: false,
      bind: true,
      poll: "unchanged",
    });
  });
});

describe("mayRegisterRecording (T32 S6 JD-A-001)", () => {
  it("allows the owner whose claim names the file", () => {
    expect(
      mayRegisterRecording({
        path: "/r/a.aac",
        ownerClaim: "/r/a.aac",
        ownerIsCurrent: true,
        screenRecPath: null,
      }),
    ).toBe(true);
  });

  it("allows the screen that started the file while it is still bound to the owner", () => {
    expect(
      mayRegisterRecording({
        path: "/r/a.aac",
        ownerClaim: null,
        ownerIsCurrent: true,
        screenRecPath: "/r/a.aac",
      }),
    ).toBe(true);
  });

  it("never lets a swapped screen's in-memory path authorize the new item", () => {
    // B loaded during the claim await: A's in-memory path is not B's claim.
    expect(
      mayRegisterRecording({
        path: "/r/a.aac",
        ownerClaim: null,
        ownerIsCurrent: false,
        screenRecPath: "/r/a.aac",
      }),
    ).toBe(false);
  });

  it("refuses a file nobody bound to this owner claimed", () => {
    expect(
      mayRegisterRecording({
        path: "/r/a.aac",
        ownerClaim: "/r/b.aac",
        ownerIsCurrent: true,
        screenRecPath: "/r/b.aac",
      }),
    ).toBe(false);
  });
});

describe("interview start gate (S15: no consent switch)", () => {
  it("starts when idle or after an error, free and no foreign live", () => {
    expect(canStartInterview({ busy: false, starting: false, foreignLive: false, state: "idle" })).toBe(true);
    expect(canStartInterview({ busy: false, starting: false, foreignLive: false, state: "error" })).toBe(true);
    expect(canStartInterview({ busy: true, starting: false, foreignLive: false, state: "idle" })).toBe(false);
    expect(canStartInterview({ busy: false, starting: true, foreignLive: false, state: "idle" })).toBe(false);
    expect(canStartInterview({ busy: false, starting: false, foreignLive: true, state: "idle" })).toBe(false);
    expect(canStartInterview({ busy: false, starting: false, foreignLive: false, state: "recording" })).toBe(false);
  });
});
