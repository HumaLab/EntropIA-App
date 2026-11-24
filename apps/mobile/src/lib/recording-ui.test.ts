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
  interruptedLabel,
  resolveStart,
  shouldPoll,
  stateLabel,
  statusErrorText,
} from "./recording-ui";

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
