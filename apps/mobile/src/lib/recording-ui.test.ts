import { describe, expect, it } from "vitest";
import {
  START_TIMEOUT_MS,
  beginStart,
  canPause,
  canRecord,
  canResume,
  canStop,
  handleStartPoll,
  handleStartRejection,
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
