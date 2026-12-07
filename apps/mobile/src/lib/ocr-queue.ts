/**
 * T49 S7 OCR batch queue: pure logic + an injectable sequential runner.
 *
 * Targets carry `{targetId, imagePath, kind, model, source}`; the runner
 * processes ONE at a time (never concurrent recognitions), calls
 * `recognizeText(path, {model})` then `setOcrText(...)`, skips targets
 * that already have text where appropriate, collects per-item failures
 * without stopping, dedupes the same target, and reports progress.
 * Resumable by design: rerunning the batch picks up the remaining
 * targets because done ones have text (batch skips good-model text and
 * upgrades fast text with the full model).
 *
 * Skip rules (kept here so T51 reuses them):
 * - `batch`: skip only text whose `modelId` is the good model (`"ocr"`);
 *   fast text (`"ocr-fast"`) is upgraded by the batch with the full model;
 * - `auto`: never overwrite text whose `modelId` is the good model
 *   (`"ocr"`); fast text may be replaced;
 * - `manual`: never skips (manual always replaces auto).
 */

import { recognizeText, type OcrResult } from "./capture";
import { getOcrText, setOcrText, type OcrText } from "./store";
import { OCR_MODEL_ID } from "./models";

/** Page id (documents) or item id (photos): the OCR store key. */
export type OcrQueueKind = "page" | "photo";

/** Good (`"ocr"`) or fast (`"ocr-fast"`, T50) weights. */
export type OcrQueueModel = "ocr" | "ocr-fast";

/** `batch` = T49 lote manual; `auto` = T51 auto; `manual` = single tap. */
export type OcrQueueSource = "manual" | "batch" | "auto";

export interface OcrQueueTarget {
  targetId: string;
  imagePath: string;
  kind: OcrQueueKind;
  model: OcrQueueModel;
  source: OcrQueueSource;
}

/**
 * True when the saved text exempts the target (pure, pinned in
 * `ocr-queue.test.ts`). `batch` skips only good-model text (fast text is
 * upgraded with the full model); `auto` keeps good-model text; `manual`
 * always re-runs.
 */
export function shouldSkipSavedText(
  saved: OcrText | null,
  source: OcrQueueSource,
): boolean {
  if (saved == null) return false;
  if (source === "batch") return saved.modelId === OCR_MODEL_ID;
  if (source === "auto") return saved.modelId === OCR_MODEL_ID;
  return false;
}

/** Keep the latest occurrence per `targetId` (edit-after-capture wins:
 * a re-enqueue while still pending replaces the stale image path). */
export function dedupeOcrTargets(targets: readonly OcrQueueTarget[]): OcrQueueTarget[] {
  const indexById = new Map<string, number>();
  const out: OcrQueueTarget[] = [];
  for (const target of targets) {
    const at = indexById.get(target.targetId);
    if (at == null) {
      indexById.set(target.targetId, out.length);
      out.push(target);
    } else {
      out[at] = target;
    }
  }
  return out;
}

/** Progress snapshot: `done` counts finished (recognized+skipped+failed). */
export interface OcrQueueProgress {
  done: number;
  total: number;
  current: OcrQueueTarget | null;
  failed: number;
}

export interface OcrQueueFailure {
  targetId: string;
  error: unknown;
}

export interface OcrQueueSummary {
  recognized: string[];
  skipped: string[];
  failed: OcrQueueFailure[];
  cancelled: boolean;
  done: number;
  total: number;
}

export interface OcrQueueDeps {
  recognizeFn?: (path: string, opts?: { model: string }) => Promise<OcrResult>;
  getFn?: (targetId: string) => Promise<OcrText | null>;
  setFn?: (
    targetId: string,
    text: string,
    modelId: string,
    modelVersion: string,
    modelSha256: string,
    opts?: { keepModelId?: string },
  ) => Promise<boolean | void>;
  onProgress?: (progress: OcrQueueProgress) => void;
}

/** Per-item outcome broadcast to subscribers (W1: batch UI across runs). */
export type OcrQueueEvent =
  | { targetId: string; kind: "recognized" }
  | { targetId: string; kind: "skipped" }
  | { targetId: string; kind: "failed"; error: unknown };

async function defaultRecognize(path: string, opts?: { model: string }): Promise<OcrResult> {
  return recognizeText(path, opts);
}

/**
 * Sequential runner (one recognition at a time). Injectable for tests;
 * production defaults hit the native bridge. Never throws for per-item
 * failures: they land in `summary.failed` and the queue continues.
 * `cancel()` stops after the current item; remaining targets are
 * neither recognized nor reported (a rerun picks them up via the skip
 * rule, since done ones have text).
 */
export class OcrQueue {
  private pending: OcrQueueTarget[] = [];
  private seen = new Set<string>();
  private cancelledFlag = false;
  private running = false;
  private listeners = new Set<(event: OcrQueueEvent) => void>();

  constructor(private readonly deps: OcrQueueDeps = {}) {}

