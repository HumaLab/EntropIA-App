/**
 * T5 S4/S5/S6: typed wrapper over the transcription plugin commands.
 * RED: pins the wire shapes before `transcription.ts` exists.
 */

import { beforeEach, describe, expect, it, vi } from "vitest";

const invokeMock = vi.fn();

vi.mock("@tauri-apps/api/core", () => ({
  invoke: (...args: unknown[]) => invokeMock(...args),
}));

import {
  cancelTranscription,
  getTranscriptionStatus,
  parseTranscriptionError,
  persistTranscript,
  pollTranscription,
  resolveTranscriptView,
  startTranscription,
  TRANSCRIPTION_ERROR_KEYS,
  type TranscriptionErrorCode,
  type TranscriptionStatus,
} from "./transcription";

beforeEach(() => {
  invokeMock.mockReset();
});

describe("startTranscription", () => {
  it("sends itemId, audioPath and diarize to transcribe_interview", async () => {
    invokeMock.mockResolvedValue({ started: true, state: "running" });
    const out = await startTranscription("it-1", "/a/audio.aac", { diarize: true });
    expect(out).toEqual({ started: true, state: "running" });
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|transcribe_interview", {
      itemId: "it-1",
      audioPath: "/a/audio.aac",
      diarize: true,
    });
  });

  it("defaults diarize to false", async () => {
    invokeMock.mockResolvedValue({ started: true, state: "running" });
    await startTranscription("it-1", "/a/audio.aac");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|transcribe_interview", {
      itemId: "it-1",
      audioPath: "/a/audio.aac",
      diarize: false,
    });
  });
});

describe("getTranscriptionStatus", () => {
  it("polls transcription_status with the item id", async () => {
    invokeMock.mockResolvedValue({ state: "running", progress: 12, phase: "decoding" });
    const out = await getTranscriptionStatus("it-1");
    expect(out.state).toBe("running");
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|transcription_status", {
      itemId: "it-1",
    });
  });
});

describe("cancelTranscription", () => {
  it("resolves the cancel command with no args", async () => {
    invokeMock.mockResolvedValue(undefined);
    await cancelTranscription();
    expect(invokeMock).toHaveBeenCalledWith("plugin:capture|cancel_transcription", {});
  });
});

describe("TRANSCRIPTION_ERROR_KEYS", () => {
  it("maps every stable code to a distinct i18n key (strings land with T6)", () => {
    const codes: TranscriptionErrorCode[] = [
      "busy",
      "models_missing",
      "audio_unreadable",
      "cancelled",
      "out_of_memory",
      "time_limit",
      "internal",
    ];
    for (const code of codes) {
      const key = TRANSCRIPTION_ERROR_KEYS[code];
      expect(typeof key).toBe("string");
      expect(key.length).toBeGreaterThan(0);
    }
    const keys = codes.map((code) => TRANSCRIPTION_ERROR_KEYS[code]);
    expect(new Set(keys).size).toBe(codes.length);
  });
});

describe("parseTranscriptionError", () => {
  it("extracts the stable code and the missing model ids", () => {
    expect(parseTranscriptionError("busy")).toEqual({ code: "busy", missingModelIds: [] });
    expect(parseTranscriptionError("models_missing:vad-silero-v5,diar-pyannote-seg-3")).toEqual({
      code: "models_missing",
      missingModelIds: ["vad-silero-v5", "diar-pyannote-seg-3"],
    });
    expect(parseTranscriptionError(new Error("audio_unreadable"))).toEqual({
      code: "audio_unreadable",
      missingModelIds: [],
    });
    expect(parseTranscriptionError("something else entirely")).toEqual({
      code: "internal",
      missingModelIds: [],
    });
  });
});

