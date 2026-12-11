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
  clearTranscriptTerminalSettled,
  getTranscriptionStatus,
  isTranscriptTerminalSettled,
  markTranscriptTerminalSettled,
  parseTranscriptionError,
  persistTranscript,
  pollTranscription,
  startTranscription,
  TRANSCRIPTION_ERROR_KEYS,
  type TranscriptionErrorCode,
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

describe("terminal snapshot settlement", () => {
  it("prevents a stale native done snapshot from resurrecting a deleted transcript, and resets on new start", () => {
    clearTranscriptTerminalSettled("iv-a");
    clearTranscriptTerminalSettled("iv-b");
    expect(isTranscriptTerminalSettled("iv-a")).toBe(false);

    // Persisting or deleting marks the item's terminal snapshot settled.
    markTranscriptTerminalSettled("iv-a");
    expect(isTranscriptTerminalSettled("iv-a")).toBe(true);
    expect(isTranscriptTerminalSettled("iv-b")).toBe(false);

    // Starting a new transcription clears the settled mark for that item.
    clearTranscriptTerminalSettled("iv-a");
    expect(isTranscriptTerminalSettled("iv-a")).toBe(false);
  });
});
