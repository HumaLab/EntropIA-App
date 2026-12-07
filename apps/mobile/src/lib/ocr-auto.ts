/**
 * T51 S6/S7 automatic OCR with the fast model (`ocr-fast`).
 *
 * After a document page or a photo is saved, the capture screens call
 * `maybeEnqueueAutoOcr` fire-and-forget (`void`, never awaited): when
 * the «Recognize text automatically» setting is ON and the fast model
 * is installed, the target joins the shared singleton queue as
 * `{model: "ocr-fast", source: "auto"}` and the background drain picks
 * it up. Everything else (OFF switch, missing model, bridge failure)
 * resolves `false` without throwing, so capture is never blocked or
 * slowed.
 *
 * Skip semantics live in the T49 queue (`shouldSkipSavedText`): auto
 * never overwrites text whose `modelId` is the full model (`"ocr"`);
 * fast text (or no text) re-runs. Edit saves enqueue unconditionally —
 * the queue drops the ones whose text came from the full model, so an
 * edit effectively re-runs only when the prior text is absent or fast.
 */

import { OCR_FAST_MODEL_ID } from "./models";
import { listModels, type ModelInfo } from "./models";
import { isFastOcrInstalled } from "./models-download";
import {
  loadOcrAutoRecognize,
} from "./settings";
import {
  runSharedOcrQueue,
  sharedOcrQueue,
  type OcrQueueKind,
  type OcrQueueTarget,
} from "./ocr-queue";
import { resolveOcrSourcePath, type OcrSourceFile } from "./ocr";

/** Gate input: the setting plus the fast-model probe. */
export interface AutoOcrGate {
  enabled: boolean;
  fastInstalled: boolean;
}

/**
 * True only when the automatic run may start: the setting is ON and
 * the fast model is installed. Pure, pinned in `ocr-auto.test.ts`.
 */
export function shouldAutoOcr(gate: AutoOcrGate): boolean {
  return gate.enabled && gate.fastInstalled;
}

/** Input for `buildAutoOcrTarget`: the saved target plus its files. */
export interface AutoOcrTargetInput {
  targetId: string;
  kind: OcrQueueKind;
  files: readonly OcrSourceFile[];
}

/**
 * Builds the `{target, image (edited ?? original), model "ocr-fast",
 * source "auto"}` target, or null when the target carries no image
 * (audio-only rows never enqueue). Pure, pinned in `ocr-auto.test.ts`.
 */
export function buildAutoOcrTarget(input: AutoOcrTargetInput): OcrQueueTarget | null {
  const imagePath = resolveOcrSourcePath(input.files);
  if (imagePath == null) return null;
  return {
    targetId: input.targetId,
    imagePath,
    kind: input.kind,
    model: "ocr-fast",
    source: "auto",
  };
}

/** Injectable seams for `maybeEnqueueAutoOcr` (tests only). */
export interface AutoOcrDeps {
  loadEnabledFn?: () => Promise<boolean>;
  listModelsFn?: () => Promise<ModelInfo[]>;
  enqueueFn?: (target: OcrQueueTarget) => boolean;
  kickDrainFn?: () => void;
}

/**
 * Fire-and-forget hook shared by every post-save path (capture flow,
 * add page, edit save, burst). Never throws and never blocks: any
 * failure (setting unreadable, catalog unreachable, enqueue dropped)
 * resolves `false`. Callers use it as `void maybeEnqueueAutoOcr(...)`.
 */
export async function maybeEnqueueAutoOcr(
  targetId: string,
  imagePath: string,
  kind: OcrQueueKind,
  deps: AutoOcrDeps = {},
): Promise<boolean> {
  const loadEnabledFn = deps.loadEnabledFn ?? loadOcrAutoRecognize;
  const listModelsFn = deps.listModelsFn ?? listModels;
  const enqueueFn = deps.enqueueFn ?? ((target) => sharedOcrQueue.enqueue(target));
  const kickDrainFn = deps.kickDrainFn ?? kickSharedOcrDrain;
  try {
    const enabled = await loadEnabledFn();
    if (!enabled) return false;
    const entries = await listModelsFn();
    if (!isFastOcrInstalled(entries)) return false;
    const kept = enqueueFn({
      targetId,
      imagePath,
      kind,
      model: OCR_FAST_MODEL_ID,
      source: "auto",
    });
    if (!kept) return false;
    kickDrainFn();
    return true;
  } catch {
    return false;
  }
}

let drainQueued = false;

/**
 * Background drain for the shared queue: processes auto targets (and
 * any leftovers) one at a time without ever blocking capture. Guarded
 * so concurrent kicks coalesce, and re-kicked when items land mid-run.
 * `runSharedOcrQueue` waits while a batch run owns the queue instead
 * of throwing, so batch and auto never overlap.
 */
export function kickSharedOcrDrain(): void {
  if (drainQueued) return;
  drainQueued = true;
  void (async () => {
    try {
      while (sharedOcrQueue.size > 0) {
        try {
          await runSharedOcrQueue();
        } catch {
          break;
        }
      }
    } finally {
      drainQueued = false;
      if (sharedOcrQueue.size > 0) kickSharedOcrDrain();
    }
  })();
}
