/**
 * T5 S4/S5/S6: typed wrapper over the transcription plugin commands
 * (`transcribe_interview`, `transcription_status`,
 * `cancel_transcription`) plus persistence through the existing
 * `store_set_transcript` command (T4).
 *
 * The job runs in the Android foreground service (survives
 * screen-off); polling `status` is the contract (the plugin emits no
 * progress events). Rejections and the `error` status use the stable
 * codes from Kotlin `TranscriptionErrors`; [TRANSCRIPTION_ERROR_KEYS]
 * maps them to i18n KEYS only (the strings land with the UI task T6).
 */

import { invoke } from "@tauri-apps/api/core";

import type { StoredTranscript } from "./store";

export type { StoredTranscript };

/** Native pipeline phase (Kotlin `TranscriptionPhases`). */
export type TranscriptionPhase = "decoding" | "transcribing" | "diarizing";

/** Job state (Kotlin `TranscriptionController` states). */
export type TranscriptionState = "idle" | "running" | "done" | "error";

/** Stable error codes (Kotlin `TranscriptionErrors`). */
export type TranscriptionErrorCode =
  | "busy"
  | "models_missing"
  | "audio_unreadable"
  | "cancelled"
  | "out_of_memory"
  | "time_limit"
  | "internal";

export interface TranscriptionSegment {
  startMs: number;
  endMs: number;
  text: string;
  speaker?: string | null;
}

export interface TranscriptionModel {
  modelId: string;
  modelVersion: string;
  modelSha256: string;
}

export interface TranscriptionResult {
  segments: TranscriptionSegment[];
  models: TranscriptionModel[];
  diarized: boolean;
}

export interface TranscriptionStart {
  started: boolean;
  state: TranscriptionState;
}

export interface TranscriptionStatus {
  state: TranscriptionState;
  itemId?: string | null;
  progress: number;
  phase?: TranscriptionPhase | null;
  result?: TranscriptionResult | null;
  error?: string | null;
  missingModelIds?: string[] | null;
}

/**
 * Stable error code → i18n KEY (never the string itself: the UI task
 * owns `es`/`en` text). Every `TranscriptionErrorCode` maps to a
 * distinct key, pinned in `transcription.test.ts`.
 */
export const TRANSCRIPTION_ERROR_KEYS: Record<TranscriptionErrorCode, string> = {
  busy: "transcriptionErrorBusy",
  models_missing: "transcriptionErrorModelsMissing",
  audio_unreadable: "transcriptionErrorAudioUnreadable",
  cancelled: "transcriptionErrorCancelled",
  out_of_memory: "transcriptionErrorOutOfMemory",
  time_limit: "transcriptionErrorTimeLimit",
  internal: "transcriptionErrorInternal",
};

const KNOWN_CODES: readonly TranscriptionErrorCode[] = [
  "busy",
  "models_missing",
  "audio_unreadable",
  "cancelled",
  "out_of_memory",
  "time_limit",
  "internal",
];

export interface ParsedTranscriptionError {
  code: TranscriptionErrorCode;
  missingModelIds: string[];
}

/**
 * Extracts the stable code (and the missing model ids after a
 * `models_missing:` colon) from a native rejection or an `error`
 * status. Unknown text reads `internal`, never throws.
 */
export function parseTranscriptionError(raw: unknown): ParsedTranscriptionError {
  const text =
    typeof raw === "string" ? raw : raw instanceof Error ? (raw.message ?? "") : String(raw ?? "");
  for (const code of KNOWN_CODES) {
    if (text === code || text.startsWith(`${code}:`) || text.includes(` ${code}`)) {
      if (code !== "models_missing") return { code, missingModelIds: [] };
      const tail = text.slice(text.indexOf(`${code}:`) + code.length + 1);
      const ids = tail
        .split(",")
        .map((id) => id.trim())
        .filter((id) => id.length > 0);
      return { code, missingModelIds: ids };
    }
  }
  return { code: "internal", missingModelIds: [] };
}

/**
 * Starts one on-device transcription (rejects while busy or when
 * installs are missing — see `parseTranscriptionError`). Resolves
 * once the foreground service owns the job; progress polls via
 * `getTranscriptionStatus`.
 */