describe("persistTranscript", () => {
  it("calls store_set_transcript with the exact store payload shape", async () => {
    invokeMock.mockResolvedValue({
      itemId: "it-1",
      segments: [],
      models: [],
      diarized: true,
      createdAt: "t",
      updatedAt: "t",
    });
    await persistTranscript("it-1", {
      segments: [
        { startMs: 500, endMs: 2000, text: "hola", speaker: "1" },
        { startMs: 2000, endMs: 3500, text: "mundo", speaker: null },
      ],
      models: [
        { modelId: "asr-moonshine-tiny-es", modelVersion: "8779ea4", modelSha256: "aa+bb" },
      ],
      diarized: true,
    });
    expect(invokeMock).toHaveBeenCalledWith("store_set_transcript", {
      item_id: "it-1",
      segments: [
        { startMs: 500, endMs: 2000, text: "hola", speaker: "1" },
        { startMs: 2000, endMs: 3500, text: "mundo", speaker: null },
      ],
      models: [{ modelId: "asr-moonshine-tiny-es", modelVersion: "8779ea4", modelSha256: "aa+bb" }],
      diarized: true,
    });
  });
});

describe("resolveTranscriptView (I8/T37 reattach)", () => {
  const storedFull = {
    itemId: "it-1",
    segments: [{ startMs: 0, endMs: 1000, text: "hola", speaker: null }],
    models: [],
    diarized: false,
    createdAt: "t",
    updatedAt: "t",
  };
  const storedEmpty = { ...storedFull, segments: [] };
  const doneFull: TranscriptionStatus = {
    state: "done",
    progress: 100,
    result: { segments: [{ startMs: 0, endMs: 1000, text: "hola", speaker: null }], models: [], diarized: false },
  };
  const doneEmpty: TranscriptionStatus = {
    state: "done",
    progress: 100,
    result: { segments: [], models: [], diarized: false },
  };

  it("prefers the live job over anything stored", () => {
    expect(
      resolveTranscriptView({ state: "running", progress: 3 }, storedFull, false).view,
    ).toBe("running");
    expect(resolveTranscriptView({ state: "running", progress: 3 }, null, true).view).toBe(
      "running",
    );
  });

  it("maps done with segments to transcript and done empty to empty", () => {
    expect(resolveTranscriptView(doneFull, null, false).view).toBe("transcript");
    expect(resolveTranscriptView(doneEmpty, null, false).view).toBe("empty");
    // A stale stored transcript never shadows the fresh empty result.
    expect(resolveTranscriptView(doneEmpty, storedFull, false).view).toBe("empty");
  });

  it("reloads the saved transcript when done carries no result", () => {
    expect(
      resolveTranscriptView({ state: "done", progress: 100 }, storedFull, false).view,
    ).toBe("transcript");
    expect(resolveTranscriptView({ state: "done", progress: 100 }, storedEmpty, false).view).toBe(
      "empty",
    );
    expect(resolveTranscriptView({ state: "done", progress: 100 }, null, true).view).toBe("empty");
    expect(resolveTranscriptView({ state: "done", progress: 100 }, null, false).view).toBe("fresh");
  });

  it("reloads the saved transcript when the native status was wiped (idle)", () => {
    expect(resolveTranscriptView({ state: "idle", progress: 0 }, storedFull, false).view).toBe(
      "transcript",
    );
    expect(resolveTranscriptView({ state: "idle", progress: 0 }, storedEmpty, false).view).toBe(
      "empty",
    );
    expect(resolveTranscriptView({ state: "idle", progress: 0 }, null, true).view).toBe("empty");
    expect(resolveTranscriptView({ state: "idle", progress: 0 }, null, false).view).toBe("fresh");
    expect(resolveTranscriptView(null, null, false).view).toBe("fresh");
  });

  it("surfaces the stable error with the status missing-model ids first", () => {
    expect(
      resolveTranscriptView(
        { state: "error", progress: 12, error: "models_missing:vad-silero-v5", missingModelIds: ["vad-silero-v5"] },
        storedFull,
        false,
      ),
    ).toEqual({ view: "error", code: "models_missing", missingModelIds: ["vad-silero-v5"] });
    expect(
      resolveTranscriptView({ state: "error", progress: 12, error: "boom" }, null, false),
    ).toEqual({ view: "error", code: "internal", missingModelIds: [] });
  });
});

