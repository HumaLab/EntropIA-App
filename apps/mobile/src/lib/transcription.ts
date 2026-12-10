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
 * I8/T37 reattach view-model for `TranscriptPanel` (pure, unit-tested).
 * Decides what the panel shows from the native status snapshot, the
 * stored transcript and whether a past run ended empty. The store
 * rejects empty segments (`transcript needs at least one segment`),
 * so that terminal state is never persisted — the caller remembers it
 * with [rememberEmptyTranscript] (see below) and passes it back here.
 *
 * Every terminal status consults the stored transcript first: a `done`
 * without result (or an `idle` after the native state was wiped, e.g.
 * a foreground-service restart around completion) reloads the saved
 * transcript or the remembered empty notice instead of showing a
 * stale progress or a fresh button while a result exists. A live
 * `running` job always wins, even over stored rows.
 */
export type TranscriptView =
  | { view: "running" }
  | { view: "transcript" }
  | { view: "empty" }
  | { view: "error"; code: TranscriptionErrorCode; missingModelIds: string[] }
  | { view: "fresh" };

export function resolveTranscriptView(
  status: TranscriptionStatus | null | undefined,
  stored: StoredTranscript | null | undefined,
  rememberedEmpty: boolean,
  opts?: { startInFlight?: boolean },
): TranscriptView {
  const state = status?.state ?? "idle";
  // T37: the first poll can land before the service reports RUNNING.
  // While a start is in flight, a bare `idle` keeps polling (`running`)
  // instead of resolving to the saved `transcript` — which would stop
  // the poll while the new job runs. Terminal states always win; the
  // caller bounds the flag (drops it after N idle polls or on running).
  if (opts?.startInFlight === true && state === "idle") return { view: "running" };
  if (state === "running") return { view: "running" };
  if (state === "error") {
    const parsed = parseTranscriptionError(status?.error ?? "internal");
    const fromStatus = status?.missingModelIds ?? [];
    return {
      view: "error",
      code: parsed.code,
      missingModelIds: fromStatus.length > 0 ? fromStatus : parsed.missingModelIds,
    };
  }
  if (state === "done") {
    const segments = status?.result?.segments;
    if (Array.isArray(segments)) {
      return segments.length > 0 ? { view: "transcript" } : { view: "empty" };
    }
    // Done without a result (wiped snapshot): fall back to storage below.
  }
  if (stored != null && stored.segments.length > 0) return { view: "transcript" };
  if ((stored != null && stored.segments.length === 0) || rememberedEmpty) {
    return { view: "empty" };
  }
  return { view: "fresh" };
}

/**
 * I8/T37 durable empty marker (one key per interview). The store
 * cannot persist an empty transcript, so a run that ends with no
 * speech is remembered here (WebView DOM storage, survives a service
 * or process restart; cleared on the next start, persist or delete).
 * Best-effort: every access is guarded and no-ops when storage is
 * unavailable (private mode, unit tests).
 */
function emptyTranscriptKey(itemId: string): string {
  return `entropia.tx.empty.${itemId}`;
}

function safeStorage(): Storage | null {
  try {
    if (typeof localStorage === "undefined") return null;
    return localStorage;
  } catch {
    return null;
  }
}

/** Remembers that this interview's last run ended with no speech. */
export function rememberEmptyTranscript(itemId: string): void {
  try {
    safeStorage()?.setItem(emptyTranscriptKey(itemId), "1");
  } catch {
    // Best-effort only: the panel still shows the notice this session.
  }
}

/** Reads back [rememberEmptyTranscript] (false when unknown). */
export function wasEmptyTranscript(itemId: string): boolean {
  try {
    return safeStorage()?.getItem(emptyTranscriptKey(itemId)) === "1";
  } catch {
    return false;
  }
}

/** Drops the marker (next start, successful persist, transcript delete). */
export function forgetEmptyTranscript(itemId: string): void {
  try {
    safeStorage()?.removeItem(emptyTranscriptKey(itemId));
  } catch {
    // Best-effort only.
  }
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