export function startTranscription(
  itemId: string,
  audioPath: string,
  opts?: { diarize?: boolean },
): Promise<TranscriptionStart> {
  return invoke<TranscriptionStart>("plugin:capture|transcribe_interview", {
    itemId,
    audioPath,
    diarize: opts?.diarize ?? false,
  });
}

/**
 * Reads the job snapshot (state/progress/phase/result-or-error).
 * `itemId` filters: another item reads `idle` (the service runs one
 * job at a time); omitted reads the running job.
 */
export function getTranscriptionStatus(itemId?: string): Promise<TranscriptionStatus> {
  return invoke<TranscriptionStatus>("plugin:capture|transcription_status", {
    itemId: itemId ?? null,
  });
}

/** Cancels the running job (best-effort, resolves when idle too). */
export function cancelTranscription(): Promise<void> {
  return invoke<void>("plugin:capture|cancel_transcription", {});
}

export interface PollTranscriptionOptions {
  /** Poll cadence in ms (default 1000). */
  intervalMs?: number;
  /** Called with every snapshot (including the terminal one). */
  onProgress?: (status: TranscriptionStatus) => void;
  /** Aborting cancels the job and rejects with `{code: "cancelled"}`. */
  signal?: AbortSignal;
}

export interface TranscriptionFailure {
  code: TranscriptionErrorCode;
  missingModelIds: string[];
}

/**
 * Starts nothing: polls `getTranscriptionStatus` until `done`
 * (resolves the result) or `error` (rejects the failure). Empty
 * results (no speech) resolve as-is; the caller decides whether to
 * persist.
 */
export async function pollTranscription(
  itemId: string,
  opts?: PollTranscriptionOptions,
): Promise<TranscriptionResult> {
  const intervalMs = opts?.intervalMs ?? 1000;
  for (;;) {
    if (opts?.signal?.aborted) {
      try {
        await cancelTranscription();
      } catch {
        // Best-effort: the abort itself is the rejection below.
      }
      throw { code: "cancelled", missingModelIds: [] } satisfies TranscriptionFailure;
    }
    const status = await getTranscriptionStatus(itemId);
    try {
      opts?.onProgress?.(status);
    } catch {
      // Listener failures never break the poll.
    }
    if (status.state === "done" && status.result != null) return status.result;
    if (status.state === "error") {
      const parsed = parseTranscriptionError(status.error ?? "internal");
      const fromStatus = status.missingModelIds ?? [];
      throw {
        code: parsed.code,
        missingModelIds: fromStatus.length > 0 ? fromStatus : parsed.missingModelIds,
      } satisfies TranscriptionFailure;
    }
    await new Promise<void>((resolve) => setTimeout(resolve, intervalMs));
  }
}

/**
 * Item ids whose latest native terminal (`done`) snapshot has already
 * been handed off to SQLite (persisted or deleted). Re-entering the
 * interview screen while the native controller still holds `STATE_DONE`
 * must not re-persist or resurrect a deleted transcript; starting a new
 * job (or seeing `running`) clears the mark.
 */
const settledTerminalItems = new Set<string>();

export function markTranscriptTerminalSettled(itemId: string): void {
  settledTerminalItems.add(itemId);
}

export function clearTranscriptTerminalSettled(itemId: string): void {
  settledTerminalItems.delete(itemId);
}

export function isTranscriptTerminalSettled(itemId: string): boolean {
  return settledTerminalItems.has(itemId);
}

/**
 * Persists a finished result with the exact payload shape the store
 * expects (`store_set_transcript`: snake_case args, camelCase segment
 * and model keys, `speaker: null` without diarization). Rejects with
 * the store validation message when the result breaks the rules.
 */
export function persistTranscript(
  itemId: string,
  result: TranscriptionResult,
): Promise<StoredTranscript> {
  return invoke<StoredTranscript>("store_set_transcript", {
    item_id: itemId,
    segments: result.segments.map((segment) => ({
      startMs: segment.startMs,
      endMs: segment.endMs,
      text: segment.text,
      speaker: segment.speaker ?? null,
    })),
    models: result.models.map((model) => ({
      modelId: model.modelId,
      modelVersion: model.modelVersion,
      modelSha256: model.modelSha256,
    })),
    diarized: result.diarized,
  });
}