describe("pollTranscription", () => {
  it("resolves the result once the job is done", async () => {
    const result = { segments: [], models: [], diarized: false };
    invokeMock
      .mockResolvedValueOnce({ state: "running", progress: 10, phase: "decoding" })
      .mockResolvedValueOnce({ state: "done", progress: 100, phase: "transcribing", result });
    const seen: number[] = [];
    const out = await pollTranscription("it-1", {
      intervalMs: 1,
      onProgress: (status) => {
        seen.push(status.progress);
      },
    });
    expect(out).toEqual(result);
    expect(seen).toEqual([10, 100]);
  });

  it("rejects with the stable error code", async () => {
    invokeMock.mockResolvedValue({
      state: "error",
      progress: 12,
      phase: "decoding",
      error: "models_missing:vad-silero-v5",
      missingModelIds: ["vad-silero-v5"],
    });
    await expect(pollTranscription("it-1", { intervalMs: 1 })).rejects.toEqual({
      code: "models_missing",
      missingModelIds: ["vad-silero-v5"],
    });
  });
});

describe("resolveTranscriptView start-in-flight (T37 retry keeps polling)", () => {
  const storedFull = {
    itemId: "it-1",
    segments: [{ startMs: 0, endMs: 1000, text: "hola", speaker: null }],
    models: [],
    diarized: false,
    createdAt: "t",
    updatedAt: "t",
  };

  it("keeps polling on idle-after-start even with a saved transcript", () => {
    // The first poll can land before the service reports RUNNING: with
    // a saved row from a previous run, a bare `idle` would resolve to
    // `transcript` and stop the poll while the new job runs.
    expect(
      resolveTranscriptView({ state: "idle", progress: 0 }, storedFull, false, {
        startInFlight: true,
      }).view,
    ).toBe("running");
    expect(
      resolveTranscriptView({ state: "idle", progress: 0 }, null, false, {
        startInFlight: true,
      }).view,
    ).toBe("running");
  });

  it("idle without start-in-flight resolves as before", () => {
    expect(resolveTranscriptView({ state: "idle", progress: 0 }, storedFull, false).view).toBe(
      "transcript",
    );
    expect(resolveTranscriptView({ state: "idle", progress: 0 }, null, false).view).toBe("fresh");
  });

  it("start-in-flight never shadows terminal states", () => {
    const doneFull: TranscriptionStatus = {
      state: "done",
      progress: 100,
      result: {
        segments: [{ startMs: 0, endMs: 1000, text: "hola", speaker: null }],
        models: [],
        diarized: false,
      },
    };
    expect(
      resolveTranscriptView(doneFull, storedFull, false, { startInFlight: true }).view,
    ).toBe("transcript");
    expect(
      resolveTranscriptView(
        { state: "error", progress: 1, error: "busy" },
        storedFull,
        false,
        { startInFlight: true },
      ),
    ).toEqual({ view: "error", code: "busy", missingModelIds: [] });
  });
});

describe("empty-transcript marker storage (T37 mount path + item delete)", () => {
  function setStorage(value: unknown): unknown {
    const scope = globalThis as unknown as Record<string, unknown>;
    const prev = scope.localStorage;
    scope.localStorage = value;
    return prev;
  }

  function restoreStorage(prev: unknown): void {
    const scope = globalThis as unknown as Record<string, unknown>;
    if (prev === undefined) delete scope.localStorage;
    else scope.localStorage = prev;
  }

  it("remembers, reads back and forgets the marker", async () => {
    const { rememberEmptyTranscript, wasEmptyTranscript, forgetEmptyTranscript } =
      await import("./transcription");
    const backing = new Map<string, string>();
    const prev = setStorage({
      getItem: (key: string) => (backing.has(key) ? (backing.get(key) as string) : null),
      setItem: (key: string, value: string) => {
        backing.set(key, value);
      },
      removeItem: (key: string) => {
        backing.delete(key);
      },
    });
    try {
      expect(wasEmptyTranscript("it-9")).toBe(false);
      rememberEmptyTranscript("it-9");
      expect(wasEmptyTranscript("it-9")).toBe(true);
      forgetEmptyTranscript("it-9");
      expect(wasEmptyTranscript("it-9")).toBe(false);
    } finally {
      restoreStorage(prev);
    }
  });
});