  /**
   * Subscribe to per-item outcomes (W1 S7: the batch UI accumulates its
   * own targets regardless of which run processes them). Returns an
   * unsubscribe function. Listener errors never break the run.
   */
  subscribe(listener: (event: OcrQueueEvent) => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  private emit(event: OcrQueueEvent): void {
    for (const listener of [...this.listeners]) {
      try {
        listener(event);
      } catch {
        // Subscriber bugs never fail a recognition run.
      }
    }
  }

  /** Enqueue one target; false when its `targetId` is already queued
   * (the pending entry keeps the latest image path, so an edit after
   * capture wins over the stale path). */
  enqueue(target: OcrQueueTarget): boolean {
    if (this.seen.has(target.targetId)) {
      const at = this.pending.findIndex((p) => p.targetId === target.targetId);
      if (at >= 0) this.pending[at] = target;
      return false;
    }
    this.seen.add(target.targetId);
    this.pending.push(target);
    return true;
  }

  /** Enqueue several; returns how many were kept (dedupe). */
  enqueueAll(targets: readonly OcrQueueTarget[]): number {
    let kept = 0;
    for (const target of targets) {
      if (this.enqueue(target)) kept += 1;
    }
    return kept;
  }

  get size(): number {
    return this.pending.length;
  }

  /**
   * T51 S6/S7 true while a `run()` owns the queue. The shared drain
   * (`runSharedOcrQueue`) waits on it instead of throwing, so batch
   * and automatic runs serialize without ever blocking capture (the
   * capture path only enqueues + kicks the drain, never awaits it).
   */
  get isRunning(): boolean {
    return this.running;
  }

  get queued(): readonly OcrQueueTarget[] {
    return this.pending;
  }

  /** Stop after the current item (the in-flight recognition finishes). */
  cancel(): void {
    this.cancelledFlag = true;
  }

  get cancelled(): boolean {
    return this.cancelledFlag;
  }

  async run(progressListener?: (progress: OcrQueueProgress) => void): Promise<OcrQueueSummary> {
    if (this.running) throw new Error("ocr queue already running");
    this.running = true;
    this.cancelledFlag = false;
    const recognizeFn = this.deps.recognizeFn ?? defaultRecognize;
    const getFn = this.deps.getFn ?? getOcrText;
    const setFn = this.deps.setFn ?? setOcrText;
    // T51 S7: a per-run listener (the batch progress UI) wins over the
    // construction-time one (the shared singleton is built with the
    // production defaults, so callers pass their UI here).
    const onProgress = progressListener ?? this.deps.onProgress;
    const snapshot = [...this.pending];
    this.pending = [];
    this.seen.clear();
    const total = snapshot.length;
    const recognized: string[] = [];
    const skipped: string[] = [];
    const failed: OcrQueueFailure[] = [];
    let done = 0;
    const notify = (current: OcrQueueTarget | null): void => {
      onProgress?.({ done, total, current, failed: failed.length });
    };
    try {
      for (const target of snapshot) {
        if (this.cancelledFlag) break;
        notify(target);
        try {
          const saved = await getFn(target.targetId);
          if (shouldSkipSavedText(saved, target.source)) {
            skipped.push(target.targetId);
            done += 1;
            this.emit({ targetId: target.targetId, kind: "skipped" });
            continue;
          }
          const result = await recognizeFn(target.imagePath, { model: target.model });
          if (target.source === "auto") {
            // B1 S6: a manual full-model save may have landed while the
            // recognition was in flight — re-check before writing.
            const fresh = await getFn(target.targetId);
            if (shouldSkipSavedText(fresh, "auto")) {
              skipped.push(target.targetId);
              done += 1;
              this.emit({ targetId: target.targetId, kind: "skipped" });
              continue;
            }
            const written = await setFn(
              target.targetId,
              result.text,
              result.modelId,
              result.modelVersion,
              result.modelSha256,
              { keepModelId: OCR_MODEL_ID },
            );
            if (written === false) {
              skipped.push(target.targetId);
              done += 1;
              this.emit({ targetId: target.targetId, kind: "skipped" });
              continue;
            }
          } else {
            await setFn(
              target.targetId,
              result.text,
              result.modelId,
              result.modelVersion,
              result.modelSha256,
            );
          }
          recognized.push(target.targetId);
          done += 1;
          this.emit({ targetId: target.targetId, kind: "recognized" });
        } catch (error) {
          failed.push({ targetId: target.targetId, error });
          done += 1;
          this.emit({ targetId: target.targetId, kind: "failed", error });
        }
      }
    } finally {
      this.running = false;
    }
    done = Math.min(done, total);
    notify(null);
    return { recognized, skipped, failed, cancelled: this.cancelledFlag, done, total };
  }
}

/** One-shot helper: dedupes, runs sequentially, returns the summary. */
export async function runOcrQueue(
  targets: readonly OcrQueueTarget[],
  deps: OcrQueueDeps = {},
): Promise<OcrQueueSummary> {
  const queue = new OcrQueue(deps);
  queue.enqueueAll(dedupeOcrTargets(targets));
  return queue.run();
}

/**
 * T51 S6/S7 shared singleton: automatic and batch runs go through
 * this instance, so recognitions never overlap (one native
 * `recognize_text` at a time, same as T49). The one-tap manual panel
 * stays a direct single-shot user action (last-writer-wins preserves
 * "manual replaces auto").
 * Built with the production bridge defaults; the batch UI passes its
 * progress listener per run (`runSharedOcrQueue`), the automatic hook
 * enqueues + kicks the drain without awaiting.
 */
export const sharedOcrQueue = new OcrQueue();

/** Poll step while another runner owns the shared queue (background only). */
const SHARED_RUN_POLL_MS = 25;

/**
 * T51 S6/S7 serialized run on the shared queue: concurrent callers
 * wait (background paths only) instead of hitting `already running`.
 * The capture path never awaits this (it only enqueues + kicks the
 * drain in `ocr-auto.ts`); the batch UI awaits it like its old local
 * run. Per-item failures still land in the summary, never throw.
 */
export async function runSharedOcrQueue(
  onProgress?: (progress: OcrQueueProgress) => void,
): Promise<OcrQueueSummary> {
  while (sharedOcrQueue.isRunning) {
    await new Promise((resolve) => setTimeout(resolve, SHARED_RUN_POLL_MS));
  }
  return sharedOcrQueue.run(onProgress);
}
